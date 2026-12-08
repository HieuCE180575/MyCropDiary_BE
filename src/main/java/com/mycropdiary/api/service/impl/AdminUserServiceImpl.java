package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.admin.CreateAdminUserReqDTO;
import com.mycropdiary.api.dto.admin.UpdateUserStatusReqDTO;
import com.mycropdiary.api.dto.admin.UserRespDTO;
import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.entity.AccountToken;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.AccountTokenRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.mapper.UserMapper;
import com.mycropdiary.api.service.admin.AdminUserService;
import com.mycropdiary.api.util.EmailTemplateBuilder;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Triển khai dịch vụ quản trị tài khoản người dùng dành cho quản trị viên (Admin).
 * <p>
 * Hỗ trợ tìm kiếm/lọc phân trang người dùng (kèm dữ liệu mở rộng về trang trại và vùng canh tác phụ trách),
 * xem chi tiết, khóa/mở khóa tài khoản, cập nhật hồ sơ/vai trò (có cơ chế bảo vệ chống Admin tự khóa
 * hoặc tự hạ quyền của chính mình) và tạo mới tài khoản kèm luồng sinh OTP + gửi email kích hoạt.
 */
@Service
@Transactional
public class AdminUserServiceImpl implements AdminUserService {

    /** Logger ghi nhận tiến trình gửi email kích hoạt và các lỗi phát sinh. */
    private static final Logger log = LoggerFactory.getLogger(AdminUserServiceImpl.class);

    /** Repository thao tác với bảng tài khoản người dùng ({@code users}). */
    private final UserRepository userRepository;

    /** Repository thành viên trang trại dùng để gắn danh sách trang trại mà người dùng tham gia. */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository phân công vùng trồng cho nhân viên, dùng để làm giàu dữ liệu chi tiết người dùng. */
    private final StaffZoneAssignmentRepository staffZoneAssignmentRepository;

    /** Repository lưu trữ mã OTP kích hoạt tài khoản (tùy chọn). */
    private final AccountTokenRepository accountTokenRepository;

    /** Bộ mã hóa mật khẩu và mã OTP (BCrypt) của Spring Security (tùy chọn). */
    private final PasswordEncoder passwordEncoder;

    /** Bộ gửi email SMTP dùng để gửi mã OTP kích hoạt tài khoản mới (tùy chọn). */
    private final JavaMailSender mailSender;

    /** Địa chỉ email người gửi mặc định lấy từ cấu hình {@code spring.mail.username}. */
    @Value("${spring.mail.username:}")
    private String mailFrom;

    /** Thời hạn hiệu lực của mã OTP kích hoạt (tính theo phút, mặc định 10 phút). */
    @Value("${app.otp.expiration-minutes:10}")
    private long otpExpirationMinutes;

    /**
     * Constructor chính do Spring tiêm phụ thuộc (các thành phần OTP/mã hóa/email là tùy chọn
     * để ứng dụng vẫn chạy tốt trong môi trường dev hoặc unit test tối giản).
     *
     * @param userRepository                repository người dùng
     * @param farmMemberRepository          repository thành viên trang trại
     * @param staffZoneAssignmentRepository repository phân công vùng trồng
     * @param accountTokenRepository        repository token OTP (tùy chọn)
     * @param passwordEncoder               bộ mã hóa mật khẩu (tùy chọn)
     * @param mailSender                    bộ gửi email (tùy chọn)
     */
    @org.springframework.beans.factory.annotation.Autowired
    public AdminUserServiceImpl(
            UserRepository userRepository,
            FarmMemberRepository farmMemberRepository,
            StaffZoneAssignmentRepository staffZoneAssignmentRepository,
            @org.springframework.beans.factory.annotation.Autowired(required = false) AccountTokenRepository accountTokenRepository,
            @org.springframework.beans.factory.annotation.Autowired(required = false) PasswordEncoder passwordEncoder,
            @org.springframework.beans.factory.annotation.Autowired(required = false) JavaMailSender mailSender
    ) {
        this.userRepository = userRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.staffZoneAssignmentRepository = staffZoneAssignmentRepository;
        this.accountTokenRepository = accountTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.mailSender = mailSender;
    }

    /**
     * Constructor rút gọn chỉ cần {@link UserRepository}, thuận tiện cho việc viết kiểm thử đơn vị.
     *
     * @param userRepository repository người dùng
     */
    public AdminUserServiceImpl(UserRepository userRepository) {
        this(userRepository, null, null, null, null, null);
    }

    /**
     * Lấy danh sách người dùng phân trang có hỗ trợ lọc theo trạng thái tài khoản và tìm kiếm từ khóa.
     * <p>
     * Dữ liệu trả về được làm giàu (enrich) bằng danh sách trang trại đang tham gia và vùng canh tác
     * đang được phân công của từng người dùng.
     *
     * @param status   trạng thái tài khoản cần lọc (ví dụ: {@code active}, {@code locked}, {@code pending})
     * @param search   từ khóa tìm kiếm (tên, email, số điện thoại...)
     * @param pageable thông tin phân trang và sắp xếp
     * @return {@link PageResp} chứa danh sách {@link UserRespDTO} đã làm giàu thông tin
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<UserRespDTO> getUsers(String status, String search, Pageable pageable) {
        // Chuẩn hóa tham số lọc đầu vào: rỗng/khoảng trắng chuyển thành null để repository bỏ qua điều kiện
        String cleanStatus = (status != null && !status.isBlank()) ? status.trim().toLowerCase() : null;
        String cleanSearch = (search != null && !search.isBlank()) ? search.trim() : null;

        // Truy vấn trang người dùng khớp điều kiện tìm kiếm
        Page<User> page = userRepository.searchUsers(cleanStatus, cleanSearch, pageable);
        // Gom nhóm trước toàn bộ bản ghi thành viên trang trại đang hoạt động theo userId để tránh truy vấn lặp N+1
        Map<Integer, List<FarmMember>> membersByUser = farmMemberRepository == null ? Collections.emptyMap() : farmMemberRepository.findAll().stream()
                .filter(m -> m.getUser() != null && m.getUser().getId() != null && m.isActive())
                .collect(Collectors.groupingBy(m -> m.getUser().getId()));
        // Gom nhóm trước toàn bộ phân công vùng canh tác đang hoạt động theo userId
        Map<Integer, List<StaffZoneAssignment>> zonesByUser = staffZoneAssignmentRepository == null ? Collections.emptyMap() : staffZoneAssignmentRepository.findAll().stream()
                .filter(a -> a.getFarmMember() != null && a.getFarmMember().getUser() != null && a.getFarmMember().getUser().getId() != null && a.isActive())
                .collect(Collectors.groupingBy(a -> a.getFarmMember().getUser().getId()));

        // Ánh xạ từng người dùng trong trang sang DTO kèm thông tin trang trại và vùng phụ trách tương ứng
        return PageResp.from(page.map(u -> toEnrichedUserResp(
                u,
                membersByUser.getOrDefault(u.getId(), Collections.emptyList()),
                zonesByUser.getOrDefault(u.getId(), Collections.emptyList())
        )));
    }

    /**
     * Xem thông tin chi tiết một người dùng theo mã ID, kèm danh sách trang trại và vùng canh tác liên quan.
     *
     * @param userId mã định danh người dùng
     * @return {@link UserRespDTO} đầy đủ thông tin
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng
     */
    @Override
    @Transactional(readOnly = true)
    public UserRespDTO getUserById(Integer userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với mã ID: " + userId));
        return enrichSingleUser(user);
    }

    /**
     * Cập nhật trạng thái tài khoản của một người dùng (ví dụ: khóa {@code locked} hoặc mở khóa {@code active}).
     *
     * @param adminUserId  mã ID của quản trị viên thực hiện thao tác
     * @param targetUserId mã ID của người dùng bị thay đổi trạng thái
     * @param request      yêu cầu chứa trạng thái tài khoản mới
     * @return {@link UserRespDTO} sau khi cập nhật
     * @throws BadRequestException       nếu quản trị viên cố tự khóa tài khoản của chính mình
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng mục tiêu
     */
    @Override
    public UserRespDTO updateUserStatus(Integer adminUserId, Integer targetUserId, UpdateUserStatusReqDTO request) {
        String newStatus = request.status().trim().toLowerCase();

        // Quy tắc an toàn: ngăn quản trị viên tự khóa tài khoản của chính mình dẫn đến mất quyền quản trị
        if (adminUserId != null && adminUserId.equals(targetUserId) && "locked".equalsIgnoreCase(newStatus)) {
            throw new BadRequestException("Quản trị viên không thể tự khóa tài khoản của chính mình.");
        }

        User user = userRepository.findById(targetUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với mã ID: " + targetUserId));

        user.setAccountStatus(newStatus);
        User savedUser = userRepository.save(user);

        // BR-21: Khi khóa hoặc vô hiệu hóa tài khoản, thu hồi ngay toàn bộ refresh token đang còn hiệu lực
        if ("locked".equalsIgnoreCase(newStatus) || "disabled".equalsIgnoreCase(newStatus)) {
            revokeActiveRefreshTokens(targetUserId);
        }

        return enrichSingleUser(savedUser);
    }

    /**
     * Cập nhật thông tin người dùng (họ tên, số điện thoại, vai trò hệ thống, trạng thái) thông qua DTO chuẩn.
     *
     * @param adminUserId  mã ID quản trị viên thực hiện thao tác
     * @param targetUserId mã ID người dùng cần cập nhật
     * @param request      DTO chứa các trường cần cập nhật (chỉ áp dụng trường khác {@code null})
     * @return {@link UserRespDTO} sau khi cập nhật
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng
     * @throws BadRequestException       nếu quản trị viên cố tự hạ quyền hoặc tự khóa tài khoản của chính mình
     */
    @Override
    public UserRespDTO updateUser(Integer adminUserId, Integer targetUserId, com.mycropdiary.api.dto.admin.UpdateUserReqDTO request) {
        User user = userRepository.findById(targetUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với mã ID: " + targetUserId));

        // Cập nhật họ tên nếu có giá trị hợp lệ
        if (request.fullName() != null && !request.fullName().isBlank()) {
            user.setFullName(request.fullName().trim());
        }
        // Cập nhật số điện thoại; nếu truyền chuỗi rỗng thì xóa về null
        if (request.phone() != null) {
            String phone = request.phone().trim();
            user.setPhone(phone.isEmpty() ? null : phone);
        }
        // Cập nhật vai trò hệ thống, đồng thời chặn Admin tự hạ quyền khỏi vai trò "admin"
        if (request.systemRole() != null && !request.systemRole().isBlank()) {
            String role = request.systemRole().trim().toLowerCase();
            if (adminUserId != null && adminUserId.equals(targetUserId) && !"admin".equalsIgnoreCase(role)) {
                throw new BadRequestException("Quản trị viên không thể tự hạ quyền của chính mình.");
            }
            user.setSystemRole(role);
        }
        // Cập nhật trạng thái tài khoản, đồng thời chặn Admin tự khóa chính mình
        boolean shouldRevokeTokens = false;
        if (request.accountStatus() != null && !request.accountStatus().isBlank()) {
            String status = request.accountStatus().trim().toLowerCase();
            if (adminUserId != null && adminUserId.equals(targetUserId) && "locked".equalsIgnoreCase(status)) {
                throw new BadRequestException("Quản trị viên không thể tự khóa tài khoản của chính mình.");
            }
            user.setAccountStatus(status);
            shouldRevokeTokens = "locked".equalsIgnoreCase(status) || "disabled".equalsIgnoreCase(status);
        }

        User saved = userRepository.save(user);
        if (shouldRevokeTokens) {
            revokeActiveRefreshTokens(targetUserId);
        }
        return enrichSingleUser(saved);
    }

    /**
     * Cập nhật linh hoạt hồ sơ người dùng từ payload dạng {@link Map} (phục vụ các endpoint PATCH động).
     *
     * @param adminUserId  mã ID quản trị viên thực hiện thao tác
     * @param targetUserId mã ID người dùng cần cập nhật
     * @param request      bản đồ key-value chứa các thuộc tính cần sửa ({@code fullName}, {@code phone},
     *                     {@code systemRole}, {@code accountStatus})
     * @return {@link UserRespDTO} sau khi cập nhật
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng
     * @throws BadRequestException       nếu quản trị viên cố tự hạ quyền hoặc tự khóa tài khoản của chính mình
     */
    @Override
    public UserRespDTO updateUserProfile(Integer adminUserId, Integer targetUserId, Map<String, Object> request) {
        User user = userRepository.findById(targetUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng với mã ID: " + targetUserId));

        // Cập nhật họ tên khi key tồn tại và không rỗng
        if (request.containsKey("fullName") && request.get("fullName") != null) {
            String fullName = String.valueOf(request.get("fullName")).trim();
            if (!fullName.isEmpty()) {
                user.setFullName(fullName);
            }
        }
        // Cập nhật số điện thoại (cho phép xóa về null nếu giá trị là null)
        if (request.containsKey("phone")) {
            String phone = request.get("phone") != null ? String.valueOf(request.get("phone")).trim() : null;
            user.setPhone(phone);
        }
        // Cập nhật vai trò hệ thống kèm kiểm tra không tự hạ quyền
        if (request.containsKey("systemRole") && request.get("systemRole") != null) {
            String role = String.valueOf(request.get("systemRole")).trim().toLowerCase();
            if (adminUserId != null && adminUserId.equals(targetUserId) && !"admin".equalsIgnoreCase(role)) {
                throw new BadRequestException("Quản trị viên không thể tự hạ quyền của chính mình.");
            }
            user.setSystemRole(role);
        }
        // Cập nhật trạng thái tài khoản kèm kiểm tra không tự khóa chính mình
        boolean shouldRevokeTokens = false;
        if (request.containsKey("accountStatus") && request.get("accountStatus") != null) {
            String status = String.valueOf(request.get("accountStatus")).trim().toLowerCase();
            if (adminUserId != null && adminUserId.equals(targetUserId) && "locked".equalsIgnoreCase(status)) {
                throw new BadRequestException("Quản trị viên không thể tự khóa tài khoản của chính mình.");
            }
            user.setAccountStatus(status);
            shouldRevokeTokens = "locked".equalsIgnoreCase(status) || "disabled".equalsIgnoreCase(status);
        }

        User saved = userRepository.save(user);
        if (shouldRevokeTokens) {
            revokeActiveRefreshTokens(targetUserId);
        }
        return enrichSingleUser(saved);
    }

    /**
     * Thu hồi toàn bộ Refresh Token chưa sử dụng của người dùng khi tài khoản bị khóa/vô hiệu hóa (BR-21).
     */
    private void revokeActiveRefreshTokens(Integer targetUserId) {
        if (accountTokenRepository == null || targetUserId == null) {
            return;
        }
        List<AccountToken> activeTokens = accountTokenRepository.findAllByUser_IdAndTokenTypeAndUsedAtIsNull(targetUserId, "refresh");
        if (activeTokens != null && !activeTokens.isEmpty()) {
            for (AccountToken token : activeTokens) {
                token.revoke();
            }
            accountTokenRepository.saveAll(activeTokens);
        }
    }

    /**
     * Tạo mới một tài khoản người dùng từ màn hình quản trị Admin.
     * <p>
     * Quy trình gồm: kiểm tra trùng email, sinh mật khẩu ngẫu nhiên (nếu không cung cấp) và mã hóa,
     * lưu tài khoản ở trạng thái {@code pending}, tạo mã OTP 6 chữ số (lưu dạng băm vào {@link AccountToken})
     * và gửi email kích hoạt cho người dùng mới.
     *
     * @param adminUserId mã ID quản trị viên thực hiện tạo tài khoản
     * @param request     thông tin tài khoản mới (email, họ tên, số điện thoại, mật khẩu và vai trò tùy chọn)
     * @return {@link UserRespDTO} của tài khoản vừa tạo
     * @throws ResourceConflictException nếu email đã tồn tại trong hệ thống
     */
    @Override
    public UserRespDTO createUser(Integer adminUserId, CreateAdminUserReqDTO request) {
        // Chuẩn hóa email về chữ thường và kiểm tra trùng lặp không phân biệt hoa thường
        String cleanEmail = request.email().trim().toLowerCase();
        if (userRepository.existsByEmailIgnoreCase(cleanEmail)) {
            throw new ResourceConflictException("Email '" + cleanEmail + "' đã được sử dụng trong hệ thống.");
        }

        // Nếu Admin không nhập mật khẩu khởi tạo thì tự sinh mật khẩu ngẫu nhiên 10 ký tự
        String rawPassword = (request.password() != null && !request.password().isBlank())
                ? request.password().trim()
                : generateRandomPassword();

        // Mã hóa mật khẩu trước khi lưu DB (fallback giữ nguyên nếu passwordEncoder chưa được cấu hình)
        String encodedPassword = passwordEncoder != null
                ? passwordEncoder.encode(rawPassword)
                : rawPassword;

        // Mặc định vai trò hệ thống là "user" nếu Admin không chỉ định
        String role = (request.systemRole() != null && !request.systemRole().isBlank())
                ? request.systemRole().trim().toLowerCase()
                : "user";

        // Khởi tạo tài khoản mới ở trạng thái "pending" chờ người dùng kích hoạt qua OTP
        User user = new User();
        user.setEmail(cleanEmail);
        user.setFullName(request.fullName().trim());
        user.setPhone(request.phone() != null ? request.phone().trim() : null);
        user.setPasswordHash(encodedPassword);
        user.setSystemRole(role);
        user.setAccountStatus("pending");

        User savedUser = userRepository.save(user);

        // Sinh OTP kích hoạt, lưu token dạng băm vào DB và gửi email kích hoạt (bắt lỗi mềm để không hủy tạo user)
        try {
            String otp = generateOtp();
            if (accountTokenRepository != null && passwordEncoder != null) {
                String hashedOtp = passwordEncoder.encode(otp);
                AccountToken otpToken = AccountToken.createOtp(savedUser, hashedOtp, Instant.now().plus(otpExpirationMinutes, ChronoUnit.MINUTES));
                accountTokenRepository.save(otpToken);
            }
            sendActivationEmail(savedUser.getEmail(), savedUser.getFullName(), otp, rawPassword);
        } catch (Exception e) {
            log.error("Không thể gửi email kích hoạt cho user mới {}: {}", cleanEmail, e.getMessage());
        }

        return enrichSingleUser(savedUser);
    }

    /**
     * Sinh ngẫu nhiên mã OTP gồm 6 chữ số (từ {@code 100000} đến {@code 999999}) bằng {@link SecureRandom}.
     *
     * @return chuỗi OTP 6 chữ số
     */
    private String generateOtp() {
        SecureRandom random = new SecureRandom();
        int otp = 100000 + random.nextInt(900000);
        return String.valueOf(otp);
    }

    /**
     * Sinh mật khẩu tạm ngẫu nhiên dài 10 ký tự gồm chữ hoa, chữ thường, chữ số và ký tự đặc biệt
     * (loại bỏ các ký tự dễ nhìn nhầm như {@code O}, {@code 0}, {@code I}, {@code l}, {@code 1}).
     *
     * @return chuỗi mật khẩu ngẫu nhiên 10 ký tự
     */
    private String generateRandomPassword() {
        // Bộ ký tự an toàn, tránh các ký tự dễ nhầm lẫn khi đọc/nhập thủ công
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789!@#$%";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    /**
     * Gửi email chứa mã OTP kích hoạt tài khoản tới người dùng mới được Admin khởi tạo.
     * <p>
     * Ở môi trường chưa cấu hình {@link JavaMailSender}, phương thức sẽ ghi log thông tin OTP/mật khẩu tạm
     * để phục vụ kiểm thử nội bộ.
     *
     * @param toEmail           địa chỉ email người nhận
     * @param fullName          họ tên người dùng
     * @param otp               mã OTP 6 chữ số
     * @param temporaryPassword mật khẩu tạm thời (dùng để ghi log ở chế độ DEV/mock)
     */
    private void sendActivationEmail(String toEmail, String fullName, String otp, String temporaryPassword) {
        // Nếu chưa cấu hình SMTP server thì ghi log mock thay vì gửi mail thật
        if (mailSender == null) {
            log.info("[DEV] Mock gửi email kích hoạt cho {}: OTP={}, Password={}", toEmail, otp, temporaryPassword);
            return;
        }
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            // Fallback khởi tạo MimeMessage nếu mock mailSender trả về null
            if (mimeMessage == null) {
                mimeMessage = new JavaMailSenderImpl().createMimeMessage();
            }
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            if (mailFrom != null && !mailFrom.isBlank()) {
                helper.setFrom(mailFrom, "MyCropDiary");
            }
            helper.setTo(toEmail);
            helper.setSubject("[MyCropDiary] Kích hoạt tài khoản người dùng mới");

            // Dựng nội dung email HTML chứa mã OTP và thời hạn hiệu lực
            String html = EmailTemplateBuilder.buildRegistrationOtpEmail(fullName, otp, otpExpirationMinutes);
            helper.setText(html, true);

            mailSender.send(mimeMessage);
            log.info("Activation email with OTP sent to: {}", toEmail);
        } catch (Exception e) {
            log.error("Lỗi khi gửi email kích hoạt tới {}: {}", toEmail, e.getMessage());
        }
    }

    /**
     * Làm giàu thông tin cho một tài khoản đơn lẻ bằng cách tải danh sách thành viên trang trại
     * và phân công vùng canh tác đang hoạt động của người dùng đó.
     *
     * @param user entity người dùng cần chuyển đổi
     * @return {@link UserRespDTO} đã gắn đầy đủ thông tin liên kết
     */
    private UserRespDTO enrichSingleUser(User user) {
        // Lọc các bản ghi thành viên trang trại đang hoạt động của user
        List<FarmMember> memberships = farmMemberRepository == null ? Collections.emptyList() : farmMemberRepository.findAll().stream()
                .filter(m -> m.getUser() != null && user.getId().equals(m.getUser().getId()) && m.isActive())
                .toList();
        // Lọc các phân công vùng canh tác đang hoạt động của user
        List<StaffZoneAssignment> zoneAssignments = staffZoneAssignmentRepository == null ? Collections.emptyList() : staffZoneAssignmentRepository.findAll().stream()
                .filter(a -> a.getFarmMember() != null && a.getFarmMember().getUser() != null && user.getId().equals(a.getFarmMember().getUser().getId()) && a.isActive())
                .toList();
        return toEnrichedUserResp(user, memberships, zoneAssignments);
    }

    /** Mapper chuyển đổi entity {@link User} cùng dữ liệu thành viên/vùng phụ trách sang {@link UserRespDTO}. */
    private final UserMapper userMapper = new UserMapper();

    /**
     * Ủy quyền cho {@link UserMapper} tạo {@link UserRespDTO} đã làm giàu thông tin.
     *
     * @param user            entity người dùng
     * @param memberships     danh sách bản ghi thành viên trang trại đang hoạt động
     * @param zoneAssignments danh sách phân công vùng canh tác đang hoạt động
     * @return {@link UserRespDTO} hoàn chỉnh
     */
    private UserRespDTO toEnrichedUserResp(User user, List<FarmMember> memberships, List<StaffZoneAssignment> zoneAssignments) {
        return userMapper.toEnrichedUserResp(user, memberships, zoneAssignments);
    }
}
