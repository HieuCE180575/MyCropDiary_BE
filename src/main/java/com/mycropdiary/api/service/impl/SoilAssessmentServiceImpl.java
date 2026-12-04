package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.soil.CreateSoilReqDTO;
import com.mycropdiary.api.dto.soil.SoilAssessmentRespDTO;
import com.mycropdiary.api.dto.soil.UpdateSoilReqDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.SoilAssessment;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.SoilAssessmentRepository;
import com.mycropdiary.api.service.SoilAssessmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý Đánh giá thổ nhưỡng / chất lượng đất (SoilAssessment) theo từng lô đất.
 * Đảm nhận ghi nhận chỉ số pH, độ ẩm, dữ liệu dinh dưỡng (JSON), báo cáo xét nghiệm phòng lab,
 * truy vấn lịch sử theo lô/trang trại, cập nhật và xóa an toàn phục vụ nhật ký truy xuất VietGAP.
 */
@Service
@Transactional
public class SoilAssessmentServiceImpl implements SoilAssessmentService {
    /** Repository thao tác dữ liệu bảng đánh giá thổ nhưỡng (SoilAssessment). */
    private final SoilAssessmentRepository soilRepository;
    /** Repository truy vấn hồ sơ thành viên trang trại để lưu vết người thực hiện đánh giá. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập Farm/Block theo vai trò người dùng. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo SoilAssessmentServiceImpl qua Constructor Injection.
     */
    public SoilAssessmentServiceImpl(SoilAssessmentRepository soilRepository,
                                    FarmMemberRepository farmMemberRepository,
                                    FarmAccessGuard accessGuard) {
        this.soilRepository = soilRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo mới một bản ghi đánh giá chất lượng đất cho lô đất chỉ định.
     */
    @Override
    public SoilAssessmentRespDTO createSoilAssessment(Integer currentUserId, Integer blockId, CreateSoilReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập lô đất và lấy ID trang trại chủ quản
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);
        Integer farmId = block.getZone().getFarm().getId();

        // Bước 2: Kiểm tra miền giá trị khoa học hợp lệ cho độ pH (0.0 - 14.0) và độ ẩm đất (0% - 100%)
        if (request.soilPh() != null && (request.soilPh().compareTo(BigDecimal.ZERO) < 0 || request.soilPh().compareTo(BigDecimal.valueOf(14.0)) > 0)) {
            throw new BadRequestException("Độ pH đất phải nằm trong khoảng từ 0.0 đến 14.0.");
        }
        if (request.moisturePercent() != null && (request.moisturePercent().compareTo(BigDecimal.ZERO) < 0 || request.moisturePercent().compareTo(BigDecimal.valueOf(100.0)) > 0)) {
            throw new BadRequestException("Độ ẩm đất phải nằm trong khoảng từ 0% đến 100%.");
        }

        // Bước 3: Tìm hồ sơ thành viên đang hoạt động làm người đánh giá (có thể null nếu thao tác bởi System Admin)
        FarmMember assessor = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active")
                .orElse(null);

        // Bước 4: Khởi tạo entity SoilAssessment; chuẩn hóa nutrientData về "{}" để đảm bảo cột JSON hợp lệ trong DB
        SoilAssessment assessment = new SoilAssessment(
                block,
                assessor,
                request.soilPh(),
                request.moisturePercent(),
                request.nutrientData() != null && !request.nutrientData().isBlank() ? request.nutrientData() : "{}",
                request.notes() != null ? request.notes().trim() : null,
                request.imageUrl(),
                request.assessedAt() != null ? request.assessedAt() : Instant.now()
        );
        // Gắn đường dẫn phiếu kết quả phân tích phòng thí nghiệm (nếu có)
        assessment.setLabTestReportUrl(request.labTestReportUrl());

        // Bước 5: Lưu xuống DB và trả về DTO phản hồi
        SoilAssessment saved = soilRepository.save(assessment);
        return SoilAssessmentRespDTO.fromEntity(saved);
    }

    /**
     * Lấy lịch sử đánh giá thổ nhưỡng của một lô đất, sắp xếp theo thời điểm đánh giá mới nhất trước.
     */
    @Override
    @Transactional(readOnly = true)
    public List<SoilAssessmentRespDTO> getSoilAssessmentHistory(Integer currentUserId, Integer blockId) {
        // Kiểm tra quyền truy cập lô đất trước khi trả về lịch sử
        accessGuard.requireBlockAccess(currentUserId, blockId);
        List<SoilAssessment> list = soilRepository.findByBlockIdOrderByAssessedAtDesc(blockId);
        return list.stream().map(SoilAssessmentRespDTO::fromEntity).toList();
    }

    /**
     * Lấy toàn bộ lịch sử đánh giá thổ nhưỡng của tất cả các lô đất trong trang trại.
     */
    @Override
    @Transactional(readOnly = true)
    public List<SoilAssessmentRespDTO> getFarmSoilAssessmentHistory(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập trang trại trước khi tổng hợp dữ liệu
        accessGuard.requireFarmAccess(currentUserId, farmId);
        List<SoilAssessment> list = soilRepository.findByFarmIdOrderByAssessedAtDesc(farmId);
        return list.stream().map(SoilAssessmentRespDTO::fromEntity).toList();
    }

    /**
     * Xem chi tiết một bản ghi đánh giá thổ nhưỡng theo ID.
     */
    @Override
    @Transactional(readOnly = true)
    public SoilAssessmentRespDTO getSoilAssessmentDetails(Integer currentUserId, Integer assessmentId) {
        // Tìm bản ghi đánh giá và xác thực quyền truy cập lô đất chứa bản ghi đó
        SoilAssessment entity = soilRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá thổ nhưỡng ID: " + assessmentId));
        accessGuard.requireBlockAccess(currentUserId, entity.getBlock().getId());
        return SoilAssessmentRespDTO.fromEntity(entity);
    }

    /**
     * Cập nhật một phần (partial update) thông tin kết quả đánh giá thổ nhưỡng.
     * Chỉ những trường khác null trong request mới được ghi đè lên bản ghi hiện có.
     */
    @Override
    public SoilAssessmentRespDTO updateSoilAssessment(Integer currentUserId, Integer assessmentId, UpdateSoilReqDTO request) {
        // Bước 1: Tìm bản ghi hiện có và kiểm tra quyền truy cập lô đất tương ứng
        SoilAssessment entity = soilRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá thổ nhưỡng ID: " + assessmentId));
        accessGuard.requireBlockAccess(currentUserId, entity.getBlock().getId());

        // Bước 2: Kiểm tra lại miền giá trị pH và độ ẩm nếu được gửi lên trong yêu cầu cập nhật
        if (request.soilPh() != null && (request.soilPh().compareTo(BigDecimal.ZERO) < 0 || request.soilPh().compareTo(BigDecimal.valueOf(14.0)) > 0)) {
            throw new BadRequestException("Độ pH đất phải nằm trong khoảng từ 0.0 đến 14.0.");
        }
        if (request.moisturePercent() != null && (request.moisturePercent().compareTo(BigDecimal.ZERO) < 0 || request.moisturePercent().compareTo(BigDecimal.valueOf(100.0)) > 0)) {
            throw new BadRequestException("Độ ẩm đất phải nằm trong khoảng từ 0% đến 100%.");
        }

        // Bước 3: Cập nhật có điều kiện từng trường dữ liệu (partial update)
        if (request.soilPh() != null) {
            entity.setSoilPh(request.soilPh());
        }
        if (request.moisturePercent() != null) {
            entity.setMoisturePercent(request.moisturePercent());
        }
        if (request.nutrientData() != null) {
            // Chuẩn hóa chuỗi rỗng thành JSON rỗng "{}" để tránh lỗi kiểu JSONB/JSON trong DB
            entity.setNutrientData(request.nutrientData().isBlank() ? "{}" : request.nutrientData());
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

        // Bước 4: Lưu thay đổi xuống DB và trả về DTO
        SoilAssessment updated = soilRepository.save(entity);
        return SoilAssessmentRespDTO.fromEntity(updated);
    }

    /**
     * Xóa một kết quả đánh giá thổ nhưỡng.
     * Chỉ Farm Owner hoặc System Admin được quyền xóa để bảo toàn tính toàn vẹn nhật ký VietGAP.
     */
    @Override
    public void deleteSoilAssessment(Integer currentUserId, Integer assessmentId) {
        // Tìm bản ghi đánh giá cần xóa
        SoilAssessment entity = soilRepository.findById(assessmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kết quả đánh giá thổ nhưỡng ID: " + assessmentId));
        // Business Rule: Delete Eligible Soil Assessment - Chỉ Farm Owner hoặc System Admin được quyền xóa để bảo toàn dữ liệu nhật ký VietGAP
        accessGuard.requireFarmOwner(currentUserId, entity.getBlock().getZone().getFarm().getId());
        soilRepository.delete(entity);
    }
}

