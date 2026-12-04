package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.notification.NotificationListRespDTO;
import com.mycropdiary.api.dto.notification.NotificationRespDTO;
import com.mycropdiary.api.entity.Notification;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.NotificationMapper;
import com.mycropdiary.api.repository.NotificationRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.service.NotificationService;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Lớp cài đặt nghiệp vụ quản lý thông báo trong hệ thống (Notification).
 * <p>
 * Hỗ trợ các chức năng:
 * <ul>
 *   <li>Lấy danh sách thông báo gần nhất của người dùng kèm tổng số thông báo chưa đọc
 *       (tự động khởi tạo thông báo chào mừng nếu người dùng chưa có thông báo nào).</li>
 *   <li>Đánh dấu đã đọc một thông báo cụ thể (có kiểm tra quyền sở hữu theo {@code userId}).</li>
 *   <li>Đánh dấu đã đọc toàn bộ thông báo của người dùng.</li>
 *   <li>Tạo mới thông báo hệ thống / nghiệp vụ gửi tới một người dùng xác định.</li>
 * </ul>
 */
@Service
public class NotificationServiceImpl implements NotificationService {

    /** Repository truy vấn và cập nhật dữ liệu thông báo {@link Notification}. */
    private final NotificationRepository notificationRepository;

    /** Repository tra cứu thực thể {@link User} khi tạo thông báo mới hoặc thông báo chào mừng. */
    private final UserRepository userRepository;

    /** Mapper chuyển đổi thực thể {@link Notification} sang {@link NotificationRespDTO}. */
    private final NotificationMapper notificationMapper = new NotificationMapper();

    /**
     * Khởi tạo {@code NotificationServiceImpl} với các repository phụ thuộc.
     *
     * @param notificationRepository repository quản lý bảng thông báo
     * @param userRepository         repository quản lý bảng người dùng
     */
    public NotificationServiceImpl(NotificationRepository notificationRepository, UserRepository userRepository) {
        this.notificationRepository = notificationRepository;
        this.userRepository = userRepository;
    }

    /**
     * Lấy danh sách thông báo mới nhất của người dùng cùng số lượng thông báo chưa đọc.
     * <p>
     * Giới hạn số lượng trả về được kẹp an toàn trong khoảng {@code [1, 50]} để tránh tải quá mức.
     * Nếu người dùng chưa từng có thông báo nào, hệ thống tự động tạo một thông báo chào mừng mặc định.
     *
     * @param userId ID của người dùng cần lấy danh sách thông báo
     * @param limit  số lượng thông báo tối đa mong muốn (tự động giới hạn từ 1 đến 50)
     * @return {@link NotificationListRespDTO} gồm danh sách thông báo và số lượng chưa đọc
     */
    @Override
    @Transactional(readOnly = true)
    public NotificationListRespDTO getMyNotifications(Integer userId, int limit) {
        // Kẹp giá trị limit trong khoảng [1, 50] để bảo vệ hiệu năng truy vấn
        int safeLimit = Math.max(1, Math.min(limit, 50));
        // Truy vấn trang đầu tiên theo thứ tự thời gian tạo giảm dần (mới nhất lên đầu)
        List<Notification> list = notificationRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, safeLimit));
        // Đếm tổng số thông báo chưa đọc để hiển thị badge trên giao diện
        long unreadCount = notificationRepository.countByUserIdAndIsReadFalse(userId);

        // Nếu người dùng chưa có bất kỳ thông báo nào, tự động khởi tạo thông báo chào mừng từ hệ thống
        if (list.isEmpty()) {
            User user = userRepository.findById(userId).orElse(null);
            if (user != null) {
                Notification welcome = new Notification(
                        user,
                        "Chào mừng đến với MyCropDiary",
                        "Hệ thống quản lý trang trại và nhật ký canh tác VietGAP đã sẵn sàng hỗ trợ bạn.",
                        "SYSTEM",
                        "/dashboard"
                );
                notificationRepository.save(welcome);
                // Cập nhật lại danh sách và bộ đếm chưa đọc ngay trong kết quả trả về
                list = List.of(welcome);
                unreadCount = 1;
            }
        }

        // Chuyển đổi danh sách thực thể sang DTO phản hồi
        List<NotificationRespDTO> dtos = notificationMapper.toResponseList(list);
        return new NotificationListRespDTO(dtos, unreadCount);
    }

    /**
     * Đánh dấu một thông báo cụ thể là đã đọc.
     * <p>
     * Kiểm tra đồng thời cả {@code notificationId} và {@code userId} để đảm bảo người dùng
     * không thể thao tác lên thông báo thuộc về tài khoản khác.
     *
     * @param userId         ID của người dùng đang thực hiện thao tác
     * @param notificationId ID của thông báo cần đánh dấu đã đọc
     * @return {@link NotificationRespDTO} thông báo sau khi đã cập nhật trạng thái
     * @throws ResourceNotFoundException nếu thông báo không tồn tại hoặc không thuộc quyền sở hữu của người dùng
     */
    @Override
    @Transactional
    public NotificationRespDTO markAsRead(Integer userId, Integer notificationId) {
        // Tìm thông báo theo ID kèm điều kiện đúng chủ sở hữu (chống truy cập trái phép IDOR)
        Notification notification = notificationRepository.findByIdAndUserId(notificationId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thông báo hoặc bạn không có quyền truy cập."));
        // Cập nhật cờ đã đọc và lưu lại vào cơ sở dữ liệu
        notification.setIsRead(true);
        Notification saved = notificationRepository.save(notification);
        return notificationMapper.toResponse(saved);
    }

    /**
     * Đánh dấu tất cả thông báo của một người dùng là đã đọc trong một lần cập nhật hàng loạt.
     *
     * @param userId ID của người dùng cần đánh dấu đã đọc toàn bộ thông báo
     */
    @Override
    @Transactional
    public void markAllAsRead(Integer userId) {
        // Thực hiện câu lệnh update hàng loạt tại tầng repository
        notificationRepository.markAllAsRead(userId);
    }

    /**
     * Tạo và lưu một thông báo mới gửi tới người dùng chỉ định.
     *
     * @param userId    ID người dùng nhận thông báo
     * @param title     tiêu đề ngắn gọn của thông báo
     * @param message   nội dung chi tiết của thông báo
     * @param type      loại thông báo (ví dụ: {@code SYSTEM}, {@code FARM_REGISTRATION}, ...)
     * @param actionUrl đường dẫn điều hướng khi người dùng nhấn vào thông báo trên giao diện
     * @throws ResourceNotFoundException nếu không tìm thấy người dùng nhận thông báo
     */
    @Override
    @Transactional
    public void createNotification(Integer userId, String title, String message, String type, String actionUrl) {
        // Xác minh người dùng nhận thông báo tồn tại trước khi tạo bản ghi
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng ID: " + userId));
        Notification notification = new Notification(user, title, message, type, actionUrl);
        notificationRepository.save(notification);
    }
}

