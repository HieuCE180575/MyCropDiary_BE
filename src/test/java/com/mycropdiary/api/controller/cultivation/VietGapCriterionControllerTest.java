package com.mycropdiary.api.controller.cultivation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mycropdiary.api.dto.vietgap.CreateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.UpdateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.VietGapCriterionRespDTO;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.GlobalExHandler;
import com.mycropdiary.api.service.cultivation.VietGapCriterionService;
import com.mycropdiary.api.util.SecurityUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("FE-09 VietGAP Internal Assessment Criterion CRUD Controller Tests (UC-29.4..29.7)")
class VietGapCriterionControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Mock
    private VietGapCriterionService criterionService;

    @Mock
    private SecurityUtils securityUtils;

    @InjectMocks
    private VietGapCriterionController controller;

    private final Integer currentUserId = 10;
    private final Integer farmId = 1;
    private final Integer criterionId = 50;

    private VietGapCriterionRespDTO sampleCriterion;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExHandler())
                .build();

        sampleCriterion = new VietGapCriterionRespDTO(
                criterionId,
                farmId,
                "Trang trại Da Lat Clean Produce",
                "Kiểm soát nước tưới",
                "Nước tưới đạt chuẩn QCVN 39:2011",
                new BigDecimal("100.00"),
                "Lấy mẫu xét nghiệm định kỳ",
                "TCVN 11892-1:2017",
                true
        );
    }

    @Test
    @DisplayName("UC-29.5: POST /api/v1/farms/{farmId}/vietgap-criteria -> 201 Created")
    void createCriterion_valid_returns201() throws Exception {
        CreateVietGapCriterionReqDTO req = new CreateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới",
                "Nước tưới đạt chuẩn QCVN 39:2011",
                new BigDecimal("100.00"),
                "Lấy mẫu xét nghiệm định kỳ",
                "TCVN 11892-1:2017",
                true
        );
        when(securityUtils.getCurrentUserId()).thenReturn(currentUserId);
        when(criterionService.createCriterion(eq(currentUserId), eq(farmId), any(CreateVietGapCriterionReqDTO.class)))
                .thenReturn(sampleCriterion);

        mockMvc.perform(post("/api/v1/farms/{farmId}/vietgap-criteria", farmId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.criterionId").value(criterionId))
                .andExpect(jsonPath("$.data.criterionName").value("Kiểm soát nước tưới"));
    }

    @Test
    @DisplayName("UC-29.5 / BR-84 (MSG-046): POST duplicate criterion name -> 400 Bad Request")
    void createCriterion_duplicateName_returns400() throws Exception {
        CreateVietGapCriterionReqDTO req = new CreateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới",
                "Mô tả",
                new BigDecimal("100.00"),
                "Phương pháp",
                "TCVN 11892-1:2017",
                true
        );
        when(securityUtils.getCurrentUserId()).thenReturn(currentUserId);
        when(criterionService.createCriterion(eq(currentUserId), eq(farmId), any(CreateVietGapCriterionReqDTO.class)))
                .thenThrow(new BadRequestException("Tiêu chuẩn đánh giá 'Kiểm soát nước tưới' đã tồn tại trong trang trại"));

        mockMvc.perform(post("/api/v1/farms/{farmId}/vietgap-criteria", farmId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("UC-29.6: PUT /api/v1/vietgap-criteria/{criterionId} -> 200 OK")
    void updateCriterion_valid_returns200() throws Exception {
        UpdateVietGapCriterionReqDTO req = new UpdateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới nâng cao",
                "Mô tả cập nhật",
                new BigDecimal("95.00"),
                "Xét nghiệm vi sinh hàng quý",
                true
        );
        VietGapCriterionRespDTO updated = new VietGapCriterionRespDTO(
                criterionId,
                farmId,
                "Trang trại Da Lat Clean Produce",
                "Kiểm soát nước tưới nâng cao",
                "Mô tả cập nhật",
                new BigDecimal("95.00"),
                "Xét nghiệm vi sinh hàng quý",
                "TCVN 11892-1:2017",
                true
        );
        when(securityUtils.getCurrentUserId()).thenReturn(currentUserId);
        when(criterionService.updateCriterion(eq(currentUserId), eq(criterionId), any(UpdateVietGapCriterionReqDTO.class)))
                .thenReturn(updated);

        mockMvc.perform(put("/api/v1/vietgap-criteria/{criterionId}", criterionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.criterionName").value("Kiểm soát nước tưới nâng cao"));
    }

    @Test
    @DisplayName("UC-29.7: DELETE /api/v1/vietgap-criteria/{criterionId} -> 200 OK")
    void deleteCriterion_eligible_returns200() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn(currentUserId);
        doNothing().when(criterionService).deleteCriterion(currentUserId, criterionId);

        mockMvc.perform(delete("/api/v1/vietgap-criteria/{criterionId}", criterionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(criterionService).deleteCriterion(currentUserId, criterionId);
    }

    @Test
    @DisplayName("UC-29.4 / UC-29.7: GET /api/v1/farms/{farmId}/vietgap-criteria preserves active criterion list")
    void getCriterionList_returnsActiveCriteria() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn(currentUserId);
        when(criterionService.getCriterionList(currentUserId, farmId, true, null))
                .thenReturn(List.of(sampleCriterion));

        mockMvc.perform(get("/api/v1/farms/{farmId}/vietgap-criteria", farmId)
                        .param("isActiveOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].criterionId").value(criterionId));
    }
}
