package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.user.ChangePasswordReqDTO;
import com.mycropdiary.api.dto.user.UpdateProfileReqDTO;
import com.mycropdiary.api.dto.user.UserProfileRespDTO;
import com.mycropdiary.api.entity.AccountToken;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.UserMapper;
import com.mycropdiary.api.repository.AccountTokenRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.service.UserProfileService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Lớp cài đặt nghiệp vụ quản lý hồ sơ cá nhân của người dùng (User Profile).
 * <p>
 * Cung cấp các chức năng:
 * <ul>
 *   <li>Xem thông tin hồ sơ cá nhân của người dùng đang đăng nhập.</li>
 *   <li>Cập nhật thông tin cá nhân (họ tên, số điện thoại, ảnh đại diện).</li>
 *   <li>Đổi mật khẩu tài khoản và tự động thu hồi toàn bộ refresh token cũ để đảm bảo an toàn phiên đăng nhập.</li>
 * </ul>
 * Mặc định mọi phương thức chạy trong giao dịch chỉ đọc ({@code readOnly = true});
 * các thao tác ghi sẽ ghi đè bằng {@code @Transactional}.
 */
@Service
@Transactional(readOnly = true)
public class UserProfileServiceImpl implements UserProfileService {

    /** Logger ghi nhận lịch sử thao tác cập nhật hồ sơ và đổi mật khẩu. */
    private static final Logger log = LoggerFactory.getLogger(UserProfileServiceImpl.class);

    /** Repository truy vấn và lưu trữ thông tin thực thể {@link User}. */
    private final UserRepository userRepository;

    /** Repository quản lý token tài khoản, dùng để thu hồi refresh token khi đổi mật khẩu. */
    private final AccountTokenRepository accountTokenRepository;

    /** Bộ mã hóa và kiểm tra khớp mật khẩu (BCrypt). */
    private final PasswordEncoder passwordEncoder;

    /** Mapper chuyển đổi thực thể {@link User} sang DTO phản hồi {@link UserProfileRespDTO}. */
    private final UserMapper userMapper = new UserMapper();

    /**
     * Khởi tạo {@code UserProfileServiceImpl} với các dependency cần thiết.
     *
     * @param userRepository         repository thao tác dữ liệu người dùng
     * @param accountTokenRepository repository thao tác token phiên đăng nhập
     * @param passwordEncoder        bộ mã hóa và đối chiếu mật khẩu
     */
    public UserProfileServiceImpl(UserRepository userRepository,
                                  AccountTokenRepository accountTokenRepository,
                                  PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.accountTokenRepository = accountTokenRepository;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * Lấy thông tin hồ sơ cá nhân của người dùng theo ID.
     *
     * @param userId ID của người dùng cần truy vấn hồ sơ
     * @return {@link UserProfileRespDTO} chứa thông tin chi tiết hồ sơ người dùng
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng tương ứng với {@code userId}
     */
    @Override
    public UserProfileRespDTO getProfile(Integer userId) {
        // Tìm người dùng theo ID, ném ngoại lệ 404 nếu không tồn tại
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng."));
        // Ánh xạ thực thể User sang DTO phản hồi để không lộ thông tin nhạy cảm (như passwordHash)
        return userMapper.toProfileResponse(user);
    }

    /**
     * Cập nhật thông tin hồ sơ cá nhân (họ tên, số điện thoại, đường dẫn ảnh đại diện).
     * <p>
     * Các trường tùy chọn ({@code phone}, {@code avatarUrl}) chỉ được cập nhật khi khác {@code null};
     * nếu người dùng gửi chuỗi rỗng hoặc toàn khoảng trắng thì sẽ xóa giá trị về {@code null}.
     *
     * @param userId  ID của người dùng cần cập nhật hồ sơ
     * @param request dữ liệu cập nhật hồ sơ mới
     * @return {@link UserProfileRespDTO} chứa thông tin hồ sơ sau khi lưu thành công
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng tương ứng với {@code userId}
     */
    @Override
    @Transactional
    public UserProfileRespDTO updateProfile(Integer userId, UpdateProfileReqDTO request) {
        // Kiểm tra tồn tại người dùng trước khi cập nhật
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng."));

        // Chuẩn hóa họ tên (loại bỏ khoảng trắng thừa ở đầu và cuối)
        user.setFullName(request.fullName().trim());

        // Chỉ cập nhật số điện thoại khi client có gửi trường phone; chuỗi rỗng sẽ được hiểu là xóa số điện thoại
        if (request.phone() != null) {
            String cleanPhone = request.phone().trim();
            user.setPhone(cleanPhone.isEmpty() ? null : cleanPhone);
        }

        // Chỉ cập nhật ảnh đại diện khi client có gửi trường avatarUrl; chuỗi rỗng sẽ xóa avatar hiện tại
        if (request.avatarUrl() != null) {
            String cleanAvatar = request.avatarUrl().trim();
            user.setAvatarUrl(cleanAvatar.isEmpty() ? null : cleanAvatar);
        }

        // Lưu thay đổi xuống cơ sở dữ liệu và trả về hồ sơ mới nhất
        User saved = userRepository.save(user);
        log.info("Cập nhật hồ sơ thành công cho userId: {}", userId);
        return userMapper.toProfileResponse(saved);
    }

    /**
     * Đổi mật khẩu cho người dùng đang đăng nhập.
     * <p>
     * Luồng kiểm tra bảo mật:
     * <ol>
     *   <li>Xác nhận mật khẩu mới khớp với mật khẩu nhập lại ({@code confirmPassword}).</li>
     *   <li>Đối chiếu mật khẩu hiện tại với mật khẩu băm đang lưu trong cơ sở dữ liệu.</li>
     *   <li>Đảm bảo mật khẩu mới khác với mật khẩu hiện tại.</li>
     *   <li>Băm mật khẩu mới và lưu vào cơ sở dữ liệu.</li>
     *   <li>Thu hồi toàn bộ refresh token đang hoạt động để buộc các thiết bị khác phải đăng nhập lại.</li>
     * </ol>
     *
     * @param userId  ID của người dùng thực hiện đổi mật khẩu
     * @param request DTO chứa mật khẩu hiện tại, mật khẩu mới và mật khẩu xác nhận
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng
     * @throws BadRequestException       nếu mật khẩu xác nhận không khớp, mật khẩu hiện tại sai,
     *                                   hoặc mật khẩu mới trùng mật khẩu cũ
     */
    @Override
    @Transactional
    public void changePassword(Integer userId, ChangePasswordReqDTO request) {
        // Truy vấn tài khoản người dùng cần đổi mật khẩu
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng."));

        // Kiểm tra mật khẩu mới và mật khẩu xác nhận phải trùng khớp tuyệt đối
        if (!request.newPassword().equals(request.confirmPassword())) {
            throw new BadRequestException("Mật khẩu xác nhận không khớp.");
        }

        // Xác thực mật khẩu hiện tại bằng PasswordEncoder để tránh đổi mật khẩu trái phép
        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new BadRequestException("Mật khẩu hiện tại không chính xác.");
        }

        // Ngăn người dùng đặt lại chính mật khẩu đang sử dụng
        if (passwordEncoder.matches(request.newPassword(), user.getPasswordHash())) {
            throw new BadRequestException("Mật khẩu mới không được trùng với mật khẩu hiện tại.");
        }

        // Mã hóa mật khẩu mới và cập nhật vào cơ sở dữ liệu
        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        userRepository.save(user);

        // Vô hiệu hóa tất cả các refresh token cũ chưa sử dụng để buộc các phiên đăng nhập khác phải xác thực lại
        List<AccountToken> oldTokens = accountTokenRepository
                .findAllByUser_IdAndTokenTypeAndUsedAtIsNull(userId, "refresh");
        oldTokens.forEach(AccountToken::revoke);
        accountTokenRepository.saveAll(oldTokens);

        log.info("Đổi mật khẩu thành công cho userId: {}", userId);
    }
}
