package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.farmregistration.FarmRegistrationReqDTO;
import com.mycropdiary.api.dto.farmregistration.FarmRegistrationRespDTO;
import com.mycropdiary.api.dto.farmregistration.FarmRegistrationSummaryRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.farmregistration.FarmRegistration;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ForbiddenException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.farmregistration.FarmRegistrationRepository;
import com.mycropdiary.api.service.NotificationService;
import com.mycropdiary.api.mapper.FarmRegistrationMapper;
import com.mycropdiary.api.service.farmregistration.FarmRegistrationService;
import com.mycropdiary.api.util.EmailTemplateBuilder;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

/**
 * Lớp cài đặt nghiệp vụ quản lý hồ sơ đăng ký trang trại của người dùng (UC-09)
 * và phối hợp quy trình xét duyệt với quản trị viên (UC-39).
 * <p>
 * Luồng nghiệp vụ chính phía người dùng:
 * <ol>
 *   <li>Tạo yêu cầu đăng ký trang trại mới với trạng thái ban đầu {@code pending}, có kiểm tra tính hợp lệ
 *       của tọa độ đa giác ranh giới trên bản đồ (diện tích phải &gt; 0 m²), đồng thời gửi thông báo
 *       cho toàn bộ quản trị viên và người nộp đơn.</li>
 *   <li>Tra cứu danh sách (phân trang) và xem chi tiết hồ sơ đăng ký của chính mình.</li>
 *   <li>Chỉnh sửa hồ sơ đăng ký khi đơn vẫn đang ở trạng thái chờ duyệt ({@code pending}).</li>
 *   <li>Hủy hồ sơ đăng ký đang chờ duyệt ({@code pending} → {@code cancelled}) kèm gửi thông báo
 *       cho cả người nộp đơn và quản trị viên.</li>
 * </ol>
 * Mọi thao tác đều xác minh tài khoản người dùng đang ở trạng thái hoạt động và không bị khóa.
 */
@Service
@Transactional(readOnly = true)
public class FarmRegistrationServiceImpl implements FarmRegistrationService {

    /** Logger ghi nhận các sự kiện xử lý hồ sơ đăng ký trang trại. */
    private static final Logger log = LoggerFactory.getLogger(FarmRegistrationServiceImpl.class);

    /** Repository truy vấn và lưu trữ bản ghi yêu cầu đăng ký trang trại {@link FarmRegistration}. */
    private final FarmRegistrationRepository farmRegistrationRepository;

    /** Repository thao tác thực thể trang trại {@link Farm}. */
    private final FarmRepository farmRepository;

    /** Repository thao tác thành viên trang trại {@link FarmMember}. */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository tra cứu thông tin người dùng và danh sách quản trị viên hệ thống. */
    private final UserRepository userRepository;

    /** Service tạo thông báo nội bộ gửi tới người nộp đơn và quản trị viên. */
    private final NotificationService notificationService;

    /** Service gửi email (tùy chọn, không bắt buộc cấu hình trong môi trường dev/test). */
    @Autowired(required = false)
    private JavaMailSender mailSender;

    /** Địa chỉ email người gửi cấu hình trong {@code spring.mail.username}. */
    @Value("${spring.mail.username:}")
    private String mailFrom;

    /**
     * Khởi tạo {@code FarmRegistrationServiceImpl} với các repository và service phụ thuộc.
     *
     * @param farmRegistrationRepository repository quản lý đơn đăng ký trang trại
     * @param userRepository             repository quản lý người dùng
     * @param farmRepository             repository quản lý trang trại
     * @param farmMemberRepository       repository quản lý thành viên trang trại
     * @param notificationService        service gửi thông báo trong hệ thống
     */
    public FarmRegistrationServiceImpl(
            FarmRegistrationRepository farmRegistrationRepository,
            UserRepository userRepository,
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            NotificationService notificationService) {
        this.farmRegistrationRepository = farmRegistrationRepository;
        this.userRepository = userRepository;
        this.farmRepository = farmRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.notificationService = notificationService;
    }

    /**
     * Kiểm tra sự tồn tại và trạng thái hợp lệ của tài khoản người dùng trước khi thực hiện nghiệp vụ.
     *
     * @param userId ID của người dùng đang thực hiện yêu cầu
     * @return thực thể {@link User} đang hoạt động và không bị khóa
     * @throws ResourceNotFoundException nếu không tìm thấy tài khoản tương ứng với {@code userId}
     * @throws ForbiddenException        nếu tài khoản chưa kích hoạt hoặc đang bị khóa
     */
    private User validateAndGetActiveUser(Integer userId) {
        // Tra cứu tài khoản người dùng trong cơ sở dữ liệu
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Tài khoản người dùng không tồn tại."));
        // Chặn thao tác nếu tài khoản chưa kích hoạt email hoặc đã bị quản trị viên khóa
        if (!user.isActive() || user.isLocked()) {
            throw new ForbiddenException("Tài khoản chưa được kích hoạt hoặc đã bị khóa.");
        }
        return user;
    }

    /**
     * Gửi thông báo nội bộ đến tất cả quản trị viên hệ thống đang ở trạng thái hoạt động.
     *
     * @param title     tiêu đề thông báo
     * @param message   nội dung chi tiết thông báo
     * @param actionUrl đường dẫn điều hướng trên trang quản trị
     */
    private void notifyAdmins(String title, String message, String actionUrl) {
        // Bỏ qua an toàn nếu notificationService chưa được inject (ví dụ trong unit test độc lập)
        if (notificationService == null) {
            return;
        }
        // Lấy toàn bộ tài khoản có vai trò "admin" và trạng thái "active"
        List<User> admins = userRepository.findAllBySystemRoleIgnoreCaseAndAccountStatusIgnoreCase(
                "admin", "active");

        // Gửi thông báo lần lượt cho từng quản trị viên
        for (User admin : admins) {
            notificationService.createNotification(
                    admin.getId(),
                    title,
                    message,
                    "FARM_REGISTRATION",
                    actionUrl);
        }
    }

    /**
     * Gửi thông báo nội bộ tới một người dùng cụ thể (thường là chủ đơn đăng ký).
     *
     * @param userId    ID người dùng nhận thông báo
     * @param title     tiêu đề thông báo
     * @param message   nội dung thông báo
     * @param type      loại thông báo (ví dụ: {@code FARM_REGISTRATION})
     * @param actionUrl đường dẫn điều hướng khi người dùng nhấn vào thông báo
     */
    private void sendUserNotification(Integer userId, String title, String message, String type, String actionUrl) {
        if (notificationService != null) {
            notificationService.createNotification(userId, title, message, type, actionUrl);
        }
    }
    // ==================== UC-09: Các API phía người dùng ====================

    /**
     * Tạo mới một hồ sơ đăng ký trang trại ở trạng thái chờ duyệt ({@code pending}).
     * <p>
     * Luồng xử lý:
     * <ol>
     *   <li>Xác thực tài khoản người nộp đơn đang hoạt động.</li>
     *   <li>Nếu có cung cấp tọa độ ranh giới ({@code boundaryCoordinates}), tính diện tích đa giác
     *       và đảm bảo diện tích &gt; 0 m² (tối thiểu 3 đỉnh hợp lệ).</li>
     *   <li>Chuẩn hóa (trim) các trường thông tin, khởi tạo trạng thái {@code pending} và lưu vào DB.</li>
     *   <li>Gửi thông báo cho toàn bộ quản trị viên và xác nhận nộp đơn thành công cho người dùng.</li>
     * </ol>
     *
     * @param currentUserId ID người dùng đang đăng nhập nộp hồ sơ
     * @param request       dữ liệu đăng ký trang trại từ client
     * @return {@link FarmRegistrationRespDTO} chi tiết hồ sơ vừa tạo
     * @throws ResourceNotFoundException                           nếu người dùng không tồn tại
     * @throws ForbiddenException                                  nếu tài khoản chưa kích hoạt hoặc bị khóa
     * @throws com.mycropdiary.api.exception.BusinessRuleException nếu đa giác ranh giới có diện tích &le; 0 m²
     */
    @Override
    @Transactional
    public com.mycropdiary.api.dto.farmregistration.FarmRegistrationRespDTO createRegistration(
            Integer currentUserId, FarmRegistrationReqDTO request) {
        // Xác minh tài khoản người nộp đơn hợp lệ và đang hoạt động
        User applicantUser = validateAndGetActiveUser(currentUserId);

        // Bắt buộc có ít nhất một tài liệu chứng minh trang trại (không chấp nhận rỗng hoặc mảng "[]")
        String trimmedDocUrl = request.documentUrl() != null ? request.documentUrl().trim() : "";
        if (trimmedDocUrl.isEmpty() || "[]".equals(trimmedDocUrl.replaceAll("\\s+", ""))) {
            throw new BadRequestException("Vui lòng đính kèm ít nhất một tài liệu chứng minh trang trại.");
        }

        // BR-40: Vĩ độ và kinh độ phải được cung cấp cùng nhau hoặc cùng bỏ trống
        if ((request.latitude() == null) != (request.longitude() == null)) {
            throw new com.mycropdiary.api.exception.BadRequestException(
                    "Vĩ độ (latitude) và kinh độ (longitude) phải được cung cấp cùng nhau hoặc cùng bỏ trống (BR-40).");
        }

        // Kiểm tra tính hợp lệ hình học của vùng ranh giới trang trại nếu người dùng có khoanh vùng trên bản đồ
        if (request.boundaryCoordinates() != null && !request.boundaryCoordinates().isBlank()) {
            double areaM2 = com.mycropdiary.api.util.GeoAreaUtils.calculatePolygonAreaM2(request.boundaryCoordinates());
            if (areaM2 <= 0.0) {
                throw new com.mycropdiary.api.exception.BusinessRuleException(
                        "Diện tích vùng ranh giới trang trại trên bản đồ phải lớn hơn 0 m² (cần ít nhất 3 điểm hợp lệ).");
            }
        }

        // Khởi tạo thực thể hồ sơ đăng ký và chuẩn hóa các trường chuỗi đầu vào
        FarmRegistration registration = new FarmRegistration();
        registration.setUser(applicantUser);
        registration.setFarmName(request.farmName().trim());
        registration.setAddress(request.addressLine().trim());
        registration.setProvince(
                request.province() != null && !request.province().isBlank() ? request.province().trim() : null);
        registration.setDistrict(
                request.district() != null && !request.district().isBlank() ? request.district().trim() : null);
        registration.setWard(request.ward() != null && !request.ward().isBlank() ? request.ward().trim() : null);
        registration.setRegistrationNote(
                request.description() != null && !request.description().isBlank() ? request.description().trim()
                        : null);
        registration.setDocumentUrl(
                request.documentUrl() != null && !request.documentUrl().isBlank() ? request.documentUrl().trim()
                        : null);
        registration.setLatitude(request.latitude());
        registration.setLongitude(request.longitude());
        registration.setBoundaryCoordinates(
                request.boundaryCoordinates() != null && !request.boundaryCoordinates().isBlank()
                        ? request.boundaryCoordinates().trim()
                        : null);
        // Thiết lập trạng thái ban đầu là "pending" (chờ duyệt) và chưa có thông tin người duyệt
        registration.setRegistrationStatus("pending");
        registration.setReviewedBy(null);
        registration.setReviewedAt(null);

        FarmRegistration saved = farmRegistrationRepository.save(registration);

        // Gửi thông báo cho toàn bộ quản trị viên để tiếp nhận và xét duyệt hồ sơ mới
        notifyAdmins(
                "New farm registration",
                "A new farm registration has been submitted and requires your review.",
                "/admin/farm-registrations");

        // Gửi thông báo xác nhận cho người nộp đơn biết hồ sơ đang chờ xét duyệt
        sendUserNotification(
                currentUserId,
                "Đăng ký trang trại thành công",
                "Yêu cầu đăng ký trang trại " + saved.getFarmName()
                        + " đã được gửi và đang chờ quản trị viên xét duyệt.",
                "FARM_REGISTRATION",
                "/farm-registrations/" + saved.getId());

        return mapToUserResponse(saved);
    }

    /**
     * Lấy danh sách phân trang các hồ sơ đăng ký trang trại thuộc về người dùng hiện tại.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param pageable      thông tin phân trang và sắp xếp
     * @return {@link PageResp} chứa danh sách tóm tắt hồ sơ đăng ký ({@link FarmRegistrationSummaryRespDTO})
     * @throws ResourceNotFoundException nếu người dùng không tồn tại
     * @throws ForbiddenException        nếu tài khoản chưa kích hoạt hoặc bị khóa
     */
    @Override
    public PageResp<FarmRegistrationSummaryRespDTO> getMyRegistrations(Integer currentUserId, Pageable pageable) {
        // Đảm bảo tài khoản người dùng đang hoạt động trước khi truy vấn
        validateAndGetActiveUser(currentUserId);
        // Chỉ lấy các hồ sơ do chính currentUserId nộp
        Page<FarmRegistration> page = farmRegistrationRepository.findByApplicantUserId(currentUserId, pageable);
        return PageResp.map(page, this::mapToSummaryResponse);
    }

    /**
     * Xem thông tin chi tiết một hồ sơ đăng ký trang trại của chính người dùng.
     *
     * @param currentUserId  ID người dùng đang đăng nhập
     * @param registrationId ID hồ sơ đăng ký cần xem
     * @return {@link FarmRegistrationRespDTO} chi tiết hồ sơ đăng ký
     * @throws ResourceNotFoundException nếu người dùng hoặc hồ sơ không tồn tại (hoặc không thuộc sở hữu của người dùng)
     * @throws ForbiddenException        nếu tài khoản chưa kích hoạt hoặc bị khóa
     */
    @Override
    public com.mycropdiary.api.dto.farmregistration.FarmRegistrationRespDTO getMyRegistrationDetail(
            Integer currentUserId, Integer registrationId) {
        validateAndGetActiveUser(currentUserId);
        // Truy vấn kèm applicantUserId để ngăn người dùng xem trộm hồ sơ của người khác
        FarmRegistration registration = farmRegistrationRepository
                .findByIdAndApplicantUserId(registrationId, currentUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Yêu cầu đăng ký trang trại không tồn tại."));
        return mapToUserResponse(registration);
    }

    /**
     * Cập nhật thông tin hồ sơ đăng ký trang trại khi hồ sơ vẫn đang ở trạng thái chờ duyệt ({@code pending}).
     *
     * @param currentUserId  ID người dùng đang đăng nhập (chủ hồ sơ)
     * @param registrationId ID hồ sơ cần chỉnh sửa
     * @param request        dữ liệu cập nhật mới
     * @return {@link FarmRegistrationRespDTO} chi tiết hồ sơ sau khi cập nhật
     * @throws ResourceNotFoundException                           nếu người dùng hoặc hồ sơ không tồn tại / không thuộc sở hữu
     * @throws ForbiddenException                                  nếu tài khoản chưa kích hoạt hoặc bị khóa
     * @throws BadRequestException                                 nếu hồ sơ không còn ở trạng thái {@code pending}
     * @throws com.mycropdiary.api.exception.BusinessRuleException nếu đa giác ranh giới mới có diện tích &le; 0 m²
     */
    @Override
    @Transactional
    public com.mycropdiary.api.dto.farmregistration.FarmRegistrationRespDTO updateRegistration(
            Integer currentUserId, Integer registrationId, FarmRegistrationReqDTO request) {
        validateAndGetActiveUser(currentUserId);
        // Tìm hồ sơ thuộc quyền sở hữu của người dùng hiện tại
        FarmRegistration registration = farmRegistrationRepository
                .findByIdAndApplicantUserId(registrationId, currentUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Yêu cầu đăng ký trang trại không tồn tại."));

        // Chỉ cho phép chỉnh sửa khi hồ sơ chưa được xét duyệt (vẫn đang ở trạng thái pending)
        if (!"pending".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException("Chỉ có thể chỉnh sửa yêu cầu đăng ký trang trại đang ở trạng thái chờ duyệt (PENDING).");
        }

        // Kiểm tra lại diện tích đa giác ranh giới nếu có dữ liệu tọa độ mới
        if (request.boundaryCoordinates() != null && !request.boundaryCoordinates().isBlank()) {
            double areaM2 = com.mycropdiary.api.util.GeoAreaUtils.calculatePolygonAreaM2(request.boundaryCoordinates());
            if (areaM2 <= 0.0) {
                throw new com.mycropdiary.api.exception.BusinessRuleException(
                        "Diện tích vùng ranh giới trang trại trên bản đồ phải lớn hơn 0 m² (cần ít nhất 3 điểm hợp lệ).");
            }
        }

        // Ghi đè các thông tin hồ sơ đã được chuẩn hóa (trim)
        registration.setFarmName(request.farmName().trim());
        registration.setAddress(request.addressLine().trim());
        registration.setProvince(
                request.province() != null && !request.province().isBlank() ? request.province().trim() : null);
        registration.setDistrict(
                request.district() != null && !request.district().isBlank() ? request.district().trim() : null);
        registration.setWard(
                request.ward() != null && !request.ward().isBlank() ? request.ward().trim() : null);
        registration.setRegistrationNote(
                request.description() != null && !request.description().isBlank() ? request.description().trim() : null);
        registration.setDocumentUrl(
                request.documentUrl() != null && !request.documentUrl().isBlank() ? request.documentUrl().trim() : null);
        registration.setLatitude(request.latitude());
        registration.setLongitude(request.longitude());
        registration.setBoundaryCoordinates(
                request.boundaryCoordinates() != null && !request.boundaryCoordinates().isBlank()
                        ? request.boundaryCoordinates().trim()
                        : null);

        FarmRegistration updated = farmRegistrationRepository.save(registration);
        return mapToUserResponse(updated);
    }

    /**
     * Hủy một hồ sơ đăng ký trang trại đang ở trạng thái chờ duyệt ({@code pending}).
     * <p>
     * Kiểm tra rõ ràng từng trạng thái hiện tại ({@code cancelled}, {@code approved}, {@code rejected})
     * để trả về thông báo lỗi chính xác nếu không thể hủy. Sau khi chuyển sang {@code cancelled},
     * hệ thống gửi thông báo cho cả chủ đơn và toàn bộ quản trị viên.
     *
     * @param currentUserId  ID người dùng đang đăng nhập (chủ hồ sơ)
     * @param registrationId ID hồ sơ cần hủy
     * @return {@link FarmRegistrationRespDTO} chi tiết hồ sơ với trạng thái {@code cancelled}
     * @throws ResourceNotFoundException nếu người dùng hoặc hồ sơ không tồn tại / không thuộc sở hữu
     * @throws ForbiddenException        nếu tài khoản chưa kích hoạt hoặc bị khóa
     * @throws BadRequestException       nếu hồ sơ đã bị hủy, đã được duyệt, đã bị từ chối hoặc không ở trạng thái {@code pending}
     */
    @Override
    @Transactional
    public com.mycropdiary.api.dto.farmregistration.FarmRegistrationRespDTO cancelRegistration(
            Integer currentUserId, Integer registrationId) {
        validateAndGetActiveUser(currentUserId);
        // Chỉ cho phép chủ đơn hủy hồ sơ của chính mình
        FarmRegistration registration = farmRegistrationRepository
                .findByIdAndApplicantUserId(registrationId, currentUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Yêu cầu đăng ký trang trại không tồn tại."));

        // Kiểm tra máy trạng thái (state machine) để trả về thông báo lỗi cụ thể theo từng trạng thái không hợp lệ
        if ("cancelled".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException("Yêu cầu đăng ký trang trại đã bị hủy trước đó.");
        }
        if ("approved".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException("Không thể hủy yêu cầu đăng ký trang trại đã được duyệt.");
        }
        if ("rejected".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException("Không thể hủy yêu cầu đăng ký trang trại đã bị từ chối.");
        }
        // Rào chắn cuối đảm bảo chỉ trạng thái "pending" mới được chuyển sang "cancelled"
        if (!"pending".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException("Chỉ có thể hủy yêu cầu đăng ký trang trại đang ở trạng thái PENDING.");
        }

        // Chuyển trạng thái hồ sơ sang đã hủy và lưu xuống cơ sở dữ liệu
        registration.setRegistrationStatus("cancelled");

        FarmRegistration updated = farmRegistrationRepository.save(registration);

        // Thông báo cho người nộp đơn xác nhận hủy thành công
        sendUserNotification(
                currentUserId,
                "Đã hủy yêu cầu đăng ký",
                "Yêu cầu đăng ký trang trại " + updated.getFarmName()
                        + " đã được hủy thành công.",
                "FARM_REGISTRATION",
                "/farm-registrations/" + updated.getId());

        // Thông báo cho quản trị viên biết đơn chờ duyệt đã được người dùng chủ động hủy
        notifyAdmins(
                "Farm registration cancelled",
                "A user has cancelled a pending farm registration.",
                "/admin/farm-registrations");

        return mapToUserResponse(updated);
    }

    /** Mapper chuyển đổi thực thể {@link FarmRegistration} sang các DTO phản hồi. */
    private final FarmRegistrationMapper farmRegistrationMapper = new FarmRegistrationMapper();

    /**
     * Chuyển đổi thực thể {@link FarmRegistration} sang DTO chi tiết trả về cho người dùng.
     *
     * @param reg thực thể hồ sơ đăng ký trang trại
     * @return {@link FarmRegistrationRespDTO} chi tiết hồ sơ
     */
    private FarmRegistrationRespDTO mapToUserResponse(FarmRegistration reg) {
        return farmRegistrationMapper.toUserResponse(reg);
    }

    /**
     * Chuyển đổi thực thể {@link FarmRegistration} sang DTO tóm tắt phục vụ hiển thị danh sách phân trang.
     *
     * @param reg thực thể hồ sơ đăng ký trang trại
     * @return {@link FarmRegistrationSummaryRespDTO} thông tin tóm tắt hồ sơ
     */
    private FarmRegistrationSummaryRespDTO mapToSummaryResponse(FarmRegistration reg) {
        return farmRegistrationMapper.toSummaryResponse(reg);
    }
}
