package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.water.CreateWaterReqDTO;
import com.mycropdiary.api.dto.water.UpdateWaterReqDTO;
import com.mycropdiary.api.dto.water.WaterAssessmentRespDTO;
import com.mycropdiary.api.dto.water.WaterSourceReqDTO;
import com.mycropdiary.api.dto.water.WaterSourceRespDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.WaterAssessment;
import com.mycropdiary.api.entity.WaterSource;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.WaterAssessmentRepository;
import com.mycropdiary.api.repository.WaterSourceRepository;
import com.mycropdiary.api.service.WaterAssessmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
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
    /** Repository tra cứu thông tin trang trại khi thao tác trực tiếp trên WaterSource. */
    private final FarmRepository farmRepository;

    /**
     * Constructor rút gọn giữ tương thích với unit test hiện hữu.
     */
    public WaterAssessmentServiceImpl(WaterAssessmentRepository waterRepository,
                                     WaterSourceRepository waterSourceRepository,
                                     FarmMemberRepository farmMemberRepository,
                                     FarmAccessGuard accessGuard) {
        this(waterRepository, waterSourceRepository, farmMemberRepository, accessGuard, null);
    }

    /**
     * Khởi tạo WaterAssessmentServiceImpl qua Constructor Injection đầy đủ.
     */
    @Autowired
    public WaterAssessmentServiceImpl(WaterAssessmentRepository waterRepository,
                                     WaterSourceRepository waterSourceRepository,
                                     FarmMemberRepository farmMemberRepository,
                                     FarmAccessGuard accessGuard,
                                     FarmRepository farmRepository) {
        this.waterRepository = waterRepository;
        this.waterSourceRepository = waterSourceRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
        this.farmRepository = farmRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public List<WaterSourceRespDTO> getFarmWaterSources(Integer currentUserId, Integer farmId) {
        accessGuard.requireFarmAccess(currentUserId, farmId);
        return waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farmId).stream()
                .map(ws -> WaterSourceRespDTO.fromEntity(ws, waterRepository.countByWaterSourceId(ws.getId())))
                .toList();
    }

    @Override
    public WaterSourceRespDTO createWaterSource(Integer currentUserId, Integer farmId, WaterSourceReqDTO request) {
        accessGuard.requireFarmAccess(currentUserId, farmId);
        Farm farm = farmRepository != null
                ? farmRepository.findById(farmId).orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId))
                : null;
        if (farm == null) {
            throw new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId);
        }

        String trimmedName = request.sourceName() != null ? request.sourceName().trim() : "";
        if (trimmedName.isEmpty()) {
            throw new BadRequestException("Tên nguồn nước không được để trống.");
        }

        List<WaterSource> existing = waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farmId);
        boolean duplicated = existing.stream()
                .anyMatch(ws -> ws.getSourceName() != null && ws.getSourceName().trim().equalsIgnoreCase(trimmedName));
        if (duplicated) {
            throw new BadRequestException("Nguồn nước '" + trimmedName + "' đã tồn tại trong trang trại.");
        }

        String sourceType = request.sourceType() != null && !request.sourceType().isBlank()
                ? request.sourceType().trim() : "Nước ngầm";
        String desc = request.description() != null && !request.description().isBlank()
                ? request.description().trim() : null;
        String img = request.imageUrl() != null && !request.imageUrl().isBlank()
                ? request.imageUrl().trim() : null;

        WaterSource saved = waterSourceRepository.save(new WaterSource(farm, trimmedName, sourceType, desc, img));
        return WaterSourceRespDTO.fromEntity(saved, 0L);
    }

    @Override
    public WaterSourceRespDTO updateWaterSource(Integer currentUserId, Integer waterSourceId, WaterSourceReqDTO request) {
        WaterSource entity = waterSourceRepository.findById(waterSourceId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguồn nước ID: " + waterSourceId));
        Integer farmId = entity.getFarm().getId();
        accessGuard.requireFarmAccess(currentUserId, farmId);

        String trimmedName = request.sourceName() != null ? request.sourceName().trim() : "";
        if (trimmedName.isEmpty()) {
            throw new BadRequestException("Tên nguồn nước không được để trống.");
        }

        List<WaterSource> existing = waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farmId);
        boolean duplicated = existing.stream()
                .anyMatch(ws -> !ws.getId().equals(waterSourceId)
                        && ws.getSourceName() != null
                        && ws.getSourceName().trim().equalsIgnoreCase(trimmedName));
        if (duplicated) {
            throw new BadRequestException("Nguồn nước '" + trimmedName + "' đã tồn tại trong trang trại.");
        }

        entity.setSourceName(trimmedName);
        if (request.sourceType() != null) {
            entity.setSourceType(request.sourceType().trim());
        }
        if (request.description() != null) {
            entity.setDescription(request.description().trim());
        }
        if (request.imageUrl() != null) {
            entity.setImageUrl(request.imageUrl().trim());
        }

        WaterSource saved = waterSourceRepository.save(entity);
        return WaterSourceRespDTO.fromEntity(saved, waterRepository.countByWaterSourceId(saved.getId()));
    }

    @Override
    public void deleteWaterSource(Integer currentUserId, Integer waterSourceId) {
        WaterSource entity = waterSourceRepository.findById(waterSourceId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguồn nước ID: " + waterSourceId));
        accessGuard.requireFarmOwner(currentUserId, entity.getFarm().getId());

        long linkedCount = waterRepository.countByWaterSourceId(waterSourceId);
        if (linkedCount > 0) {
            throw new BadRequestException("Không thể xóa nguồn nước đang có " + linkedCount + " phiếu đánh giá gắn liền.");
        }
        waterSourceRepository.delete(entity);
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

        // Bước 3: Xác định nguồn nước (WaterSource) theo tên nhập vào, ID chỉ định hoặc fallback mặc định của trang trại
        WaterSource waterSource = resolveOrCreateWaterSource(
                farm,
                request.waterSourceId(),
                request.waterSourceName(),
                request.waterSourceType(),
                true
        );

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
        // Cập nhật lại nguồn nước liên kết theo tên mới (ưu tiên nếu có nhập) hoặc theo waterSourceId
        Farm farm = entity.getBlock() != null && entity.getBlock().getZone() != null
                ? entity.getBlock().getZone().getFarm()
                : (entity.getWaterSource() != null ? entity.getWaterSource().getFarm() : null);
        if (farm != null && ((request.waterSourceName() != null && !request.waterSourceName().isBlank()) || request.waterSourceId() != null)) {
            WaterSource resolvedSource = resolveOrCreateWaterSource(
                    farm,
                    request.waterSourceId(),
                    request.waterSourceName(),
                    request.waterSourceType(),
                    false
            );
            if (resolvedSource != null) {
                entity.setWaterSource(resolvedSource);
            }
        }

        // Bước 3: Lưu bản ghi đã cập nhật và trả về DTO
        WaterAssessment saved = waterRepository.save(entity);
        return WaterAssessmentRespDTO.fromEntity(saved);
    }

    /**
     * Xác định hoặc tự động tạo mới nguồn nước (WaterSource) trong phạm vi trang trại.
     * Ưu tiên khớp/tạo mới theo {@code waterSourceName} khi người dùng nhập tên nguồn nước,
     * tránh ghi đè bằng nguồn nước đầu tiên có sẵn của trang trại.
     */
    private WaterSource resolveOrCreateWaterSource(
            Farm farm,
            Integer waterSourceId,
            String waterSourceName,
            String waterSourceType,
            boolean fallbackToDefault
    ) {
        String trimmedName = (waterSourceName != null && !waterSourceName.isBlank()) ? waterSourceName.trim() : null;
        String trimmedType = (waterSourceType != null && !waterSourceType.isBlank()) ? waterSourceType.trim() : null;

        // 1. Nếu client gửi tên nguồn nước -> tìm trùng tên trong farm, chưa có thì tạo mới
        if (trimmedName != null) {
            List<WaterSource> farmSources = waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farm.getId());
            for (WaterSource existing : farmSources) {
                if (existing.getSourceName() != null && existing.getSourceName().trim().equalsIgnoreCase(trimmedName)) {
                    if (trimmedType != null && (existing.getSourceType() == null || existing.getSourceType().isBlank())) {
                        existing.setSourceType(trimmedType);
                        return waterSourceRepository.save(existing);
                    }
                    return existing;
                }
            }
            String effectiveType = trimmedType != null ? trimmedType : "Giếng khoan & Hồ lắng";
            return waterSourceRepository.save(
                    new WaterSource(farm, trimmedName, effectiveType, "Nguồn nước cấp hệ thống tưới", null)
            );
        }

        // 2. Nếu không gửi tên nhưng có waterSourceId -> tìm theo ID
        if (waterSourceId != null) {
            WaterSource byId = waterSourceRepository.findById(waterSourceId).orElse(null);
            if (byId != null) {
                return byId;
            }
        }

        if (!fallbackToDefault) {
            return null;
        }

        // 3. Fallback mặc định khi tạo mới mà không truyền cả tên lẫn ID
        List<WaterSource> farmSources = waterSourceRepository.findByFarmIdOrderBySourceNameAsc(farm.getId());
        if (!farmSources.isEmpty()) {
            return farmSources.get(0);
        }
        String effectiveType = trimmedType != null ? trimmedType : "Giếng khoan & Hồ lắng";
        return waterSourceRepository.save(
                new WaterSource(farm, "Nguồn nước chính trang trại", effectiveType, "Nguồn nước cấp hệ thống tưới", null)
        );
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

