package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.ai.*;
import com.mycropdiary.api.entity.*;
import com.mycropdiary.api.entity.cultivation.ChecklistRule;
import com.mycropdiary.api.entity.knowledge.KnowledgeArticle;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.*;
import com.mycropdiary.api.repository.cultivation.ChecklistRuleRepository;
import com.mycropdiary.api.repository.knowledge.KnowledgeArticleRepository;
import com.mycropdiary.api.service.AIAssistantService;
import com.mycropdiary.api.service.ai.OpenAIService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Triển khai nghiệp vụ cốt lõi cho Trợ lý AI nông nghiệp VietGAP ({@link AIAssistantService}).
 *
 * <p><b>Vai trò kiến trúc:</b> Là tầng dịch vụ nghiệp vụ trung tâm (Business Logic / Orchestration Layer)
 * điều phối toàn bộ luồng AI ở Backend: quản lý phiên hội thoại, truy xuất tri thức nông trại (RAG),
 * gọi mô hình ngôn ngữ lớn (LLM) qua {@link OpenAIService}, xử lý cơ chế dự phòng (Fallback) khi mất kết nối AI,
 * và bóc tách giọng nói/văn bản tự nhiên thành bản nháp nhật ký canh tác.
 *
 * <p><b>Luồng hoạt động tổng thể của chức năng Hỏi - Đáp AI ({@link #askAIAssistant}):</b>
 * <ol>
 *   <li>Xác thực người dùng và xác định phiên hội thoại mục tiêu (dùng phiên chỉ định, phiên gần nhất hoặc tạo mới).</li>
 *   <li>Lưu tin nhắn câu hỏi của người dùng ({@code senderType = "user"}) xuống cơ sở dữ liệu.</li>
 *   <li>Tải lịch sử các tin nhắn trước đó trong phiên để giữ ngữ cảnh hội thoại nhiều lượt (multi-turn).</li>
 *   <li>Thực hiện bước <b>Retrieval (RAG)</b>: truy vấn {@link ChecklistRule} theo trang trại/từ khóa và {@link KnowledgeArticle} đã xuất bản.</li>
 *   <li>Thực hiện bước <b>Augmentation</b>: ghép dữ liệu RAG thành {@code systemPrompt} gắn chặt tiêu chuẩn VietGAP TCVN 11892-1:2017.</li>
 *   <li>Thực hiện bước <b>Generation</b>: gọi {@link OpenAIService#generateAnswer}; nếu thành công thì ghi nhận model & danh sách nguồn trích dẫn.</li>
 *   <li>Nếu LLM lỗi/chưa cấu hình key: tự động chuyển sang <b>Fallback nội bộ</b> ({@link #generateVietGAPAdvice}) để hệ thống luôn trả lời ổn định.</li>
 *   <li>Lưu tin nhắn trả lời ({@code senderType = "assistant"}), cập nhật {@code updatedAt} của hội thoại và trả DTO về Controller.</li>
 * </ol>
 */
@Service
public class AIAssistantServiceImpl implements AIAssistantService {

    /** Logger ghi nhận cảnh báo khi truy vấn ngữ cảnh RAG hoặc khi chuyển đổi sang chế độ Fallback. */
    private static final Logger log = LoggerFactory.getLogger(AIAssistantServiceImpl.class);

    /** Repository quản lý bảng {@code ai_conversations} (các phiên trò chuyện với AI). */
    private final AIConversationRepository conversationRepository;

    /** Repository quản lý bảng {@code ai_messages} (lịch sử tin nhắn hai chiều user / assistant). */
    private final AIMessageRepository messageRepository;

    /** Repository quản lý bảng {@code ai_feedbacks} (dùng để xóa sạch feedback liên quan khi xóa hội thoại). */
    private final AIFeedbackRepository feedbackRepository;

    /** Repository truy vấn thông tin người dùng sở hữu phiên hội thoại. */
    private final UserRepository userRepository;

    /** Repository truy vấn thông tin trang trại để gắn ngữ cảnh nông trại cho phiên hội thoại. */
    private final FarmRepository farmRepository;

    /** Repository truy vấn bộ tiêu chí đánh giá VietGAP (Checklist Rules) phục vụ nạp ngữ cảnh RAG. */
    private final ChecklistRuleRepository checklistRuleRepository;

    /** Repository truy vấn các bài viết cẩm nang kỹ thuật nông nghiệp đã xuất bản phục vụ RAG. */
    private final KnowledgeArticleRepository knowledgeArticleRepository;

    /** Service tầng tích hợp dùng để gọi LLM (Gemini / OpenAI Chat Completions API). */
    private final OpenAIService openAIService;

    /** Guard kiểm tra quyền thành viên trang trại khi phiên AI có gắn ngữ cảnh {@code farmId} (BR-03). */
    private final FarmAccessGuard farmAccessGuard;

    /**
     * Constructor rút gọn phục vụ Unit Test hoặc kịch bản chạy không có các thành phần RAG/LLM ngoài
     * (khi đó {@code checklistRuleRepository}, {@code knowledgeArticleRepository} và {@code openAIService} sẽ là {@code null},
     * hệ thống sẽ tự động vận hành ở chế độ Fallback nội bộ).
     *
     * @param conversationRepository Repository phiên hội thoại AI.
     * @param messageRepository      Repository tin nhắn AI.
     * @param feedbackRepository     Repository phản hồi AI.
     * @param userRepository         Repository người dùng.
     * @param farmRepository         Repository trang trại.
     */
    public AIAssistantServiceImpl(
            AIConversationRepository conversationRepository,
            AIMessageRepository messageRepository,
            AIFeedbackRepository feedbackRepository,
            UserRepository userRepository,
            FarmRepository farmRepository) {
        this(conversationRepository, messageRepository, feedbackRepository, userRepository, farmRepository, null, null, null, null);
    }

    /**
     * Constructor tương thích ngược phục vụ Unit Test không truyền {@link FarmAccessGuard}.
     */
    public AIAssistantServiceImpl(
            AIConversationRepository conversationRepository,
            AIMessageRepository messageRepository,
            AIFeedbackRepository feedbackRepository,
            UserRepository userRepository,
            FarmRepository farmRepository,
            ChecklistRuleRepository checklistRuleRepository,
            KnowledgeArticleRepository knowledgeArticleRepository,
            OpenAIService openAIService) {
        this(conversationRepository, messageRepository, feedbackRepository, userRepository, farmRepository,
                checklistRuleRepository, knowledgeArticleRepository, openAIService, null);
    }

    /**
     * Constructor chính được Spring inject đầy đủ các Repository, {@link OpenAIService} và {@link FarmAccessGuard}.
     *
     * @param conversationRepository     Repository phiên hội thoại AI.
     * @param messageRepository          Repository tin nhắn AI.
     * @param feedbackRepository         Repository phản hồi AI.
     * @param userRepository             Repository người dùng.
     * @param farmRepository             Repository trang trại.
     * @param checklistRuleRepository    Repository tiêu chí đánh giá VietGAP (RAG).
     * @param knowledgeArticleRepository Repository cẩm nang tri thức nông nghiệp (RAG).
     * @param openAIService              Service gọi OpenAI/Gemini API.
     * @param farmAccessGuard            Guard kiểm tra quyền truy cập trang trại khi có {@code farmId}.
     */
    @Autowired
    public AIAssistantServiceImpl(
            AIConversationRepository conversationRepository,
            AIMessageRepository messageRepository,
            AIFeedbackRepository feedbackRepository,
            UserRepository userRepository,
            FarmRepository farmRepository,
            ChecklistRuleRepository checklistRuleRepository,
            KnowledgeArticleRepository knowledgeArticleRepository,
            OpenAIService openAIService,
            @Autowired(required = false) FarmAccessGuard farmAccessGuard) {
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.feedbackRepository = feedbackRepository;
        this.userRepository = userRepository;
        this.farmRepository = farmRepository;
        this.checklistRuleRepository = checklistRuleRepository;
        this.knowledgeArticleRepository = knowledgeArticleRepository;
        this.openAIService = openAIService;
        this.farmAccessGuard = farmAccessGuard;
    }

    /**
     * Khởi tạo một phiên hội thoại mới cho người dùng, tùy chọn gắn với một trang trại cụ thể
     * và tự động tạo tin nhắn chào mừng đầu tiên từ Trợ lý AI.
     *
     * @param userId ID người dùng đang đăng nhập.
     * @param req    Thông tin tạo phiên hội thoại gồm {@code title} và {@code farmId} (tùy chọn).
     * @return {@link AIConversationRespDTO} chứa thông tin phiên hội thoại mới cùng tin nhắn chào mừng.
     * @throws ResourceNotFoundException Nếu không tìm thấy người dùng theo {@code userId}.
     */
    @Override
    @Transactional
    public AIConversationRespDTO createConversation(Integer userId, CreateAIConversationReqDTO req) {
        // Kiểm tra tồn tại người dùng tạo hội thoại
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng ID: " + userId));
        // BR-03: Nếu có truyền farmId thì bắt buộc xác thực quyền thành viên trang trại trước khi gắn ngữ cảnh
        if (req.farmId() != null && farmAccessGuard != null) {
            farmAccessGuard.requireFarmMember(userId, req.farmId());
        }
        // Nếu có truyền farmId thì tra cứu trang trại để gắn ngữ cảnh RAG cho các câu hỏi về sau (không bắt buộc)
        Farm farm = req.farmId() != null ? farmRepository.findById(req.farmId()).orElse(null) : null;

        // Khởi tạo và lưu thực thể phiên hội thoại mới
        AIConversation conversation = new AIConversation(user, farm, req.title().trim());
        AIConversation saved = conversationRepository.save(conversation);

        // Tự động tạo tin nhắn chào mừng (welcome greeting) từ phía Trợ lý AI để người dùng thấy ngay khi mở phiên
        AIMessage welcomeMsg = new AIMessage(
                saved,
                "assistant",
                "Xin chào! Tôi là Trợ lý AI nông nghiệp VietGAP của MyCropDiary. Tôi được kết nối trực tiếp với Cơ sở tri thức và Bộ tiêu chí đánh giá VietGAP của trang trại để hỗ trợ bạn chẩn đoán sâu bệnh, tư vấn danh mục phân bón/thuốc BVTV, thời gian cách ly (PHI) và nhật ký canh tác chuẩn TCVN 11892-1:2017. Bạn cần hỗ trợ gì hôm nay?",
                "VietGAP-LLM-RAG"
        );
        messageRepository.save(welcomeMsg);

        // Trả về DTO tóm tắt với tổng số tin nhắn ban đầu = 1 và đoạn preview chính là tin nhắn chào mừng
        return new AIConversationRespDTO(
                saved.getId(),
                saved.getConversationTitle(),
                saved.getConversationStatus(),
                saved.getCreatedAt(),
                saved.getUpdatedAt(),
                1,
                welcomeMsg.getMessageText()
        );
    }

    /**
     * Lấy danh sách các phiên hội thoại AI của người dùng hiện tại, có hỗ trợ tìm kiếm theo từ khóa.
     * Kèm theo tổng số tin nhắn và đoạn trích ngắn (tối đa 80 ký tự) của tin nhắn gần nhất trong mỗi phiên.
     *
     * @param userId  ID người dùng sở hữu hội thoại.
     * @param keyword Từ khóa tìm kiếm tùy chọn trong tiêu đề/nội dung (null hoặc rỗng sẽ lấy toàn bộ).
     * @return Danh sách {@link AIConversationRespDTO} sắp xếp theo thời gian cập nhật gần nhất.
     */
    @Override
    @Transactional(readOnly = true)
    public List<AIConversationRespDTO> getMyConversations(Integer userId, String keyword) {
        // Nếu có từ khóa thì tìm kiếm theo userId + keyword, ngược lại lấy toàn bộ hội thoại của user mới nhất trước
        List<AIConversation> list;
        if (keyword != null && !keyword.trim().isEmpty()) {
            list = conversationRepository.searchByUserIdAndKeyword(userId, keyword.trim());
        } else {
            list = conversationRepository.findByUserIdOrderByUpdatedAtDesc(userId);
        }

        // Bổ sung thông tin thống kê (số tin nhắn, đoạn xem trước tin nhắn cuối) cho từng phiên hội thoại
        List<AIConversationRespDTO> result = new ArrayList<>();
        for (AIConversation conv : list) {
            long count = messageRepository.countByConversationId(conv.getId());
            // Lấy tin nhắn mới nhất và cắt gọn tối đa 80 ký tự (77 ký tự + "...") để hiển thị gọn trên thanh lịch sử
            String lastSnippet = messageRepository.findTopByConversationIdOrderByCreatedAtDesc(conv.getId())
                    .map(m -> {
                        String txt = m.getMessageText();
                        return txt.length() > 80 ? txt.substring(0, 77) + "..." : txt;
                    })
                    .orElse("Chưa có tin nhắn");
            result.add(new AIConversationRespDTO(
                    conv.getId(),
                    conv.getConversationTitle(),
                    conv.getConversationStatus(),
                    conv.getCreatedAt(),
                    conv.getUpdatedAt(),
                    count,
                    lastSnippet
            ));
        }
        return result;
    }

    /**
     * Lấy chi tiết một phiên hội thoại bao gồm toàn bộ danh sách tin nhắn theo thứ tự thời gian tăng dần
     * và các nguồn tham chiếu VietGAP được suy diễn cho từng tin nhắn của AI.
     *
     * @param userId         ID người dùng hiện tại (dùng để kiểm tra quyền sở hữu hội thoại).
     * @param conversationId ID phiên hội thoại cần xem chi tiết.
     * @return {@link AIConversationDetailRespDTO} chứa metadata hội thoại và danh sách tin nhắn.
     * @throws ResourceNotFoundException Nếu hội thoại không tồn tại hoặc không thuộc quyền sở hữu của {@code userId}.
     */
    @Override
    @Transactional(readOnly = true)
    public AIConversationDetailRespDTO getConversationDetail(Integer userId, Integer conversationId) {
        // Kiểm tra đồng thời ID hội thoại và quyền sở hữu của userId (tránh IDOR xem trộm hội thoại người khác)
        AIConversation conversation = conversationRepository.findByIdAndUserId(conversationId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc hội thoại hoặc bạn không có quyền truy cập."));

        // Tải toàn bộ tin nhắn theo thứ tự cũ -> mới và gắn danh sách nguồn trích dẫn tương ứng
        List<AIMessage> messages = messageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        List<AIMessageRespDTO> messageResps = messages.stream()
                .map(m -> AIMessageRespDTO.fromEntity(m, extractSources(m.getMessageText(), m.getSenderType())))
                .toList();

        return new AIConversationDetailRespDTO(
                conversation.getId(),
                conversation.getConversationTitle(),
                conversation.getConversationStatus(),
                conversation.getCreatedAt(),
                conversation.getUpdatedAt(),
                messageResps
        );
    }

    /**
     * Xử lý luồng hỏi - đáp chính với Trợ lý AI (RAG + LLM + Fallback an toàn).
     *
     * @param userId ID người dùng đặt câu hỏi.
     * @param req    Yêu cầu chứa nội dung câu hỏi ({@code question}), {@code conversationId} (tùy chọn) và {@code farmId} (tùy chọn).
     * @return {@link AIMessageRespDTO} chứa nội dung câu trả lời vừa lưu, tên model đã sử dụng và danh sách nguồn tham chiếu.
     * @throws ResourceNotFoundException Nếu không tìm thấy người dùng hoặc không tìm thấy phiên hội thoại thuộc quyền sở hữu của người dùng.
     */
    @Override
    @Transactional
    public AIMessageRespDTO askAIAssistant(Integer userId, AskAIQuestionReqDTO req) {
        // Xác thực người dùng tồn tại trong hệ thống
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng ID: " + userId));

        // Xác định phiên hội thoại mục tiêu:
        // - Nếu có conversationId: bắt buộc kiểm tra đúng chủ sở hữu.
        // - Nếu không có conversationId (endpoint /ask nhanh): lấy phiên gần nhất của user, hoặc tự tạo phiên mới từ 40 ký tự đầu của câu hỏi.
        AIConversation conversation;
        if (req.conversationId() != null) {
            conversation = conversationRepository.findByIdAndUserId(req.conversationId(), userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc hội thoại ID: " + req.conversationId()));
        } else {
            // Tìm phiên hội thoại gần nhất của người dùng hoặc khởi tạo phiên mới nếu chưa từng chat
            List<AIConversation> existing = conversationRepository.findByUserIdOrderByUpdatedAtDesc(userId);
            if (!existing.isEmpty()) {
                conversation = existing.get(0);
            } else {
                String title = req.question().trim();
                if (title.length() > 40) title = title.substring(0, 37) + "...";
                conversation = new AIConversation(user, null, title);
                conversation = conversationRepository.save(conversation);
            }
        }

        // 1. Lưu tin nhắn câu hỏi của người dùng xuống DB trước khi gọi AI
        AIMessage userMsg = new AIMessage(conversation, "user", req.question().trim(), null);
        messageRepository.save(userMsg);

        // 2. Thu thập lịch sử hội thoại nhiều lượt (multi-turn context) để gửi kèm cho LLM hiểu mạch trò chuyện
        // Loại trừ chính userMsg vừa lưu vì câu hỏi hiện tại sẽ được OpenAIService gắn riêng ở cuối mảng messages
        List<AIMessage> previousMessages = messageRepository.findByConversationIdOrderByCreatedAtAsc(conversation.getId());
        List<Map<String, String>> historyList = new ArrayList<>();
        for (AIMessage m : previousMessages) {
            if (m.getId() != null && !m.getId().equals(userMsg.getId())) {
                historyList.add(Map.of(
                        "role", "user".equalsIgnoreCase(m.getSenderType()) ? "user" : "assistant",
                        "content", m.getMessageText()
                ));
            }
        }

        // 3. Bước Retrieval (RAG): Xác thực quyền truy cập trang trại nếu có farmId (BR-03) và truy vấn tiêu chí VietGAP / cẩm nang
        Integer farmId = req.farmId() != null
                ? req.farmId()
                : (conversation.getFarm() != null ? conversation.getFarm().getId() : null);
        if (farmId != null && farmAccessGuard != null) {
            farmAccessGuard.requireFarmMember(userId, farmId);
        }
        List<ChecklistRule> activeRules = getRelevantChecklistRules(farmId, req.question().trim());
        List<KnowledgeArticle> articles = getRelevantArticles(req.question().trim());

        // 4. Bước Augmentation: Xây dựng System Prompt nạp đầy đủ tiêu chí đánh giá & cẩm nang vừa truy xuất
        String systemPrompt = buildRAGSystemPrompt(activeRules, articles);

        // 5. Bước Generation: Gọi OpenAI/Gemini API; nếu thất bại hoặc chưa cấu hình key thì chuyển sang Fallback nội bộ
        String aiAnswer;
        String modelUsed;
        List<String> sources = new ArrayList<>();

        Optional<String> openAIAnswerOpt = openAIService != null
                ? openAIService.generateAnswer(systemPrompt, historyList, req.question().trim())
                : Optional.empty();

        if (openAIAnswerOpt.isPresent()) {
            // Nhánh thành công từ LLM: gắn nhãn model thực tế (Gemini AI RAG hoặc OpenAI RAG) để theo dõi
            aiAnswer = openAIAnswerOpt.get();
            String rawModel = openAIService.getModel();
            modelUsed = rawModel + (rawModel.toLowerCase().contains("gemini") ? " (Gemini AI RAG)" : " (OpenAI RAG)");

            // Ghi nhận toàn bộ nguồn tài liệu RAG đã đưa vào prompt để hiển thị minh bạch cho người dùng
            sources.add("TCVN 11892-1:2017 (Quy chuẩn VietGAP Trồng trọt)");
            for (ChecklistRule r : activeRules) {
                sources.add("Tiêu chí VietGAP: " + r.getRuleName() + " (" + (r.getCategory() != null ? r.getCategory() : "Canh tác") + ")");
            }
            for (KnowledgeArticle a : articles) {
                sources.add("Cẩm nang: " + a.getTitle());
            }
        } else {
            // Nhánh Fallback: dùng bộ quy tắc tư vấn chuẩn VietGAP nội bộ giúp hệ thống không bao giờ trả lỗi trắng khi mất mạng/hết quota
            aiAnswer = generateVietGAPAdvice(req.question().trim());
            modelUsed = "VietGAP-Expert-Fallback";
            sources = extractSources(aiAnswer, "assistant");
            // Bổ sung thêm tên các tiêu chí liên quan (tối đa 4 nguồn) để tăng tính tham chiếu
            for (ChecklistRule r : activeRules) {
                if (sources.size() < 4) {
                    sources.add("Tiêu chí: " + r.getRuleName());
                }
            }
        }

        // 6. Lưu tin nhắn trả lời của Trợ lý AI kèm tên model đã xử lý
        AIMessage assistantMsg = new AIMessage(conversation, "assistant", aiAnswer, modelUsed);
        messageRepository.save(assistantMsg);

        // 7. Cập nhật mốc thời gian updatedAt của phiên hội thoại để đẩy phiên lên đầu danh sách lịch sử
        conversation.setUpdatedAt(Instant.now());
        conversationRepository.save(conversation);

        return AIMessageRespDTO.fromEntity(assistantMsg, sources);
    }

    /**
     * Thu thập danh sách tiêu chí đánh giá VietGAP ({@link ChecklistRule}) đang hoạt động từ cơ sở dữ liệu
     * và lọc theo chủ đề từ khóa của câu hỏi để làm ngữ cảnh RAG.
     *
     * <p>Chiến lược truy xuất:
     * <ul>
     *   <li>Ưu tiên lấy tiêu chí đang kích hoạt theo {@code farmId}; nếu trống thì lấy toàn bộ tiêu chí hệ thống.</li>
     *   <li>Lọc theo 5 nhóm từ khóa nông nghiệp: Phân bón/Dinh dưỡng, Sâu bệnh/Thuốc BVTV, Nước tưới/pH, Đất/Giá thể, Thu hoạch/Bảo quản.</li>
     *   <li>Giới hạn tối đa 6 tiêu chí khớp từ khóa (hoặc 5 tiêu chí tiêu biểu mặc định nếu không khớp nhóm nào) để tối ưu độ dài prompt.</li>
     * </ul>
     *
     * @param farmId   ID trang trại gắn với phiên hội thoại (có thể null).
     * @param question Câu hỏi của người dùng dùng để so khớp nhóm chủ đề.
     * @return Danh sách {@link ChecklistRule} liên quan nhất (hoặc danh sách rỗng nếu có lỗi truy vấn).
     */
    private List<ChecklistRule> getRelevantChecklistRules(Integer farmId, String question) {
        if (checklistRuleRepository == null) return List.of();
        try {
            // Ưu tiên tiêu chí cấu hình riêng cho trang trại; nếu không gắn farmId thì lấy toàn bộ
            List<ChecklistRule> allRules = farmId != null
                    ? checklistRuleRepository.findActiveByFarmId(farmId)
                    : checklistRuleRepository.findAll();

            // Nếu trang trại chưa có tiêu chí riêng thì lấy bộ tiêu chí chung toàn hệ thống
            if (allRules.isEmpty()) {
                allRules = checklistRuleRepository.findAll();
            }

            String q = question.toLowerCase();
            List<ChecklistRule> matched = new ArrayList<>();

            // Duyệt các tiêu chí đang active và so khớp theo nhóm chủ đề của câu hỏi
            for (ChecklistRule rule : allRules) {
                if (rule.getIsActive() != null && !rule.getIsActive()) continue;
                String name = (rule.getRuleName() != null ? rule.getRuleName() : "").toLowerCase();
                String desc = (rule.getDescription() != null ? rule.getDescription() : "").toLowerCase();
                String cat = (rule.getCategory() != null ? rule.getCategory() : "").toLowerCase();

                if (q.contains("phân") || q.contains("bón") || q.contains("đạm") || q.contains("dinh dưỡng")) {
                    if (name.contains("phân") || desc.contains("phân") || cat.contains("phân") || cat.contains("dinh dưỡng")) {
                        matched.add(rule);
                    }
                } else if (q.contains("sâu") || q.contains("bệnh") || q.contains("thuốc") || q.contains("bvtv")) {
                    if (name.contains("bvtv") || name.contains("thuốc") || desc.contains("sâu") || cat.contains("bvtv")) {
                        matched.add(rule);
                    }
                } else if (q.contains("nước") || q.contains("tưới") || q.contains("ph")) {
                    if (name.contains("nước") || desc.contains("nước") || cat.contains("nước")) {
                        matched.add(rule);
                    }
                } else if (q.contains("đất") || q.contains("giá thể")) {
                    if (name.contains("đất") || desc.contains("đất") || cat.contains("đất")) {
                        matched.add(rule);
                    }
                } else if (q.contains("thu hoạch") || q.contains("bảo quản")) {
                    if (name.contains("thu hoạch") || desc.contains("thu hoạch") || cat.contains("thu hoạch")) {
                        matched.add(rule);
                    }
                }
            }

            // Nếu không khớp từ khóa chuyên biệt, lấy tối đa 5 tiêu chí tiêu biểu làm ngữ cảnh nền
            if (matched.isEmpty()) {
                return allRules.stream().limit(5).toList();
            }
            // Giới hạn tối đa 6 tiêu chí khớp để tránh vượt quá ngữ cảnh token của LLM
            return matched.stream().limit(6).toList();
        } catch (Exception e) {
            // Không để lỗi truy vấn RAG làm gián đoạn luồng chat
            log.warn("Không thể truy vấn ChecklistRule cho AI context: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Thu thập các bài viết cẩm nang kỹ thuật nông nghiệp ({@link KnowledgeArticle}) ở trạng thái đã xuất bản ({@code published})
     * có tiêu đề hoặc thẻ (tags) liên quan đến câu hỏi người dùng để bổ sung cho ngữ cảnh RAG.
     *
     * @param question Câu hỏi của người dùng.
     * @return Tối đa 3 bài viết {@link KnowledgeArticle} phù hợp nhất (hoặc 3 bài tiêu biểu nếu không khớp từ khóa).
     */
    private List<KnowledgeArticle> getRelevantArticles(String question) {
        if (knowledgeArticleRepository == null) return List.of();
        try {
            // Chỉ lấy các bài viết đã xuất bản (published) để đảm bảo kiến thức đã qua kiểm duyệt
            List<KnowledgeArticle> published = knowledgeArticleRepository.findByStatusString("published");
            if (published.isEmpty()) return List.of();

            String q = question.toLowerCase();
            List<KnowledgeArticle> matched = new ArrayList<>();
            // So khớp từ khóa chủ đề phổ biến giữa câu hỏi với tiêu đề và tags của bài viết
            for (KnowledgeArticle a : published) {
                String title = (a.getTitle() != null ? a.getTitle() : "").toLowerCase();
                String tags = (a.getTags() != null ? a.getTags() : "").toLowerCase();
                if (q.contains("bọ trĩ") && (title.contains("bọ trĩ") || tags.contains("bọ trĩ"))) {
                    matched.add(a);
                } else if (q.contains("phân") && (title.contains("phân") || tags.contains("phân"))) {
                    matched.add(a);
                } else if (q.contains("nước") && (title.contains("nước") || tags.contains("nước"))) {
                    matched.add(a);
                } else if (q.contains("đất") && (title.contains("đất") || tags.contains("đất"))) {
                    matched.add(a);
                }
            }
            // Nếu không có bài nào khớp trực tiếp, lấy 3 bài viết tiêu biểu để AI vẫn có ngữ cảnh tham khảo
            if (matched.isEmpty()) {
                return published.stream().limit(3).toList();
            }
            return matched.stream().limit(3).toList();
        } catch (Exception e) {
            log.warn("Không thể truy vấn KnowledgeArticle cho AI context: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Đóng gói chuỗi {@code systemPrompt} theo kỹ thuật RAG (Retrieval-Augmented Generation)
     * để thiết lập vai trò chuyên gia VietGAP, nhúng trực tiếp các tiêu chí đánh giá và cẩm nang từ DB,
     * đồng thời ràng buộc quy tắc trình bày và an toàn canh tác cho LLM.
     *
     * @param rules    Danh sách {@link ChecklistRule} liên quan đã truy xuất từ DB.
     * @param articles Danh sách {@link KnowledgeArticle} liên quan đã truy xuất từ DB.
     * @return Chuỗi System Prompt hoàn chỉnh gửi ở vị trí {@code role = "system"} tới LLM.
     */
    private String buildRAGSystemPrompt(List<ChecklistRule> rules, List<KnowledgeArticle> articles) {
        StringBuilder sb = new StringBuilder();
        // Phần 1: Định danh vai trò (Persona) và phạm vi chuyên môn (VietGAP TCVN 11892-1:2017)
        sb.append("Bạn là Trợ lý Cố vấn Nông nghiệp & Chuyên gia Kiểm định VietGAP của nền tảng quản lý trang trại MyCropDiary.\n");
        sb.append("Nhiệm vụ của bạn là giải đáp thắc mắc, hướng dẫn kỹ thuật canh tác và tư vấn đánh giá tuân thủ quy chuẩn VietGAP (TCVN 11892-1:2017) cho nông dân, kỹ sư và chủ trang trại.\n\n");

        // Phần 2: Chèn dữ liệu tri thức nội bộ của trang trại (RAG Grounding Context)
        sb.append("DƯỚI ĐÂY LÀ BỘ TIÊU CHÍ ĐÁNH GIÁ VIETGAP VÀ CẨM NANG TRI THỨC ĐƯỢC LẤY TRỰC TIẾP TỪ HỆ THỐNG TRANG TRẠI:\n");
        sb.append("============================================================\n");

        // Nhúng danh sách Checklist Rules kèm nhóm danh mục và mô tả yêu cầu tuân thủ
        if (!rules.isEmpty()) {
            sb.append("[CÁC TIÊU CHÍ ĐÁNH GIÁ VIETGAP CẦN TUÂN THỦ (CHECKLIST RULES)]:\n");
            int idx = 1;
            for (ChecklistRule r : rules) {
                sb.append(idx++).append(". [Nhóm: ").append(r.getCategory() != null ? r.getCategory() : "Chung").append("] ")
                        .append(r.getRuleName()).append(": ")
                        .append(r.getDescription() != null ? r.getDescription() : "Tuân thủ theo quy trình kiểm tra thực địa.")
                        .append("\n");
            }
            sb.append("\n");
        }

        // Nhúng tiêu đề và tóm tắt của các bài viết cẩm nang nông nghiệp
        if (!articles.isEmpty()) {
            sb.append("[CẨM NANG TRI THỨC NÔNG NGHIỆP TRANG TRẠI]:\n");
            for (KnowledgeArticle a : articles) {
                sb.append("- Bài viết: ").append(a.getTitle()).append("\n");
                if (a.getSummary() != null && !a.getSummary().isBlank()) {
                    sb.append("  Tóm tắt: ").append(a.getSummary()).append("\n");
                }
            }
            sb.append("\n");
        }

        // Phần 3: Các quy tắc ràng buộc chất lượng câu trả lời (trích dẫn tiêu chí, PHI, 4 đúng, định dạng rõ ràng)
        sb.append("============================================================\n\n");
        sb.append("QUY TẮC PHẢN HỒI:\n");
        sb.append("1. Trả lời một cách chuyên nghiệp, dễ hiểu, thực tế và bám sát các tiêu chuẩn VietGAP TCVN 11892-1:2017.\n");
        sb.append("2. Nếu câu hỏi liên quan đến tiêu chí đánh giá ở trên, hãy trích dẫn cụ thể tên tiêu chí và hướng dẫn cách tuân thủ, ghi chép bằng chứng.\n");
        sb.append("3. Luôn nhấn mạnh các nguyên tắc an toàn: Thời gian cách ly an toàn (PHI), nguyên tắc 4 đúng khi dùng phân/thuốc BVTV, kiểm tra nguồn nước/đất, bảo hộ lao động và ghi chép nhật ký canh tác điện tử.\n");
        sb.append("4. Trình bày rõ ràng theo từng đầu mục 1, 2, 3 có xuống dòng mạch lạc.\n");
        sb.append("5. Nếu không có nguồn tri thức hoặc tiêu chí đã duyệt đáng tin cậy trong ngữ cảnh trên để trả lời chính xác, hãy nói rõ rằng hệ thống chưa có đủ căn cứ đáng tin cậy để trả lời và TUYỆT ĐỐI KHÔNG tự bịa đặt số liệu, quy định, hướng dẫn sử dụng thuốc hay trích dẫn (BR-17).\n");
        sb.append("6. TUYỆT ĐỐI KHÔNG đưa ra khuyến nghị liều lượng thuốc bảo vệ thực vật cụ thể trừ khi liều lượng chính xác đó có trong nguồn cẩm nang đã duyệt ở trên và phù hợp với ngữ cảnh người dùng nêu (BR-19).");

        return sb.toString();
    }

    /**
     * Xóa vĩnh viễn một phiên hội thoại AI cùng toàn bộ dữ liệu phụ thuộc theo đúng thứ tự khóa ngoại:
     * {@code AIFeedback} -> {@code AIMessage} -> {@code AIConversation}.
     *
     * @param userId         ID người dùng hiện tại (đảm bảo chỉ chủ sở hữu mới được xóa).
     * @param conversationId ID phiên hội thoại cần xóa.
     * @throws ResourceNotFoundException Nếu hội thoại không tồn tại hoặc không thuộc về {@code userId}.
     */
    @Override
    @Transactional
    public void deleteConversation(Integer userId, Integer conversationId) {
        // Kiểm tra tồn tại và quyền sở hữu trước khi xóa
        AIConversation conversation = conversationRepository.findByIdAndUserId(conversationId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc hội thoại ID: " + conversationId));

        // Xóa theo thứ tự từ bảng con lên bảng cha để tránh lỗi ràng buộc khóa ngoại (Foreign Key constraint)
        List<AIMessage> messages = messageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        if (!messages.isEmpty()) {
            List<Integer> msgIds = messages.stream().map(AIMessage::getId).toList();
            // Bước 1: Xóa toàn bộ feedback gắn với các tin nhắn trong hội thoại
            List<AIFeedback> feedbacks = feedbackRepository.findByMessageIdIn(msgIds);
            if (!feedbacks.isEmpty()) {
                feedbackRepository.deleteAll(feedbacks);
            }
            // Bước 2: Xóa toàn bộ tin nhắn của hội thoại
            messageRepository.deleteAll(messages);
        }
        // Bước 3: Xóa bản ghi phiên hội thoại
        conversationRepository.delete(conversation);
    }

    /**
     * Cơ chế dự phòng (Fallback nội bộ) sinh câu trả lời tư vấn chuẩn VietGAP dựa trên luật từ khóa (Rule-based)
     * khi chưa cấu hình API Key hoặc kết nối tới OpenAI/Gemini gặp sự cố.
     *
     * <p>Bao phủ 5 nhóm chuyên đề cốt lõi: Sâu bệnh (IPM), Bón phân/Dinh dưỡng, Nước tưới (QCVN 39),
     * Đất/Giá thể (QCVN 03), Thu hoạch/Sau thu hoạch, cùng câu trả lời tổng quan mặc định theo TCVN 11892-1:2017.
     *
     * @param question Câu hỏi của người dùng.
     * @return Văn bản tư vấn chuẩn VietGAP tương ứng với chủ đề câu hỏi.
     */
    private String generateVietGAPAdvice(String question) {
        String q = question.toLowerCase();
        // Nhóm 1: Phòng trừ sâu bệnh sinh học (IPM) & thời gian cách ly PHI
        if (q.contains("bọ trĩ") || q.contains("sâu") || q.contains("rầy") || q.contains("phấn trắng") || q.contains("nấm")) {
            return "Quy trình xử lý sâu bệnh hại sinh học chuẩn VietGAP (IPM):\n\n" +
                    "1. Biện pháp sinh học: Sử dụng nấm đối kháng Chaetomium spp., Trichoderma hoặc tinh dầu sầu đâu (Neem oil) nồng độ 0.3% phun ướt đều 2 mặt lá vào sáng sớm hoặc chiều mát.\n" +
                    "2. Biện pháp cơ học: Căng bẫy dính màu vàng/xanh biển với mật độ 1 bẫy/15-20m2 trong nhà màng để phát hiện và tiêu diệt bọ trĩ trưởng thành.\n" +
                    "3. Thời gian cách ly (PHI): Các chế phẩm sinh học đối kháng có PHI rất ngắn (3-5 ngày), đảm bảo tuyệt đối không tồn dư hóa chất trước thu hoạch.";
        // Nhóm 2: Quản lý dinh dưỡng, nguyên tắc 4 đúng & kiểm soát dư lượng Nitrate
        } else if (q.contains("bón") || q.contains("phân") || q.contains("dinh dưỡng") || q.contains("đạm") || q.contains("kali")) {
            return "Quy trình quản lý dinh dưỡng và bón phân theo chuẩn VietGAP:\n\n" +
                    "1. Nguyên tắc 4 đúng: Đúng loại phân, Đúng liều lượng, Đúng thời điểm và Đúng phương pháp.\n" +
                    "2. Kiểm soát dư lượng Nitrate (NO3-): Ngừng bón phân đạm (N) vô cơ tối thiểu 15 ngày trước thu hoạch đối với rau ăn lá và cây ăn quả ngắn ngày.\n" +
                    "3. Phân hữu cơ: Chỉ sử dụng phân chuồng đã qua ủ nóng hoai mục bằng chế phẩm vi sinh Trichoderma đạt tiêu chuẩn vi sinh vật (không chứa vi khuẩn E.coli và Salmonella sống sót).\n" +
                    "4. Ghi chép nhật ký: Bắt buộc ghi chép ngày bón, loại phân, mã lô sản xuất và người bón phân vào nhật ký canh tác.";
        // Nhóm 3: Chất lượng nguồn nước tưới tiêu theo QCVN 39:2011/BTNMT
        } else if (q.contains("nước") || q.contains("tưới") || q.contains("ph") || q.contains("ec")) {
            return "Tiêu chuẩn nguồn nước tưới tiêu theo Quy chuẩn kỹ thuật Quốc gia QCVN 39:2011/BTNMT:\n\n" +
                    "1. Giới hạn vi sinh: Coliform tổng số < 200 MPN/100ml; E.Coli phải âm tính đối với nước tưới cho rau ăn sống hoặc quả ăn liền.\n" +
                    "2. Kim loại nặng: Hàm lượng Asen (Thạch tín) < 0.05 mg/L, Chì (Pb) < 0.1 mg/L, Cadimi (Cd) < 0.01 mg/L.\n" +
                    "3. Thông số kỹ thuật canh tác: Duy trì độ pH nước tưới từ 6.0 - 6.8; Chỉ số dẫn điện EC từ 1.2 - 1.8 mS/cm tùy theo từng giai đoạn sinh trưởng của cây trồng.";
        // Nhóm 4: Đánh giá đất & giá thể canh tác theo QCVN 03-MT:2015/BTNMT
        } else if (q.contains("đất") || q.contains("giá thể") || q.contains("kim loại")) {
            return "Quy định đánh giá chất lượng đất và giá thể canh tác theo VietGAP:\n\n" +
                    "1. Khảo sát tiền sử vùng sản xuất: Không canh tác trên vùng đất từng là bãi rác, kho hóa chất, nghĩa trang hoặc nước thải công nghiệp chưa qua xử lý.\n" +
                    "2. Đánh giá mẫu đất định kỳ: Kiểm nghiệm dư lượng kim loại nặng (Pb, Cd, As) định kỳ hàng năm theo QCVN 03-MT:2015/BTNMT.\n" +
                    "3. Vùng đệm cách ly: Nếu tiếp giáp vùng canh tác truyền thống có nguy cơ trôi dạt hóa chất, phải thiết lập rào chắn sinh học hoặc dải đệm tối thiểu 3 - 5 mét.";
        // Nhóm 5: Thu hoạch, sơ chế, đóng gói & truy xuất nguồn gốc
        } else if (q.contains("thu hoạch") || q.contains("bảo quản") || q.contains("đóng gói")) {
            return "Quy trình thu hoạch và xử lý sau thu hoạch chuẩn VietGAP:\n\n" +
                    "1. Thời gian cách ly: Bắt buộc kiểm tra sổ theo dõi PHI trước khi quyết định ngày thu hái.\n" +
                    "2. Dụng cụ chứa đựng: Sử dụng thùng nhựa nguyên sinh chuyên dụng đã rửa sạch và khử khuẩn. Tuyệt đối không để nông sản tiếp xúc trực tiếp với mặt đất.\n" +
                    "3. Sơ chế & đóng gói: Nước rửa nông sản phải là nước sạch đạt quy chuẩn nước sinh hoạt QCVN 01-1:2018/BYT. Dán tem truy xuất nguồn gốc đầy đủ thông tin trang trại và lô thu hoạch.";
        }

        // Mặc định: hướng dẫn chung theo TCVN 11892-1:2017 và gợi ý các chủ đề chi tiết
        return "Căn cứ theo tiêu chuẩn VietGAP TCVN 11892-1:2017:\n\n" +
                "Mọi hoạt động canh tác tại trang trại cần tuân thủ nguyên tắc an toàn thực phẩm, bảo vệ môi trường, bảo vệ sức khỏe người lao động và truy xuất nguồn gốc rõ ràng.\n" +
                "Bạn có thể đặt thêm câu hỏi chi tiết về: 1) Phòng trừ sâu bệnh sinh học, 2) Công thức bón phân theo giai đoạn, 3) Tiêu chuẩn kiểm nghiệm đất/nước, hoặc 4) Quy trình thu hoạch và ghi chép nhật ký điện tử.";
    }

    /**
     * Suy diễn danh sách nguồn tài liệu tham chiếu (QCVN/TCVN/Danh mục BVTV) từ nội dung câu trả lời của AI.
     * Chỉ áp dụng cho tin nhắn có {@code senderType = "assistant"}.
     *
     * @param text       Nội dung văn bản tin nhắn.
     * @param senderType Loại người gửi ({@code user} hoặc {@code assistant}).
     * @return Danh sách tên các quy chuẩn/tài liệu tham chiếu tương ứng (hoặc rỗng nếu là tin nhắn của {@code user}).
     */
    private List<String> extractSources(String text, String senderType) {
        // Tin nhắn của người dùng không có danh sách nguồn trích dẫn
        if (!"assistant".equalsIgnoreCase(senderType)) return List.of();
        List<String> sources = new ArrayList<>();
        // Luôn gắn quy chuẩn nền VietGAP Trồng trọt
        sources.add("TCVN 11892-1:2017 (Quy chuẩn VietGAP)");
        if (text.contains("QCVN 39")) {
            sources.add("QCVN 39:2011/BTNMT (Chất lượng nước tưới tiêu)");
        }
        if (text.contains("QCVN 03")) {
            sources.add("QCVN 03-MT:2015/BTNMT (Dư lượng kim loại nặng trong đất)");
        }
        if (text.contains("sinh học") || text.contains("IPM") || text.contains("Neem")) {
            sources.add("Danh mục thuốc BVTV sinh học được phép sử dụng tại VN");
        }
        return sources;
    }

    /**
     * Bóc tách câu nói / đoạn văn bản tự nhiên của nông dân thành bản nháp hoạt động canh tác có cấu trúc
     * ({@link FarmingDraftRespDTO}) để tự động điền vào form nhật ký trên Frontend.
     *
     * <p><b>Hai tầng xử lý:</b>
     * <ol>
     *   <li><b>Ưu tiên AI (LLM Structured JSON Extraction):</b> Gửi System Prompt quy định rõ danh sách
     *       {@code activityType} hợp lệ, danh sách lô đất ({@code availableBlocks}) và schema JSON đầu ra.
     *       Làm sạch markdown code fence ({@code ```json ... ```}) nếu LLM vô tình bọc thêm, rồi parse bằng Jackson.</li>
     *   <li><b>Fallback Heuristic (Rule-based):</b> Nếu chưa cấu hình AI hoặc parse JSON lỗi, tự phân loại
     *       {@code activityType}, đối chiếu tên lô đất xuất hiện trong câu nói và suy diễn điều kiện thời tiết bằng từ khóa.</li>
     * </ol>
     *
     * @param req Dữ liệu đầu vào gồm đoạn văn bản chuyển từ giọng nói ({@code text}) và danh sách tên lô đất hiện có ({@code availableBlocks}).
     * @return {@link FarmingDraftRespDTO} chứa các trường đã bóc tách sẵn sàng điền form.
     */
    @Override
    public FarmingDraftRespDTO parseVoiceActivity(GenerateDraftReqDTO req) {
        // Chuẩn hóa văn bản đầu vào; nếu rỗng thì trả về bản nháp mặc định ngay
        String text = req.text() != null ? req.text().trim() : "";
        if (text.isEmpty()) {
            return new FarmingDraftRespDTO("Other", "Hoạt động canh tác", null, "", "Trời nắng nhẹ", "");
        }

        // Danh sách tên các lô đất thuộc mùa vụ hiện tại để AI/heuristic khớp đúng lô đất người dùng nhắc tới
        List<String> blocks = req.availableBlocks() != null ? req.availableBlocks() : List.of();

        // Tầng 1: Gọi LLM bóc tách JSON có cấu trúc nếu OpenAIService đã được cấu hình API Key
        if (openAIService != null && openAIService.isConfigured()) {
            try {
                // Xây dựng System Prompt ép kiểu đầu ra JSON thuần khớp với enum activityType và các lô đất của trang trại
                String systemPrompt = "Bạn là trợ lý AI của hệ thống MyCropDiary. " +
                        "Nhiệm vụ của bạn là bóc tách lời nói của nông dân/kỹ thuật viên thành dữ liệu JSON để tự động điền vào form hoạt động canh tác.\n" +
                        "Các loại hoạt động hợp lệ (activityType): Fertilizing (Bón phân), Spraying (Phun thuốc), Watering (Tưới nước), Harvesting (Thu hoạch), Planting (Gieo trồng), Pruning (Cắt tỉa/làm cỏ), SoilCare (Xử lý đất), Other (Khác).\n" +
                        "Danh sách lô đất hiện có của mùa vụ: " + String.join(", ", blocks) + ".\n" +
                        "Hãy trả về JSON thuần túy (không kèm markdown ```json): " +
                        "{\"activityType\": \"...\", \"activityName\": \"...\", \"matchedBlockName\": \"...\", \"description\": \"...\", \"weatherNotes\": \"...\", \"resultNotes\": \"...\"}";

                // Không cần lịch sử hội thoại (List.of()) vì đây là tác vụ bóc tách độc lập 1 lượt
                Optional<String> aiAnswer = openAIService.generateAnswer(systemPrompt, List.of(), text);
                if (aiAnswer.isPresent()) {
                    // Làm sạch các dấu bọc Markdown (```json ... ```) phòng trường hợp LLM không trả JSON thuần
                    String raw = aiAnswer.get().trim();
                    if (raw.startsWith("```json")) raw = raw.substring(7);
                    if (raw.startsWith("```")) raw = raw.substring(3);
                    if (raw.endsWith("```")) raw = raw.substring(0, raw.length() - 3);
                    raw = raw.trim();

                    // Parse chuỗi JSON thành JsonNode và lấy từng trường với giá trị mặc định an toàn nếu thiếu key
                    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(raw);
                    String actType = root.hasNonNull("activityType") ? root.get("activityType").asText() : "Fertilizing";
                    String actName = root.hasNonNull("activityName") ? root.get("activityName").asText() : text;
                    String matchedBlock = root.hasNonNull("matchedBlockName") ? root.get("matchedBlockName").asText() : null;
                    String desc = root.hasNonNull("description") ? root.get("description").asText() : text;
                    String weather = root.hasNonNull("weatherNotes") ? root.get("weatherNotes").asText() : "Trời nắng nhẹ";
                    String result = root.hasNonNull("resultNotes") ? root.get("resultNotes").asText() : "";

                    return new FarmingDraftRespDTO(actType, actName, matchedBlock, desc, weather, result);
                }
            } catch (Exception e) {
                // Nếu LLM trả sai định dạng JSON hoặc gặp lỗi mạng -> ghi log và rơi xuống tầng Fallback Heuristic bên dưới
                log.warn("[AI Voice Parser] Lỗi phân tích bằng AI, fallback sang heuristic regex: {}", e.getMessage());
            }
        }

        // Tầng 2 (Fallback Heuristic): Phân loại hoạt động, lô đất và thời tiết bằng so khớp từ khóa tiếng Việt
        String lower = text.toLowerCase();
        String actType = "Other";
        String actName = "Hoạt động canh tác";

        if (lower.contains("bón") || lower.contains("phân") || lower.contains("đạm") || lower.contains("lân") || lower.contains("kali") || lower.contains("npk")) {
            actType = "Fertilizing";
            actName = "Bón phân bổ sung dinh dưỡng";
        } else if (lower.contains("phun") || lower.contains("thuốc") || lower.contains("trừ sâu") || lower.contains("nấm") || lower.contains("diệt cỏ")) {
            actType = "Spraying";
            actName = "Phun chế phẩm phòng trừ dịch hại";
        } else if (lower.contains("tưới") || lower.contains("nước") || lower.contains("nhỏ giọt") || lower.contains("ẩm")) {
            actType = "Watering";
            actName = "Tưới nước giữ ẩm";
        } else if (lower.contains("thu hoạch") || lower.contains("cắt củ") || lower.contains("hái quả")) {
            actType = "Harvesting";
            actName = "Thu hoạch nông sản";
        } else if (lower.contains("gieo") || lower.contains("trồng") || lower.contains("cấy") || lower.contains("hạt")) {
            actType = "Planting";
            actName = "Gieo trồng cây giống vụ mới";
        } else if (lower.contains("tỉa") || lower.contains("làm cỏ") || lower.contains("bấm ngọn")) {
            actType = "Pruning";
            actName = "Cắt tỉa nhánh và làm sạch cỏ dại";
        }

        // Tìm tên lô đất đầu tiên trong danh sách availableBlocks xuất hiện trong câu nói
        String matchedBlock = null;
        for (String block : blocks) {
            if (lower.contains(block.toLowerCase())) {
                matchedBlock = block;
                break;
            }
        }

        // Suy diễn ghi chú thời tiết dựa trên từ khóa trong lời nói (mặc định "Trời nắng nhẹ, độ ẩm 75%")
        String weather = "Trời nắng nhẹ, độ ẩm 75%";
        if (lower.contains("mưa")) weather = "Trời mưa nhỏ, đất ẩm";
        else if (lower.contains("nắng")) weather = "Trời nắng ráo, thông thoáng";
        else if (lower.contains("âm u") || lower.contains("mát")) weather = "Trời râm mát";

        return new FarmingDraftRespDTO(actType, actName, matchedBlock, text, weather, "Ghi nhận nhanh qua giọng nói");
    }
}
