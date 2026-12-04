package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.vietgap.ConductAssessmentReqDTO;
import com.mycropdiary.api.dto.vietgap.InternalAssessmentItemReqDTO;
import com.mycropdiary.api.dto.vietgap.InternalAssessmentItemRespDTO;
import com.mycropdiary.api.dto.vietgap.AssessmentRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.entity.cultivation.AssessmentCriterion;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.cultivation.InternalAssessment;
import com.mycropdiary.api.entity.cultivation.InternalAssessmentItem;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.repository.cultivation.AssessmentCriterionRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.cultivation.InternalAssessmentItemRepository;
import com.mycropdiary.api.repository.cultivation.InternalAssessmentRepository;
import com.mycropdiary.api.service.cultivation.InternalAssessmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Lớp triển khai nghiệp vụ đánh giá nội bộ (Internal Audit) theo tiêu chuẩn VietGAP cho trang trại.
 * <p>
 * Cho phép ghi nhận các đợt tự đánh giá nội bộ gắn với trang trại, mùa vụ hoặc phân khu cụ thể,
 * chấm điểm từng tiêu chí đánh giá (kèm minh chứng hình ảnh và ghi chú), đồng thời tra cứu lịch sử
 * và chi tiết các đợt đánh giá đã thực hiện.
 */
@Service
@Transactional
public class InternalAssessmentServiceImpl implements InternalAssessmentService {

    /** Repository thao tác với bảng đợt đánh giá nội bộ ({@link InternalAssessment}). */
    private final InternalAssessmentRepository assessmentRepository;
    /** Repository thao tác với các mục chấm điểm chi tiết ({@link InternalAssessmentItem}). */
    private final InternalAssessmentItemRepository itemRepository;
    /** Repository truy vấn danh mục tiêu chí đánh giá ({@link AssessmentCriterion}). */
    private final AssessmentCriterionRepository criterionRepository;
    /** Repository truy vấn thông tin trang trại ({@link Farm}). */
    private final FarmRepository farmRepository;
    /** Repository truy vấn thông tin mùa vụ ({@link CropSeason}). */
    private final CropSeasonRepository cropSeasonRepository;
    /** Repository truy vấn thông tin phân khu canh tác ({@link Zone}). */
    private final ZoneRepository zoneRepository;
    /** Repository truy vấn thông tin thành viên trang trại ({@link FarmMember}) để xác định người đánh giá. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập trang trại của người dùng hiện tại. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo {@link InternalAssessmentServiceImpl} với các dependency cần thiết.
     *
     * @param assessmentRepository repository quản lý đợt đánh giá nội bộ
     * @param itemRepository       repository quản lý các mục điểm chi tiết trong đợt đánh giá
     * @param criterionRepository  repository quản lý tiêu chí đánh giá
     * @param farmRepository       repository quản lý trang trại
     * @param cropSeasonRepository repository quản lý mùa vụ
     * @param zoneRepository       repository quản lý phân khu
     * @param farmMemberRepository repository quản lý thành viên trang trại
     * @param accessGuard          bộ kiểm tra phân quyền truy cập trang trại
     */
    public InternalAssessmentServiceImpl(InternalAssessmentRepository assessmentRepository,
                                         InternalAssessmentItemRepository itemRepository,
                                         AssessmentCriterionRepository criterionRepository,
                                         FarmRepository farmRepository,
                                         CropSeasonRepository cropSeasonRepository,
                                         ZoneRepository zoneRepository,
                                         FarmMemberRepository farmMemberRepository,
                                         FarmAccessGuard accessGuard) {
        this.assessmentRepository = assessmentRepository;
        this.itemRepository = itemRepository;
        this.criterionRepository = criterionRepository;
        this.farmRepository = farmRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.zoneRepository = zoneRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Thực hiện và lưu một đợt đánh giá nội bộ (Internal Audit) mới cho trang trại.
     * <p>
     * Quy trình gồm: xác thực quyền truy cập, kiểm tra hợp lệ trang trại/mùa vụ/phân khu,
     * lưu thông tin chung của đợt đánh giá, sau đó kiểm tra và lưu điểm từng tiêu chí
     * (đảm bảo tiêu chí thuộc đúng trang trại và điểm chấm không vượt quá điểm tối đa).
     *
     * @param currentUserId ID người dùng hiện tại thực hiện đánh giá
     * @param farmId        ID trang trại được đánh giá
     * @param request       dữ liệu đợt đánh giá và danh sách điểm chi tiết theo từng tiêu chí
     * @return kết quả đợt đánh giá nội bộ kèm danh sách mục chấm điểm dưới dạng {@link AssessmentRespDTO}
     * @throws ResourceNotFoundException nếu trang trại, mùa vụ, phân khu hoặc tiêu chí không tồn tại
     * @throws BadRequestException       nếu mùa vụ/phân khu/tiêu chí không thuộc trang trại hoặc điểm vượt mức tối đa
     */
    @Override
    public AssessmentRespDTO conductInternalAssessment(Integer currentUserId, Integer farmId, ConductAssessmentReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập trang trại của người dùng hiện tại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Tìm trang trại theo ID
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId));

        // Bước 3: Kiểm tra mùa vụ (nếu có truyền) tồn tại và thuộc đúng trang trại
        CropSeason season = null;
        if (request.cropSeasonId() != null) {
            season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mùa vụ ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này");
            }
        }

        // Bước 4: Kiểm tra phân khu (nếu có truyền) tồn tại và thuộc đúng trang trại
        Zone zone = null;
        if (request.zoneId() != null) {
            zone = zoneRepository.findById(request.zoneId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phân khu ID: " + request.zoneId()));
            if (!zone.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Phân khu không thuộc trang trại này");
            }
        }

        // Bước 5: Xác định thành viên đánh giá (đang ở trạng thái active trong trang trại)
        FarmMember assessor = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active")
                .orElse(null);

        // Bước 6: Khởi tạo và lưu bản ghi tổng quan đợt đánh giá nội bộ
        InternalAssessment assessment = new InternalAssessment(
                farm,
                season,
                zone,
                assessor,
                request.assessmentTitle().trim(),
                request.assessedAt() != null ? request.assessedAt() : Instant.now(),
                request.notes() != null ? request.notes().trim() : null,
                request.evidenceImageUrl() != null ? request.evidenceImageUrl().trim() : null
        );

        InternalAssessment savedAssessment = assessmentRepository.save(assessment);

        // Bước 7: Duyệt từng mục tiêu chí được chấm điểm, kiểm tra hợp lệ và lưu vào cơ sở dữ liệu
        List<InternalAssessmentItemRespDTO> itemResps = new ArrayList<>();
        for (InternalAssessmentItemReqDTO itemReq : request.items()) {
            // Tìm tiêu chí đánh giá theo ID
            AssessmentCriterion criterion = criterionRepository.findById(itemReq.assessmentCriterionId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tiêu chí đánh giá ID: " + itemReq.assessmentCriterionId()));

            // Đảm bảo tiêu chí thuộc về đúng trang trại đang đánh giá
            if (!criterion.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Tiêu chí '" + criterion.getCriterionName() + "' không thuộc trang trại này");
            }

            // Kiểm tra điểm số nhập vào không được vượt quá điểm tối đa (maxScore) của tiêu chí
            if (itemReq.score().compareTo(criterion.getMaxScore()) > 0) {
                throw new BadRequestException("Điểm số (" + itemReq.score() + ") cho tiêu chí '"
                        + criterion.getCriterionName() + "' vượt quá điểm tối đa (" + criterion.getMaxScore() + ")");
            }

            // Tạo và lưu mục chấm điểm chi tiết cho tiêu chí
            InternalAssessmentItem item = new InternalAssessmentItem(
                    savedAssessment,
                    criterion,
                    itemReq.score(),
                    itemReq.resultNotes() != null ? itemReq.resultNotes().trim() : null,
                    itemReq.evidenceImageUrl() != null ? itemReq.evidenceImageUrl().trim() : null
            );
            InternalAssessmentItem savedItem = itemRepository.save(item);
            itemResps.add(InternalAssessmentItemRespDTO.fromEntity(savedItem));
        }

        // Bước 8: Trả về DTO tổng hợp đợt đánh giá cùng danh sách mục chấm điểm
        return AssessmentRespDTO.fromEntity(savedAssessment, itemResps);
    }

    /**
     * Lấy lịch sử các đợt đánh giá nội bộ của trang trại, có thể lọc tùy chọn theo mùa vụ và phân khu.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param cropSeasonId  ID mùa vụ cần lọc (có thể {@code null} để lấy tất cả mùa vụ)
     * @param zoneId        ID phân khu cần lọc (có thể {@code null} để lấy tất cả phân khu)
     * @return danh sách {@link AssessmentRespDTO} kèm các mục chấm điểm tương ứng
     */
    @Override
    @Transactional(readOnly = true)
    public List<AssessmentRespDTO> getInternalAssessmentHistory(Integer currentUserId, Integer farmId, Integer cropSeasonId, Integer zoneId) {
        // Kiểm tra quyền truy cập trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Truy vấn danh sách đợt đánh giá theo trang trại và bộ lọc tùy chọn
        List<InternalAssessment> assessments = assessmentRepository.findAssessmentsByFarm(farmId, cropSeasonId, zoneId);

        // Với mỗi đợt đánh giá, nạp kèm danh sách mục chấm điểm chi tiết và chuyển sang DTO
        return assessments.stream().map(assessment -> {
            List<InternalAssessmentItem> items = itemRepository.findByInternalAssessmentIdWithCriterion(assessment.getId());
            List<InternalAssessmentItemRespDTO> itemResps = items.stream().map(InternalAssessmentItemRespDTO::fromEntity).toList();
            return AssessmentRespDTO.fromEntity(assessment, itemResps);
        }).toList();
    }

    /**
     * Lấy thông tin chi tiết của một đợt đánh giá nội bộ cụ thể cùng toàn bộ các mục tiêu chí đã chấm điểm.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param assessmentId  ID đợt đánh giá nội bộ cần xem
     * @return thông tin chi tiết đợt đánh giá dưới dạng {@link AssessmentRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy đợt đánh giá theo ID
     */
    @Override
    @Transactional(readOnly = true)
    public AssessmentRespDTO getInternalAssessmentDetails(Integer currentUserId, Integer assessmentId) {
        // Tìm đợt đánh giá kèm thông tin liên quan (trang trại, mùa vụ, phân khu, người đánh giá)
        InternalAssessment assessment = assessmentRepository.findByIdWithDetails(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đợt đánh giá nội bộ ID: " + assessmentId));

        // Kiểm tra người dùng có quyền truy cập vào trang trại sở hữu đợt đánh giá này
        accessGuard.requireFarmAccess(currentUserId, assessment.getFarm().getId());

        // Nạp danh sách các mục chấm điểm kèm thông tin tiêu chí và ánh xạ sang DTO
        List<InternalAssessmentItem> items = itemRepository.findByInternalAssessmentIdWithCriterion(assessmentId);
        List<InternalAssessmentItemRespDTO> itemResps = items.stream().map(InternalAssessmentItemRespDTO::fromEntity).toList();

        return AssessmentRespDTO.fromEntity(assessment, itemResps);
    }
}

