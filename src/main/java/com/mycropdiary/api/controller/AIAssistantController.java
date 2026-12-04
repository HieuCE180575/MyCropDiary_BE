package com.mycropdiary.api.controller;

import com.mycropdiary.api.dto.ai.*;
import com.mycropdiary.api.dto.common.ApiResp;
import com.mycropdiary.api.service.AIAssistantService;
import com.mycropdiary.api.util.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST Controller tiếp nhận toàn bộ các yêu cầu HTTP liên quan đến Trợ lý AI nông nghiệp VietGAP
 * dưới tiền tố đường dẫn {@code /api/v1/ai}.
 *
 * <p><b>Vai trò kiến trúc:</b> Đóng vai trò là tầng giao tiếp API (Presentation / Web Layer),
 * chịu trách nhiệm:
 * <ul>
 *   <li>Xác thực danh tính người dùng hiện tại từ JWT Token thông qua {@link SecurityUtils}.</li>
 *   <li>Kiểm tra tính hợp lệ dữ liệu đầu vào (Bean Validation qua {@code @Valid}).</li>
 *   <li>Ủy quyền xử lý nghiệp vụ cho {@link AIAssistantService} và đóng gói kết quả theo chuẩn {@link ApiResp}.</li>
 * </ul>
 *
 * <p><b>Luồng tổng thể:</b> Client (Web/Mobile) gửi request kèm Bearer JWT -> Controller lấy {@code currentUserId}
 * -> gọi {@link AIAssistantService} (thực hiện RAG + gọi LLM hoặc Fallback) -> trả về JSON chuẩn {@link ApiResp}.
 */
@RestController
@RequestMapping("/api/v1/ai")
@Tag(name = "12 & 13. Trợ lý AI & Lịch sử hội thoại (AI Assistant & Feedback)", description = "APIs tư vấn nông nghiệp AI VietGAP, quản lý phiên trò chuyện, tìm kiếm và phản hồi/báo cáo câu trả lời")
@SecurityRequirement(name = "BearerAuthentication")
public class AIAssistantController {

    /** Service xử lý nghiệp vụ cốt lõi của Trợ lý AI (hội thoại, RAG, gọi LLM, bóc tách giọng nói). */
    private final AIAssistantService aiService;

    /** Tiện ích trích xuất thông tin người dùng đang đăng nhập từ Spring SecurityContext (JWT). */
    private final SecurityUtils securityUtils;

    /**
     * Khởi tạo {@link AIAssistantController} bằng Constructor Injection.
     *
     * @param aiService     Service nghiệp vụ Trợ lý AI.
     * @param securityUtils Tiện ích lấy ID người dùng đang xác thực.
     */
    public AIAssistantController(AIAssistantService aiService, SecurityUtils securityUtils) {
        this.aiService = aiService;
        this.securityUtils = securityUtils;
    }

    /**
     * Khởi tạo một phiên hội thoại mới với Trợ lý AI (kèm tin nhắn chào mừng mặc định).
     *
     * @param req Dữ liệu tạo hội thoại (tiêu đề phiên, {@code farmId} tùy chọn để gắn ngữ cảnh trang trại).
     * @return {@link ApiResp} chứa thông tin phiên hội thoại vừa tạo (HTTP 201 Created).
     */
    @Operation(summary = "Tạo phiên hội thoại mới", description = "Khởi tạo một phiên trò chuyện mới với Trợ lý AI.")
    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResp<AIConversationRespDTO> createConversation(@Valid @RequestBody CreateAIConversationReqDTO req) {
        // Lấy ID người dùng bắt buộc từ JWT (ném lỗi 401 nếu chưa đăng nhập)
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        // Gọi tầng Service tạo phiên hội thoại mới và tin nhắn chào mừng
        AIConversationRespDTO resp = aiService.createConversation(currentUserId, req);
        return ApiResp.ok("Khởi tạo cuộc hội thoại thành công.", resp);
    }

    /**
     * Lấy danh sách lịch sử các cuộc hội thoại AI thuộc quyền sở hữu của người dùng hiện tại,
     * có hỗ trợ lọc/tìm kiếm theo từ khóa.
     *
     * @param keyword Từ khóa tìm kiếm tùy chọn theo tiêu đề hoặc nội dung tin nhắn (có thể null/rỗng).
     * @return {@link ApiResp} chứa danh sách tóm tắt các phiên hội thoại sắp xếp mới nhất trước.
     */
    @Operation(summary = "Xem và tìm kiếm lịch sử các cuộc hội thoại (UC-12.2 & UC-12.3)", description = "Lấy danh sách các cuộc hội thoại của tôi và tìm kiếm theo từ khóa trong tiêu đề/nội dung.")
    @GetMapping("/conversations")
    public ApiResp<List<AIConversationRespDTO>> getMyConversations(@RequestParam(required = false) String keyword) {
        // Chỉ trả về các hội thoại thuộc chính người dùng đang đăng nhập (đảm bảo cô lập dữ liệu)
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        List<AIConversationRespDTO> list = aiService.getMyConversations(currentUserId, keyword);
        return ApiResp.ok("Lấy danh sách cuộc hội thoại thành công.", list);
    }

    /**
     * Xem chi tiết toàn bộ lịch sử tin nhắn của một phiên hội thoại cụ thể.
     *
     * @param conversationId ID phiên hội thoại cần xem chi tiết (truyền trên đường dẫn URL).
     * @return {@link ApiResp} chứa thông tin phiên hội thoại kèm danh sách tin nhắn theo thứ tự thời gian tăng dần.
     */
    @Operation(summary = "Xem chi tiết tin nhắn trong cuộc hội thoại", description = "Lấy toàn bộ lịch sử tin nhắn của một cuộc hội thoại cụ thể.")
    @GetMapping("/conversations/{conversationId}")
    public ApiResp<AIConversationDetailRespDTO> getConversationDetail(@PathVariable Integer conversationId) {
        // Lấy ID người dùng hiện tại để tầng Service kiểm tra quyền sở hữu hội thoại
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        AIConversationDetailRespDTO detail = aiService.getConversationDetail(currentUserId, conversationId);
        return ApiResp.ok("Lấy chi tiết cuộc hội thoại thành công.", detail);
    }

    /**
     * Gửi câu hỏi cho Trợ lý AI trong một phiên hội thoại đã tồn tại.
     * Endpoint này ép buộc sử dụng {@code conversationId} từ Path Variable để tránh sai lệch với body JSON.
     *
     * @param conversationId ID phiên hội thoại đích trên URL.
     * @param req            Nội dung câu hỏi và {@code farmId} tùy chọn đã được validate qua {@code @Valid}.
     * @return {@link ApiResp} chứa tin nhắn phản hồi từ Trợ lý AI kèm danh sách nguồn tham chiếu VietGAP.
     */
    @Operation(summary = "Hỏi Trợ lý AI trong phiên hội thoại (UC-12.1: Ask AI Assistant)", description = "Gửi câu hỏi về quy trình kỹ thuật, sâu bệnh, bón phân VietGAP và nhận phản hồi tức thì.")
    @PostMapping("/conversations/{conversationId}/messages")
    public ApiResp<AIMessageRespDTO> askInConversation(
            @PathVariable Integer conversationId,
            @Valid @RequestBody AskAIQuestionReqDTO req) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        // Tạo lại DTO với conversationId lấy chuẩn từ PathVariable nhằm tránh client truyền nhầm ID trong body
        AskAIQuestionReqDTO effectiveReq = new AskAIQuestionReqDTO(req.question(), conversationId, req.farmId());
        // Chuyển xuống Service thực hiện lưu câu hỏi -> RAG -> gọi LLM/Fallback -> lưu câu trả lời
        AIMessageRespDTO resp = aiService.askAIAssistant(currentUserId, effectiveReq);
        return ApiResp.ok("Nhận câu trả lời từ Trợ lý AI thành công.", resp);
    }

    /**
     * Gửi câu hỏi nhanh tới Trợ lý AI mà không cần client tự tạo hay quản lý phiên hội thoại trước.
     * Nếu {@code req.conversationId()} bị null, tầng Service sẽ tự tiếp tục phiên gần nhất hoặc tạo phiên mới.
     *
     * @param req Nội dung câu hỏi (có thể kèm hoặc không kèm {@code conversationId}, {@code farmId}).
     * @return {@link ApiResp} chứa câu trả lời của Trợ lý AI kèm nguồn trích dẫn.
     */
    @Operation(summary = "Hỏi nhanh Trợ lý AI (Tự động tạo/tiếp tục phiên)", description = "Gửi câu hỏi mà không cần tự quản lý ID phiên hội thoại.")
    @PostMapping("/ask")
    public ApiResp<AIMessageRespDTO> askQuick(@Valid @RequestBody AskAIQuestionReqDTO req) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        AIMessageRespDTO resp = aiService.askAIAssistant(currentUserId, req);
        return ApiResp.ok("Nhận câu trả lời từ Trợ lý AI thành công.", resp);
    }

    /**
     * Xóa vĩnh viễn một phiên hội thoại AI cùng toàn bộ tin nhắn và phản hồi (feedback) liên quan.
     *
     * @param conversationId ID phiên hội thoại cần xóa.
     * @return {@link ApiResp} rỗng xác nhận thao tác xóa thành công.
     */
    @Operation(summary = "Xóa cuộc hội thoại AI (UC-12: Delete Conversation)", description = "Xóa phiên hội thoại và toàn bộ tin nhắn liên quan.")
    @DeleteMapping("/conversations/{conversationId}")
    public ApiResp<Void> deleteConversation(@PathVariable Integer conversationId) {
        // Lấy ID người dùng hiện tại để đảm bảo chỉ chủ sở hữu mới được xóa phiên hội thoại
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        aiService.deleteConversation(currentUserId, conversationId);
        return ApiResp.ok("Xóa cuộc hội thoại thành công.", null);
    }

    /**
     * Bóc tách văn bản tự nhiên (hoặc văn bản chuyển từ giọng nói Speech-to-Text ở Frontend)
     * thành bản nháp có cấu trúc (loại hoạt động, tên hoạt động, lô đất, thời tiết, ghi chú)
     * để tự động điền vào biểu mẫu nhật ký canh tác.
     *
     * @param req Chứa đoạn văn bản giọng nói và danh sách tên các lô đất hiện có của mùa vụ.
     * @return {@link ApiResp} chứa đối tượng {@link FarmingDraftRespDTO} đã bóc tách.
     */
    @Operation(summary = "Bóc tách hoạt động canh tác từ giọng nói / văn bản tự nhiên", description = "AI phân tích câu nói của người dùng và trả về các trường dữ liệu để tự động điền form.")
    @PostMapping("/parse-voice-activity")
    public ApiResp<FarmingDraftRespDTO> parseVoiceActivity(@Valid @RequestBody GenerateDraftReqDTO req) {
        // Ủy quyền cho Service phân tích bằng LLM (JSON mode qua prompt) hoặc fallback sang luật từ khóa heuristic
        FarmingDraftRespDTO resp = aiService.parseVoiceActivity(req);
        return ApiResp.ok("Bóc tách thông tin giọng nói thành công.", resp);
    }
}

