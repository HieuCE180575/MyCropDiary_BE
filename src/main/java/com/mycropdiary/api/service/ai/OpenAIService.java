package com.mycropdiary.api.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Service tích hợp giao thức OpenAI Chat Completions API ({@code /chat/completions})
 * dùng để kết nối với các mô hình ngôn ngữ lớn (LLM) như Google Gemini (qua endpoint tương thích OpenAI)
 * hoặc OpenAI GPT.
 *
 * <p><b>Vai trò kiến trúc:</b> Đóng vai trò là tầng tích hợp AI bên ngoài (AI Client / Infrastructure Service),
 * được gọi bởi {@code AIAssistantServiceImpl} để thực hiện:
 * <ul>
 *   <li>Trả lời tư vấn nông nghiệp VietGAP theo cơ chế RAG (Retrieval-Augmented Generation).</li>
 *   <li>Bóc tách văn bản/giọng nói thành dữ liệu JSON có cấu trúc cho form nhật ký canh tác.</li>
 * </ul>
 *
 * <p><b>Luồng hoạt động tổng thể:</b>
 * <ol>
 *   <li>Đọc cấu hình API Key, Model, Base URL và Timeout từ Spring {@code @Value} (có cơ chế tự tìm key dự phòng từ biến môi trường và file {@code .env}).</li>
 *   <li>Nhận {@code systemPrompt} (ngữ cảnh RAG), lịch sử hội thoại và câu hỏi mới nhất từ tầng nghiệp vụ.</li>
 *   <li>Đóng gói mảng {@code messages} chuẩn Chat Completions (giới hạn 6 tin nhắn lịch sử gần nhất để tiết kiệm token).</li>
 *   <li>Gửi HTTP POST lần lượt qua danh sách model ưu tiên (model chính + các model Gemini dự phòng khi có lỗi/quá tải).</li>
 *   <li>Parse kết quả JSON tại {@code choices[0].message.content}; nếu lỗi mạng/chưa cấu hình key thì trả về {@link Optional#empty()}
 *       để tầng nghiệp vụ chuyển sang cơ chế Fallback nội bộ an toàn.</li>
 * </ol>
 */
@Service
public class OpenAIService {

    /** Logger ghi nhận trạng thái khởi tạo cấu hình, quá trình gọi LLM và các cảnh báo/lỗi mạng. */
    private static final Logger log = LoggerFactory.getLogger(OpenAIService.class);

    /** Khóa API dùng để xác thực với nhà cung cấp LLM (OpenAI hoặc Google Gemini). */
    private final String apiKey;

    /** Tên model LLM chính được cấu hình (ví dụ: {@code gemini-flash-lite-latest}, {@code gpt-4o-mini}). */
    private final String model;

    /** Đường dẫn gốc của API tương thích OpenAI (không chứa dấu {@code /} ở cuối). */
    private final String baseUrl;

    /** Thời gian chờ tối đa (tính bằng giây) cho mỗi yêu cầu gọi API từ cấu hình ứng dụng. */
    private final int timeoutSeconds;

    /** HTTP Client chuẩn Java 11+ dùng để gửi request REST đồng bộ tới máy chủ LLM. */
    private final HttpClient httpClient;

    /** Bộ chuyển đổi Jackson dùng để serialize payload request sang JSON và parse JSON phản hồi từ LLM. */
    private final ObjectMapper objectMapper;

    /**
     * Khởi tạo {@link OpenAIService} với các tham số cấu hình từ file {@code application.properties/yml}.
     * Nếu API Key trong cấu hình bị trống hoặc là giá trị mẫu (placeholder), constructor sẽ tự động
     * gọi {@link #resolveFallbackKey()} để tìm key từ biến môi trường hoặc file {@code .env}.
     *
     * @param apiKey         Khóa API cấu hình qua {@code openai.api-key} (mặc định chuỗi rỗng).
     * @param model          Tên model LLM cấu hình qua {@code openai.model} (mặc định {@code gemini-flash-lite-latest}).
     * @param baseUrl        Base URL của provider cấu hình qua {@code openai.base-url}
     *                       (mặc định endpoint OpenAI-compatible của Google Gemini).
     * @param timeoutSeconds Thời gian timeout tính bằng giây qua {@code openai.timeout-seconds} (mặc định 25 giây).
     * @param objectMapper   Bean {@link ObjectMapper} do Spring inject (không bắt buộc; nếu null sẽ tự khởi tạo mới).
     */
    public OpenAIService(
            @Value("${openai.api-key:}") String apiKey,
            @Value("${openai.model:gemini-flash-lite-latest}") String model,
            @Value("${openai.base-url:https://generativelanguage.googleapis.com/v1beta/openai}") String baseUrl,
            @Value("${openai.timeout-seconds:25}") int timeoutSeconds,
            @org.springframework.beans.factory.annotation.Autowired(required = false) ObjectMapper objectMapper) {
        // Chuẩn hóa API key đọc từ cấu hình Spring
        String resolvedKey = apiKey != null ? apiKey.trim() : "";
        // Nếu key rỗng hoặc vẫn đang là placeholder mẫu thì tìm key dự phòng từ OS env / file .env
        if (resolvedKey.isBlank() || resolvedKey.startsWith("YOUR_") || resolvedKey.equalsIgnoreCase("sk-placeholder")) {
            resolvedKey = resolveFallbackKey();
        }
        this.apiKey = resolvedKey;
        // Chuẩn hóa tên model, dùng model mặc định nếu cấu hình rỗng
        this.model = model != null && !model.isBlank() ? model.trim() : "gemini-flash-lite-latest";
        // Loại bỏ toàn bộ dấu '/' dư ở cuối baseUrl để tránh tạo URL lỗi '//chat/completions'
        this.baseUrl = baseUrl != null && !baseUrl.isBlank() ? baseUrl.trim().replaceAll("/+$", "") : "https://generativelanguage.googleapis.com/v1beta/openai";
        // Đảm bảo timeout luôn là số dương hợp lệ (mặc định 25 giây)
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 25;
        // Khởi tạo HttpClient với thời gian thiết lập kết nối TCP tối đa 10 giây
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        // Tận dụng ObjectMapper của Spring nếu có, ngược lại tự tạo và đăng ký các module mặc định
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        // Ghi log thông báo trạng thái sẵn sàng của AI Service ngay khi ứng dụng khởi động
        if (isConfigured()) {
            log.info("[OpenAI/Gemini] Khởi tạo AI Service thành công. Base URL: {}, Model: {}", this.baseUrl, this.model);
        } else {
            log.warn("[OpenAI/Gemini] Chưa cấu hình API Key. Sẽ dùng cơ chế Fallback nội bộ.");
        }
    }

    /**
     * Tìm kiếm API Key dự phòng khi cấu hình {@code openai.api-key} trong Spring chưa được thiết lập.
     *
     * <p>Thứ tự ưu tiên tìm kiếm:
     * <ol>
     *   <li>Biến môi trường hệ thống {@code OPENAI_API_KEY}.</li>
     *   <li>Biến môi trường hệ thống {@code GEMINI_API_KEY}.</li>
     *   <li>Đọc trực tiếp từ file {@code .env.local} hoặc {@code .env} tại các thư mục {@code .}, {@code ..}, {@code dev/MyCropDiary_BE}.</li>
     * </ol>
     *
     * @return API Key hợp lệ tìm được, hoặc chuỗi rỗng {@code ""} nếu không tìm thấy ở bất kỳ nguồn nào.
     */
    private static String resolveFallbackKey() {
        // Bước 1: Kiểm tra biến môi trường OPENAI_API_KEY
        String envKey = System.getenv("OPENAI_API_KEY");
        if (envKey != null && !envKey.isBlank()) return envKey.trim();

        // Bước 2: Kiểm tra biến môi trường GEMINI_API_KEY
        String geminiEnv = System.getenv("GEMINI_API_KEY");
        if (geminiEnv != null && !geminiEnv.isBlank()) return geminiEnv.trim();

        // Bước 3: Quét các file cấu hình cục bộ (.env.local ưu tiên trước .env) ở các thư mục phổ biến
        for (String filename : List.of(".env.local", ".env")) {
            for (String dir : List.of(".", "..", "dev/MyCropDiary_BE")) {
                try {
                    java.nio.file.Path p = java.nio.file.Path.of(dir, filename);
                    if (java.nio.file.Files.exists(p)) {
                        for (String line : java.nio.file.Files.readAllLines(p)) {
                            String trimmed = line.trim();
                            // Chấp nhận cả định dạng biến môi trường và định dạng properties
                            if (trimmed.startsWith("OPENAI_API_KEY=") || trimmed.startsWith("openai.api-key=")) {
                                String val = trimmed.substring(trimmed.indexOf('=') + 1).trim();
                                // Bỏ qua các giá trị mẫu chưa thay thế (bắt đầu bằng YOUR_)
                                if (!val.isBlank() && !val.startsWith("YOUR_")) return val;
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Bỏ qua lỗi đọc file (không có quyền đọc, đường dẫn không tồn tại...) để thử nguồn kế tiếp
                }
            }
        }
        return "";
    }

    /**
     * Kiểm tra xem cấu hình API Key đã hợp lệ và sẵn sàng gọi LLM hay chưa.
     *
     * @return {@code true} nếu API Key khác rỗng và không phải chuỗi placeholder mẫu; ngược lại {@code false}.
     */
    public boolean isConfigured() {
        return !apiKey.isEmpty() && !apiKey.startsWith("YOUR_") && !apiKey.equalsIgnoreCase("sk-placeholder");
    }

    /**
     * Lấy tên model LLM chính đang được cấu hình cho service.
     * Thường dùng để lưu vết tên model đã phục vụ câu trả lời vào trường {@code modelUsed} trong database.
     *
     * @return Tên model hiện tại (ví dụ: {@code gemini-flash-lite-latest}).
     */
    public String getModel() {
        return model;
    }

    /**
     * Gửi câu hỏi của người dùng kèm System Prompt (ngữ cảnh RAG VietGAP) và lịch sử đối thoại
     * tới API của nhà cung cấp LLM để sinh câu trả lời.
     *
     * <p>Hỗ trợ cơ chế tự động thử lại theo danh sách model dự phòng (model fallback) nếu đang dùng họ model Gemini.
     *
     * @param systemPrompt        Ngữ cảnh quy chuẩn VietGAP, Checklist Rules và cẩm nang kỹ thuật đóng vai trò chỉ dẫn hệ thống.
     * @param conversationHistory Danh sách tin nhắn các lượt trước đó (mỗi phần tử gồm {@code role}: {@code user}/{@code assistant} và {@code content}).
     * @param userQuestion        Câu hỏi hoặc văn bản mới nhất của người dùng.
     * @return {@link Optional} chứa nội dung câu trả lời nếu gọi LLM thành công; hoặc {@link Optional#empty()}
     *         nếu chưa cấu hình API Key, hết timeout hoặc tất cả model đều lỗi.
     */
    public Optional<String> generateAnswer(
            String systemPrompt,
            List<Map<String, String>> conversationHistory,
            String userQuestion) {

        // Kiểm tra nhanh: nếu chưa có API Key hợp lệ thì trả về rỗng ngay để tầng Service dùng Fallback nội bộ
        if (!isConfigured()) {
            log.warn("[OpenAI/Gemini] API key chưa được cấu hình. Chuyển sang cơ chế Fallback nội bộ.");
            return Optional.empty();
        }

        try {
            // Danh sách messages theo chuẩn OpenAI Chat Completions: [system, ...history, user]
            List<Map<String, String>> messages = new ArrayList<>();

            // 1. System Prompt chứa toàn bộ tài liệu, tiêu chí VietGAP & quy tắc phản hồi (RAG Context)
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.add(Map.of("role", "system", "content", systemPrompt.trim()));
            }

            // 2. Lịch sử hội thoại nhiều lượt (giới hạn tối đa 6 tin nhắn gần nhất để tiết kiệm token và giữ ngữ cảnh tập trung)
            if (conversationHistory != null) {
                int start = Math.max(0, conversationHistory.size() - 6);
                for (int i = start; i < conversationHistory.size(); i++) {
                    messages.add(conversationHistory.get(i));
                }
            }

            // 3. Câu hỏi hiện tại của người dùng được đặt ở cuối cùng để LLM phản hồi trực tiếp
            messages.add(Map.of("role", "user", "content", userQuestion.trim()));

            // 4. Chuẩn bị danh sách model ưu tiên: luôn thử model chính trước, sau đó mới thử các model dự phòng
            List<String> candidateModels = new ArrayList<>();
            candidateModels.add(this.model);
            // Nếu đang cấu hình họ model Gemini thì bổ sung chuỗi fallback các bản Gemini khác phòng trường hợp quota/rate-limit
            if (this.model.toLowerCase().contains("gemini")) {
                for (String alt : List.of("gemini-flash-latest", "gemini-flash-lite-latest", "gemini-pro-latest")) {
                    if (!candidateModels.contains(alt)) {
                        candidateModels.add(alt);
                    }
                }
            }

            // 5. Lần lượt gọi từng model cho đến khi nhận được câu trả lời hợp lệ đầu tiên
            for (String candidateModel : candidateModels) {
                Optional<String> answer = executeRequest(candidateModel, messages);
                if (answer.isPresent()) {
                    return answer;
                }
            }
        } catch (Exception e) {
            // Bắt mọi ngoại lệ bất ngờ để không làm sập luồng chat, cho phép fallback an toàn
            log.error("[OpenAI/Gemini] Ngoại lệ khi kết nối AI API: {}", e.getMessage(), e);
        }

        return Optional.empty();
    }

    /**
     * Thực thi một yêu cầu HTTP POST tới endpoint {@code {baseUrl}/chat/completions} cho một model cụ thể.
     *
     * <p>Cấu trúc JSON payload gửi đi:
     * <ul>
     *   <li>{@code model}: Tên model đích cần gọi.</li>
     *   <li>{@code messages}: Danh sách hội thoại gồm system prompt, lịch sử và câu hỏi hiện tại.</li>
     *   <li>{@code temperature = 0.4}: Độ sáng tạo thấp-trung bình giúp câu trả lời nông nghiệp/VietGAP chính xác, ít bịa đặt nhưng vẫn tự nhiên.</li>
     *   <li>{@code max_tokens = 1500}: Giới hạn độ dài phản hồi để tránh quá tải chi phí và đảm bảo tốc độ phản hồi.</li>
     * </ul>
     *
     * @param targetModel Tên model sẽ được gửi trong trường {@code model} của payload.
     * @param messages    Danh sách tin nhắn đã chuẩn hóa theo định dạng Chat Completions.
     * @return {@link Optional} chứa chuỗi phản hồi đã trim nếu HTTP 200 và có nội dung hợp lệ; ngược lại {@link Optional#empty()}.
     */
    private Optional<String> executeRequest(String targetModel, List<Map<String, String>> messages) {
        try {
            // Đóng gói payload JSON theo đúng đặc tả OpenAI Chat Completions API
            Map<String, Object> requestPayload = new LinkedHashMap<>();
            requestPayload.put("model", targetModel);
            requestPayload.put("messages", messages);
            requestPayload.put("temperature", 0.4); // Nhiệt độ 0.4 ưu tiên tính chính xác kỹ thuật & nhất quán
            requestPayload.put("max_tokens", 1500); // Giới hạn tối đa ~1500 token cho mỗi câu trả lời

            // Chuyển Map payload thành chuỗi JSON để gửi trong body HTTP POST
            String requestBodyJson = objectMapper.writeValueAsString(requestPayload);

            // Giới hạn timeout tối đa 12 giây cho mỗi model để nếu lỗi còn kịp chuyển sang model fallback mà không treo client
            int perModelTimeout = Math.min(timeoutSeconds, 12);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(perModelTimeout));

            // Endpoint của Google Gemini chấp nhận thêm header x-goog-api-key song song với Bearer token
            if (baseUrl.contains("googleapis.com")) {
                reqBuilder.header("x-goog-api-key", apiKey);
            }

            HttpRequest request = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(requestBodyJson))
                    .build();

            log.info("[OpenAI/Gemini] Đang gọi {} với model {} (số lượng messages: {})...", baseUrl, targetModel, messages.size());
            // Gửi request đồng bộ và nhận toàn bộ body phản hồi dưới dạng String
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            // Kiểm tra HTTP 200 OK và bóc tách văn bản trả lời theo đường dẫn JSON: choices[0].message.content
            if (response.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode choices = root.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    String answer = choices.get(0).path("message").path("content").asText();
                    if (answer != null && !answer.isBlank()) {
                        log.info("[OpenAI/Gemini] Model {} phản hồi thành công (độ dài: {} ký tự).", targetModel, answer.length());
                        return Optional.of(answer.trim());
                    }
                }
            } else {
                // Ghi log chi tiết mã lỗi (401 sai key, 429 quá quota, 5xx lỗi server...) để dễ gỡ lỗi
                log.warn("[OpenAI/Gemini] Lỗi từ API với model {} (Status {}): {}", targetModel, response.statusCode(), response.body());
            }
        } catch (Exception ex) {
            // Bắt lỗi mạng, timeout hoặc lỗi parse JSON của model này để vòng lặp ngoài có thể thử model kế tiếp
            log.warn("[OpenAI/Gemini] Thất bại khi gọi model {}: {}", targetModel, ex.getMessage());
        }
        return Optional.empty();
    }
}

