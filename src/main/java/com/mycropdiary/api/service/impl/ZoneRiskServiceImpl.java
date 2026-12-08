package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.risk.CreateZoneRiskReqDTO;
import com.mycropdiary.api.dto.risk.UpdateRiskControlReqDTO;
import com.mycropdiary.api.dto.risk.ZoneRiskRespDTO;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.entity.ZoneRiskAssessment;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.ZoneRiskAssessmentRepository;
import com.mycropdiary.api.service.ZoneRiskService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Service triển khai nghiệp vụ quản lý Đánh giá rủi ro phân khu (ZoneRiskAssessment).
 * Hỗ trợ ghi nhận rủi ro (thiên tai, sâu bệnh, ô nhiễm...), theo dõi lịch sử đánh giá theo phân khu/trang trại,
 * cập nhật biện pháp kiểm soát (mitigation plan) và bảo vệ quyền xóa hồ sơ rủi ro theo chuẩn VietGAP.
 */
@Service
@Transactional
public class ZoneRiskServiceImpl implements ZoneRiskService {
    /** Danh sách mức độ rủi ro hợp lệ mà hệ thống chấp nhận (chuẩn hóa chữ thường). */
    private static final Set<String> VALID_RISK_LEVELS = Set.of("low", "medium", "high", "critical");

    /** Repository thao tác dữ liệu bảng đánh giá rủi ro phân khu. */
    private final ZoneRiskAssessmentRepository riskRepository;
    /** Repository truy vấn thông tin thành viên trang trại để lưu vết người đánh giá (assessor). */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập Farm/Zone theo vai trò người dùng. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo ZoneRiskServiceImpl qua Constructor Injection.
     */
    public ZoneRiskServiceImpl(ZoneRiskAssessmentRepository riskRepository,
                               FarmMemberRepository farmMemberRepository,
                               FarmAccessGuard accessGuard) {
        this.riskRepository = riskRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Ghi nhận một bản ghi đánh giá rủi ro mới cho phân khu.
     */
    @Override
    public ZoneRiskRespDTO recordZoneRisk(Integer currentUserId, Integer zoneId, CreateZoneRiskReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập phân khu và lấy ID trang trại chủ quản
        Zone zone = accessGuard.requireZoneAccess(currentUserId, zoneId);
        Integer farmId = zone.getFarm().getId();

        // Bước 2: Chuẩn hóa và kiểm tra mức độ rủi ro cùng biện pháp giảm thiểu rủi ro (BR-58)
        String riskLevel = request.riskLevel().toLowerCase().trim();
        if (!VALID_RISK_LEVELS.contains(riskLevel)) {
            throw new BadRequestException("Mức độ rủi ro không hợp lệ. Chỉ chấp nhận: low, medium, high, critical.");
        }
        if (request.mitigationPlan() == null || request.mitigationPlan().isBlank()) {
            throw new BadRequestException("Biện pháp kiểm soát/giảm thiểu rủi ro không được để trống (BR-58).");
        }

        // Bước 3: Tìm hồ sơ thành viên đang hoạt động làm người đánh giá (có thể null nếu thao tác bởi System Admin)
        FarmMember assessor = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active")
                .orElse(null);

        // Bước 4: Khởi tạo entity đánh giá rủi ro (chuẩn hóa chuỗi đầu vào, mặc định thời điểm hiện tại nếu assessedAt null)
        ZoneRiskAssessment assessment = new ZoneRiskAssessment(
                zone,
                assessor,
                request.riskType().trim(),
                riskLevel,
                request.description() != null ? request.description().trim() : null,
                request.mitigationPlan() != null ? request.mitigationPlan().trim() : null,
                request.imageUrl(),
                request.assessedAt() != null ? request.assessedAt() : Instant.now()
        );

        // Bước 5: Lưu xuống DB và trả về DTO phản hồi
        ZoneRiskAssessment saved = riskRepository.save(assessment);
        return ZoneRiskRespDTO.fromEntity(saved);
    }

    /**
     * Lấy lịch sử đánh giá rủi ro của một phân khu, sắp xếp theo thời điểm đánh giá mới nhất trước.
     */
    @Override
    @Transactional(readOnly = true)
    public List<ZoneRiskRespDTO> getZoneRiskHistory(Integer currentUserId, Integer zoneId) {
        // Kiểm tra quyền truy cập phân khu trước khi truy xuất dữ liệu
        accessGuard.requireZoneAccess(currentUserId, zoneId);
        List<ZoneRiskAssessment> list = riskRepository.findByZoneIdOrderByAssessedAtDesc(zoneId);
        return list.stream().map(ZoneRiskRespDTO::fromEntity).toList();
    }

    /**
     * Lấy toàn bộ lịch sử đánh giá rủi ro của tất cả các phân khu thuộc một trang trại.
     */
    @Override
    @Transactional(readOnly = true)
    public List<ZoneRiskRespDTO> getFarmRiskHistory(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập trang trại trước khi truy xuất tổng hợp rủi ro
        accessGuard.requireFarmAccess(currentUserId, farmId);
        List<ZoneRiskAssessment> list = riskRepository.findByFarmIdOrderByAssessedAtDesc(farmId);
        return list.stream().map(ZoneRiskRespDTO::fromEntity).toList();
    }

    /**
     * Xem chi tiết một bản ghi đánh giá rủi ro theo ID.
     */
    @Override
    @Transactional(readOnly = true)
    public ZoneRiskRespDTO getZoneRiskDetails(Integer currentUserId, Integer riskId) {
        // Tìm bản ghi rủi ro và xác thực quyền truy cập vào phân khu chứa bản ghi đó
        ZoneRiskAssessment entity = riskRepository.findById(riskId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bản ghi rủi ro ID: " + riskId));
        accessGuard.requireZoneAccess(currentUserId, entity.getZone().getId());
        return ZoneRiskRespDTO.fromEntity(entity);
    }

    /**
     * Cập nhật biện pháp kiểm soát rủi ro (mitigation plan) và các thông tin bổ sung (partial update).
     */
    @Override
    public ZoneRiskRespDTO updateRiskControlMeasures(Integer currentUserId, Integer riskId, UpdateRiskControlReqDTO request) {
        // Bước 1: Tìm bản ghi rủi ro và kiểm tra quyền truy cập phân khu tương ứng
        ZoneRiskAssessment entity = riskRepository.findById(riskId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bản ghi rủi ro ID: " + riskId));
        accessGuard.requireZoneAccess(currentUserId, entity.getZone().getId());

        // Bước 2: Bắt buộc phải có nội dung biện pháp kiểm soát rủi ro (trọng tâm của thao tác cập nhật)
        if (request.mitigationPlan() == null || request.mitigationPlan().isBlank()) {
            throw new BadRequestException("Biện pháp kiểm soát rủi ro không được để trống.");
        }
        entity.setMitigationPlan(request.mitigationPlan().trim());

        // Bước 3: Nếu có cập nhật mức độ rủi ro thì chuẩn hóa và kiểm tra lại theo tập giá trị hợp lệ
        if (request.riskLevel() != null && !request.riskLevel().isBlank()) {
            String updatedLevel = request.riskLevel().toLowerCase().trim();
            if (!VALID_RISK_LEVELS.contains(updatedLevel)) {
                throw new BadRequestException("Mức độ rủi ro không hợp lệ. Chỉ chấp nhận: low, medium, high, critical.");
            }
            entity.setRiskLevel(updatedLevel);
        }

        // Bước 4: Cập nhật các trường tùy chọn khác nếu client có truyền lên
        if (request.riskType() != null && !request.riskType().isBlank()) {
            entity.setRiskType(request.riskType().trim());
        }

        if (request.description() != null) {
            entity.setDescription(request.description().trim());
        }
        if (request.imageUrl() != null) {
            entity.setImageUrl(request.imageUrl());
        }

        // Bước 5: Lưu bản ghi đã cập nhật và trả về DTO
        ZoneRiskAssessment updated = riskRepository.save(entity);
        return ZoneRiskRespDTO.fromEntity(updated);
    }

    /**
     * Xóa một bản ghi đánh giá rủi ro phân khu.
     * Chỉ chủ trang trại (Owner / Admin) được phép xóa để bảo toàn hồ sơ quản lý rủi ro VietGAP.
     */
    @Override
    public void deleteZoneRisk(Integer currentUserId, Integer riskId) {
        // Tìm bản ghi cần xóa
        ZoneRiskAssessment entity = riskRepository.findById(riskId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy bản ghi rủi ro ID: " + riskId));
        // Kiểm tra quyền chủ trang trại trước khi xóa vĩnh viễn
        accessGuard.requireFarmOwner(currentUserId, entity.getZone().getFarm().getId());
        riskRepository.delete(entity);
    }
}

