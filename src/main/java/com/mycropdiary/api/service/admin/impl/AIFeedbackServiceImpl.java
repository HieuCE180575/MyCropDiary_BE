package com.mycropdiary.api.service.admin.impl;

import com.mycropdiary.api.dto.admin.AIFeedbackDetailRespDTO;
import com.mycropdiary.api.entity.AIFeedback;
import com.mycropdiary.api.entity.AIFeedbackReply;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.AIFeedbackMapper;
import com.mycropdiary.api.repository.AIFeedbackRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.service.admin.AIFeedbackService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Triển khai nghiệp vụ quản trị và xử lý phản hồi/báo cáo câu trả lời AI dành cho Quản trị viên (Admin).
 *
 * <p><b>Vai trò kiến trúc:</b> Bean Spring mang tên {@code adminAIFeedbackService} (tách biệt với
 * {@code userAIFeedbackService} của người dùng). Phục vụ các màn hình kiểm duyệt chất lượng AI ở Admin Dashboard.
 *
 * <p><b>Luồng hoạt động tổng thể:</b>
 * <ul>
 *   <li>Liệt kê và lọc toàn bộ phản hồi AI trên hệ thống theo trạng thái suy diễn ({@code OPEN} / {@code RESOLVED}) và số sao ({@code rating}).</li>
 *   <li>Xem chi tiết một phản hồi kèm ngữ cảnh tin nhắn AI và lịch sử hồi đáp.</li>
 *   <li>Gửi nội dung hồi đáp chính thức từ Admin tới người dùng ({@link #replyFeedback}).</li>
 *   <li>Chuyển trạng thái phản hồi sang {@code RESOLVED} bằng cách tự động thêm một bản ghi hồi đáp xác nhận nếu chưa có ({@link #updateFeedbackStatus}).</li>
 * </ul>
 *
 * <p><b>Lưu ý thiết kế trạng thái:</b> Trạng thái {@code OPEN} / {@code RESOLVED} được suy diễn động từ
 * danh sách {@code replies}: chưa có reply nào là {@code OPEN}, đã có ít nhất 1 reply là {@code RESOLVED}.
 */
@Service("adminAIFeedbackService")
@Transactional
public class AIFeedbackServiceImpl implements AIFeedbackService {

    /** Repository thao tác với bảng {@code ai_feedbacks} trong cơ sở dữ liệu. */
    private final AIFeedbackRepository feedbackRepository;

    /** Repository truy vấn thông tin tài khoản Admin thực hiện hồi đáp hoặc đóng phản hồi. */
    private final UserRepository userRepository;

    /** Mapper chuyển đổi {@link AIFeedback} sang DTO chi tiết dành cho Admin ({@link AIFeedbackDetailRespDTO}). */
    private final AIFeedbackMapper aiFeedbackMapper;

    /**
     * Constructor chính được Spring inject đầy đủ dependency.
     *
     * @param feedbackRepository Repository phản hồi AI.
     * @param userRepository     Repository người dùng/quản trị viên.
     * @param aiFeedbackMapper   Mapper chuyển đổi DTO (nếu null sẽ tự khởi tạo mặc định).
     */
    @Autowired
    public AIFeedbackServiceImpl(
            AIFeedbackRepository feedbackRepository,
            UserRepository userRepository,
            AIFeedbackMapper aiFeedbackMapper) {
        this.feedbackRepository = feedbackRepository;
        this.userRepository = userRepository;
        this.aiFeedbackMapper = aiFeedbackMapper != null ? aiFeedbackMapper : new AIFeedbackMapper();
    }

    /**
     * Constructor rút gọn phục vụ kiểm thử đơn vị (Unit Test) khi không cần inject {@link AIFeedbackMapper}.
     *
     * @param feedbackRepository Repository phản hồi AI.
     * @param userRepository     Repository người dùng/quản trị viên.
     */
    public AIFeedbackServiceImpl(AIFeedbackRepository feedbackRepository, UserRepository userRepository) {
        this(feedbackRepository, userRepository, new AIFeedbackMapper());
    }

    /**
     * Lấy danh sách toàn bộ phản hồi AI trên hệ thống (mới nhất trước), hỗ trợ lọc tùy chọn
     * theo trạng thái xử lý và điểm đánh giá.
     *
     * @param status Trạng thái cần lọc ({@code OPEN} hoặc {@code RESOLVED}, không phân biệt hoa thường; null/rỗng sẽ lấy tất cả).
     * @param rating Điểm đánh giá cần lọc (ví dụ 1..5; null sẽ bỏ qua điều kiện lọc theo điểm).
     * @return Danh sách {@link AIFeedbackDetailRespDTO} thỏa mãn bộ lọc.
     */
    @Override
    @Transactional(readOnly = true)
    public List<AIFeedbackDetailRespDTO> getAllFeedbacks(String status, Integer rating) {
        // Truy vấn toàn bộ feedback sắp xếp theo thời điểm tạo giảm dần
        List<AIFeedback> list = feedbackRepository.findAllByOrderByCreatedAtDesc();
        return list.stream()
                .filter(f -> {
                    // Suy diễn trạng thái động: chưa có reply nào -> OPEN; đã có ít nhất 1 reply -> RESOLVED
                    String s = f.getReplies() == null || f.getReplies().isEmpty() ? "OPEN" : "RESOLVED";
                    // Lọc theo trạng thái nếu Admin có truyền tham số status
                    if (status != null && !status.isBlank() && !s.equalsIgnoreCase(status.trim())) {
                        return false;
                    }
                    // Lọc theo điểm rating nếu Admin có truyền tham số rating
                    if (rating != null && f.getRating() != null && !f.getRating().equals(rating)) {
                        return false;
                    }
                    return true;
                })
                // Chuyển từng Entity đạt điều kiện sang DTO chi tiết cho giao diện quản trị
                .map(aiFeedbackMapper::toDetailResponse)
                .toList();
    }

    /**
     * Xem thông tin chi tiết một phản hồi AI cụ thể theo ID.
     *
     * @param feedbackId ID của bản ghi phản hồi cần tra cứu.
     * @return {@link AIFeedbackDetailRespDTO} chứa đầy đủ thông tin người báo cáo, tin nhắn AI và các hồi đáp.
     * @throws ResourceNotFoundException Nếu không tìm thấy phản hồi tương ứng với {@code feedbackId}.
     */
    @Override
    @Transactional(readOnly = true)
    public AIFeedbackDetailRespDTO getFeedbackById(Integer feedbackId) {
        AIFeedback feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phản hồi AI ID: " + feedbackId));
        return aiFeedbackMapper.toDetailResponse(feedback);
    }

    /**
     * Quản trị viên gửi nội dung hồi đáp chính thức cho một phản hồi/báo cáo của người dùng.
     * Sau khi thêm reply, trạng thái suy diễn của phản hồi sẽ tự động là {@code RESOLVED}.
     *
     * @param adminUserId ID tài khoản Admin thực hiện hồi đáp (có thể null nếu thao tác hệ thống).
     * @param feedbackId  ID phản hồi AI được trả lời.
     * @param replyText   Nội dung câu trả lời từ phía Admin/chuyên gia.
     * @return {@link AIFeedbackDetailRespDTO} đã bao gồm bản ghi hồi đáp mới.
     * @throws ResourceNotFoundException Nếu không tìm thấy phản hồi theo {@code feedbackId}.
     */
    @Override
    public AIFeedbackDetailRespDTO replyFeedback(Integer adminUserId, Integer feedbackId, String replyText) {
        // Bước 1: Tìm bản ghi phản hồi mục tiêu
        AIFeedback feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phản hồi AI ID: " + feedbackId));

        // Bước 2: Tra cứu thực thể Admin (nếu có adminUserId) để ghi nhận người phụ trách hồi đáp
        User adminUser = adminUserId != null ? userRepository.findById(adminUserId).orElse(null) : null;

        // Bước 3: Tạo bản ghi hồi đáp mới, gắn vào danh sách replies của feedback và lưu xuống DB
        AIFeedbackReply reply = new AIFeedbackReply(feedback, adminUser, replyText.trim());
        feedback.getReplies().add(reply);
        AIFeedback saved = feedbackRepository.save(feedback);
        return aiFeedbackMapper.toDetailResponse(saved);
    }

    /**
     * Cập nhật trạng thái xử lý của phản hồi AI.
     * Vì trạng thái {@code RESOLVED} được xác định bởi việc đã có ít nhất một hồi đáp, nếu Admin đánh dấu
     * {@code RESOLVED} trên một phản hồi chưa có reply nào thì hệ thống sẽ tự động chèn một hồi đáp mặc định.
     *
     * @param adminUserId ID tài khoản Admin thực hiện chuyển trạng thái.
     * @param feedbackId  ID phản hồi AI cần cập nhật trạng thái.
     * @param status      Trạng thái đích (hiện xử lý đặc biệt khi là {@code RESOLVED}).
     * @return {@link AIFeedbackDetailRespDTO} sau khi cập nhật.
     * @throws ResourceNotFoundException Nếu không tìm thấy phản hồi theo {@code feedbackId}.
     */
    @Override
    public AIFeedbackDetailRespDTO updateFeedbackStatus(Integer adminUserId, Integer feedbackId, String status) {
        // Bước 1: Kiểm tra tồn tại bản ghi phản hồi
        AIFeedback feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phản hồi AI ID: " + feedbackId));

        // Bước 2: Nếu chuyển sang RESOLVED nhưng chưa có bất kỳ hồi đáp nào -> tạo hồi đáp tự động để phản ánh trạng thái đã xử lý
        if ("RESOLVED".equalsIgnoreCase(status) && (feedback.getReplies() == null || feedback.getReplies().isEmpty())) {
            User adminUser = adminUserId != null ? userRepository.findById(adminUserId).orElse(null) : null;
            AIFeedbackReply autoReply = new AIFeedbackReply(
                    feedback,
                    adminUser,
                    "Ban quản trị đã ghi nhận và xử lý góp ý cải tiến câu trả lời AI của bạn."
            );
            feedback.getReplies().add(autoReply);
            feedback = feedbackRepository.save(feedback);
        }
        return aiFeedbackMapper.toDetailResponse(feedback);
    }
}
