package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.knowledge.CreateKnowledgeArticleReqDTO;
import com.mycropdiary.api.dto.knowledge.KnowledgeArticleRespDTO;
import com.mycropdiary.api.dto.knowledge.UpdateKnowledgeArticleReqDTO;
import com.mycropdiary.api.dto.knowledge.UpdateKnowledgeStatusReqDTO;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.knowledge.KnowledgeArticle;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.KnowledgeArticleMapper;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.knowledge.KnowledgeArticleRepository;
import com.mycropdiary.api.service.admin.AdminKnowledgeArticleService;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Triển khai dịch vụ quản trị bài viết tri thức nông nghiệp (Knowledge Articles) dành cho quản trị viên (Admin).
 * <p>
 * Cung cấp đầy đủ các chức năng tìm kiếm/lọc động bằng JPA {@link Specification}, xem chi tiết,
 * tạo mới, chỉnh sửa nội dung, thay đổi trạng thái xuất bản, xóa bài viết và tự động sinh URL slug
 * không dấu tiếng Việt đảm bảo tính duy nhất trong cơ sở dữ liệu.
 */
@Service
@Transactional
public class AdminKnowledgeArticleServiceImpl implements AdminKnowledgeArticleService {

    /** Repository thao tác với bảng bài viết tri thức ({@code knowledge_articles}). */
    private final KnowledgeArticleRepository knowledgeArticleRepository;

    /** Repository người dùng dùng để gắn thông tin tác giả (Admin) khi tạo bài viết mới. */
    private final UserRepository userRepository;

    /** Mapper chuyển đổi giữa entity {@link KnowledgeArticle} và DTO {@link KnowledgeArticleRespDTO}. */
    private final KnowledgeArticleMapper knowledgeArticleMapper;

    /**
     * Khởi tạo {@code AdminKnowledgeArticleServiceImpl} với các dependency bắt buộc.
     *
     * @param knowledgeArticleRepository repository bài viết tri thức
     * @param userRepository             repository người dùng
     * @param knowledgeArticleMapper     mapper chuyển đổi bài viết sang DTO
     */
    public AdminKnowledgeArticleServiceImpl(KnowledgeArticleRepository knowledgeArticleRepository,
                                           UserRepository userRepository,
                                           KnowledgeArticleMapper knowledgeArticleMapper) {
        this.knowledgeArticleRepository = knowledgeArticleRepository;
        this.userRepository = userRepository;
        this.knowledgeArticleMapper = knowledgeArticleMapper;
    }

    /**
     * Truy vấn danh sách bài viết tri thức cho Admin có hỗ trợ lọc theo trạng thái, danh mục,
     * tìm kiếm từ khóa và phân trang.
     *
     * @param status   trạng thái bài viết ({@code draft}, {@code published}, {@code archived}, hoặc {@code all})
     * @param category chuyên mục bài viết (hoặc {@code all} để lấy mọi chuyên mục)
     * @param search   từ khóa tìm kiếm gần đúng trên tiêu đề, tóm tắt và thẻ (tags)
     * @param pageable thông tin phân trang và sắp xếp
     * @return {@link PageResp} chứa trang kết quả {@link KnowledgeArticleRespDTO}
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<KnowledgeArticleRespDTO> getAdminArticles(String status, String category, String search, Pageable pageable) {
        // Xây dựng tiêu chí lọc động (JPA Specification) dựa trên các tham số không rỗng
        Specification<KnowledgeArticle> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            // Lọc theo trạng thái bài viết (bỏ qua nếu rỗng hoặc giá trị là "all")
            if (StringUtils.hasText(status) && !"all".equalsIgnoreCase(status.trim())) {
                predicates.add(cb.equal(cb.lower(root.get("articleStatus")), status.trim().toLowerCase()));
            }

            // Lọc theo danh mục bài viết (bỏ qua nếu rỗng hoặc giá trị là "all")
            if (StringUtils.hasText(category) && !"all".equalsIgnoreCase(category.trim())) {
                predicates.add(cb.equal(cb.lower(root.get("category")), category.trim().toLowerCase()));
            }

            // Tìm kiếm từ khóa theo kiểu LIKE không phân biệt hoa thường trên cả 3 trường: title, summary, tags
            if (StringUtils.hasText(search)) {
                String pattern = "%" + search.trim().toLowerCase() + "%";
                Predicate titleLike = cb.like(cb.lower(root.get("title")), pattern);
                Predicate summaryLike = cb.like(cb.lower(root.get("summary")), pattern);
                Predicate tagsLike = cb.like(cb.lower(root.get("tags")), pattern);
                predicates.add(cb.or(titleLike, summaryLike, tagsLike));
            }

            // Kết hợp tất cả điều kiện lọc bằng phép AND
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // Thực thi truy vấn phân trang và ánh xạ từng entity sang DTO
        Page<KnowledgeArticleRespDTO> page = knowledgeArticleRepository.findAll(spec, pageable)
                .map(knowledgeArticleMapper::toDTO);

        return PageResp.from(page);
    }

    /**
     * Lấy thông tin chi tiết một bài viết tri thức theo mã ID.
     *
     * @param id mã định danh bài viết
     * @return {@link KnowledgeArticleRespDTO} chi tiết bài viết
     * @throws ResourceNotFoundException nếu không tìm thấy bài viết
     */
    @Override
    @Transactional(readOnly = true)
    public KnowledgeArticleRespDTO getAdminArticleById(Integer id) {
        KnowledgeArticle article = knowledgeArticleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id));
        return knowledgeArticleMapper.toDTO(article);
    }

    /**
     * Tạo mới một bài viết tri thức nông nghiệp.
     * <p>
     * Tự động sinh slug duy nhất từ slug tùy chỉnh (nếu có) hoặc tiêu đề, khởi tạo lượt xem bằng {@code 0},
     * mặc định trạng thái {@code draft} và ghi nhận {@code publishedAt} ngay nếu bài viết được tạo ở trạng thái {@code published}.
     *
     * @param adminUserId mã ID quản trị viên tạo bài viết (có thể {@code null})
     * @param request     dữ liệu nội dung bài viết mới
     * @return {@link KnowledgeArticleRespDTO} của bài viết vừa lưu
     */
    @Override
    public KnowledgeArticleRespDTO createArticle(Integer adminUserId, CreateKnowledgeArticleReqDTO request) {
        // Tra cứu thông tin tác giả (Admin) nếu có truyền adminUserId
        User author = null;
        if (adminUserId != null) {
            author = userRepository.findById(adminUserId).orElse(null);
        }

        // Sinh slug duy nhất không trùng với bất kỳ bài viết nào trong hệ thống (excludeId = null)
        String slug = generateUniqueSlug(request.title(), request.slug(), null);

        // Khởi tạo entity bài viết và chuẩn hóa các trường văn bản
        KnowledgeArticle article = new KnowledgeArticle();
        article.setCreatedBy(author);
        article.setTitle(request.title().trim());
        article.setSlug(slug);
        article.setSummary(request.summary() != null ? request.summary().trim() : null);
        article.setBody(request.body().trim());
        article.setCoverImageUrl(request.coverImageUrl() != null ? request.coverImageUrl().trim() : null);
        article.setCategory(request.category() != null ? request.category().trim().toLowerCase() : null);
        article.setTags(request.tags() != null ? request.tags().trim() : null);
        article.setSourceUrl(request.sourceUrl() != null ? request.sourceUrl().trim() : null);
        article.setViewCount(0);

        // Mặc định trạng thái là "draft" (bản nháp) nếu không chỉ định; nếu là "published" thì ghi nhận thời điểm xuất bản
        String status = StringUtils.hasText(request.status()) ? request.status().trim().toLowerCase() : "draft";
        article.setArticleStatus(status);
        if ("published".equalsIgnoreCase(status)) {
            article.setPublishedAt(Instant.now());
        }

        KnowledgeArticle saved = knowledgeArticleRepository.save(article);
        return knowledgeArticleMapper.toDTO(saved);
    }

    /**
     * Cập nhật toàn bộ nội dung và thông tin meta của một bài viết tri thức theo ID.
     *
     * @param adminUserId mã ID quản trị viên thực hiện cập nhật
     * @param id          mã định danh bài viết cần sửa
     * @param request     dữ liệu bài viết mới
     * @return {@link KnowledgeArticleRespDTO} sau khi cập nhật
     * @throws ResourceNotFoundException nếu không tìm thấy bài viết
     */
    @Override
    public KnowledgeArticleRespDTO updateArticle(Integer adminUserId, Integer id, UpdateKnowledgeArticleReqDTO request) {
        // Tìm bài viết hiện tại; báo lỗi 404 nếu không tồn tại
        KnowledgeArticle article = knowledgeArticleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id));

        // Sinh lại slug duy nhất (loại trừ chính bài viết hiện tại theo id để không tự báo trùng với chính nó)
        String slug = generateUniqueSlug(request.title(), request.slug(), id);

        // Cập nhật các trường nội dung và metadata sau khi cắt khoảng trắng thừa
        article.setTitle(request.title().trim());
        article.setSlug(slug);
        article.setSummary(request.summary() != null ? request.summary().trim() : null);
        article.setBody(request.body().trim());
        article.setCoverImageUrl(request.coverImageUrl() != null ? request.coverImageUrl().trim() : null);
        article.setCategory(request.category() != null ? request.category().trim().toLowerCase() : null);
        article.setTags(request.tags() != null ? request.tags().trim() : null);
        article.setSourceUrl(request.sourceUrl() != null ? request.sourceUrl().trim() : null);

        // Nếu có cập nhật trạng thái: tự động gán thời điểm xuất bản ở lần đầu chuyển sang "published"
        if (StringUtils.hasText(request.status())) {
            String newStatus = request.status().trim().toLowerCase();
            if ("published".equalsIgnoreCase(newStatus) && article.getPublishedAt() == null) {
                article.setPublishedAt(Instant.now());
            }
            article.setArticleStatus(newStatus);
        }

        KnowledgeArticle saved = knowledgeArticleRepository.save(article);
        return knowledgeArticleMapper.toDTO(saved);
    }

    /**
     * Thay đổi nhanh trạng thái xuất bản của bài viết (ví dụ: {@code draft}, {@code published}, {@code archived}).
     *
     * @param adminUserId mã ID quản trị viên thực hiện thao tác
     * @param id          mã định danh bài viết
     * @param request     yêu cầu chứa trạng thái mới
     * @return {@link KnowledgeArticleRespDTO} sau khi đổi trạng thái
     * @throws ResourceNotFoundException nếu không tìm thấy bài viết
     */
    @Override
    public KnowledgeArticleRespDTO updateArticleStatus(Integer adminUserId, Integer id, UpdateKnowledgeStatusReqDTO request) {
        KnowledgeArticle article = knowledgeArticleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id));

        String newStatus = request.status().trim().toLowerCase();
        // Ghi nhận thời điểm xuất bản nếu bài viết lần đầu được chuyển sang trạng thái "published"
        if ("published".equalsIgnoreCase(newStatus) && article.getPublishedAt() == null) {
            article.setPublishedAt(Instant.now());
        }
        article.setArticleStatus(newStatus);

        KnowledgeArticle saved = knowledgeArticleRepository.save(article);
        return knowledgeArticleMapper.toDTO(saved);
    }

    /**
     * Xóa vĩnh viễn một bài viết tri thức khỏi cơ sở dữ liệu theo ID.
     *
     * @param adminUserId mã ID quản trị viên thực hiện xóa
     * @param id          mã định danh bài viết cần xóa
     * @throws ResourceNotFoundException nếu không tìm thấy bài viết
     */
    @Override
    public void deleteArticle(Integer adminUserId, Integer id) {
        KnowledgeArticle article = knowledgeArticleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id));
        knowledgeArticleRepository.delete(article);
    }

    /**
     * Sinh đường dẫn thân thiện (slug) đảm bảo không trùng lặp trong bảng {@code knowledge_articles}.
     * <p>
     * Ưu tiên dùng {@code customSlug} nếu người dùng nhập; ngược lại chuyển đổi từ {@code title}.
     * Nếu slug tạo ra đã tồn tại, tự động nối hậu tố số tăng dần ({@code -1}, {@code -2}, ...) cho đến khi duy nhất.
     *
     * @param title      tiêu đề bài viết
     * @param customSlug slug tùy chỉnh do Admin nhập (tùy chọn)
     * @param excludeId  ID bài viết cần loại trừ khi kiểm tra trùng (dùng lúc cập nhật, {@code null} khi tạo mới)
     * @return chuỗi slug duy nhất hợp lệ
     */
    private String generateUniqueSlug(String title, String customSlug, Integer excludeId) {
        // Ưu tiên chuỗi customSlug nếu có, nếu không thì dùng tiêu đề bài viết làm gốc
        String base = StringUtils.hasText(customSlug) ? customSlug.trim() : title;
        String slug = toSlug(base);
        // Phòng trường hợp tiêu đề chỉ chứa ký tự đặc biệt khiến slug rỗng -> sinh slug mặc định theo timestamp
        if (slug.isBlank()) {
            slug = "bai-viet-" + System.currentTimeMillis();
        }

        // Lặp kiểm tra trùng và gắn hậu tố -1, -2... cho đến khi tìm được slug chưa được sử dụng
        String finalSlug = slug;
        int counter = 1;
        while (isSlugExists(finalSlug, excludeId)) {
            finalSlug = slug + "-" + counter;
            counter++;
        }
        return finalSlug;
    }

    /**
     * Kiểm tra xem một slug đã tồn tại trong cơ sở dữ liệu hay chưa.
     *
     * @param slug      chuỗi slug cần kiểm tra
     * @param excludeId ID bài viết cần bỏ qua (khi cập nhật), hoặc {@code null} (khi tạo mới)
     * @return {@code true} nếu slug đã bị bài viết khác sử dụng
     */
    private boolean isSlugExists(String slug, Integer excludeId) {
        if (excludeId == null) {
            return knowledgeArticleRepository.existsBySlug(slug);
        }
        return knowledgeArticleRepository.existsBySlugAndIdNot(slug, excludeId);
    }

    /**
     * Chuyển đổi chuỗi tiếng Việt có dấu thành chuỗi URL slug chuẩn ASCII (chữ thường, ngăn cách bằng dấu gạch ngang).
     *
     * @param input chuỗi văn bản đầu vào
     * @return chuỗi slug đã chuẩn hóa, hoặc chuỗi rỗng nếu đầu vào rỗng/{@code null}
     */
    private String toSlug(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        // Tách ký tự và dấu thanh tiếng Việt bằng chuẩn Unicode NFD
        String normalized = Normalizer.normalize(input.trim().toLowerCase(), Normalizer.Form.NFD);
        // Xóa toàn bộ dấu kết hợp (diacritical marks) và chuyển riêng ký tự 'đ'/'Đ' thành 'd'
        Pattern pattern = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
        String noAccent = pattern.matcher(normalized).replaceAll("")
                .replace('đ', 'd')
                .replace('Đ', 'd');
        // Loại bỏ ký tự đặc biệt ngoài chữ/số/khoảng trắng/gạch ngang, chuyển khoảng trắng thành '-' và gộp nhiều '-' liên tiếp
        String slug = noAccent.replaceAll("[^a-z0-9\\s-]", "").replaceAll("\\s+", "-").replaceAll("-+", "-");
        // Cắt bỏ dấu '-' dư ở đầu và cuối chuỗi
        return slug.replaceAll("^-|-$", "");
    }
}

