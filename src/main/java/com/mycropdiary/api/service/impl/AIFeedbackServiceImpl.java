package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.ai.AIFeedbackRespDTO;
import com.mycropdiary.api.dto.ai.ReportAIMessageReqDTO;
import com.mycropdiary.api.dto.ai.UpdateAIFeedbackReqDTO;
import com.mycropdiary.api.entity.AIFeedback;
import com.mycropdiary.api.entity.AIFeedbackReply;
import com.mycropdiary.api.entity.AIMessage;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.AIFeedbackMapper;
import com.mycropdiary.api.repository.AIFeedbackRepository;
import com.mycropdiary.api.repository.AIMessageRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.service.AIFeedbackService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Triển khai nghiệp vụ quản lý phản hồi/báo cáo câu trả lời AI dành cho phía Người dùng cuối (User).
 *
 * <p><b>Vai trò kiến trúc:</b> Bean Spring được đặt tên {@code userAIFeedbackService} nhằm phân biệt rõ
 * với {@code adminAIFeedbackService} (cùng tên class ở package admin). Chịu trách nhiệm xử lý toàn bộ
 * vòng đời phản hồi của nông dân/chủ trang trại đối với các câu trả lời do Trợ lý AI sinh ra.
 *
 * <p><b>Luồng hoạt động tổng thể:</b>
 * <ol>
 *   <li>Người dùng đánh giá (rating) hoặc báo cáo sai sót một tin nhắn có {@code senderType = "assistant"}.</li>
 *   <li>Hệ thống kiểm tra tồn tại User, AIMessage và xác thực đúng loại tin nhắn AI.</li>
 *   <li>Thực hiện cơ chế Upsert (mỗi user chỉ có 1 bản ghi feedback cho 1 tin nhắn: tạo mới hoặc cập nhật đè).</li>
 *   <li>Tự động gắn một phản hồi xác nhận tiếp nhận (auto-acknowledgment) nếu feedback chưa có reply nào.</li>
 *   <li>Cho phép người dùng xem lại lịch sử phản hồi của bản thân và chỉnh sửa phản hồi thuộc quyền sở hữu.</li>
 * </ol>
 */
@Service("userAIFeedbackService")
@Transactional
public class AIFeedbackServiceImpl implements AIFeedbackService {

    /** Repository thao tác bảng {@code ai_feedbacks} (lưu đánh giá/báo cáo của người dùng). */
    private final AIFeedbackRepository feedbackRepository;

    /** Repository truy vấn bảng {@code ai_messages} để kiểm tra tin nhắn AI được phản hồi. */
    private final AIMessageRepository messageRepository;

    /** Repository truy vấn bảng {@code users} để xác thực người gửi phản hồi. */
    private final UserRepository userRepository;

    /** Mapper chuyển đổi giữa Entity {@link AIFeedback} và DTO phản hồi {@link AIFeedbackRespDTO}. */
    private final AIFeedbackMapper aiFeedbackMapper;

    /**
     * Constructor chính được Spring dùng để inject đầy đủ các dependency.
     *
     * @param feedbackRepository Repository quản lý phản hồi AI.
     * @param messageRepository  Repository quản lý tin nhắn AI.
     * @param userRepository     Repository quản lý người dùng.
     * @param aiFeedbackMapper   Mapper chuyển đổi DTO (nếu null sẽ tự khởi tạo mặc định để an toàn khi test).
     */
    @Autowired
    public AIFeedbackServiceImpl(
            AIFeedbackRepository feedbackRepository,
            AIMessageRepository messageRepository,
            UserRepository userRepository,
            AIFeedbackMapper aiFeedbackMapper) {
        this.feedbackRepository = feedbackRepository;
        this.messageRepository = messageRepository;
        this.userRepository = userRepository;
        this.aiFeedbackMapper = aiFeedbackMapper != null ? aiFeedbackMapper : new AIFeedbackMapper();
    }

    /**
     * Constructor rút gọn phục vụ Unit Test khi không cần truyền sẵn {@link AIFeedbackMapper}.
     *
     * @param feedbackRepository Repository quản lý phản hồi AI.
     * @param messageRepository  Repository quản lý tin nhắn AI.
     * @param userRepository     Repository quản lý người dùng.
     */
    public AIFeedbackServiceImpl(
            AIFeedbackRepository feedbackRepository,
            AIMessageRepository messageRepository,
            UserRepository userRepository) {
        this(feedbackRepository, messageRepository, userRepository, new AIFeedbackMapper());
    }

    /**
     * Gửi mới hoặc cập nhật phản hồi/báo cáo của người dùng đối với một câu trả lời của Trợ lý AI.
     *
     * @param userId    ID của người dùng đang đăng nhập thực hiện gửi phản hồi.
     * @param messageId ID của tin nhắn AI bị đánh giá/báo cáo.
     * @param req       Nội dung yêu cầu gồm điểm đánh giá ({@code rating}) và lý do ({@code reason}).
     * @return {@link AIFeedbackRespDTO} chứa thông tin phản hồi đã lưu cùng danh sách hồi đáp (replies).
     * @throws ResourceNotFoundException Nếu không tìm thấy người dùng hoặc tin nhắn theo ID.
     * @throws BadRequestException       Nếu tin nhắn được báo cáo không phải do AI ({@code assistant}) tạo ra.
     */
    @Override
    public AIFeedbackRespDTO reportAIMessage(Integer userId, Integer messageId, ReportAIMessageReqDTO req) {
        // Bước 1: Kiểm tra tồn tại người dùng gửi phản hồi
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng ID: " + userId));
        // Bước 2: Kiểm tra tồn tại tin nhắn mục tiêu trong lịch sử hội thoại
        AIMessage message = messageRepository.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tin nhắn AI ID: " + messageId));

        // Bước 3: Validation nghiệp vụ — chỉ cho phép báo cáo/đánh giá tin nhắn do AI ("assistant") sinh ra, không áp dụng cho tin nhắn của user
        if (!"assistant".equalsIgnoreCase(message.getSenderType())) {
            throw new BadRequestException("Chỉ có thể phản hồi hoặc báo cáo các câu trả lời từ AI.");
        }

        // Bước 4: Cơ chế Upsert — nếu user đã từng feedback tin nhắn này thì lấy bản ghi cũ để cập nhật, ngược lại tạo mới
        AIFeedback feedback = feedbackRepository.findByMessageIdAndUserId(messageId, userId)
                .orElseGet(() -> new AIFeedback(message, user, req.rating(), req.reason().trim()));
        // Cập nhật điểm đánh giá và nội dung lý do mới nhất
        feedback.setRating(req.rating());
        feedback.setFeedbackText(req.reason().trim());

        // Lưu bản ghi feedback xuống database
        AIFeedback saved = feedbackRepository.save(feedback);

        // Bước 5: Nếu đây là lần đầu tiên (chưa có reply nào), hệ thống tự động tạo 1 tin nhắn xác nhận tiếp nhận (adminUser = null)
        if (saved.getReplies().isEmpty()) {
            AIFeedbackReply acknowledgment = new AIFeedbackReply(
                    saved,
                    null,
                    "Ban cố vấn chuyên gia VietGAP của MyCropDiary đã tiếp nhận phản hồi của bạn để kiểm định lại dữ liệu tri thức. Cảm ơn đóng góp của bạn!"
            );
            saved.getReplies().add(acknowledgment);
            // Lưu lại để cascade persist bản ghi AIFeedbackReply mới
            saved = feedbackRepository.save(saved);
        }

        // Bước 6: Chuyển Entity sang DTO trả về cho Controller
        return aiFeedbackMapper.toResponse(saved);
    }

    /**
     * Lấy toàn bộ lịch sử phản hồi/báo cáo câu trả lời AI của riêng người dùng hiện tại,
     * sắp xếp theo thời gian tạo mới nhất trước.
     *
     * @param userId ID của người dùng cần tra cứu lịch sử phản hồi.
     * @return Danh sách {@link AIFeedbackRespDTO} thuộc về người dùng.
     */
    @Override
    @Transactional(readOnly = true)
    public List<AIFeedbackRespDTO> getMyFeedbackHistory(Integer userId) {
        // Truy vấn tất cả feedback của user theo thứ tự thời gian giảm dần (readOnly tối ưu hiệu năng Hibernate)
        List<AIFeedback> list = feedbackRepository.findByUserIdOrderByCreatedAtDesc(userId);
        return aiFeedbackMapper.toResponseList(list);
    }

    /**
     * Cập nhật điểm đánh giá và nội dung lý do cho một phản hồi AI đã gửi trước đó.
     *
     * @param userId     ID người dùng đang đăng nhập (dùng để kiểm tra quyền sở hữu).
     * @param feedbackId ID bản ghi phản hồi cần chỉnh sửa.
     * @param req        Dữ liệu cập nhật gồm {@code rating} và {@code reason} mới.
     * @return {@link AIFeedbackRespDTO} sau khi đã lưu thay đổi.
     * @throws ResourceNotFoundException Nếu không tìm thấy bản ghi phản hồi theo {@code feedbackId}.
     * @throws BadRequestException       Nếu người dùng hiện tại không phải là chủ sở hữu của bản ghi phản hồi.
     */
    @Override
    public AIFeedbackRespDTO updateFeedback(Integer userId, Integer feedbackId, UpdateAIFeedbackReqDTO req) {
        // Bước 1: Tìm bản ghi phản hồi theo ID
        AIFeedback feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phản hồi ID: " + feedbackId));
        // Bước 2: Kiểm tra phân quyền sở hữu — chặn người dùng sửa phản hồi của người khác
        if (!feedback.getUser().getId().equals(userId)) {
            throw new BadRequestException("Bạn không có quyền chỉnh sửa phản hồi này.");
        }
        // Bước 3: Ghi đè điểm đánh giá và nội dung phản hồi mới, sau đó lưu xuống DB
        feedback.setRating(req.rating());
        feedback.setFeedbackText(req.reason().trim());
        AIFeedback saved = feedbackRepository.save(feedback);
        return aiFeedbackMapper.toResponse(saved);
    }
}
