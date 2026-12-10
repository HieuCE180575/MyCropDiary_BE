package com.mycropdiary.api.service.unit;

import com.mycropdiary.api.dto.training.CreateTrainingReqDTO;
import com.mycropdiary.api.dto.training.TrainingAttendeeReqDTO;
import com.mycropdiary.api.dto.training.TrainingRecordRespDTO;
import com.mycropdiary.api.dto.training.UpdateTrainingReqDTO;
import com.mycropdiary.api.dto.vietgap.CreateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.UpdateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.VietGapCriterionRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.cultivation.AssessmentCriterion;
import com.mycropdiary.api.entity.cultivation.FarmWorker;
import com.mycropdiary.api.entity.cultivation.TrainingAttendee;
import com.mycropdiary.api.entity.cultivation.TrainingRecord;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.AssessmentCriterionRepository;
import com.mycropdiary.api.repository.cultivation.FarmWorkerRepository;
import com.mycropdiary.api.repository.cultivation.InternalAssessmentItemRepository;
import com.mycropdiary.api.repository.cultivation.TrainingAttendeeRepository;
import com.mycropdiary.api.repository.cultivation.TrainingRecordRepository;
import com.mycropdiary.api.service.impl.TrainingRecordServiceImpl;
import com.mycropdiary.api.service.impl.VietGapCriterionServiceImpl;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("Training Records & VietGAP Criteria Service Unit Tests")
public class FE09_TrainingRecordAndVietGapCriterionUnitTest {

    @Mock
    private TrainingRecordRepository trainingRecordRepository;

    @Mock
    private TrainingAttendeeRepository attendeeRepository;

    @Mock
    private FarmRepository farmRepository;

    @Mock
    private FarmMemberRepository farmMemberRepository;

    @Mock
    private FarmWorkerRepository farmWorkerRepository;

    @Mock
    private AssessmentCriterionRepository criterionRepository;

    @Mock
    private InternalAssessmentItemRepository internalAssessmentItemRepository;

    @Mock
    private FarmAccessGuard accessGuard;

    @InjectMocks
    private TrainingRecordServiceImpl trainingService;

    @InjectMocks
    private VietGapCriterionServiceImpl criterionService;

    private Farm testFarm;
    private FarmMember testMember;
    private FarmWorker testWorker;
    private User testUser;

    @BeforeEach
    void setUp() {
        testFarm = new Farm();
        ReflectionTestUtils.setField(testFarm, "id", 1);
        testFarm.setFarmName("Trang trại Da Lat Clean Produce");

        testUser = new User();
        ReflectionTestUtils.setField(testUser, "id", 10);
        testUser.setFullName("Nguyen Van Nong Dan");

        testMember = new FarmMember();
        ReflectionTestUtils.setField(testMember, "id", 5);
        testMember.setFarm(testFarm);
        testMember.setUser(testUser);

        testWorker = new FarmWorker();
        ReflectionTestUtils.setField(testWorker, "id", 20);
        testWorker.setFarmMember(testMember);
        testWorker.setWorkerCode("WRK-001");
        testWorker.setJobTitle("Kỹ thuật viên chăm sóc");
    }

    @Test
    @DisplayName("Create Training Record: Thành công lưu hồ sơ và danh sách công nhân tham gia")
    void createTrainingRecord_success() {
        when(farmRepository.findById(1)).thenReturn(Optional.of(testFarm));
        when(farmMemberRepository.findById(5)).thenReturn(Optional.of(testMember));
        when(farmWorkerRepository.findById(20)).thenReturn(Optional.of(testWorker));

        when(trainingRecordRepository.save(any(TrainingRecord.class))).thenAnswer(invocation -> {
            TrainingRecord tr = invocation.getArgument(0);
            if (tr.getId() == null) {
                ReflectionTestUtils.setField(tr, "id", 100);
            }
            return tr;
        });

        CreateTrainingReqDTO req = new CreateTrainingReqDTO(
                "Tập huấn an toàn sử dụng thuốc BVTV VietGAP",
                "Hướng dẫn pha thuốc đúng nồng độ và sử dụng trang phục bảo hộ PPE",
                LocalDate.of(2026, 3, 15),
                "https://example.com/photo.jpg",
                5,
                List.of(new TrainingAttendeeReqDTO(20, "attended", "Đạt chuẩn thực hành"))
        );

        TrainingRecordRespDTO resp = trainingService.createTrainingRecord(10, 1, req);

        assertNotNull(resp);
        assertEquals(100, resp.trainingRecordId());
        assertEquals("Tập huấn an toàn sử dụng thuốc BVTV VietGAP", resp.trainingTitle());
        assertEquals(1, resp.attendeeCount());
        assertNotNull(resp.attendees());
        assertEquals(1, resp.attendees().size());
        assertEquals("WRK-001", resp.attendees().get(0).workerCode());
        assertEquals("attended", resp.attendees().get(0).attendanceStatus());

        verify(accessGuard).requireFarmAccess(10, 1);
        verify(trainingRecordRepository, atLeastOnce()).save(any(TrainingRecord.class));
    }

    @Test
    @DisplayName("View Training Record Details: Lấy thông tin chi tiết và danh sách điểm danh")
    void getTrainingRecordDetails_success() {
        TrainingRecord tr = new TrainingRecord();
        ReflectionTestUtils.setField(tr, "id", 100);
        tr.setFarm(testFarm);
        tr.setOrganizedBy(testMember);
        tr.setTrainingTitle("Hướng dẫn thu hái dưa lưới");
        tr.setTrainingDate(LocalDate.of(2026, 4, 1));

        TrainingAttendee att = new TrainingAttendee(tr, testWorker, "attended", "Thao tác tốt");
        tr.setAttendees(new ArrayList<>(List.of(att)));

        when(trainingRecordRepository.findById(100)).thenReturn(Optional.of(tr));

        TrainingRecordRespDTO resp = trainingService.getTrainingRecordDetails(10, 100);

        assertNotNull(resp);
        assertEquals(100, resp.trainingRecordId());
        assertEquals(1, resp.attendeeCount());
        assertEquals("WRK-001", resp.attendees().get(0).workerCode());

        verify(accessGuard).requireFarmAccess(10, 1);
    }

    @Test
    @DisplayName("Update Training Record: Cập nhật tiêu đề và danh sách công nhân")
    void updateTrainingRecord_success() {
        TrainingRecord tr = new TrainingRecord();
        ReflectionTestUtils.setField(tr, "id", 100);
        tr.setFarm(testFarm);
        tr.setOrganizedBy(testMember);
        tr.setTrainingTitle("Tiêu đề cũ");
        tr.setTrainingDate(LocalDate.of(2026, 4, 1));
        tr.setAttendees(new ArrayList<>());

        when(trainingRecordRepository.findById(100)).thenReturn(Optional.of(tr));
        when(farmWorkerRepository.findById(20)).thenReturn(Optional.of(testWorker));
        when(trainingRecordRepository.save(any(TrainingRecord.class))).thenReturn(tr);

        UpdateTrainingReqDTO req = new UpdateTrainingReqDTO(
                "Tiêu đề mới cập nhật",
                "Mô tả chi tiết hơn",
                LocalDate.of(2026, 4, 2),
                null,
                null,
                List.of(new TrainingAttendeeReqDTO(20, "attended", "Đã hoàn thành"))
        );

        TrainingRecordRespDTO resp = trainingService.updateTrainingRecord(10, 100, req);

        assertNotNull(resp);
        assertEquals("Tiêu đề mới cập nhật", tr.getTrainingTitle());
        assertEquals(1, tr.getAttendees().size());
        verify(trainingRecordRepository).save(tr);
    }

    @Test
    @DisplayName("Create VietGAP Criterion from TCVN: Thành công tạo mới tiêu chuẩn")
    void createCriterion_success() {
        when(farmRepository.findById(1)).thenReturn(Optional.of(testFarm));
        when(criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(1, "Kiểm soát nước tưới")).thenReturn(false);

        when(criterionRepository.save(any(AssessmentCriterion.class))).thenAnswer(invocation -> {
            AssessmentCriterion c = invocation.getArgument(0);
            ReflectionTestUtils.setField(c, "id", 50);
            return c;
        });

        CreateVietGapCriterionReqDTO req = new CreateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới",
                "Nước tưới phải đạt chuẩn QCVN 39:2011",
                new BigDecimal("100.00"),
                "Lấy mẫu xét nghiệm vi sinh định kỳ",
                "TCVN 11892-1:2017",
                true
        );

        VietGapCriterionRespDTO resp = criterionService.createCriterion(10, 1, req);

        assertNotNull(resp);
        assertEquals(50, resp.criterionId());
        assertEquals("Kiểm soát nước tưới", resp.criterionName());
        assertEquals("TCVN 11892-1:2017", resp.standardReference());
        assertEquals("Lấy mẫu xét nghiệm vi sinh định kỳ", resp.evaluationMethod());

        verify(accessGuard).requireFarmOwner(10, 1);
    }

    @Test
    @DisplayName("Create VietGAP Criterion: Báo lỗi trùng tên tiêu chuẩn")
    void createCriterion_duplicateNameThrows() {
        when(farmRepository.findById(1)).thenReturn(Optional.of(testFarm));
        when(criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(1, "Kiểm soát nước tưới")).thenReturn(true);

        CreateVietGapCriterionReqDTO req = new CreateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới",
                "Mô tả",
                new BigDecimal("100.00"),
                "Phương pháp"
        );

        assertThrows(BadRequestException.class, () -> criterionService.createCriterion(10, 1, req));
    }

    @Test
    @DisplayName("Import TCVN Standard Criteria: Khởi tạo danh mục 10 tiêu chuẩn VietGAP TCVN 11892-1:2017")
    void importTcvnStandardCriteria_success() {
        when(farmRepository.findById(1)).thenReturn(Optional.of(testFarm));
        when(criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(eq(1), anyString())).thenReturn(false);

        when(criterionRepository.save(any(AssessmentCriterion.class))).thenAnswer(invocation -> {
            AssessmentCriterion c = invocation.getArgument(0);
            ReflectionTestUtils.setField(c, "id", 1);
            return c;
        });

        List<VietGapCriterionRespDTO> list = criterionService.importTcvnStandardCriteria(10, 1);

        assertNotNull(list);
        assertEquals(10, list.size());
        assertTrue(list.get(0).criterionName().contains("TCVN 11892-1:2017"));

        verify(accessGuard).requireFarmOwner(10, 1);
        verify(criterionRepository, times(10)).save(any(AssessmentCriterion.class));
    }

    @Test
    @DisplayName("Update VietGAP Criterion and Evaluation Method: Cập nhật phương pháp đánh giá")
    void updateCriterion_success() {
        AssessmentCriterion c = new AssessmentCriterion(
                testFarm,
                "Quản lý đất",
                "Mô tả ban đầu\n[Phương pháp đánh giá]: Phương pháp cũ",
                new BigDecimal("100.00"),
                true
        );
        ReflectionTestUtils.setField(c, "id", 70);

        when(criterionRepository.findById(70)).thenReturn(Optional.of(c));
        when(criterionRepository.save(any(AssessmentCriterion.class))).thenReturn(c);

        UpdateVietGapCriterionReqDTO req = new UpdateVietGapCriterionReqDTO(
                "Quản lý đất trồng",
                "Mô tả mới",
                new BigDecimal("90.00"),
                "Phương pháp mới cập nhật",
                true
        );

        VietGapCriterionRespDTO resp = criterionService.updateCriterion(10, 70, req);

        assertNotNull(resp);
        assertEquals("Quản lý đất trồng", c.getCriterionName());
        assertEquals("Phương pháp mới cập nhật", resp.evaluationMethod());
        assertEquals("Mô tả mới", resp.description());

        verify(accessGuard).requireFarmOwner(10, 1);
    }

    @Test
    @DisplayName("UC-29.6 / BR-84: Cập nhật tiêu chí trùng tên với tiêu chí khác trong trang trại -> Ném BadRequestException (MSG-046)")
    void updateCriterion_duplicateNameThrows() {
        AssessmentCriterion existing = new AssessmentCriterion(
                testFarm,
                "Quản lý đất",
                "Mô tả cũ",
                new BigDecimal("100.00"),
                true
        );
        ReflectionTestUtils.setField(existing, "id", 70);

        when(criterionRepository.findById(70)).thenReturn(Optional.of(existing));
        when(criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(1, "Kiểm soát nước tưới")).thenReturn(true);

        UpdateVietGapCriterionReqDTO req = new UpdateVietGapCriterionReqDTO(
                "Kiểm soát nước tưới",
                null,
                null,
                null,
                null
        );

        assertThrows(BadRequestException.class, () -> criterionService.updateCriterion(10, 70, req));
        verify(accessGuard).requireFarmOwner(10, 1);
        verify(criterionRepository, never()).save(any(AssessmentCriterion.class));
    }

    @Test
    @DisplayName("UC-29.7: Xóa tiêu chí đánh giá nội bộ chưa từng được sử dụng -> Thành công")
    void deleteCriterion_unused_deletesSuccessfully() {
        AssessmentCriterion unused = new AssessmentCriterion(
                testFarm,
                "Tiêu chí tạm",
                "Mô tả",
                new BigDecimal("50.00"),
                true
        );
        ReflectionTestUtils.setField(unused, "id", 71);

        when(criterionRepository.findById(71)).thenReturn(Optional.of(unused));
        when(internalAssessmentItemRepository.existsByAssessmentCriterionId(71)).thenReturn(false);

        criterionService.deleteCriterion(10, 71);

        verify(accessGuard).requireFarmOwner(10, 1);
        verify(criterionRepository).delete(unused);
    }

    @Test
    @DisplayName("UC-29.7 / BR-20: Chặn xóa cứng tiêu chí đã có lịch sử đánh giá nội bộ -> Ném BadRequestException")
    void deleteCriterion_referencedByAssessment_throwsBadRequest() {
        AssessmentCriterion used = new AssessmentCriterion(
                testFarm,
                "Quản lý phân bón",
                "Mô tả",
                new BigDecimal("100.00"),
                true
        );
        ReflectionTestUtils.setField(used, "id", 72);

        when(criterionRepository.findById(72)).thenReturn(Optional.of(used));
        when(internalAssessmentItemRepository.existsByAssessmentCriterionId(72)).thenReturn(true);

        assertThrows(BadRequestException.class, () -> criterionService.deleteCriterion(10, 72));
        verify(accessGuard).requireFarmOwner(10, 1);
        verify(criterionRepository, never()).delete(any(AssessmentCriterion.class));
    }
}

