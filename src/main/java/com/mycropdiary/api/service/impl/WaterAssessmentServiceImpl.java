package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.water.CreateWaterReqDTO;
import com.mycropdiary.api.dto.water.UpdateWaterReqDTO;
import com.mycropdiary.api.dto.water.WaterAssessmentRespDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.WaterAssessment;
import com.mycropdiary.api.entity.WaterSource;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.WaterAssessmentRepository;
import com.mycropdiary.api.repository.WaterSourceRepository;
import com.mycropdiary.api.service.WaterAssessmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý Đánh giá chất lượng nguồn nước tưới (WaterAssessment).
 * Hỗ trợ ghi nhận chỉ số pH, nhiệt độ, trạng thái đạt chuẩn, phiếu xét nghiệm phòng lab,
 * tự động liên kết hoặc khởi tạo nguồn nước mặc định của trang trại, và kiểm soát phân quyền truy cập/xóa theo chuẩn VietGAP.
 */
@Service
@Transactional
public class WaterAssessmentServiceImpl implements WaterAssessmentService {

    /** Repository thao tác dữ liệu bảng đánh giá nguồn nước (WaterAssessment). */
    private final WaterAssessmentRepository waterRepository;
    /** Repository quản lý danh mục nguồn nước (WaterSource) của trang trại. */
    private final WaterSourceRepository waterSourceRepository;
    /** Repository truy vấn hồ sơ thành viên trang trại để lưu vết người đánh giá. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập Farm/Block theo vai trò người dùng. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo WaterAssessmentServiceImpl qua Constructor Injection.
     */
    public WaterAssessmentServiceImpl(WaterAssessmentRepository waterRepository,
                                     WaterSourceRepository waterSourceRepository,
                                     FarmMemberRepository farmMemberRepository,
                                     FarmAccessGuard accessGuard) {
        this.waterRepository = waterRepository;
        this.waterSourceRepository = waterSourceRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo mới một bản ghi đánh giá chất lượng nước tưới cho lô đất chỉ định.
     * Tự động xử lý nguồn nước theo 3 mức fallback để không làm gián đoạn luồng ghi nhận nhật ký.
     */
    @Override
    public WaterAssessmentRespDTO createWaterAssessment(Integer currentUserId, Integer blockId, CreateWaterReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập lô đất và lấy trang trại chủ quản
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);
        Farm farm = block.getZone().getFarm();

        // Bước 2: Kiểm tra độ pH nước nằm trong thang đo hóa học hợp lệ (0.0 - 14.0)
        if (request.waterPh() != null && (request.waterPh().compareTo(BigDecimal.ZERO) < 0 || request.waterPh().compareTo(BigDecimal.valueOf(14.0)) > 0)) {
            throw new BadRequestException("Độ pH nước phải nằm trong khoảng từ 0.0 đến 14.0.");
        }

        // Bước 3: Xác định nguồn nước (WaterSource) gắn với bản ghi đánh giá theo cơ chế 3 tầng fallback
        WaterSource waterSource = null;
        if (request.waterSourceId() != null) {
            // Tầng 1: Ưu tiên dùng nguồn nước theo ID client chỉ định
            waterSource = waterSourceRepository.findById(request.waterSourceId()).orElse(null);
        }
        if (waterSource == null) {
            List<WaterSource> farmSources = waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farm.getId());
            if (!farmSources.isEmpty()) {
                // Tầng 2: Nếu không truyền hoặc không tìm thấy ID -> dùng nguồn nước đầu tiên hiện có của trang trại
                waterSource = farmSources.get(0);
            } else {
                // Tầng 3: Nếu trang trại chưa khai báo nguồn nước nào -> tự động tạo mới nguồn nước mặc định
                String sourceName = request.waterSourceName() != null && !request.waterSourceName().isBlank()
                        ? request.waterSourceName().trim() : "Nguồn nước chính trang trại";
                String sourceType = request.waterSourceType() != null && !request.waterSourceType().isBlank()
                        ? request.waterSourceType().trim() : "Giếng khoan & Hồ lắng";
                waterSource = waterSourceRepository.save(new WaterSource(farm, sourceName, sourceType, "Nguồn nước cấp hệ thống tưới", null));
            }
        }

        // Bước 4: Tìm hồ sơ thành viên đang hoạt động làm người đánh giá (có thể null nếu thao tác bởi System Admin)
        FarmMember assessor = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farm.getId(), currentUserId, "active")
                .orElse(null);

        // Bước 5: Khởi tạo entity WaterAssessment (mặc định trạng thái "DAT_CHUAN" và thời điểm hiện tại nếu không truyền)
        WaterAssessment assessment = new WaterAssessment(
                waterSource,
                block,
                assessor,
                request.waterPh(),
                request.temperatureC(),
                request.qualityStatus() != null ? request.qualityStatus().trim() : "DAT_CHUAN",
                request.notes() != null ? request.notes().trim() : null,
                request.imageUrl(),
                request.assessedAt() != null ? request.assessedAt() : Instant.now()
        );
        // Gắn đường dẫn báo cáo xét nghiệm phòng lab (nếu có)
        assessment.setLabTestReportUrl(request.labTestReportUrl());

        // Bước 6: Lưu xuống DB và trả về DTO phản hồi
        WaterAssessment saved = waterRepository.save(assessment);
        return WaterAssessmentRespDTO.fromEntity(saved);
    }

    /**
     * Lấy lịch sử đánh giá nguồn nước của một lô đất, sắp xếp mới nhất trước.
     */
    @Override
    @Transactional(readOnly = true)
    public List<WaterAssessmentRespDTO> getWaterAssessmentHistory(Integer currentUserId, Integer blockId) {
        // Kiểm tra quyền truy cập lô đất trước khi truy xuất dữ liệu
        accessGuard.requireBlockAccess(currentUserId, blockId);
        List<WaterAssessment> list = waterRepository.findByBlockIdOrderByAssessedAtDesc(blockId);
        return list.stream().map(WaterAssessmentRespDTO::fromEntity).toList();
    }

    /**
     * Lấy toàn bộ lịch sử đánh giá nguồn nước của một trang trại.
     */
    @Override
    @Transactional(readOnly = true)
    public List<WaterAssessmentRespDTO> getFarmWaterAssessmentHistory(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập trang trại trước khi tổng hợp lịch sử
        accessGuard.requireFarmAccess(currentUserId, farmId);
        List<WaterAssessment> list = waterRepository.findByFarmIdOrderByAssessedAtDesc(farmId);
        return list.stream().map(WaterAssessmentRespDTO::fromEntity).toList();
    }

    /**
     * Xem chi tiết một kết quả đánh giá nguồn nước theo ID.
     */
    @Override
    @Transactional(readOnly = true)
    public WaterAssessmentRespDTO getWaterAssessmentDetails(Integer currentUserId, Integer assessmentId) {
        // Tìm bản ghi đánh giá theo ID
        WaterAssessment entity = waterRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá nguồn nước ID: " + assessmentId));
        // Kiểm tra quyền truy cập: ưu tiên theo lô đất gắn liền, fallback theo trang trại của nguồn nước nếu đánh giá ở cấp Farm
        if (entity.getBlock() != null) {
            accessGuard.requireBlockAccess(currentUserId, entity.getBlock().getId());
        } else if (entity.getWaterSource() != null) {
            accessGuard.requireFarmAccess(currentUserId, entity.getWaterSource().getFarm().getId());
        }
        return WaterAssessmentRespDTO.fromEntity(entity);
    }

    /**
     * Cập nhật một phần (partial update) thông tin kết quả đánh giá nguồn nước.
     */
    @Override
    public WaterAssessmentRespDTO updateWaterAssessment(Integer currentUserId, Integer assessmentId, UpdateWaterReqDTO request) {
        // Bước 1: Tìm bản ghi hiện có và xác thực quyền truy cập theo lô đất hoặc theo trang trại của nguồn nước
        WaterAssessment entity = waterRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá nguồn nước ID: " + assessmentId));
        if (entity.getBlock() != null) {
            accessGuard.requireBlockAccess(currentUserId, entity.getBlock().getId());
        } else if (entity.getWaterSource() != null) {
            accessGuard.requireFarmAccess(currentUserId, entity.getWaterSource().getFarm().getId());
        }

        // Bước 2: Cập nhật từng trường có giá trị trong request (kiểm tra lại thang pH 0.0 - 14.0 nếu có thay đổi)
        if (request.waterPh() != null) {
            if (request.waterPh().compareTo(BigDecimal.ZERO) < 0 || request.waterPh().compareTo(BigDecimal.valueOf(14.0)) > 0) {
                throw new BadRequestException("Độ pH nước phải nằm trong khoảng từ 0.0 đến 14.0.");
            }
            entity.setWaterPh(request.waterPh());
        }
        if (request.temperatureC() != null) {
            entity.setTemperatureC(request.temperatureC());
        }
        if (request.qualityStatus() != null) {
            entity.setQualityStatus(request.qualityStatus().trim());
        }
        if (request.notes() != null) {
            entity.setNotes(request.notes().trim());
        }
        if (request.imageUrl() != null) {
            entity.setImageUrl(request.imageUrl());
        }
        if (request.labTestReportUrl() != null) {
            entity.setLabTestReportUrl(request.labTestReportUrl());
        }
        if (request.assessedAt() != null) {
            entity.setAssessedAt(request.assessedAt());
        }
        // Cập nhật lại nguồn nước liên kết nếu waterSourceId được truyền lên và tồn tại trong DB
        if (request.waterSourceId() != null) {
            waterSourceRepository.findById(request.waterSourceId()).ifPresent(entity::setWaterSource);
        }

        // Bước 3: Lưu bản ghi đã cập nhật và trả về DTO
        WaterAssessment saved = waterRepository.save(entity);
        return WaterAssessmentRespDTO.fromEntity(saved);
    }

    /**
     * Xóa một kết quả đánh giá nguồn nước.
     * Chỉ chủ trang trại (Farm Owner / Admin) được quyền xóa để bảo toàn hồ sơ chất lượng nước VietGAP.
     */
    @Override
    public void deleteWaterAssessment(Integer currentUserId, Integer assessmentId) {
        // Bước 1: Tìm bản ghi cần xóa
        WaterAssessment entity = waterRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá nguồn nước ID: " + assessmentId));
        // Bước 2: Xác định ID trang trại chủ quản (ưu tiên lấy qua WaterSource, fallback qua chuỗi Block -> Zone -> Farm)
        Integer farmId = entity.getWaterSource() != null && entity.getWaterSource().getFarm() != null
                ? entity.getWaterSource().getFarm().getId()
                : (entity.getBlock() != null ? entity.getBlock().getZone().getFarm().getId() : null);

        // Bước 3: Yêu cầu quyền chủ trang trại trước khi xóa bản ghi
        if (farmId != null) {
            accessGuard.requireFarmOwner(currentUserId, farmId);
        }
        waterRepository.delete(entity);
    }
}

