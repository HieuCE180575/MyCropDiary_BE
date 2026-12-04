package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.farm.AdminFarmRegRespDTO;
import com.mycropdiary.api.dto.farm.HandleFarmRegReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.farmregistration.FarmRegistration;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ForbiddenException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.AdminFarmRegMapper;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.farmregistration.FarmRegistrationRepository;
import com.mycropdiary.api.service.NotificationService;
import com.mycropdiary.api.service.farmregistration.AdminFarmRegService;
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
import java.util.Map;

/**
 * Triển khai dịch vụ quản trị và xét duyệt hồ sơ đăng ký trang trại dành cho quản trị viên (Admin).
 * <p>
 * Hỗ trợ xem danh sách phân trang theo trạng thái, xem chi tiết, hiệu chỉnh thông tin đơn đăng ký
 * và thực hiện nghiệp vụ phê duyệt ({@code APPROVED}) hoặc từ chối ({@code REJECTED}) cho cả đơn
 * tạo trang trại mới lẫn đơn yêu cầu cập nhật thông tin trang trại hiện có.
 */
@Service
@Transactional(readOnly = true)
public class AdminFarmRegServiceImpl implements AdminFarmRegService {

    /** Logger ghi nhận các cảnh báo khi gửi thông báo trong ứng dụng hoặc gửi email thất bại. */
    private static final Logger log = LoggerFactory.getLogger(AdminFarmRegServiceImpl.class);

    /** Repository thao tác với bảng đơn đăng ký trang trại ({@code farm_registrations}). */
    private final FarmRegistrationRepository farmRegistrationRepository;

    /** Repository thao tác với bảng trang trại ({@code farms}) khi tạo mới hoặc cập nhật sau duyệt. */
    private final FarmRepository farmRepository;

    /** Repository quản lý thành viên trang trại để gắn người nộp đơn làm chủ trang trại ({@code owner}). */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository quản lý tài khoản người dùng để xác thực Admin và nâng vai trò hệ thống lên {@code owner}. */
    private final UserRepository userRepository;

    /** Dịch vụ tạo thông báo trong ứng dụng (in-app notification) cho người nộp đơn. */
    private final NotificationService notificationService;

    /** Mapper chuyển đổi entity {@link FarmRegistration} sang DTO phản hồi dành cho Admin. */
    private final AdminFarmRegMapper adminFarmRegMapper;

    /** Bộ gửi email SMTP của Spring (tùy chọn, có thể {@code null} ở môi trường chưa cấu hình mail). */
    @Autowired(required = false)
    private JavaMailSender mailSender;

    /** Địa chỉ email người gửi mặc định lấy từ cấu hình {@code spring.mail.username}. */
    @Value("${spring.mail.username:}")
    private String mailFrom;

    /**
     * Constructor chính do Spring tiêm các phụ thuộc cần thiết.
     *
     * @param farmRegistrationRepository repository đơn đăng ký trang trại
     * @param userRepository             repository người dùng
     * @param farmRepository             repository trang trại
     * @param farmMemberRepository       repository thành viên trang trại
     * @param notificationService        dịch vụ thông báo trong ứng dụng
     * @param adminFarmRegMapper         mapper chuyển đổi dữ liệu; nếu {@code null} sẽ tự khởi tạo mới
     */
    @Autowired
    public AdminFarmRegServiceImpl(
            FarmRegistrationRepository farmRegistrationRepository,
            UserRepository userRepository,
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            NotificationService notificationService,
            AdminFarmRegMapper adminFarmRegMapper) {
        this.farmRegistrationRepository = farmRegistrationRepository;
        this.userRepository = userRepository;
        this.farmRepository = farmRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.notificationService = notificationService;
        // Fallback khởi tạo mapper mặc định nếu bean không được truyền vào
        this.adminFarmRegMapper = adminFarmRegMapper != null ? adminFarmRegMapper : new AdminFarmRegMapper();
    }

    /**
     * Constructor phụ không yêu cầu truyền {@link AdminFarmRegMapper}, thuận tiện cho kiểm thử đơn vị.
     *
     * @param farmRegistrationRepository repository đơn đăng ký trang trại
     * @param farmRepository             repository trang trại
     * @param farmMemberRepository       repository thành viên trang trại
     * @param userRepository             repository người dùng
     * @param notificationService        dịch vụ thông báo trong ứng dụng
     */
    public AdminFarmRegServiceImpl(
            FarmRegistrationRepository farmRegistrationRepository,
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            UserRepository userRepository,
            NotificationService notificationService) {
        this(farmRegistrationRepository, userRepository, farmRepository, farmMemberRepository, notificationService, new AdminFarmRegMapper());
    }

    /**
     * Lấy danh sách đơn đăng ký trang trại có phân trang và tùy chọn lọc theo trạng thái.
     *
     * @param status   trạng thái cần lọc (ví dụ: {@code pending}, {@code approved}, {@code rejected});
     *                 nếu rỗng hoặc {@code null} sẽ lấy tất cả
     * @param pageable thông tin phân trang và sắp xếp
     * @return trang kết quả {@link PageResp} chứa danh sách {@link AdminFarmRegRespDTO}
     */
    @Override
    public PageResp<AdminFarmRegRespDTO> getRegistrations(String status, Pageable pageable) {
        Page<FarmRegistration> page;
        // Nếu có truyền trạng thái lọc thì chuẩn hóa về chữ thường để khớp dữ liệu lưu trong DB
        if (status != null && !status.isBlank()) {
            page = farmRegistrationRepository.findByStatusString(status.trim().toLowerCase(), pageable);
        } else {
            // Không lọc trạng thái -> truy vấn toàn bộ đơn theo phân trang
            page = farmRegistrationRepository.findAll(pageable);
        }
        return PageResp.map(page, adminFarmRegMapper::toAdminResponse);
    }

    /**
     * Lấy thông tin chi tiết của một đơn đăng ký trang trại theo mã định danh.
     *
     * @param registrationId mã ID của đơn đăng ký
     * @return {@link AdminFarmRegRespDTO} chi tiết hồ sơ
     * @throws ResourceNotFoundException nếu không tìm thấy đơn đăng ký
     */
    @Override
    public AdminFarmRegRespDTO getRegistrationById(Integer registrationId) {
        FarmRegistration registration = farmRegistrationRepository.findById(registrationId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Không tìm thấy đơn đăng ký trang trại với ID: " + registrationId));
        return adminFarmRegMapper.toAdminResponse(registration);
    }

    /**
     * Cho phép quản trị viên chỉnh sửa nhanh thông tin trên đơn đăng ký trang trại trước hoặc sau khi duyệt.
     * <p>
     * Chấp nhận nhiều khóa tương đương từ client (như {@code farmName}/{@code name},
     * {@code addressLine}/{@code address}, {@code description}/{@code registrationNote}) để đảm bảo linh hoạt.
     *
     * @param registrationId mã ID đơn đăng ký cần cập nhật
     * @param updates        bản đồ chứa các trường cần cập nhật
     * @return {@link AdminFarmRegRespDTO} sau khi lưu thay đổi
     * @throws ResourceNotFoundException nếu không tìm thấy đơn đăng ký
     */
    @Override
    @Transactional
    public AdminFarmRegRespDTO updateRegistration(Integer registrationId, Map<String, Object> updates) {
        // Tìm đơn đăng ký cần hiệu chỉnh; báo lỗi 404 nếu không tồn tại
        FarmRegistration registration = farmRegistrationRepository.findById(registrationId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Không tìm thấy đơn đăng ký trang trại với ID: " + registrationId));

        if (updates != null) {
            // Cập nhật tên trang trại (hỗ trợ cả key "farmName" và alias "name")
            Object farmName = updates.get("farmName") != null ? updates.get("farmName") : updates.get("name");
            if (farmName != null && !String.valueOf(farmName).isBlank()) {
                registration.setFarmName(String.valueOf(farmName).trim());
            }
            // Cập nhật địa chỉ chi tiết (hỗ trợ cả key "addressLine" và "address")
            Object address = updates.get("addressLine") != null ? updates.get("addressLine") : updates.get("address");
            if (address != null && !String.valueOf(address).isBlank()) {
                registration.setAddress(String.valueOf(address).trim());
            }
            // Cập nhật đơn vị hành chính (Tỉnh/Thành phố, Quận/Huyện, Phường/Xã); cho phép xóa về null nếu truyền rỗng
            if (updates.containsKey("province")) {
                Object v = updates.get("province");
                registration.setProvince(v != null && !String.valueOf(v).isBlank() ? String.valueOf(v).trim() : null);
            }
            if (updates.containsKey("district")) {
                Object v = updates.get("district");
                registration.setDistrict(v != null && !String.valueOf(v).isBlank() ? String.valueOf(v).trim() : null);
            }
            if (updates.containsKey("ward")) {
                Object v = updates.get("ward");
                registration.setWard(v != null && !String.valueOf(v).isBlank() ? String.valueOf(v).trim() : null);
            }
            // Cập nhật mô tả / ghi chú đăng ký (hỗ trợ cả key "description" và "registrationNote")
            if (updates.containsKey("description") || updates.containsKey("registrationNote")) {
                Object v = updates.get("description") != null ? updates.get("description") : updates.get("registrationNote");
                registration.setRegistrationNote(v != null ? String.valueOf(v).trim() : null);
            }
        }

        FarmRegistration saved = farmRegistrationRepository.save(registration);
        return adminFarmRegMapper.toAdminResponse(saved);
    }

    /**
     * Xử lý quyết định xét duyệt (phê duyệt hoặc từ chối) đối với một đơn đăng ký trang trại đang chờ duyệt.
     *
     * @param adminUserId    mã ID của quản trị viên thực hiện xét duyệt
     * @param registrationId mã ID đơn đăng ký cần xử lý
     * @param request        yêu cầu chứa hành động ({@code APPROVED} / {@code REJECTED}) và lý do từ chối (nếu có)
     * @return {@link AdminFarmRegRespDTO} phản ánh kết quả sau khi xét duyệt
     * @throws ResourceNotFoundException nếu không tìm thấy tài khoản Admin hoặc đơn đăng ký
     * @throws ForbiddenException        nếu người thực hiện không có vai trò {@code admin}
     * @throws BadRequestException       nếu đơn không còn ở trạng thái {@code pending} hoặc thiếu lý do từ chối
     */
    @Override
    @Transactional
    public AdminFarmRegRespDTO handleRegistration(Integer adminUserId, Integer registrationId, HandleFarmRegReqDTO request) {
        // Bước 1: Kiểm tra tài khoản quản trị viên thực hiện thao tác có tồn tại hay không
        User adminUser = userRepository.findById(adminUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản admin với ID: " + adminUserId));

        // Bước 2: Xác thực vai trò hệ thống bắt buộc phải là "admin"
        if (!"admin".equalsIgnoreCase(adminUser.getSystemRole())) {
            throw new ForbiddenException("Chỉ quản trị viên mới có quyền xét duyệt đơn đăng ký.");
        }

        // Bước 3: Tìm đơn đăng ký cần xét duyệt
        FarmRegistration registration = farmRegistrationRepository.findById(registrationId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Không tìm thấy đơn đăng ký trang trại với ID: " + registrationId));

        // Bước 4: Chỉ cho phép xét duyệt các đơn đang ở trạng thái "pending" để tránh xử lý trùng lặp
        if (!"pending".equalsIgnoreCase(registration.getRegistrationStatus())) {
            throw new BadRequestException(
                    "Đơn đăng ký này đã được xử lý trước đó (trạng thái hiện tại: "
                            + registration.getRegistrationStatus() + "). Không thể xử lý lại.");
        }

        // Bước 5: Điều hướng sang luồng phê duyệt hoặc từ chối theo hành động yêu cầu
        String action = request.action().toUpperCase();
        if ("APPROVED".equals(action)) {
            return handleApproval(registration, adminUser);
        } else {
            return handleRejection(registration, adminUser, request.rejectionReason());
        }
    }

    /**
     * Thực hiện quy trình phê duyệt hồ sơ đăng ký trang trại.
     * <p>
     * Quy trình gồm các bước:
     * <ol>
     *     <li>Tạo mới {@link Farm} (nếu là đơn đăng ký mới) hoặc tải lại {@link Farm} hiện có (nếu là đơn yêu cầu cập nhật).</li>
     *     <li>Sao chép toàn bộ thông tin tên, địa chỉ, mô tả, tọa độ GPS, ranh giới và bản đồ vào trang trại.</li>
     *     <li>Thêm người nộp đơn làm thành viên với vai trò {@code owner} nếu chưa tồn tại trong {@code farm_members}.</li>
     *     <li>Nâng vai trò hệ thống của người nộp đơn từ {@code user} lên {@code owner}.</li>
     *     <li>Đánh dấu đơn là {@code approved}, lưu thông tin người duyệt, thời điểm duyệt và ID trang trại kết quả.</li>
     *     <li>Gửi thông báo trong ứng dụng và email chúc mừng tới người nộp đơn.</li>
     * </ol>
     *
     * @param registration đơn đăng ký trang trại cần phê duyệt
     * @param adminUser    tài khoản quản trị viên thực hiện phê duyệt
     * @return {@link AdminFarmRegRespDTO} sau khi phê duyệt
     */
    private AdminFarmRegRespDTO handleApproval(FarmRegistration registration, User adminUser) {
        Farm farm;
        // Nếu đơn đã gắn sẵn resultingFarmId -> đây là yêu cầu cập nhật thông tin cho trang trại đang tồn tại
        boolean isUpdateRequest = registration.getResultingFarmId() != null;
        if (isUpdateRequest) {
            // Tải trang trại cũ cần cập nhật; phòng hờ trường hợp không tìm thấy thì tạo đối tượng mới
            farm = farmRepository.findById(registration.getResultingFarmId()).orElseGet(Farm::new);
        } else {
            // Đơn đăng ký mới hoàn toàn -> khởi tạo trang trại mới và ghi nhận người tạo
            farm = new Farm();
            farm.setCreatedBy(registration.getUser());
        }
        // Đồng bộ các thông tin cơ bản từ hồ sơ sang trang trại
        farm.setFarmName(registration.getFarmName());
        farm.setAddress(registration.getAddress());
        // Loại bỏ tiền tố hệ thống "[Cập nhật trang trại #ID]" (nếu có) trước khi lưu vào mô tả trang trại
        String note = registration.getRegistrationNote();
        if (note != null) {
            note = note.replaceFirst("^\\[Cập nhật trang trại #\\d+\\]\\s*", "");
        }
        farm.setDescription(note);
        // Sao chép tọa độ địa lý (vĩ độ, kinh độ) và đa giác ranh giới trang trại
        farm.setLatitude(registration.getLatitude());
        farm.setLongitude(registration.getLongitude());
        farm.setBoundaryCoordinates(registration.getBoundaryCoordinates());
        // Nếu hồ sơ có đính kèm tài liệu/bản đồ thì cập nhật làm bản đồ trang trại
        if (registration.getDocumentUrl() != null && !registration.getDocumentUrl().isBlank()) {
            farm.setFarmMapUrl(registration.getDocumentUrl());
        }
        // Kích hoạt trang trại và lưu vào cơ sở dữ liệu để có ID chính thức
        farm.setFarmStatus("active");
        farm = farmRepository.save(farm);

        // Đảm bảo người nộp đơn có bản ghi thành viên vai trò "owner" đang hoạt động trong trang trại
        if (!isUpdateRequest || farmMemberRepository.findByFarmIdAndUserId(farm.getId(), registration.getUser().getId()).isEmpty()) {
            FarmMember ownerMember = new FarmMember(farm, registration.getUser(), "owner", "active");
            farmMemberRepository.save(ownerMember);
        }

        // Nếu tài khoản nộp đơn vẫn đang ở vai trò cơ bản "user" thì nâng quyền hệ thống lên "owner"
        User applicant = registration.getUser();
        if (applicant != null && "user".equalsIgnoreCase(applicant.getSystemRole())) {
            applicant.setSystemRole("owner");
            userRepository.save(applicant);
        }

        // Cập nhật trạng thái hồ sơ sang "approved" và lưu vết xét duyệt
        registration.setRegistrationStatus("approved");
        registration.setReviewedBy(adminUser);
        registration.setReviewedAt(Instant.now());
        registration.setResultingFarmId(farm.getId());
        farmRegistrationRepository.save(registration);

        // Gửi thông báo trong ứng dụng với tiêu đề, nội dung và đường dẫn điều hướng phù hợp từng loại đơn
        sendUserNotification(
                registration.getUser().getId(),
                isUpdateRequest ? "Yêu cầu cập nhật trang trại được phê duyệt" : "Đăng ký trang trại được phê duyệt",
                isUpdateRequest
                        ? "Yêu cầu chỉnh sửa thông tin trang trại \"" + farm.getFarmName()
                                + "\" của bạn đã được phê duyệt và áp dụng."
                        : "Chúc mừng! Trang trại " + farm.getFarmName()
                                + " của bạn đã được phê duyệt. Bạn hiện có thể bắt đầu quản lý trang trại.",
                "FARM_REGISTRATION",
                isUpdateRequest ? "/farms/" + farm.getId() : "/dashboard");

        // Gửi email thông báo phê duyệt tới người nộp đơn (không chặn giao dịch nếu lỗi SMTP)
        sendApprovalEmail(registration, farm);
        return adminFarmRegMapper.toAdminResponse(registration);
    }

    /**
     * Thực hiện quy trình từ chối hồ sơ đăng ký trang trại.
     * <p>
     * Bắt buộc quản trị viên phải cung cấp lý do từ chối hợp lệ (không rỗng và tối đa 1000 ký tự),
     * sau đó cập nhật trạng thái đơn sang {@code rejected}, gửi thông báo trong ứng dụng và email phản hồi.
     *
     * @param registration    đơn đăng ký trang trại bị từ chối
     * @param adminUser       tài khoản quản trị viên thực hiện từ chối
     * @param rejectionReason lý do từ chối do quản trị viên nhập
     * @return {@link AdminFarmRegRespDTO} sau khi từ chối
     * @throws BadRequestException nếu lý do từ chối bị bỏ trống hoặc dài quá 1000 ký tự
     */
    private AdminFarmRegRespDTO handleRejection(FarmRegistration registration, User adminUser, String rejectionReason) {
        // Kiểm tra bắt buộc phải có lý do từ chối để người dùng biết cần bổ sung/sửa gì
        if (rejectionReason == null || rejectionReason.isBlank()) {
            throw new BadRequestException("Vui lòng cung cấp lý do từ chối đơn đăng ký.");
        }
        // Cắt khoảng trắng thừa và kiểm tra giới hạn độ dài tối đa 1000 ký tự
        String trimmedReason = rejectionReason.trim();
        if (trimmedReason.length() > 1000) {
            throw new BadRequestException("Lý do từ chối không được vượt quá 1000 ký tự.");
        }

        // Lưu trạng thái từ chối, người duyệt, thời điểm duyệt và lý do từ chối
        registration.setRegistrationStatus("rejected");
        registration.setReviewedBy(adminUser);
        registration.setReviewedAt(Instant.now());
        registration.setRejectionReason(trimmedReason);
        farmRegistrationRepository.save(registration);

        // Xác định loại đơn (cập nhật hay tạo mới) để soạn nội dung thông báo tương ứng
        boolean isUpdateRequest = registration.getResultingFarmId() != null;
        sendUserNotification(
                registration.getUser().getId(),
                isUpdateRequest ? "Yêu cầu cập nhật trang trại bị từ chối" : "Đăng ký trang trại bị từ chối",
                isUpdateRequest
                        ? "Yêu cầu chỉnh sửa thông tin trang trại \"" + registration.getFarmName()
                                + "\" đã bị từ chối. Lý do: " + trimmedReason
                        : "Yêu cầu đăng ký trang trại " + registration.getFarmName()
                                + " đã bị từ chối. Lý do: " + trimmedReason,
                "FARM_REGISTRATION",
                "/farms/registrations/" + registration.getId());

        // Gửi email thông báo kết quả từ chối kèm lý do chi tiết tới người nộp đơn
        sendRejectionEmail(registration, trimmedReason);
        return adminFarmRegMapper.toAdminResponse(registration);
    }

    /**
     * Gửi thông báo trong ứng dụng (in-app notification) cho người dùng một cách an toàn.
     * <p>
     * Nếu dịch vụ thông báo gặp sự cố, chỉ ghi log cảnh báo để không làm hỏng giao dịch xét duyệt chính.
     *
     * @param userId    mã ID người nhận thông báo
     * @param title     tiêu đề thông báo
     * @param message   nội dung chi tiết thông báo
     * @param type      loại thông báo (ví dụ: {@code FARM_REGISTRATION})
     * @param actionUrl đường dẫn điều hướng khi người dùng nhấn vào thông báo
     */
    private void sendUserNotification(Integer userId, String title, String message, String type, String actionUrl) {
        if (notificationService == null || userId == null) {
            return;
        }
        try {
            notificationService.createNotification(userId, title, message, type, actionUrl);
        } catch (Exception e) {
            // Bắt ngoại lệ để lỗi tạo notification không làm rollback kết quả duyệt/từ chối đơn
            log.warn("Không thể tạo notification cho userId {}: {}", userId, e.getMessage());
        }
    }

    /**
     * Gửi email HTML chúc mừng khi đơn đăng ký trang trại được phê duyệt.
     *
     * @param registration hồ sơ đăng ký đã được duyệt
     * @param farm         trang trại vừa được tạo hoặc cập nhật
     */
    private void sendApprovalEmail(FarmRegistration registration, Farm farm) {
        // Bỏ qua nếu hệ thống không cấu hình JavaMailSender
        if (mailSender == null) return;
        try {
            User applicant = registration.getUser();
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            // Fallback khởi tạo MimeMessage nếu mock mailSender trong test trả về null
            if (mimeMessage == null) mimeMessage = new JavaMailSenderImpl().createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            if (mailFrom != null && !mailFrom.isBlank()) helper.setFrom(mailFrom, "MyCropDiary");
            helper.setTo(applicant.getEmail());
            helper.setSubject("[MyCropDiary] Chúc mừng! Đơn đăng ký trang trại của bạn đã được phê duyệt");
            // Dựng nội dung email HTML từ template chuẩn gồm họ tên, tên trang trại và mã trang trại
            helper.setText(EmailTemplateBuilder.buildFarmApprovedEmail(applicant.getFullName(), farm.getFarmName(), farm.getFarmCode()), true);
            mailSender.send(mimeMessage);
        } catch (Exception e) {
            log.warn("Không thể gửi email thông báo duyệt trang trại tới {}: {}", registration.getUser().getEmail(), e.getMessage());
        }
    }

    /**
     * Gửi email HTML thông báo kết quả từ chối hồ sơ đăng ký trang trại kèm lý do.
     *
     * @param registration    hồ sơ đăng ký bị từ chối
     * @param rejectionReason lý do từ chối đã chuẩn hóa
     */
    private void sendRejectionEmail(FarmRegistration registration, String rejectionReason) {
        // Bỏ qua nếu hệ thống không cấu hình JavaMailSender
        if (mailSender == null) return;
        try {
            User applicant = registration.getUser();
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            // Fallback khởi tạo MimeMessage nếu mock mailSender trong test trả về null
            if (mimeMessage == null) mimeMessage = new JavaMailSenderImpl().createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            if (mailFrom != null && !mailFrom.isBlank()) helper.setFrom(mailFrom, "MyCropDiary");
            helper.setTo(applicant.getEmail());
            helper.setSubject("[MyCropDiary] Kết quả thẩm định đơn đăng ký trang trại");
            // Dựng nội dung email HTML thông báo từ chối kèm lý do chi tiết
            helper.setText(EmailTemplateBuilder.buildFarmRejectedEmail(applicant.getFullName(), registration.getFarmName(), rejectionReason), true);
            mailSender.send(mimeMessage);
        } catch (Exception e) {
            log.warn("Không thể gửi email thông báo từ chối trang trại tới {}: {}", registration.getUser().getEmail(), e.getMessage());
        }
    }
}
