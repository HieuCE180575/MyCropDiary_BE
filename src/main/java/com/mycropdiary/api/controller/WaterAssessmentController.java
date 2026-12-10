package com.mycropdiary.api.controller;

import com.mycropdiary.api.dto.common.ApiResp;
import com.mycropdiary.api.dto.water.CreateWaterReqDTO;
import com.mycropdiary.api.dto.water.UpdateWaterReqDTO;
import com.mycropdiary.api.dto.water.WaterAssessmentRespDTO;
import com.mycropdiary.api.dto.water.WaterSourceReqDTO;
import com.mycropdiary.api.dto.water.WaterSourceRespDTO;
import com.mycropdiary.api.service.WaterAssessmentService;
import com.mycropdiary.api.util.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "11. Đánh giá chất lượng nước tưới tiêu (Water Assessment Management)", description = "Đánh giá, giám sát và lưu trữ lịch sử chất lượng nguồn nước tưới tiêu (Water History)")
@RestController
@RequestMapping("/api/v1")
public class WaterAssessmentController {

    private final WaterAssessmentService waterService;
    private final SecurityUtils securityUtils;

    public WaterAssessmentController(WaterAssessmentService waterService, SecurityUtils securityUtils) {
        this.waterService = waterService;
        this.securityUtils = securityUtils;
    }

    @Operation(summary = "Danh sách nguồn nước của trang trại (List Farm Water Sources)")
    @GetMapping("/farms/{farmId}/water-sources")
    public ApiResp<List<WaterSourceRespDTO>> getFarmWaterSources(@PathVariable Integer farmId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        return ApiResp.ok("Danh sách nguồn nước trang trại", waterService.getFarmWaterSources(currentUserId, farmId));
    }

    @Operation(summary = "Thêm mới nguồn nước trang trại (Create Water Source)")
    @PostMapping("/farms/{farmId}/water-sources")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResp<WaterSourceRespDTO> createWaterSource(
            @PathVariable Integer farmId,
            @Valid @RequestBody WaterSourceReqDTO request) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        return ApiResp.ok("Thêm nguồn nước thành công", waterService.createWaterSource(currentUserId, farmId, request));
    }

    @Operation(summary = "Cập nhật nguồn nước trang trại (Update Water Source)")
    @PutMapping("/water-sources/{waterSourceId}")
    public ApiResp<WaterSourceRespDTO> updateWaterSource(
            @PathVariable Integer waterSourceId,
            @Valid @RequestBody WaterSourceReqDTO request) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        return ApiResp.ok("Cập nhật nguồn nước thành công", waterService.updateWaterSource(currentUserId, waterSourceId, request));
    }

    @Operation(summary = "Xóa nguồn nước chưa gắn phiếu đánh giá (Delete Water Source)")
    @DeleteMapping("/water-sources/{waterSourceId}")
    public ApiResp<Void> deleteWaterSource(@PathVariable Integer waterSourceId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        waterService.deleteWaterSource(currentUserId, waterSourceId);
        return ApiResp.ok("Đã xóa nguồn nước thành công", null);
    }

    @Operation(summary = "Tạo mới đánh giá chất lượng nguồn nước theo Block (Record Water Assessment)")
    @PostMapping("/blocks/{blockId}/water-assessments")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResp<WaterAssessmentRespDTO> createWaterAssessment(
            @PathVariable Integer blockId,
            @Valid @RequestBody CreateWaterReqDTO request) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        WaterAssessmentRespDTO response = waterService.createWaterAssessment(currentUserId, blockId, request);
        return ApiResp.ok("Tạo phiếu đánh giá nguồn nước thành công", response);
    }

    @Operation(summary = "Xem lịch sử đánh giá nước của Block (View Water History)")
    @GetMapping("/blocks/{blockId}/water-assessments")
    public ApiResp<List<WaterAssessmentRespDTO>> getWaterAssessmentHistory(@PathVariable Integer blockId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        List<WaterAssessmentRespDTO> history = waterService.getWaterAssessmentHistory(currentUserId, blockId);
        return ApiResp.ok("Lịch sử đánh giá chất lượng nước lô đất", history);
    }

    @Operation(summary = "Xem lịch sử đánh giá nguồn nước toàn trang trại (View Water History)")
    @GetMapping("/farms/{farmId}/water-assessments")
    public ApiResp<List<WaterAssessmentRespDTO>> getFarmWaterAssessmentHistory(@PathVariable Integer farmId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        List<WaterAssessmentRespDTO> history = waterService.getFarmWaterAssessmentHistory(currentUserId, farmId);
        return ApiResp.ok("Lịch sử đánh giá nguồn nước toàn trang trại", history);
    }

    @Operation(summary = "Xem chi tiết đánh giá nguồn nước (View Water Assessment Details)")
    @GetMapping("/water-assessments/{assessmentId}")
    public ApiResp<WaterAssessmentRespDTO> getWaterAssessmentDetails(@PathVariable Integer assessmentId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        WaterAssessmentRespDTO response = waterService.getWaterAssessmentDetails(currentUserId, assessmentId);
        return ApiResp.ok("Chi tiết đánh giá nguồn nước", response);
    }

    @Operation(summary = "Cập nhật phiếu đánh giá nguồn nước (Update Water Assessment)")
    @PutMapping("/water-assessments/{assessmentId}")
    public ApiResp<WaterAssessmentRespDTO> updateWaterAssessment(
            @PathVariable Integer assessmentId,
            @Valid @RequestBody UpdateWaterReqDTO request) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        WaterAssessmentRespDTO response = waterService.updateWaterAssessment(currentUserId, assessmentId, request);
        return ApiResp.ok("Cập nhật đánh giá nguồn nước thành công", response);
    }

    @Operation(summary = "Xóa phiếu đánh giá nguồn nước đủ điều kiện (Delete Eligible Water Assessment)")
    @DeleteMapping("/water-assessments/{assessmentId}")
    public ApiResp<Void> deleteWaterAssessment(@PathVariable Integer assessmentId) {
        Integer currentUserId = securityUtils.getRequiredCurrentUserId();
        waterService.deleteWaterAssessment(currentUserId, assessmentId);
        return ApiResp.ok("Đã xóa phiếu đánh giá nguồn nước thành công", null);
    }
}

