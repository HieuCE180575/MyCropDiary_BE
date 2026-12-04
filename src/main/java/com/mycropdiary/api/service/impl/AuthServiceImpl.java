package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.auth.*;
import com.mycropdiary.api.entity.AccountToken;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.repository.AccountTokenRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.security.JwtTokenProvider;
import com.mycropdiary.api.service.AuthService;
import com.mycropdiary.api.util.EmailTemplateBuilder;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Lớp cài đặt nghiệp vụ xác thực và quản lý phiên đăng nhập của hệ thống MyCropDiary.
 * <p>
 * Bao phủ đầy đủ các ca sử dụng bảo mật tài khoản:
 * <ul>
 *   <li><b>UC-04</b>: Đăng ký tài khoản mới, sinh mã OTP an toàn gửi qua email, xác thực OTP để kích hoạt tài khoản và gửi lại OTP.</li>
 *   <li><b>UC-03</b>: Đăng nhập bằng email/mật khẩu thông qua Spring Security {@link AuthenticationManager} và cấp cặp JWT (Access/Refresh Token).</li>
 *   <li><b>UC-05</b>: Đăng xuất (thu hồi Refresh Token trong DB) và làm mới Access Token từ Refresh Token hợp lệ.</li>
 *   <li><b>UC-06</b>: Quên mật khẩu (gửi OTP đặt lại mật khẩu mà không tiết lộ sự tồn tại của email) và đặt lại mật khẩu kèm thu hồi toàn bộ phiên cũ.</li>
 *   <li><b>Google OAuth2</b>: Đăng nhập/đăng ký nhanh bằng Google ID Token, xác thực chữ ký RSA (RS256) qua Google JWK certs (kèm fallback {@code tokeninfo}).</li>
 * </ul>
 * <p>
 * Cơ chế bảo mật nổi bật:
 * <ul>
 *   <li>Giới hạn mật khẩu tối đa 72 bytes UTF-8 (tránh cắt cụt ngầm của BCrypt).</li>
 *   <li>Mã OTP được sinh bằng {@link SecureRandom}, lưu dạng băm BCrypt và khóa sau số lần nhập sai tối đa.</li>
 *   <li>Refresh Token được lưu trong DB dưới dạng mã băm SHA-256 thay vì bản rõ.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class AuthServiceImpl implements AuthService {
    /** Logger ghi nhận các sự kiện xác thực, cấp/thu hồi token và lỗi gửi email. */
    private static final Logger log = LoggerFactory.getLogger(AuthServiceImpl.class);

    /** Bộ sinh số ngẫu nhiên an toàn mật mã dùng để tạo mã OTP. */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Giới hạn tối đa 72 bytes UTF-8 cho mật khẩu để tương thích an toàn với thuật toán băm BCrypt. */
    private static final int MAX_PASSWORD_BYTES = 72;

    /** Độ dài tối đa cho phép của họ tên người dùng khi đăng ký. */
    private static final int MAX_FULL_NAME_LENGTH = 150;

    /** Endpoint công khai của Google cung cấp danh sách khóa công khai JWK (RSA) để xác thực ID Token. */
    private static final String GOOGLE_CERTS_URL = "https://www.googleapis.com/oauth2/v3/certs";

    /** ObjectMapper dùng chung để phân tích JSON header/claims của Google ID Token và JWK certs. */
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** Bộ nhớ đệm thread-safe lưu khóa công khai RSA của Google theo {@code kid} nhằm giảm số lần gọi HTTP. */
    private final Map<String, PublicKey> googleJwkCache = new ConcurrentHashMap<>();

    /** Repository thao tác dữ liệu tài khoản người dùng {@link User}. */
    private final UserRepository userRepository;

    /** Repository quản lý token tài khoản (OTP xác thực email, OTP đặt lại mật khẩu, Refresh Token). */
    private final AccountTokenRepository accountTokenRepository;

    /** Bộ mã hóa và đối chiếu mật khẩu / mã OTP (BCrypt). */
    private final PasswordEncoder passwordEncoder;

    /** Thành phần sinh và xác thực JWT (Access Token &amp; Refresh Token). */
    private final JwtTokenProvider jwtTokenProvider;

    /** Bộ quản lý xác thực của Spring Security dùng cho luồng đăng nhập email/mật khẩu. */
    private final AuthenticationManager authenticationManager;

    /** Service gửi email HTML chứa mã OTP cho người dùng. */
    private final JavaMailSender mailSender;

    /** Thời hạn hiệu lực của mã OTP (tính bằng phút), đọc từ cấu hình {@code app.otp.expiration-minutes}. */
    @Value("${app.otp.expiration-minutes}")
    private int otpExpirationMinutes;

    /** Số chữ số của mã OTP (ví dụ: 6 chữ số), đọc từ cấu hình {@code app.otp.length}. */
    @Value("${app.otp.length}")
    private int otpLength;

    /** Địa chỉ email người gửi mặc định, đọc từ cấu hình {@code spring.mail.username}. */
    @Value("${spring.mail.username:}")
    private String mailFrom;

    /**
     * Khởi tạo {@code AuthServiceImpl} với đầy đủ các dependency bảo mật và gửi thư.
     *
     * @param userRepository         repository quản lý người dùng
     * @param accountTokenRepository repository quản lý OTP và refresh token
     * @param passwordEncoder        bộ mã hóa mật khẩu/OTP
     * @param jwtTokenProvider       bộ phát hành và kiểm tra JWT
     * @param authenticationManager  bộ xác thực thông tin đăng nhập Spring Security
     * @param mailSender             bộ gửi email SMTP
     */
    public AuthServiceImpl(UserRepository userRepository,
                           AccountTokenRepository accountTokenRepository,
                           PasswordEncoder passwordEncoder,
                           JwtTokenProvider jwtTokenProvider,
                           AuthenticationManager authenticationManager,
                           JavaMailSender mailSender) {
        this.userRepository = userRepository;
        this.accountTokenRepository = accountTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
        this.authenticationManager = authenticationManager;
        this.mailSender = mailSender;
    }

    // ==================== UC-04: Đăng ký tài khoản ====================

    /**
     * Đăng ký tài khoản người dùng mới và gửi mã OTP xác thực qua email (UC-04).
     * <p>
     * Luồng xử lý:
     * <ol>
     *   <li>Chuẩn hóa email (trim + lowercase), kiểm tra độ dài họ tên và giới hạn 72 bytes của mật khẩu.</li>
     *   <li>Kiểm tra trùng lặp email (không phân biệt hoa/thường).</li>
     *   <li>Tạo thực thể {@link User} với mật khẩu đã băm BCrypt và lưu vào DB (trạng thái chưa kích hoạt).</li>
     *   <li>Sinh mã OTP ngẫu nhiên, lưu bản băm OTP vào DB và gửi email hướng dẫn kích hoạt.</li>
     * </ol>
     *
     * @param request dữ liệu đăng ký gồm email, mật khẩu, họ tên và số điện thoại
     * @throws BadRequestException nếu họ tên, mật khẩu không hợp lệ hoặc email đã được sử dụng
     */
    @Override
    @Transactional
    public void register(RegisterAccReqDTO request) {
        // Chuẩn hóa email và họ tên để tránh dữ liệu thừa khoảng trắng hoặc khác biệt hoa/thường
        String trimmedEmail = request.email().trim();
        String normalizedEmail = trimmedEmail.toLowerCase();
        String trimmedFullName = request.fullName() != null ? request.fullName().trim() : "";
        if (trimmedFullName.isEmpty() || trimmedFullName.length() > MAX_FULL_NAME_LENGTH) {
            throw new BadRequestException("Họ tên phải từ 1 đến " + MAX_FULL_NAME_LENGTH + " ký tự.");
        }
        // Kiểm tra mật khẩu không rỗng và không vượt quá giới hạn 72 bytes UTF-8 của BCrypt
        String normalizedPassword = normalizeAndValidatePassword(request.password());

        // Đảm bảo email chưa từng tồn tại trong hệ thống
        if (userRepository.existsByEmailIgnoreCase(trimmedEmail)) {
            throw new BadRequestException("Email đã được sử dụng. Vui lòng dùng email khác.");
        }

        // Tạo người dùng mới với mật khẩu đã được mã hóa một chiều
        User user = new User(
                normalizedEmail,
                passwordEncoder.encode(normalizedPassword),
                trimmedFullName,
                request.phoneNumber()
        );
        userRepository.save(user);

        // Sinh mã OTP, lưu token xác thực email vào DB và gửi email cho người dùng
        String otp = generateOtp();
        saveOtpToken(user, otp);
        sendOtpEmail(user.getEmail(), user.getFullName(), otp);

        log.info("Đăng ký thành công cho email: {}. OTP đã gửi.", user.getEmail());
    }

    // ==================== UC-04: Xác thực OTP ====================

    /**
     * Xác thực mã OTP kích hoạt tài khoản sau khi đăng ký và tự động đăng nhập (UC-04).
     * <p>
     * Sử dụng {@code noRollbackFor = BadRequestException.class} để đảm bảo số lần nhập sai OTP
     * ({@code failedAttempts}) vẫn được lưu lại xuống cơ sở dữ liệu ngay cả khi ném ngoại lệ báo sai mã.
     *
     * @param request DTO chứa email và mã OTP người dùng nhập
     * @return {@link AuthRespDTO} chứa Access Token, Refresh Token và thông tin người dùng
     * @throws BadRequestException nếu tài khoản không tồn tại, đã kích hoạt, không có OTP,
     *                             OTP hết hạn, bị khóa do nhập sai quá số lần hoặc mã OTP không khớp
     */
    @Override
    @Transactional(noRollbackFor = BadRequestException.class)
    public AuthRespDTO verifyOtp(VerifyOtpReqDTO request) {
        // Tra cứu tài khoản theo email
        User user = userRepository.findByEmailIgnoreCase(request.email().trim())
                .orElseThrow(() -> new BadRequestException("Không tìm thấy tài khoản với email này."));

        // Từ chối nếu tài khoản đã được kích hoạt trước đó
        if (user.isActive()) {
            throw new BadRequestException("Tài khoản đã được kích hoạt trước đó.");
        }

        // Lấy mã OTP xác thực email mới nhất chưa được sử dụng của người dùng
        AccountToken otpToken = accountTokenRepository
                .findFirstByUser_IdAndTokenTypeAndUsedAtIsNullOrderByCreatedAtDesc(
                        user.getId(), "email_verification")
                .orElseThrow(() -> new BadRequestException("Không tìm thấy mã OTP. Vui lòng yêu cầu gửi lại."));

        // Đối chiếu OTP (kiểm tra hết hạn, số lần sai, khớp hash); nếu sai sẽ tăng bộ đếm lỗi và ném BadRequestException
        verifyOtpTokenOrThrow(otpToken, request.otp());

        // Đánh dấu mã OTP đã sử dụng để chống dùng lại (replay attack)
        otpToken.markUsed();
        accountTokenRepository.save(otpToken);

        // Kích hoạt tài khoản và ghi nhận thời điểm xác thực email thành công
        user.setAccountStatus("active");
        user.setEmailVerifiedAt(Instant.now());
        userRepository.save(user);

        log.info("Xác thực OTP thành công. Tài khoản {} đã kích hoạt.", user.getEmail());
        // Cấp ngay cặp Access Token và Refresh Token để người dùng vào hệ thống
        return issueTokens(user);
    }

    // ==================== UC-03: Đăng nhập ====================

    /**
     * Xác thực thông tin đăng nhập bằng email/mật khẩu và cấp phát bộ JWT token (UC-03).
     *
     * @param request DTO chứa email và mật khẩu đăng nhập
     * @return {@link AuthRespDTO} chứa Access Token, Refresh Token và thông tin cơ bản của tài khoản
     * @throws BadRequestException                                              nếu mật khẩu vi phạm quy tắc đầu vào hoặc không tìm thấy tài khoản
     * @throws org.springframework.security.core.AuthenticationException nếu thông tin đăng nhập sai hoặc tài khoản bị khóa/chưa kích hoạt
     */
    @Override
    @Transactional
    public AuthRespDTO login(LoginReqDTO request) {
        // Chuẩn hóa đầu vào email và kiểm tra mật khẩu trước khi chuyển cho Spring Security
        String normalizedEmail = request.email() != null ? request.email().trim() : "";
        String normalizedPassword = normalizeAndValidatePassword(request.password());

        // Ủy quyền cho AuthenticationManager xác thực mật khẩu và kiểm tra trạng thái tài khoản (UserDetails)
        authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(normalizedEmail, normalizedPassword)
        );

        // Tải thông tin thực thể User để cập nhật thời gian đăng nhập cuối và sinh token
        User user = userRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() -> new BadRequestException("Không tìm thấy tài khoản."));

        user.setLastLoginAt(Instant.now());
        userRepository.save(user);

        log.info("Đăng nhập thành công: {}", user.getEmail());
        return issueTokens(user);
    }

    // ==================== Gửi lại OTP ====================

    /**
     * Thu hồi toàn bộ mã OTP kích hoạt cũ và gửi một mã OTP mới qua email cho tài khoản chưa kích hoạt.
     *
     * @param email địa chỉ email của tài khoản cần nhận lại mã OTP
     * @throws BadRequestException nếu tài khoản không tồn tại hoặc đã được kích hoạt trước đó
     */
    @Override
    @Transactional
    public void resendOtp(String email) {
        User user = userRepository.findByEmailIgnoreCase(email)
                .orElseThrow(() -> new BadRequestException("Không tìm thấy tài khoản với email này."));

        // Không gửi lại OTP nếu tài khoản đã kích hoạt thành công
        if (user.isActive()) {
            throw new BadRequestException("Tài khoản đã được kích hoạt, không cần xác thực OTP.");
        }

        // Vô hiệu hóa tất cả mã OTP cũ để đảm bảo chỉ mã mới nhất có hiệu lực
        revokeAllOldOtps(user.getId());

        // Sinh mã OTP mới, lưu vào DB và gửi email
        String otp = generateOtp();
        saveOtpToken(user, otp);
        sendOtpEmail(user.getEmail(), user.getFullName(), otp);

        log.info("Đã gửi lại OTP cho email: {}", user.getEmail());
    }

    // ==================== UC-05: Đăng xuất – Thu hồi Refresh Token ====================

    /**
     * Đăng xuất phiên hiện tại bằng cách thu hồi Refresh Token tương ứng trong cơ sở dữ liệu (UC-05).
     * <p>
     * Nếu Refresh Token đã bị thu hồi trước đó, phương thức kết thúc êm đẹp (idempotent) thay vì báo lỗi.
     *
     * @param refreshToken chuỗi Refresh Token dạng bản rõ do client gửi lên
     * @throws BadRequestException nếu Refresh Token không tồn tại trong hệ thống
     */
    @Override
    @Transactional
    public void logout(String refreshToken) {
        // Băm SHA-256 chuỗi refresh token để tra cứu bản ghi tương ứng trong DB
        String tokenHash = hashToken(refreshToken);
        AccountToken storedToken = accountTokenRepository
                .findByTokenHashAndTokenType(tokenHash, "refresh")
                .orElseThrow(() -> new BadRequestException("Refresh token không hợp lệ hoặc đã bị thu hồi."));

        // Xử lý idempotent: nếu token đã được đánh dấu sử dụng/thu hồi rồi thì bỏ qua
        if (storedToken.isUsed()) {
            log.warn("UC-05: Refresh token đã bị thu hồi trước đó (tokenId: {})", storedToken.getId());
            return;
        }

        // Thu hồi token để không thể dùng xin cấp Access Token mới được nữa
        storedToken.revoke();
        accountTokenRepository.save(storedToken);
        log.info("UC-05: Đăng xuất thành công – Refresh token đã bị thu hồi (tokenId: {})", storedToken.getId());
    }

    // ==================== UC-05: Cấp mới Access Token từ Refresh Token ====================

    /**
     * Cấp phát Access Token mới dựa trên một Refresh Token còn hiệu lực (UC-05).
     * <p>
     * Thực hiện kiểm tra 3 lớp: chữ ký/hạn của JWT, trạng thái lưu trữ chưa bị thu hồi trong DB,
     * và trạng thái tài khoản người dùng vẫn đang hoạt động ({@code active}).
     *
     * @param refreshToken chuỗi Refresh Token hiện tại của client
     * @return {@link AuthRespDTO} chứa Access Token mới (giữ nguyên Refresh Token hiện tại) và thông tin user
     * @throws BadRequestException nếu Refresh Token sai chữ ký, hết hạn, bị thu hồi hoặc tài khoản đã bị vô hiệu hóa
     */
    @Override
    @Transactional
    public AuthRespDTO refreshToken(String refreshToken) {
        // Lớp 1: Kiểm tra chữ ký số và thời hạn hết hạn của chuỗi JWT Refresh Token
        if (!jwtTokenProvider.validateToken(refreshToken)) {
            throw new BadRequestException("Refresh token không hợp lệ hoặc đã hết hạn.");
        }

        // Lớp 2: Kiểm tra sự tồn tại và tính hợp lệ (chưa bị thu hồi / chưa hết hạn) trong bảng account_tokens
        String tokenHash = hashToken(refreshToken);
        AccountToken storedToken = accountTokenRepository
                .findByTokenHashAndTokenType(tokenHash, "refresh")
                .orElseThrow(() -> new BadRequestException("Refresh token không tồn tại trong hệ thống."));

        if (!storedToken.isValid()) {
            throw new BadRequestException("Phiên đăng nhập đã hết hạn hoặc bị thu hồi. Vui lòng đăng nhập lại.");
        }

        // Lớp 3: Trích xuất userId từ JWT và đảm bảo tài khoản vẫn tồn tại, chưa bị khóa/vô hiệu hóa
        Integer userId = jwtTokenProvider.getUserIdFromToken(refreshToken);
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BadRequestException("Không tìm thấy tài khoản."));

        if (!user.isActive()) {
            throw new BadRequestException("Tài khoản đã bị vô hiệu hóa. Không thể cấp token mới.");
        }

        // Sinh Access Token mới với vai trò và thông tin mới nhất của người dùng
        String newAccessToken = jwtTokenProvider.generateAccessToken(
                user.getId(), user.getEmail(), user.getSystemRole());

        log.info("UC-05: Đã cấp access token mới cho user: {}", user.getEmail());

        return AuthRespDTO.of(newAccessToken, refreshToken,
                user.getId(), user.getEmail(), user.getFullName(), user.getSystemRole());
    }

    // ==================== UC-06: Quên mật khẩu – Gửi OTP ====================

    /**
     * Khởi tạo quy trình quên mật khẩu bằng cách gửi mã OTP đặt lại mật khẩu tới email người dùng (UC-06).
     * <p>
     * Để chống kỹ thuật dò quét tài khoản (Account Enumeration), phương thức âm thầm kết thúc
     * (không ném ngoại lệ) nếu email không tồn tại hoặc tài khoản chưa kích hoạt.
     *
     * @param email địa chỉ email yêu cầu đặt lại mật khẩu
     */
    @Override
    @Transactional
    public void forgotPassword(String email) {
        var userOpt = userRepository.findByEmailIgnoreCase(email);
        // Trả về âm thầm nếu email không tồn tại để tránh kẻ tấn công dò biết danh sách email đã đăng ký
        if (userOpt.isEmpty()) {
            log.warn("UC-06: Yêu cầu quên mật khẩu cho email không tồn tại: {}", email);
            return;
        }

        User user = userOpt.get();
        // Tương tự, bỏ qua nếu tài khoản chưa được kích hoạt
        if (!user.isActive()) {
            log.warn("UC-06: Yêu cầu quên mật khẩu cho tài khoản chưa kích hoạt: {}", email);
            return;
        }

        // Thu hồi toàn bộ OTP đặt lại mật khẩu cũ trước khi phát hành mã mới
        revokeAllOldTokens(user.getId(), "password_reset");

        String otp = generateOtp();
        savePasswordResetOtp(user, otp);
        sendPasswordResetEmail(user.getEmail(), user.getFullName(), otp);

        log.info("UC-06: Đã gửi OTP đặt lại mật khẩu cho email: {}", user.getEmail());
    }

    // ==================== UC-06: Đặt lại mật khẩu ====================

    /**
     * Đặt lại mật khẩu mới sau khi xác thực thành công mã OTP đặt lại mật khẩu (UC-06).
     * <p>
     * Sử dụng {@code noRollbackFor = BadRequestException.class} để giữ nguyên bộ đếm số lần nhập sai OTP.
     * Sau khi đổi mật khẩu thành công, toàn bộ Refresh Token cũ sẽ bị thu hồi để đăng xuất mọi thiết bị.
     *
     * @param request DTO chứa email, mã OTP và mật khẩu mới
     * @throws BadRequestException nếu mật khẩu mới không hợp lệ, trùng mật khẩu cũ, tài khoản không hợp lệ
     *                             hoặc mã OTP sai / hết hạn / bị khóa
     */
    @Override
    @Transactional(noRollbackFor = BadRequestException.class)
    public void resetPassword(ResetPasswordReqDTO request) {
        // Chuẩn hóa và kiểm tra giới hạn 72 bytes cho mật khẩu mới
        String normalizedNewPassword = normalizeAndValidatePassword(request.newPassword());

        User user = userRepository.findByEmailIgnoreCase(request.email().trim())
                .orElseThrow(() -> new BadRequestException("Không tìm thấy tài khoản với email này."));

        // Chỉ cho phép tài khoản đã kích hoạt thực hiện đặt lại mật khẩu
        if (!user.isActive()) {
            throw new BadRequestException("Tài khoản chưa được kích hoạt. Vui lòng xác thực email trước.");
        }

        // Tìm mã OTP loại "password_reset" mới nhất chưa được sử dụng
        AccountToken resetToken = accountTokenRepository
                .findFirstByUser_IdAndTokenTypeAndUsedAtIsNullOrderByCreatedAtDesc(
                        user.getId(), "password_reset")
                .orElseThrow(() -> new BadRequestException(
                        "Không tìm thấy mã OTP đặt lại mật khẩu. Vui lòng yêu cầu gửi lại."));

        // Xác thực OTP (hết hạn, số lần sai, đối chiếu hash)
        verifyOtpTokenOrThrow(resetToken, request.otp());

        // Không cho phép đặt mật khẩu mới giống hệt mật khẩu đang sử dụng
        if (user.getPasswordHash() != null && passwordEncoder.matches(normalizedNewPassword, user.getPasswordHash())) {
            throw new BadRequestException("Mật khẩu mới không được trùng với mật khẩu hiện tại.");
        }

        // Đánh dấu OTP đã dùng để không thể tái sử dụng
        resetToken.markUsed();
        accountTokenRepository.save(resetToken);

        // Cập nhật mật khẩu băm mới cho người dùng
        user.setPasswordHash(passwordEncoder.encode(normalizedNewPassword));
        userRepository.save(user);

        // Thu hồi tất cả Refresh Token cũ nhằm buộc các phiên đăng nhập trước đó phải đăng nhập lại bằng mật khẩu mới
        revokeAllOldTokens(user.getId(), "refresh");

        log.info("UC-06: Đặt lại mật khẩu thành công cho email: {}", user.getEmail());
    }

    // ==================== Đăng nhập / Đăng ký bằng Google OAuth2 ====================

    /**
     * Đăng nhập hoặc tự động đăng ký tài khoản mới thông qua Google OAuth2.
     * <p>
     * Luồng xử lý:
     * <ol>
     *   <li>Nếu client gửi kèm {@code idToken}, xác thực chữ ký mật mã với Google để lấy claims đáng tin cậy
     *       ({@code email}, {@code name}, {@code picture}).</li>
     *   <li>Nếu email đã tồn tại: tự động kích hoạt tài khoản (nếu chưa active), bổ sung ảnh đại diện nếu đang trống,
     *       cập nhật thời gian đăng nhập và cấp JWT.</li>
     *   <li>Nếu email chưa tồn tại: tự động tạo tài khoản mới ở trạng thái {@code active} với mật khẩu ngẫu nhiên UUID
     *       đã mã hóa và cấp JWT.</li>
     * </ol>
     *
     * @param request DTO chứa {@code idToken} của Google (và tùy chọn email, họ tên, ảnh đại diện)
     * @return {@link AuthRespDTO} chứa Access Token, Refresh Token và thông tin người dùng
     * @throws BadRequestException nếu dữ liệu yêu cầu bị {@code null}, ID Token không hợp lệ
     *                             hoặc không xác định được email từ tài khoản Google
     */
    @Override
    @Transactional
    public AuthRespDTO loginWithGoogle(GoogleAuthReqDTO request) {
        if (request == null) {
            throw new BadRequestException("Dữ liệu xác thực Google không hợp lệ.");
        }

        String email = request.email();
        String fullName = request.fullName();
        String avatarUrl = request.avatarUrl();

        // Ưu tiên xác thực Google ID Token trực tiếp để lấy email và hồ sơ đã được Google ký xác nhận
        if (request.idToken() != null && !request.idToken().isBlank()) {
            JsonNode verifiedClaims = verifyGoogleIdToken(request.idToken().trim());
            if (verifiedClaims.hasNonNull("email")) {
                email = verifiedClaims.get("email").asText();
            }
            if (verifiedClaims.hasNonNull("name") && (fullName == null || fullName.isBlank())) {
                fullName = verifiedClaims.get("name").asText();
            }
            if (verifiedClaims.hasNonNull("picture") && (avatarUrl == null || avatarUrl.isBlank())) {
                avatarUrl = verifiedClaims.get("picture").asText();
            }
        }

        // Bắt buộc phải có email hợp lệ để định danh tài khoản
        if (email == null || email.isBlank()) {
            throw new BadRequestException("Không xác định được email từ tài khoản Google.");
        }

        email = email.trim().toLowerCase();

        // Kiểm tra xem email này đã có tài khoản trong hệ thống hay chưa
        User user = userRepository.findByEmailIgnoreCase(email).orElse(null);

        if (user != null) {
            // Tài khoản đã tồn tại: vì email đã được Google xác minh, tự động kích hoạt nếu tài khoản đang chờ xác thực
            if (!user.isActive()) {
                user.setAccountStatus("active");
                user.setEmailVerifiedAt(Instant.now());
            }
            // Chỉ điền ảnh đại diện từ Google nếu người dùng chưa tự thiết lập avatar trước đó
            if ((user.getAvatarUrl() == null || user.getAvatarUrl().isBlank()) && avatarUrl != null && !avatarUrl.isBlank()) {
                user.setAvatarUrl(avatarUrl);
            }
            user.setLastLoginAt(Instant.now());
            userRepository.save(user);
            log.info("Google Sign-In thành công cho tài khoản hiện có: {}", user.getEmail());
            return issueTokens(user);
        } else {
            // Tài khoản chưa tồn tại: sinh mật khẩu ngẫu nhiên không đoán được (người dùng đăng nhập bằng Google)
            String randomPassword = UUID.randomUUID().toString();
            // Nếu Google không trả về tên hiển thị thì lấy tạm phần tên trước dấu '@' của email
            String name = (fullName != null && !fullName.isBlank()) ? fullName.trim() : email.split("@")[0];
            User newUser = new User(
                    email,
                    passwordEncoder.encode(randomPassword),
                    name,
                    null,
                    "user",
                    "active"
            );
            if (avatarUrl != null && !avatarUrl.isBlank()) {
                newUser.setAvatarUrl(avatarUrl);
            }
            newUser.setEmailVerifiedAt(Instant.now());
            newUser.setLastLoginAt(Instant.now());
            User saved = userRepository.save(newUser);
            log.info("Tạo mới tài khoản và đăng nhập thành công qua Google: {}", saved.getEmail());
            return issueTokens(saved);
        }
    }

    // ==================== Các phương thức hỗ trợ nội bộ ====================

    /**
     * Chuẩn hóa và kiểm tra tính hợp lệ của mật khẩu thô.
     * <p>
     * Loại bỏ khoảng trắng đầu/cuối và giới hạn độ dài tối đa 72 bytes UTF-8
     * vì BCrypt chỉ xử lý 72 bytes đầu tiên của mật khẩu.
     *
     * @param rawPassword mật khẩu thô nhận từ client
     * @return chuỗi mật khẩu đã được cắt khoảng trắng thừa
     * @throws BadRequestException nếu mật khẩu bị {@code null}, rỗng hoặc vượt quá 72 bytes UTF-8
     */
    private String normalizeAndValidatePassword(String rawPassword) {
        if (rawPassword == null || rawPassword.trim().isEmpty()) {
            throw new BadRequestException("Mật khẩu không được để trống.");
        }
        String trimmed = rawPassword.trim();
        // Đếm theo số byte UTF-8 (vì ký tự tiếng Việt có dấu có thể chiếm 2-3 bytes)
        if (trimmed.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BadRequestException("Mật khẩu không được vượt quá 72 bytes.");
        }
        return trimmed;
    }

    /**
     * Kiểm tra tính hợp lệ của mã OTP so với bản ghi {@link AccountToken} trong cơ sở dữ liệu.
     * <p>
     * Kiểm tra lần lượt: thời gian hết hạn, trạng thái đã dùng / đã chạm giới hạn sai,
     * và đối chiếu mã OTP bằng {@link PasswordEncoder#matches}. Nếu sai, tự động tăng số lần thử sai
     * và lưu ngay vào DB để chống tấn công dò mã (brute-force).
     *
     * @param otpToken bản ghi token OTP trong cơ sở dữ liệu
     * @param rawOtp   mã OTP bản rõ do người dùng nhập
     * @throws BadRequestException nếu OTP hết hạn, bị khóa do nhập sai quá số lần cho phép hoặc không khớp
     */
    private void verifyOtpTokenOrThrow(AccountToken otpToken, String rawOtp) {
        // Kiểm tra thời hạn hiệu lực của mã OTP
        if (otpToken.isExpired()) {
            throw new BadRequestException("Mã OTP đã hết hạn. Vui lòng yêu cầu gửi lại.");
        }
        // Từ chối nếu mã đã bị đánh dấu sử dụng hoặc đã chạm ngưỡng khóa brute-force
        if (otpToken.isUsed() || otpToken.isAttemptLimitReached()) {
            throw new BadRequestException("Mã OTP đã bị khóa do nhập sai quá " + AccountToken.MAX_FAILED_ATTEMPTS + " lần. Vui lòng yêu cầu gửi lại mã mới.");
        }
        // So khớp mã OTP người dùng nhập với chuỗi băm lưu trong DB
        if (!passwordEncoder.matches(rawOtp, otpToken.getTokenHash())) {
            // Tăng bộ đếm sai và lưu lại (transaction ngoài đặt noRollbackFor để giữ nguyên bộ đếm này)
            int attempts = otpToken.incrementFailedAttempts();
            accountTokenRepository.save(otpToken);
            if (attempts >= AccountToken.MAX_FAILED_ATTEMPTS) {
                throw new BadRequestException("Mã OTP đã bị khóa do nhập sai quá " + AccountToken.MAX_FAILED_ATTEMPTS + " lần. Vui lòng yêu cầu gửi lại mã mới.");
            }
            throw new BadRequestException("Mã OTP không chính xác. Vui lòng kiểm tra lại.");
        }
    }

    /**
     * Xác thực Google ID Token (JWT) và trích xuất phần payload claims đã được kiểm chứng.
     * <p>
     * Chiến lược xác thực 2 tầng:
     * <ol>
     *   <li><b>Ưu tiên xác thực cục bộ bằng mật mã RSA (RS256)</b>: tách 3 phần JWT, đọc {@code kid} từ header,
     *       lấy khóa công khai từ Google JWK certs (có cache), kiểm tra chữ ký {@code SHA256withRSA},
     *       kiểm tra thời hạn ({@code exp}) và nhà phát hành ({@code iss} phải là Google).</li>
     *   <li><b>Fallback qua endpoint chính thức {@code tokeninfo} của Google</b>: tuyệt đối không tin tưởng
     *       dữ liệu Base64 chưa qua xác thực chữ ký.</li>
     * </ol>
     *
     * @param idToken chuỗi Google ID Token dạng JWT do client gửi lên
     * @return {@link JsonNode} chứa các claims đã được xác thực (email, name, picture, exp, iss, ...)
     * @throws BadRequestException nếu chữ ký không hợp lệ, token hết hạn, sai issuer hoặc cả hai tầng xác thực đều thất bại
     */
    protected JsonNode verifyGoogleIdToken(String idToken) {
        // Tách JWT thành 3 phần: header.payload.signature
        String[] parts = idToken.split("\\.");
        if (parts.length == 3) {
            try {
                // Giải mã Base64URL phần header để lấy thuật toán ký (alg) và mã định danh khóa (kid)
                JsonNode header = OBJECT_MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
                String alg = header.hasNonNull("alg") ? header.get("alg").asText() : "";
                String kid = header.hasNonNull("kid") ? header.get("kid").asText() : null;
                if ("RS256".equalsIgnoreCase(alg) && kid != null && !kid.isBlank()) {
                    // Tra cứu khóa công khai RSA của Google ứng với kid
                    PublicKey publicKey = resolveGooglePublicKey(kid);
                    if (publicKey != null) {
                        // Xác minh chữ ký SHA256withRSA trên chuỗi "header.payload"
                        byte[] signedBytes = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
                        byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
                        Signature sig = Signature.getInstance("SHA256withRSA");
                        sig.initVerify(publicKey);
                        sig.update(signedBytes);
                        if (!sig.verify(signatureBytes)) {
                            throw new BadRequestException("Chữ ký Google ID Token không hợp lệ.");
                        }
                        // Chỉ giải mã payload claims sau khi chữ ký RSA đã được xác thực thành công
                        JsonNode claims = OBJECT_MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
                        // Kiểm tra token chưa hết hạn theo trường exp (Unix epoch seconds)
                        if (claims.hasNonNull("exp")) {
                            long exp = claims.get("exp").asLong();
                            if (Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
                                throw new BadRequestException("Google ID Token đã hết hạn.");
                            }
                        }
                        // Kiểm tra nhà phát hành (issuer) phải thuộc về Google Accounts
                        if (claims.hasNonNull("iss")) {
                            String iss = claims.get("iss").asText();
                            if (!"https://accounts.google.com".equals(iss) && !"accounts.google.com".equals(iss)) {
                                throw new BadRequestException("Google ID Token issuer không hợp lệ.");
                            }
                        }
                        return claims;
                    }
                }
            } catch (BadRequestException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Xác thực chữ ký RSA Google ID Token thất bại: {}", e.getMessage());
            }
        }

        // Dự phòng gọi trực tiếp endpoint tokeninfo chính thức của Google (tuyệt đối không tin claims Base64 chưa xác thực)
        try {
            java.net.http.HttpRequest verifyReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("https://oauth2.googleapis.com/tokeninfo?id_token=" + idToken))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> verifyResp = java.net.http.HttpClient.newHttpClient()
                    .send(verifyReq, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (verifyResp.statusCode() == 200) {
                return OBJECT_MAPPER.readTree(verifyResp.body());
            }
        } catch (Exception ex) {
            log.warn("Google tokeninfo verify thất bại: {}", ex.getMessage());
        }
        throw new BadRequestException("Google ID Token không hợp lệ hoặc không thể xác thực chữ ký.");
    }

    /**
     * Tra cứu khóa công khai RSA của Google theo {@code kid} (Key ID).
     * <p>
     * Nếu khóa đã có trong {@link #googleJwkCache} thì trả về ngay; nếu chưa có sẽ gọi HTTP GET
     * tới {@link #GOOGLE_CERTS_URL}, dựng lại đối tượng {@link PublicKey} từ cặp tham số RSA ({@code n}, {@code e})
     * và nạp toàn bộ tập khóa mới vào cache.
     *
     * @param kid mã định danh khóa ({@code kid}) trích xuất từ header của Google ID Token
     * @return đối tượng {@link PublicKey} tương ứng, hoặc {@code null} nếu không tải được / không tìm thấy {@code kid}
     */
    protected PublicKey resolveGooglePublicKey(String kid) {
        // Kiểm tra bộ nhớ đệm trước để tránh gọi mạng lặp lại
        PublicKey cached = googleJwkCache.get(kid);
        if (cached != null) {
            return cached;
        }
        try {
            // Tải danh sách khóa công khai JWK hiện hành từ Google
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(GOOGLE_CERTS_URL))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp = java.net.http.HttpClient.newHttpClient()
                    .send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode keys = OBJECT_MAPPER.readTree(resp.body()).path("keys");
                if (keys.isArray()) {
                    KeyFactory kf = KeyFactory.getInstance("RSA");
                    for (JsonNode k : keys) {
                        String keyId = k.path("kid").asText(null);
                        String nStr = k.path("n").asText(null);
                        String eStr = k.path("e").asText(null);
                        if (keyId != null && nStr != null && eStr != null) {
                            // Giải mã modulus (n) và public exponent (e) dạng số nguyên dương (signum = 1) để dựng RSAPublicKeySpec
                            BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(nStr));
                            BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(eStr));
                            PublicKey pk = kf.generatePublic(new RSAPublicKeySpec(modulus, exponent));
                            googleJwkCache.put(keyId, pk);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Không thể tải Google JWK certs: {}", ex.getMessage());
        }
        return googleJwkCache.get(kid);
    }

    /**
     * Phát hành cặp Access Token &amp; Refresh Token mới cho người dùng và lưu bản băm Refresh Token vào cơ sở dữ liệu.
     *
     * @param user thực thể {@link User} đã được xác thực thành công
     * @return {@link AuthRespDTO} chứa bộ token và thông tin định danh tài khoản
     */
    private AuthRespDTO issueTokens(User user) {
        // Tạo Access Token ngắn hạn (chứa userId, email, role) và Refresh Token dài hạn (chỉ chứa userId)
        String accessToken = jwtTokenProvider.generateAccessToken(
                user.getId(), user.getEmail(), user.getSystemRole());
        String refreshToken = jwtTokenProvider.generateRefreshToken(user.getId());

        // Chỉ lưu mã băm SHA-256 của Refresh Token vào DB để bảo vệ phiên đăng nhập nếu dữ liệu DB bị lộ
        AccountToken refreshTokenEntity = AccountToken.createRefreshToken(
                user,
                hashToken(refreshToken),
                Instant.now().plusMillis(jwtTokenProvider.getRefreshTokenExpirationMs())
        );
        accountTokenRepository.save(refreshTokenEntity);

        return AuthRespDTO.of(accessToken, refreshToken,
                user.getId(), user.getEmail(), user.getFullName(), user.getSystemRole());
    }

    /**
     * Băm chuỗi token bằng thuật toán SHA-256 và biểu diễn dưới dạng chuỗi thập lục phân (hex).
     *
     * @param token chuỗi token bản rõ (ví dụ: Refresh Token)
     * @return chuỗi băm SHA-256 dạng hex gồm 64 ký tự
     * @throws IllegalStateException nếu môi trường JVM không hỗ trợ thuật toán SHA-256
     */
    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Thuật toán SHA-256 không khả dụng", e);
        }
    }

    /**
     * Sinh ngẫu nhiên mã OTP dạng số có độ dài {@link #otpLength} bằng {@link SecureRandom},
     * tự động đệm số {@code 0} ở đầu để đảm bảo đủ chữ số.
     *
     * @return chuỗi mã OTP (ví dụ: {@code "048291"} khi {@code otpLength = 6})
     */
    private String generateOtp() {
        int bound = (int) Math.pow(10, otpLength);
        int otp = SECURE_RANDOM.nextInt(bound);
        return String.format("%0" + otpLength + "d", otp);
    }

    /**
     * Thu hồi toàn bộ OTP xác thực email cũ và lưu mã OTP mới (dạng băm BCrypt) kèm thời điểm hết hạn.
     *
     * @param user người dùng sở hữu mã OTP
     * @param otp  mã OTP bản rõ vừa được sinh
     */
    private void saveOtpToken(User user, String otp) {
        // Vô hiệu hóa các mã OTP cũ chưa dùng để tránh tồn tại nhiều mã hợp lệ song song
        revokeAllOldOtps(user.getId());

        AccountToken otpToken = AccountToken.createOtp(
                user,
                passwordEncoder.encode(otp),
                Instant.now().plus(otpExpirationMinutes, ChronoUnit.MINUTES)
        );
        accountTokenRepository.save(otpToken);
    }

    /**
     * Lưu mã OTP đặt lại mật khẩu (dạng băm BCrypt) kèm thời điểm hết hạn vào cơ sở dữ liệu.
     *
     * @param user người dùng yêu cầu đặt lại mật khẩu
     * @param otp  mã OTP bản rõ vừa được sinh
     */
    private void savePasswordResetOtp(User user, String otp) {
        AccountToken otpToken = AccountToken.createPasswordResetOtp(
                user,
                passwordEncoder.encode(otp),
                Instant.now().plus(otpExpirationMinutes, ChronoUnit.MINUTES)
        );
        accountTokenRepository.save(otpToken);
    }

    /**
     * Thu hồi tất cả mã OTP xác thực email ({@code email_verification}) chưa sử dụng của một người dùng.
     *
     * @param userId ID người dùng cần thu hồi OTP cũ
     */
    private void revokeAllOldOtps(Integer userId) {
        List<AccountToken> oldTokens = accountTokenRepository
                .findAllByUser_IdAndTokenTypeAndUsedAtIsNull(userId, "email_verification");
        oldTokens.forEach(AccountToken::revoke);
        accountTokenRepository.saveAll(oldTokens);
    }

    /**
     * Thu hồi tất cả các token chưa sử dụng thuộc một loại cụ thể (ví dụ: {@code refresh}, {@code password_reset})
     * của một người dùng.
     *
     * @param userId    ID người dùng sở hữu token
     * @param tokenType loại token cần thu hồi
     */
    private void revokeAllOldTokens(Integer userId, String tokenType) {
        List<AccountToken> oldTokens = accountTokenRepository
                .findAllByUser_IdAndTokenTypeAndUsedAtIsNull(userId, tokenType);
        oldTokens.forEach(AccountToken::revoke);
        accountTokenRepository.saveAll(oldTokens);
    }

    /**
     * Gửi email HTML chứa mã OTP kích hoạt tài khoản tới địa chỉ email người dùng.
     * <p>
     * Nếu việc gửi SMTP gặp sự cố (ví dụ chưa cấu hình mail server ở môi trường local),
     * phương thức sẽ ghi log lỗi và in OTP ra log thay vì làm thất bại cả luồng đăng ký.
     *
     * @param toEmail  địa chỉ email người nhận
     * @param fullName họ tên người nhận để hiển thị trong mẫu email
     * @param otp      mã OTP bản rõ cần gửi
     */
    private void sendOtpEmail(String toEmail, String fullName, String otp) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            // Phòng trường hợp mock/bean mailSender trả về null trong môi trường kiểm thử
            if (mimeMessage == null) {
                mimeMessage = new JavaMailSenderImpl().createMimeMessage();
            }
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            if (mailFrom != null && !mailFrom.isBlank()) {
                helper.setFrom(mailFrom, "MyCropDiary");
            }
            helper.setTo(toEmail);
            helper.setSubject("[MyCropDiary] Mã xác thực tài khoản (OTP)");
            // Dựng nội dung HTML từ template dùng chung
            String htmlContent = EmailTemplateBuilder.buildRegistrationOtpEmail(fullName, otp, otpExpirationMinutes);
            helper.setText(htmlContent, true);

            mailSender.send(mimeMessage);
            log.info("OTP email sent to: {}", toEmail);
        } catch (Exception e) {
            log.error("Không thể gửi email OTP tới {}: {}", toEmail, e.getMessage());
            log.info("OTP cho {}: {} (hiển thị trong log do không gửi được email)", toEmail, otp);
        }
    }

    /**
     * Gửi email HTML chứa mã OTP đặt lại mật khẩu tới địa chỉ email người dùng.
     * <p>
     * Tương tự {@link #sendOtpEmail}, lỗi gửi thư được bắt và ghi log để không làm gián đoạn phản hồi API.
     *
     * @param toEmail  địa chỉ email người nhận
     * @param fullName họ tên người nhận để hiển thị trong mẫu email
     * @param otp      mã OTP bản rõ cần gửi
     */
    private void sendPasswordResetEmail(String toEmail, String fullName, String otp) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            if (mimeMessage == null) {
                mimeMessage = new JavaMailSenderImpl().createMimeMessage();
            }
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            if (mailFrom != null && !mailFrom.isBlank()) {
                helper.setFrom(mailFrom, "MyCropDiary");
            }
            helper.setTo(toEmail);
            helper.setSubject("[MyCropDiary] Mã OTP đặt lại mật khẩu");
            String htmlContent = EmailTemplateBuilder.buildPasswordResetOtpEmail(fullName, otp, otpExpirationMinutes);
            helper.setText(htmlContent, true);

            mailSender.send(mimeMessage);
            log.info("Password reset OTP email sent to: {}", toEmail);
        } catch (Exception e) {
            log.error("Không thể gửi email đặt lại mật khẩu tới {}: {}", toEmail, e.getMessage());
            log.info("Password reset OTP cho {}: {} (hiển thị trong log do không gửi được email)", toEmail, otp);
        }
    }
}
