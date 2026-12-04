package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.knowledge.KnowledgeArticleRespDTO;
import com.mycropdiary.api.entity.knowledge.KnowledgeArticle;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.KnowledgeArticleMapper;
import com.mycropdiary.api.repository.knowledge.KnowledgeArticleRepository;
import com.mycropdiary.api.service.KnowledgeArticleService;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Lớp hiện thực hóa dịch vụ xử lý nghiệp vụ đọc và tìm kiếm Bài viết Kiến thức Nông nghiệp công khai (Public).
 * <p>
 * Chỉ hiển thị các bài viết đã xuất bản ({@code articleStatus = "published"}), hỗ trợ lọc theo danh mục,
 * tìm kiếm từ khóa, sắp xếp theo thời gian hoặc mức độ phổ biến, và tự động tăng lượt xem khi xem chi tiết.
 */
@Service
@Transactional(readOnly = true)
public class KnowledgeArticleServiceImpl implements KnowledgeArticleService {

    /** Repository thao tác với bảng bài viết kiến thức nông nghiệp. */
    private final KnowledgeArticleRepository knowledgeArticleRepository;

    /** Mapper chuyển đổi thực thể {@link KnowledgeArticle} sang DTO phản hồi. */
    private final KnowledgeArticleMapper knowledgeArticleMapper;

    /**
     * Khởi tạo {@code KnowledgeArticleServiceImpl} với repository và mapper bài viết.
     *
     * @param knowledgeArticleRepository repository truy vấn và lưu bài viết kiến thức
     * @param knowledgeArticleMapper     mapper ánh xạ thực thể bài viết sang DTO
     */
    public KnowledgeArticleServiceImpl(KnowledgeArticleRepository knowledgeArticleRepository,
                                       KnowledgeArticleMapper knowledgeArticleMapper) {
        this.knowledgeArticleRepository = knowledgeArticleRepository;
        this.knowledgeArticleMapper = knowledgeArticleMapper;
    }

    /**
     * Lấy danh sách bài viết kiến thức công khai có phân trang với thứ tự sắp xếp mặc định là mới nhất ({@code "newest"}).
     *
     * @param page       chỉ số trang (bắt đầu từ 0)
     * @param size       số lượng bài viết trên mỗi trang
     * @param keyword    từ khóa tìm kiếm tùy chọn theo tiêu đề, tóm tắt hoặc thẻ tags
     * @param categoryId mã danh mục bài viết cần lọc (bỏ qua nếu rỗng hoặc {@code "all"})
     * @return kết quả phân trang chứa danh sách {@link KnowledgeArticleRespDTO}
     */
    @Override
    public PageResp<KnowledgeArticleRespDTO> getPublicArticles(int page, int size, String keyword, String categoryId) {
        // Ủy quyền sang phương thức đầy đủ với tiêu chí sắp xếp mặc định là mới nhất
        return getPublicArticles(page, size, keyword, categoryId, "newest");
    }

    /**
     * Lấy danh sách bài viết kiến thức công khai có hỗ trợ phân trang, lọc danh mục, tìm kiếm từ khóa và sắp xếp.
     *
     * @param page       chỉ số trang (bắt đầu từ 0)
     * @param size       số lượng bài viết trên mỗi trang
     * @param keyword    từ khóa tìm kiếm tương đối (không phân biệt hoa thường)
     * @param categoryId mã danh mục cần lọc (bỏ qua nếu rỗng hoặc {@code "all"})
     * @param sort       kiểu sắp xếp: {@code "popular"} (theo lượt xem giảm dần) hoặc mặc định (mới xuất bản nhất)
     * @return kết quả phân trang chứa danh sách {@link KnowledgeArticleRespDTO}
     */
    @Override
    public PageResp<KnowledgeArticleRespDTO> getPublicArticles(int page, int size, String keyword, String categoryId, String sort) {
        // Xác định tiêu chí sắp xếp: phổ biến nhất (viewCount giảm dần) hoặc mới nhất (publishedAt, createdAt giảm dần)
        Sort sortOrder;
        if ("popular".equalsIgnoreCase(sort)) {
            sortOrder = Sort.by(Sort.Direction.DESC, "viewCount").and(Sort.by(Sort.Direction.DESC, "publishedAt"));
        } else {
            sortOrder = Sort.by(Sort.Direction.DESC, "publishedAt", "createdAt");
        }

        // Tạo thông tin phân trang kèm thứ tự sắp xếp
        Pageable pageable = PageRequest.of(page, size, sortOrder);

        // Xây dựng câu điều kiện động (JPA Specification) để lọc bài viết công khai
        Specification<KnowledgeArticle> spec = (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();

            // 1. Trạng thái bài viết BẮT BUỘC là published
            predicates.add(criteriaBuilder.equal(criteriaBuilder.lower(root.get("articleStatus")), "published"));

            // 2. Lọc theo danh mục nếu được truyền và khác "all"
            if (StringUtils.hasText(categoryId) && !"all".equalsIgnoreCase(categoryId.trim())) {
                predicates.add(criteriaBuilder.equal(
                        criteriaBuilder.lower(root.get("category")),
                        categoryId.trim().toLowerCase()
                ));
            }

            // 3. Lọc theo từ khóa (tìm tương đối trong Tiêu đề, Tóm tắt hoặc Thẻ Tags)
            if (StringUtils.hasText(keyword)) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate titleLike = criteriaBuilder.like(criteriaBuilder.lower(root.get("title")), pattern);
                Predicate summaryLike = criteriaBuilder.like(criteriaBuilder.lower(root.get("summary")), pattern);
                Predicate tagsLike = criteriaBuilder.like(criteriaBuilder.lower(root.get("tags")), pattern);
                predicates.add(criteriaBuilder.or(titleLike, summaryLike, tagsLike));
            }

            return criteriaBuilder.and(predicates.toArray(new Predicate[0]));
        };

        // Thực thi truy vấn phân trang và ánh xạ từng bài viết sang DTO phản hồi
        Page<KnowledgeArticleRespDTO> dtoPage = knowledgeArticleRepository.findAll(spec, pageable)
                .map(knowledgeArticleMapper::toDTO);

        // Đóng gói kết quả phân trang theo định dạng chuẩn của API
        return PageResp.from(dtoPage);
    }

    /**
     * Lấy chi tiết một bài viết kiến thức công khai theo ID và tự động tăng lượt xem.
     * <p>
     * Ghi đè {@code @Transactional} (cho phép ghi) để lưu lại lượt xem mới vào cơ sở dữ liệu.
     *
     * @param id ID của bài viết kiến thức
     * @return thông tin chi tiết bài viết dưới dạng {@link KnowledgeArticleRespDTO}
     * @throws ResourceNotFoundException nếu bài viết không tồn tại hoặc chưa ở trạng thái {@code "published"}
     */
    @Override
    @Transactional
    public KnowledgeArticleRespDTO getPublicArticleById(Integer id) {
        // 1. Tìm bài viết theo ID; báo lỗi 404 nếu không tồn tại
        KnowledgeArticle article = knowledgeArticleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id));

        // 2. Chặn truy cập công khai đối với bài viết chưa xuất bản (nháp/ẩn) bằng cùng thông báo 404
        if (!"published".equalsIgnoreCase(article.getArticleStatus())) {
            throw new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với ID: " + id);
        }

        // 3. Tăng số lượt xem và lưu cập nhật xuống cơ sở dữ liệu
        article.incrementViewCount();
        knowledgeArticleRepository.save(article);

        // 4. Chuyển đổi sang DTO để trả về cho người đọc
        return knowledgeArticleMapper.toDTO(article);
    }

    /**
     * Lấy chi tiết một bài viết kiến thức công khai theo đường dẫn thân thiện (slug) và tự động tăng lượt xem.
     *
     * @param slug chuỗi định danh URL duy nhất của bài viết
     * @return thông tin chi tiết bài viết dưới dạng {@link KnowledgeArticleRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy bài viết đã xuất bản ứng với {@code slug}
     */
    @Override
    @Transactional
    public KnowledgeArticleRespDTO getPublicArticleBySlug(String slug) {
        // 1. Tìm bài viết theo slug kèm điều kiện trạng thái là published (không phân biệt hoa thường)
        KnowledgeArticle article = knowledgeArticleRepository.findBySlugAndArticleStatusIgnoreCase(slug, "published")
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bài viết kiến thức với đường dẫn: " + slug));

        // 2. Tăng số lượt xem và lưu cập nhật xuống cơ sở dữ liệu
        article.incrementViewCount();
        knowledgeArticleRepository.save(article);

        // 3. Chuyển đổi sang DTO để trả về cho người đọc
        return knowledgeArticleMapper.toDTO(article);
    }
}
