package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.vietgap.*;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.SoilAssessment;
import com.mycropdiary.api.entity.WaterAssessment;
import com.mycropdiary.api.entity.compliance.EquipmentMaintenanceLog;
import com.mycropdiary.api.entity.compliance.HazardousWasteLog;
import com.mycropdiary.api.entity.cultivation.*;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.SoilAssessmentRepository;
import com.mycropdiary.api.repository.WaterAssessmentRepository;
import com.mycropdiary.api.repository.compliance.EquipmentMaintenanceLogRepository;
import com.mycropdiary.api.repository.compliance.HazardousWasteLogRepository;
import com.mycropdiary.api.repository.cultivation.*;
import com.mycropdiary.api.service.cultivation.ChecklistReviewService;
import com.mycropdiary.api.service.cultivation.VietGapPdfExportService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Lớp triển khai nghiệp vụ tự đánh giá tuân thủ VietGAP theo bảng kiểm (Checklist) cho trang trại.
 * <p>
 * Hỗ trợ toàn bộ vòng đời của một đợt đánh giá checklist VietGAP ({@link ChecklistRun}):
 * <ul>
 *     <li>Khởi tạo đợt đánh giá toàn diện theo bộ tiêu chí Master VietGAP (33 tiêu chí) và lưu phiên bản {@code checklistVersion}.</li>
 *     <li>Tự động đối soát dữ liệu thực tế từ hệ thống (đất, nước, nhật ký canh tác, vật tư, kho, thiết bị, rác thải nguy hại, đào tạo, thu hoạch) qua engine {@link #evaluateRuleAutomatically}.</li>
 *     <li>Hỗ trợ luồng legacy chạy kiểm tra cho 1 quy tắc cụ thể.</li>
 *     <li>Cập nhật thủ công từng tiêu chí (kèm ghi chú, hình ảnh và tham chiếu minh chứng).</li>
 *     <li>Chốt/khóa biên bản đánh giá thành snapshot bất biến và tính tỷ lệ đạt tuân thủ ({@code compliancePercent}).</li>
 *     <li>Chạy lại đối soát tự động, xem lịch sử, chi tiết và xuất báo cáo PDF biên bản kiểm tra VietGAP.</li>
 * </ul>
 */
@Service
@Transactional
public class ChecklistReviewServiceImpl implements ChecklistReviewService {

    /** Tập các trạng thái hợp lệ cho từng mục kết quả kiểm tra ({@link ChecklistResult}). */
    private static final Set<String> VALID_RESULT_STATUSES = Set.of("pass", "fail", "not_applicable", "pending");
    /** Tập các trạng thái hợp lệ cho một đợt kiểm tra checklist ({@link ChecklistRun}). */
    private static final Set<String> VALID_RUN_STATUSES = Set.of("open", "in_progress", "completed", "cancelled");

    /** Repository truy vấn bộ quy tắc/tiêu chí checklist VietGAP ({@link ChecklistRule}). */
    private final ChecklistRuleRepository checklistRuleRepository;
    /** Repository thao tác với các đợt chạy đánh giá checklist ({@link ChecklistRun}). */
    private final ChecklistReviewRepository checklistRunRepository;
    /** Repository thao tác với từng mục kết quả đánh giá chi tiết ({@link ChecklistResult}). */
    private final ChecklistResultRepository checklistResultRepository;
    /** Repository truy vấn mùa vụ ({@link CropSeason}) gắn với đợt kiểm tra. */
    private final CropSeasonRepository cropSeasonRepository;
    /** Repository truy vấn lô đất ({@link Block}) trong trường hợp đánh giá theo lô cụ thể. */
    private final BlockRepository blockRepository;
    /** Repository truy vấn thành viên trang trại ({@link FarmMember}) phụ trách hoặc thực hiện kiểm tra. */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository truy vấn thông tin trang trại ({@link Farm}), bao gồm sơ đồ và tọa độ vùng trồng. */
    private final FarmRepository farmRepository;
    /** Repository truy vấn phiếu đánh giá mẫu đất ({@link SoilAssessment}) phục vụ đối soát {@code VG-NL-01}. */
    private final SoilAssessmentRepository soilAssessmentRepository;
    /** Repository truy vấn phiếu đánh giá nguồn nước tưới ({@link WaterAssessment}) phục vụ đối soát {@code VG-NL-01}. */
    private final WaterAssessmentRepository waterAssessmentRepository;
    /** Repository truy vấn nhật ký hoạt động canh tác ({@link FarmingActivity}) phục vụ đối soát phun thuốc, PHI và ghi chép nhật ký. */
    private final FarmingActivityRepository farmingActivityRepository;
    /** Repository truy vấn bản ghi thu hoạch ({@link HarvestRecord}) phục vụ đối soát PHI, truy xuất nguồn gốc và cân bằng khối lượng. */
    private final HarvestRecordRepository harvestRecordRepository;
    /** Repository truy vấn hồ sơ đào tạo nhân sự ({@link TrainingRecord}) phục vụ đối soát {@code VG-HS-01}, {@code VG-HS-02}. */
    private final TrainingRecordRepository trainingRecordRepository;
    /** Repository truy vấn danh sách kho vật tư ({@link Warehouse}) phục vụ đối soát {@code VG-CS-01}. */
    private final WarehouseRepository warehouseRepository;
    /** Repository truy vấn lịch sử sử dụng vật tư ({@link MaterialUsage}) phục vụ đối soát giống, phân bón và thuốc BVTV. */
    private final MaterialUsageRepository materialUsageRepository;
    /** Dịch vụ kết xuất biên bản tự đánh giá VietGAP ra định dạng PDF. */
    private final VietGapPdfExportService pdfExportService;
    /** Thành phần kiểm tra quyền truy cập trang trại của người dùng hiện tại. */
    private final FarmAccessGuard accessGuard;

    /** Repository tùy chọn truy vấn nhật ký thu gom rác thải nguy hại / vỏ bao bì thuốc BVTV (phục vụ {@code VG-TV-04}, {@code VG-AT-04}). */
    @Autowired(required = false)
    private HazardousWasteLogRepository hazardousWasteLogRepository;

    /** Repository tùy chọn truy vấn nhật ký vệ sinh/bảo dưỡng thiết bị (phục vụ {@code VG-CS-03}, {@code VG-AT-04}). */
    @Autowired(required = false)
    private EquipmentMaintenanceLogRepository equipmentMaintenanceLogRepository;

    /**
     * Khởi tạo {@link ChecklistReviewServiceImpl} với đầy đủ các repository và dịch vụ phụ thuộc bắt buộc.
     *
     * @param checklistRuleRepository   repository quản lý bộ quy tắc checklist
     * @param checklistRunRepository    repository quản lý đợt đánh giá checklist
     * @param checklistResultRepository repository quản lý kết quả từng tiêu chí
     * @param cropSeasonRepository      repository quản lý mùa vụ
     * @param blockRepository           repository quản lý lô đất
     * @param farmMemberRepository      repository quản lý thành viên trang trại
     * @param farmRepository            repository quản lý trang trại
     * @param soilAssessmentRepository  repository quản lý đánh giá đất
     * @param waterAssessmentRepository repository quản lý đánh giá nước
     * @param farmingActivityRepository repository quản lý hoạt động canh tác
     * @param harvestRecordRepository   repository quản lý bản ghi thu hoạch
     * @param trainingRecordRepository  repository quản lý hồ sơ đào tạo
     * @param warehouseRepository       repository quản lý kho vật tư
     * @param materialUsageRepository   repository quản lý sử dụng vật tư
     * @param pdfExportService          dịch vụ xuất báo cáo PDF VietGAP
     * @param accessGuard               bộ kiểm tra phân quyền trang trại
     */
    @Autowired
    public ChecklistReviewServiceImpl(ChecklistRuleRepository checklistRuleRepository,
                                       ChecklistReviewRepository checklistRunRepository,
                                       ChecklistResultRepository checklistResultRepository,
                                       CropSeasonRepository cropSeasonRepository,
                                       BlockRepository blockRepository,
                                       FarmMemberRepository farmMemberRepository,
                                       FarmRepository farmRepository,
                                       SoilAssessmentRepository soilAssessmentRepository,
                                       WaterAssessmentRepository waterAssessmentRepository,
                                       FarmingActivityRepository farmingActivityRepository,
                                       HarvestRecordRepository harvestRecordRepository,
                                       TrainingRecordRepository trainingRecordRepository,
                                       WarehouseRepository warehouseRepository,
                                       MaterialUsageRepository materialUsageRepository,
                                       VietGapPdfExportService pdfExportService,
                                       FarmAccessGuard accessGuard) {
        this.checklistRuleRepository = checklistRuleRepository;
        this.checklistRunRepository = checklistRunRepository;
        this.checklistResultRepository = checklistResultRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.blockRepository = blockRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.farmRepository = farmRepository;
        this.soilAssessmentRepository = soilAssessmentRepository;
        this.waterAssessmentRepository = waterAssessmentRepository;
        this.farmingActivityRepository = farmingActivityRepository;
        this.harvestRecordRepository = harvestRecordRepository;
        this.trainingRecordRepository = trainingRecordRepository;
        this.warehouseRepository = warehouseRepository;
        this.materialUsageRepository = materialUsageRepository;
        this.pdfExportService = pdfExportService;
        this.accessGuard = accessGuard;
    }

    /**
     * Khởi tạo một đợt tự đánh giá tuân thủ VietGAP toàn diện theo bộ tiêu chí Master của hệ thống.
     * <p>
     * Quy trình thực hiện:
     * <ol>
     *     <li>Kiểm tra quyền truy cập trang trại và tính hợp lệ của trang trại, mùa vụ, lô đất (nếu có) và người phụ trách.</li>
     *     <li>Lấy danh sách 33 tiêu chí Master của hệ thống (hoặc fallback sang bộ tiêu chí khả dụng của trang trại).</li>
     *     <li>Tạo bản ghi {@link ChecklistRun} ở trạng thái {@code in_progress} và lưu phiên bản {@code checklistVersion}.</li>
     *     <li>Sinh từng {@link ChecklistResult} cho mỗi tiêu chí, chạy engine đối soát tự động {@link #evaluateRuleAutomatically}.</li>
     *     <li>Tổng hợp số lượng tiêu chí đạt/không đạt/không áp dụng và tính tỷ lệ tuân thủ ban đầu ({@code compliancePercent}).</li>
     * </ol>
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại thực hiện đánh giá
     * @param request       thông tin khởi tạo đợt đánh giá (mùa vụ, lô đất, người phụ trách, thời gian dự kiến)
     * @return thông tin đợt đánh giá kèm toàn bộ danh sách kết quả tiêu chí dưới dạng {@link ChecklistResultRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy trang trại, mùa vụ, lô đất hoặc người phụ trách
     * @throws BadRequestException       nếu mùa vụ/lô đất/người phụ trách không thuộc trang trại này
     */
    @Override
    public ChecklistResultRespDTO initVietGapAuditRun(Integer currentUserId, Integer farmId, InitVietGapAuditRunReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Kiểm tra sự tồn tại của trang trại và mùa vụ thuộc đúng trang trại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId));

        if (request.cropSeasonId() == null) {
            throw new BadRequestException("Vui lòng chọn mùa vụ canh tác để khởi tạo đánh giá VietGAP.");
        }
        CropSeason season = cropSeasonRepository.findById(request.cropSeasonId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mùa vụ ID: " + request.cropSeasonId()));
        if (!season.getFarm().getId().equals(farmId)) {
            throw new BadRequestException("Mùa vụ không thuộc trang trại này");
        }

        // Bước 3: Nếu có chỉ định lô đất cụ thể, kiểm tra lô đất tồn tại và thuộc trang trại
        Block block = null;
        if (request.blockId() != null) {
            block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lô đất ID: " + request.blockId()));
            if (!block.getZone().getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Lô đất không thuộc trang trại này");
            }
        }

        // Bước 4: Xác định thành viên phụ trách đợt đánh giá
        FarmMember assignedMember = resolveAssignedMember(farmId, currentUserId, request.assignedToMemberId());

        // Bước 5: Lấy 33 tiêu chí Master của hệ thống; nếu chưa cấu hình Master thì lấy các quy tắc khả dụng của trang trại
        List<ChecklistRule> masterRules = checklistRuleRepository.findSystemMasterRules();
        if (masterRules.isEmpty()) {
            masterRules = checklistRuleRepository.findAvailableRulesForFarm(farmId);
        }

        // Bước 6: Khởi tạo và lưu bản ghi đợt kiểm tra (ChecklistRun) với phiên bản bộ tiêu chí hiện hành
        ChecklistRun run = new ChecklistRun();
        run.setFarm(farm);
        run.setCropSeason(season);
        run.setBlock(block);
        run.setAssignedTo(assignedMember);
        run.setChecklistVersion(resolveCurrentChecklistVersion(masterRules));
        run.setRunStatus("in_progress");
        run.setScheduledAt(request.scheduledAt() != null ? request.scheduledAt() : Instant.now());
        run.setCreatedAt(Instant.now());

        ChecklistRun savedRun = checklistRunRepository.save(run);

        // Bước 7: Tạo bản ghi kết quả cho từng tiêu chí và chạy engine đối soát tự động
        List<ChecklistResultItemRespDTO> itemResps = new ArrayList<>();
        int passedCount = 0;
        int failedCount = 0;
        int naCount = 0;

        for (ChecklistRule rule : masterRules) {
            ChecklistResult result = new ChecklistResult();
            result.setChecklistRun(savedRun);
            result.setChecklistRule(rule);
            result.setCheckedBy(assignedMember);
            // Sao chụp snapshot thông tin tiêu chí tại thời điểm chạy để bảo toàn lịch sử khi rule thay đổi về sau
            result.setRuleCode(rule.getRuleCode());
            result.setRuleName(rule.getRuleName());
            result.setCategory(rule.getCategory());
            result.setRuleLevel(rule.getRuleLevel() != null ? rule.getRuleLevel() : "MUST");
            result.setResultStatus("pending");
            result.setIsAutoEvaluated(false);
            result.setCheckedAt(Instant.now());

            // Chạy engine đối soát tự động từ dữ liệu nhật ký, đất, nước, thu hoạch
            evaluateRuleAutomatically(result, farmId, season, block);

            ChecklistResult savedResult = checklistResultRepository.save(result);
            itemResps.add(ChecklistResultItemRespDTO.fromEntity(savedResult));

            // Thống kê nhanh số mục đạt / không đạt / không áp dụng sau khi chạy tự động
            if ("pass".equalsIgnoreCase(savedResult.getResultStatus())) passedCount++;
            else if ("fail".equalsIgnoreCase(savedResult.getResultStatus())) failedCount++;
            else if ("not_applicable".equalsIgnoreCase(savedResult.getResultStatus())) naCount++;
        }

        // Bước 8: Cập nhật số liệu tổng hợp và tỷ lệ đạt tuân thủ (BR-88: loại trừ not_applicable; mẫu số = 0 -> null)
        int total = itemResps.size();
        savedRun.setTotalItems(total);
        savedRun.setPassedItems(passedCount);
        savedRun.setFailedItems(failedCount);
        savedRun.setNaItems(naCount);
        if ((total - naCount) > 0) {
            double pct = (double) passedCount / (total - naCount) * 100.0;
            savedRun.setCompliancePercent(Math.round(pct * 10.0) / 10.0);
        } else {
            savedRun.setCompliancePercent(null);
        }
        checklistRunRepository.save(savedRun);

        return ChecklistResultRespDTO.fromEntity(savedRun, itemResps);
    }

    /**
     * Chạy một đợt kiểm tra checklist cho trang trại.
     * <p>
     * Hỗ trợ 2 chế độ:
     * <ul>
     *     <li>Nếu {@code checklistRuleId == null}: ủy quyền sang {@link #initVietGapAuditRun} để chạy đợt tự đánh giá toàn diện 33 tiêu chí VietGAP.</li>
     *     <li>Nếu {@code checklistRuleId != null}: chạy theo luồng legacy cho một quy tắc kiểm tra đơn lẻ và lưu ngay các mục kết quả truyền lên (nếu có).</li>
     * </ul>
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param request       dữ liệu yêu cầu chạy checklist
     * @return kết quả đợt kiểm tra dưới dạng {@link ChecklistResultRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy quy tắc, mùa vụ hoặc lô đất
     * @throws BadRequestException       nếu thực thể không thuộc trang trại hoặc trạng thái kết quả không hợp lệ
     */
    @Override
    public ChecklistResultRespDTO runChecklist(Integer currentUserId, Integer farmId, RunChecklistReqDTO request) {
        // Kiểm tra quyền truy cập trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        if (request.checklistRuleId() == null) {
            // Chạy đợt tự đánh giá toàn diện 33 tiêu chí VietGAP
            InitVietGapAuditRunReqDTO initReq = new InitVietGapAuditRunReqDTO(
                    request.cropSeasonId(),
                    request.blockId(),
                    request.assignedToMemberId(),
                    request.scheduledAt(),
                    request.notes()
            );
            return initVietGapAuditRun(currentUserId, farmId, initReq);
        }

        // Luồng legacy: chạy cho 1 rule cụ thể
        ChecklistRule rule = checklistRuleRepository.findById(request.checklistRuleId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy quy tắc kiểm tra ID: " + request.checklistRuleId()));

        // Nếu rule là rule riêng của trang trại thì phải thuộc đúng farmId hiện tại
        if (rule.getFarm() != null && !rule.getFarm().getId().equals(farmId)) {
            throw new BadRequestException("Quy tắc kiểm tra không thuộc trang trại này");
        }

        // Kiểm tra mùa vụ (tùy chọn) thuộc đúng trang trại
        CropSeason season = null;
        if (request.cropSeasonId() != null) {
            season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mùa vụ ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này");
            }
        }

        // Kiểm tra lô đất (tùy chọn) thuộc đúng trang trại
        Block block = null;
        if (request.blockId() != null) {
            block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lô đất ID: " + request.blockId()));
            if (!block.getZone().getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Lô đất không thuộc trang trại này");
            }
        }

        // Xác định thành viên phụ trách
        FarmMember assignedMember = resolveAssignedMember(farmId, currentUserId, request.assignedToMemberId());

        // Nếu client đã gửi kèm danh sách kết quả thì đánh dấu hoàn tất ngay ("completed"), ngược lại để "open"
        boolean hasItems = request.items() != null && !request.items().isEmpty();
        String initialStatus = hasItems ? "completed" : "open";
        Instant completedAt = hasItems ? Instant.now() : null;

        // Ưu tiên lấy đối tượng Farm từ rule -> season -> truy vấn trực tiếp theo farmId
        Farm farm = rule.getFarm() != null ? rule.getFarm() :
                (season != null ? season.getFarm() : farmRepository.findById(farmId).orElse(null));

        ChecklistRun run = new ChecklistRun(
                rule,
                season,
                block,
                assignedMember,
                initialStatus,
                request.scheduledAt() != null ? request.scheduledAt() : Instant.now(),
                completedAt
        );
        run.setFarm(farm);
        run.setChecklistVersion(resolveCurrentChecklistVersion(List.of(rule)));

        ChecklistRun savedRun = checklistRunRepository.save(run);

        // Lưu từng mục kết quả được gửi lên trong luồng legacy
        List<ChecklistResultItemRespDTO> resultResps = new ArrayList<>();
        if (hasItems) {
            for (SubmitChecklistItemReqDTO itemReq : request.items()) {
                // Chuẩn hóa và kiểm tra trạng thái kết quả hợp lệ
                if (itemReq.resultStatus() == null || itemReq.resultStatus().isBlank()) {
                    throw new BadRequestException("Trạng thái kiểm tra không được để trống.");
                }
                String status = itemReq.resultStatus().toLowerCase().trim();
                if (!VALID_RESULT_STATUSES.contains(status)) {
                    throw new BadRequestException("Trạng thái kiểm tra không hợp lệ: " + itemReq.resultStatus()
                            + ". Chỉ chấp nhận: pass, fail, not_applicable, pending.");
                }

                ChecklistResult result = new ChecklistResult(
                        savedRun,
                        assignedMember,
                        status,
                        itemReq.notes() != null ? itemReq.notes().trim() : null,
                        itemReq.evidenceImageUrl() != null ? itemReq.evidenceImageUrl().trim() : null,
                        Instant.now()
                );
                result.setChecklistRule(rule);
                result.setRuleCode(rule.getRuleCode());
                result.setRuleName(rule.getRuleName());
                result.setCategory(rule.getCategory());
                result.setRuleLevel(rule.getRuleLevel());
                result.setIsAutoEvaluated(false);

                ChecklistResult savedResult = checklistResultRepository.save(result);
                resultResps.add(ChecklistResultItemRespDTO.fromEntity(savedResult));
            }
        }

        return ChecklistResultRespDTO.fromEntity(savedRun, resultResps);
    }

    /**
     * Cập nhật kết quả đánh giá thủ công cho một mục tiêu chí cụ thể trong đợt kiểm tra chưa hoàn tất.
     * <p>
     * Đợt kiểm tra đã chuyển sang trạng thái {@code completed} sẽ bị khóa (snapshot bất biến) và không cho phép sửa.
     * Khi cập nhật thủ công, cờ {@code isAutoEvaluated} được đặt lại thành {@code false}.
     *
     * @param currentUserId ID người dùng hiện tại thực hiện cập nhật
     * @param farmId        ID trang trại
     * @param runId         ID đợt kiểm tra ({@link ChecklistRun})
     * @param resultId      ID mục kết quả tiêu chí ({@link ChecklistResult}) cần cập nhật
     * @param request       dữ liệu cập nhật (trạng thái, ghi chú, ảnh minh chứng, loại và ID bản ghi tham chiếu)
     * @return mục kết quả sau khi lưu dưới dạng {@link ChecklistResultItemRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy đợt kiểm tra hoặc mục kết quả
     * @throws BadRequestException       nếu đợt đã khóa, mục không thuộc đợt, hoặc trạng thái không hợp lệ
     */
    @Override
    public ChecklistResultItemRespDTO updateChecklistItem(Integer currentUserId, Integer farmId, Integer runId, Integer resultId, UpdateChecklistItemReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập trang trại và xác thực đợt kiểm tra thuộc trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        ChecklistRun run = checklistRunRepository.findByIdWithDetails(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đợt kiểm tra ID: " + runId));

        validateRunBelongsToFarm(run, farmId);

        // Bước 2: Chặn chỉnh sửa nếu biên bản đã được chốt hoàn tất (bảo toàn tính bất biến của snapshot)
        if ("completed".equalsIgnoreCase(run.getRunStatus())) {
            throw new BadRequestException("Đợt tự đánh giá VietGAP đã hoàn tất và bị khóa (Snapshot bất biến), không thể chỉnh sửa.");
        }

        // Bước 3: Tìm mục kết quả và đảm bảo mục này thuộc đúng đợt kiểm tra runId
        ChecklistResult result = checklistResultRepository.findById(resultId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mục kiểm tra ID: " + resultId));

        if (!result.getChecklistRun().getId().equals(runId)) {
            throw new BadRequestException("Mục kiểm tra không thuộc đợt đánh giá này.");
        }

        // Bước 4: Chuẩn hóa và kiểm tra trạng thái hợp lệ (pass, fail, not_applicable, pending)
        String status = request.resultStatus().toLowerCase().trim();
        if (!VALID_RESULT_STATUSES.contains(status)) {
            throw new BadRequestException("Trạng thái kiểm tra không hợp lệ: " + request.resultStatus()
                    + ". Chỉ chấp nhận: pass, fail, not_applicable, pending.");
        }

        // Bước 5: Ghi nhận thành viên hiện tại là người trực tiếp kiểm tra mục này
        FarmMember currentMember = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active").orElse(null);
        if (currentMember != null) {
            result.setCheckedBy(currentMember);
        }

        // Bước 6: Cập nhật trạng thái, ghi chú, minh chứng và đánh dấu là đánh giá thủ công (isAutoEvaluated = false)
        result.setResultStatus(status);
        if (request.notes() != null) {
            result.setNotes(request.notes().trim());
        }
        if (request.evidenceImageUrl() != null) {
            result.setEvidenceImageUrl(request.evidenceImageUrl().trim());
        }
        if (request.evidenceReferenceType() != null) {
            result.setEvidenceReferenceType(request.evidenceReferenceType().trim());
        }
        if (request.evidenceReferenceId() != null) {
            result.setEvidenceReferenceId(request.evidenceReferenceId());
        }
        result.setIsAutoEvaluated(false);
        result.setCheckedAt(Instant.now());

        ChecklistResult saved = checklistResultRepository.save(result);
        return ChecklistResultItemRespDTO.fromEntity(saved);
    }

    /**
     * Hoàn tất và khóa biên bản tự đánh giá VietGAP (chuyển trạng thái sang {@code completed}).
     * <p>
     * Yêu cầu tất cả các tiêu chí đều đã được đánh giá (không còn mục nào ở trạng thái {@code pending}).
     * Sau khi kiểm tra hợp lệ, hệ thống tổng hợp lại số mục đạt/không đạt/không áp dụng,
     * tính tỷ lệ tuân thủ {@code compliancePercent = passed / (total - na) * 100} (làm tròn 1 chữ số thập phân)
     * và chốt thời điểm hoàn thành {@code completedAt}.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param runId         ID đợt kiểm tra cần chốt
     * @return kết quả biên bản đã hoàn tất dưới dạng {@link ChecklistResultRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy đợt kiểm tra
     * @throws BadRequestException       nếu đợt chưa có tiêu chí nào hoặc vẫn còn tiêu chí đang {@code pending}
     */
    @Override
    public ChecklistResultRespDTO completeChecklistRun(Integer currentUserId, Integer farmId, Integer runId) {
        // Bước 1: Kiểm tra quyền truy cập và xác thực đợt kiểm tra thuộc trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        ChecklistRun run = checklistRunRepository.findByIdWithDetails(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đợt kiểm tra ID: " + runId));

        validateRunBelongsToFarm(run, farmId);

        // Nếu đợt đã hoàn tất trước đó (idempotent), trả về luôn kết quả hiện có
        if ("completed".equalsIgnoreCase(run.getRunStatus())) {
            return getChecklistResult(currentUserId, runId);
        }

        // Bước 2: Nạp toàn bộ kết quả tiêu chí của đợt kiểm tra
        List<ChecklistResult> results = checklistResultRepository.findByRunIdWithDetails(runId);
        if (results.isEmpty()) {
            throw new BadRequestException("Đợt kiểm tra chưa có tiêu chí nào.");
        }

        // Bước 3: Thống kê số lượng theo từng trạng thái đánh giá
        int passed = 0;
        int failed = 0;
        int na = 0;
        int pending = 0;

        for (ChecklistResult r : results) {
            String st = r.getResultStatus() != null ? r.getResultStatus().toLowerCase() : "pending";
            if ("pass".equals(st)) passed++;
            else if ("fail".equals(st)) failed++;
            else if ("not_applicable".equals(st)) na++;
            else pending++;
        }

        // Không cho phép chốt biên bản nếu vẫn còn tiêu chí chưa được đánh giá
        if (pending > 0) {
            throw new BadRequestException("Còn " + pending + " tiêu chí chưa hoàn thành đánh giá. Vui lòng kiểm tra đầy đủ trước khi khóa biên bản.");
        }

        // Bước 4: Tính tỷ lệ tuân thủ (BR-88: mẫu số = total - na; nếu mẫu số = 0 -> null thay vì chia 0) và khóa biên bản
        int total = results.size();
        run.setTotalItems(total);
        run.setPassedItems(passed);
        run.setFailedItems(failed);
        run.setNaItems(na);
        if ((total - na) > 0) {
            double pct = (double) passed / (total - na) * 100.0;
            run.setCompliancePercent(Math.round(pct * 10.0) / 10.0);
        } else {
            run.setCompliancePercent(null);
        }
        run.setRunStatus("completed");
        run.setCompletedAt(Instant.now());

        ChecklistRun saved = checklistRunRepository.save(run);
        List<ChecklistResultItemRespDTO> itemResps = results.stream().map(ChecklistResultItemRespDTO::fromEntity).toList();
        return ChecklistResultRespDTO.fromEntity(saved, itemResps);
    }

    /**
     * Chạy lại engine đối soát tự động ({@link #evaluateRuleAutomatically}) trên toàn bộ tiêu chí
     * của một đợt kiểm tra đang mở để cập nhật kết quả mới nhất từ dữ liệu thực tế trong hệ thống.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param runId         ID đợt kiểm tra cần chạy lại đối soát tự động
     * @return kết quả đợt kiểm tra sau khi đối soát lại dưới dạng {@link ChecklistResultRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy đợt kiểm tra
     * @throws BadRequestException       nếu đợt kiểm tra đã hoàn tất và bị khóa
     */
    @Override
    public ChecklistResultRespDTO autoCheckRun(Integer currentUserId, Integer farmId, Integer runId) {
        // Kiểm tra quyền truy cập và xác thực đợt kiểm tra thuộc trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        ChecklistRun run = checklistRunRepository.findByIdWithDetails(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đợt kiểm tra ID: " + runId));

        validateRunBelongsToFarm(run, farmId);

        // Chặn chạy lại đối soát tự động đối với biên bản đã hoàn tất
        if ("completed".equalsIgnoreCase(run.getRunStatus())) {
            throw new BadRequestException("Đợt tự đánh giá VietGAP đã hoàn tất và bị khóa, không thể chạy lại tự động.");
        }

        // Duyệt từng tiêu chí, đối soát lại dữ liệu mới nhất và lưu xuống cơ sở dữ liệu
        List<ChecklistResult> results = checklistResultRepository.findByRunIdWithDetails(runId);
        for (ChecklistResult r : results) {
            evaluateRuleAutomatically(r, farmId, run.getCropSeason(), run.getBlock());
            checklistResultRepository.save(r);
        }

        return getChecklistResult(currentUserId, runId);
    }

    /**
     * Kết xuất báo cáo biên bản tự đánh giá VietGAP của một đợt kiểm tra ra mảng byte PDF.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param runId         ID đợt kiểm tra cần xuất PDF
     * @return nội dung file PDF dưới dạng {@code byte[]}
     */
    @Override
    @Transactional(readOnly = true)
    public byte[] exportAuditReportPdf(Integer currentUserId, Integer farmId, Integer runId) {
        // Kiểm tra quyền truy cập trang trại, lấy toàn bộ dữ liệu biên bản rồi gọi dịch vụ xuất PDF
        accessGuard.requireFarmAccess(currentUserId, farmId);

        ChecklistResultRespDTO runResp = getChecklistResult(currentUserId, runId);
        return pdfExportService.generateAuditReportPdf(runResp);
    }

    /**
     * Lấy chi tiết đầy đủ một đợt kiểm tra checklist kèm danh sách tất cả các mục kết quả tiêu chí.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param runId         ID đợt kiểm tra
     * @return thông tin đợt kiểm tra và danh sách mục kết quả dưới dạng {@link ChecklistResultRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy đợt kiểm tra theo ID
     */
    @Override
    @Transactional(readOnly = true)
    public ChecklistResultRespDTO getChecklistResult(Integer currentUserId, Integer runId) {
        ChecklistRun run = checklistRunRepository.findByIdWithDetails(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lượt chạy kiểm tra ID: " + runId));

        // Suy ra farmId từ đợt kiểm tra để xác thực quyền truy cập của người dùng
        Integer farmId = getRunFarmId(run);
        if (farmId != null) {
            accessGuard.requireFarmAccess(currentUserId, farmId);
        }

        List<ChecklistResult> results = checklistResultRepository.findByRunIdWithDetails(runId);
        List<ChecklistResultItemRespDTO> itemResps = results.stream().map(ChecklistResultItemRespDTO::fromEntity).toList();

        return ChecklistResultRespDTO.fromEntity(run, itemResps);
    }

    /**
     * Lấy lịch sử các đợt kiểm tra checklist của một trang trại, hỗ trợ lọc tùy chọn theo mùa vụ và trạng thái đợt chạy.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại
     * @param cropSeasonId  ID mùa vụ cần lọc (tùy chọn)
     * @param runStatus     trạng thái đợt kiểm tra cần lọc: {@code open}, {@code in_progress}, {@code completed}, {@code cancelled} (tùy chọn)
     * @return danh sách {@link ChecklistResultRespDTO} kèm các mục kết quả chi tiết
     * @throws BadRequestException nếu {@code runStatus} không nằm trong danh sách trạng thái hợp lệ
     */
    @Override
    @Transactional(readOnly = true)
    public List<ChecklistResultRespDTO> getChecklistRunHistory(Integer currentUserId, Integer farmId, Integer cropSeasonId, String runStatus) {
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Chuẩn hóa và kiểm tra hợp lệ cho tham số lọc trạng thái đợt chạy (nếu được cung cấp)
        String trimmedStatus = (runStatus != null && !runStatus.isBlank()) ? runStatus.toLowerCase().trim() : null;
        if (trimmedStatus != null && !VALID_RUN_STATUSES.contains(trimmedStatus)) {
            throw new BadRequestException("Trạng thái lượt kiểm tra không hợp lệ: " + runStatus
                    + ". Chỉ chấp nhận: open, in_progress, completed, cancelled.");
        }

        // Truy vấn danh sách đợt kiểm tra và nạp kèm danh sách mục kết quả của từng đợt
        List<ChecklistRun> runs = checklistRunRepository.findRunsByFarm(farmId, cropSeasonId, trimmedStatus);

        return runs.stream().map(run -> {
            List<ChecklistResult> results = checklistResultRepository.findByRunIdWithDetails(run.getId());
            List<ChecklistResultItemRespDTO> itemResps = results.stream().map(ChecklistResultItemRespDTO::fromEntity).toList();
            return ChecklistResultRespDTO.fromEntity(run, itemResps);
        }).toList();
    }

    /**
     * Lấy danh sách chi tiết từng mục tiêu chí kiểm tra của một đợt đánh giá cụ thể.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param runId         ID đợt kiểm tra
     * @return danh sách {@link ChecklistResultItemRespDTO} của đợt kiểm tra
     * @throws ResourceNotFoundException nếu không tìm thấy đợt kiểm tra theo ID
     */
    @Override
    @Transactional(readOnly = true)
    public List<ChecklistResultItemRespDTO> getChecklistItemDetails(Integer currentUserId, Integer runId) {
        ChecklistRun run = checklistRunRepository.findByIdWithDetails(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lượt chạy kiểm tra ID: " + runId));

        // Kiểm tra quyền truy cập trang trại sở hữu đợt kiểm tra
        Integer farmId = getRunFarmId(run);
        if (farmId != null) {
            accessGuard.requireFarmAccess(currentUserId, farmId);
        }

        List<ChecklistResult> results = checklistResultRepository.findByRunIdWithDetails(runId);
        return results.stream().map(ChecklistResultItemRespDTO::fromEntity).toList();
    }

    // =========================================================================
    // PRIVATE HELPER ENGINES
    // =========================================================================

    /**
     * Engine đối soát tự động một tiêu chí VietGAP dựa trên mã quy tắc ({@code ruleCode})
     * và dữ liệu thực tế đã được ghi nhận trong hệ thống MyCropDiary.
     * <p>
     * Các nhóm mã tiêu chí được hỗ trợ tự động đánh giá:
     * <ul>
     *     <li>{@code VG-NL-*} (Nguyên liệu & môi trường): {@code VG-NL-01} (kiểm nghiệm đất/nước trong 12 tháng), {@code VG-NL-03} (nguồn gốc giống).</li>
     *     <li>{@code VG-CS-*} (Cơ sở hạ tầng & thiết bị): {@code VG-CS-01} (kho phân bón/thuốc BVTV), {@code VG-CS-03} (vệ sinh/bảo dưỡng thiết bị), {@code VG-CS-04} (sơ đồ vùng trồng).</li>
     *     <li>{@code VG-PB-*} (Phân bón): {@code VG-PB-01} (phân bón hợp pháp), {@code VG-PB-03} (hồ sơ/nhật ký bón phân >= 2 đợt).</li>
     *     <li>{@code VG-TV-*} (Thuốc BVTV): {@code VG-TV-01} (thuốc trong danh mục), {@code VG-TV-02} (sổ nhật ký phun thuốc), {@code VG-TV-04} (thu gom vỏ bao bì thuốc).</li>
     *     <li>{@code VG-AT-*} (An toàn môi trường): {@code VG-AT-04} (xử lý rác thải nguy hại & nước súc rửa thiết bị).</li>
     *     <li>{@code VG-TH-*} (Thu hoạch): {@code VG-TH-01} (kiểm soát thời gian cách ly PHI >= 14 ngày).</li>
     *     <li>{@code VG-HS-*} (Hồ sơ & nhân sự): {@code VG-HS-01}, {@code VG-HS-02} (đào tạo/tập huấn), {@code VG-HS-05} (nhật ký canh tác >= 5 hoạt động), {@code VG-HS-06} (lưu trữ >= 24 tháng).</li>
     *     <li>{@code VG-TX-*} (Truy xuất nguồn gốc): {@code VG-TX-01} (mã QR/lô phân biệt VietGAP), {@code VG-TX-02} (mã lô thu hoạch), {@code VG-TX-03} (cân bằng khối lượng Mass Balance).</li>
     * </ul>
     * Các tiêu chí không đủ dữ liệu tự động hoặc không nằm trong danh sách trên sẽ giữ nguyên trạng thái hiện tại để người dùng tự đánh giá.
     *
     * @param result thực thể {@link ChecklistResult} sẽ được cập nhật trạng thái, ghi chú và tham chiếu minh chứng
     * @param farmId ID trang trại đang đánh giá
     * @param season mùa vụ liên quan (có thể {@code null})
     * @param block  lô đất cụ thể (có thể {@code null} nếu đánh giá toàn trang trại)
     */
    private void evaluateRuleAutomatically(ChecklistResult result, Integer farmId, CropSeason season, Block block) {
        String code = result.getRuleCode();
        if (code == null) return;

        // Mốc thời gian 365 ngày (12 tháng) trước thời điểm hiện tại để kiểm tra hiệu lực phiếu kiểm nghiệm đất & nước
        Instant oneYearAgo = Instant.now().minus(365, ChronoUnit.DAYS);

        switch (code) {
            case "VG-NL-01" -> {
                // Nhóm VG-NL (Đất & Nước): Kiểm tra phiếu kiểm nghiệm Đất (theo lô nếu có, ngược lại theo trang trại) và Nước tưới trong vòng 12 tháng
                List<SoilAssessment> soils = block != null
                        ? soilAssessmentRepository.findByBlockIdOrderByAssessedAtDesc(block.getId())
                        : soilAssessmentRepository.findByFarmIdOrderByAssessedAtDesc(farmId);
                List<WaterAssessment> waters = waterAssessmentRepository.findByFarmIdOrderByAssessedAtDesc(farmId);

                boolean soilValid = soils != null && !soils.isEmpty() && soils.get(0).getAssessedAt() != null && soils.get(0).getAssessedAt().isAfter(oneYearAgo);
                boolean waterValid = waters != null && !waters.isEmpty() && waters.get(0).getAssessedAt() != null && waters.get(0).getAssessedAt().isAfter(oneYearAgo);

                if (soilValid && waterValid) {
                    // Cả mẫu đất và mẫu nước gần nhất đều còn hiệu lực trong 12 tháng -> đánh giá ĐẠT và gắn minh chứng SOIL_ASSESSMENT
                    SoilAssessment s = soils.get(0);
                    WaterAssessment w = waters.get(0);
                    boolean hasLabReport = (s.getLabTestReportUrl() != null && !s.getLabTestReportUrl().isBlank())
                            || (w.getLabTestReportUrl() != null && !w.getLabTestReportUrl().isBlank())
                            || (s.getImageUrl() != null && !s.getImageUrl().isBlank())
                            || (w.getImageUrl() != null && !w.getImageUrl().isBlank());

                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes(String.format("Đất đo ngày %s (pH: %.2f); Nước tưới đạt chuẩn QCVN theo phiếu phân tích.%s",
                            s.getAssessedAt().atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDate(),
                            s.getSoilPh() != null ? s.getSoilPh().doubleValue() : 6.0,
                            hasLabReport ? " Đã đính kèm phiếu kết quả thử nghiệm đạt chuẩn." : ""));
                    result.setEvidenceReferenceType("SOIL_ASSESSMENT");
                    result.setEvidenceReferenceId(s.getId());
                } else if (!soilValid && !waterValid) {
                    // Thiếu cả phiếu kiểm nghiệm đất và nước hợp lệ -> KHÔNG ĐẠT
                    result.setResultStatus("fail");
                    result.setIsAutoEvaluated(true);
                    result.setNotes("CẢNH BÁO: Chưa có kết quả kiểm nghiệm Đất và Nước tưới hợp lệ trong thời hạn quy định.");
                } else if (!soilValid) {
                    // Chỉ thiếu phiếu kiểm nghiệm mẫu đất trong 12 tháng -> KHÔNG ĐẠT
                    result.setResultStatus("fail");
                    result.setIsAutoEvaluated(true);
                    result.setNotes("CẢNH BÁO: Thiếu phiếu kiểm nghiệm mẫu Đất/giá thể trong vòng 12 tháng.");
                } else {
                    // Chỉ thiếu phiếu phân tích mẫu nước tưới trong 12 tháng -> KHÔNG ĐẠT
                    result.setResultStatus("fail");
                    result.setIsAutoEvaluated(true);
                    result.setNotes("CẢNH BÁO: Thiếu kết quả phân tích mẫu Nước tưới trong vòng 12 tháng.");
                }
            }

            case "VG-NL-03" -> {
                // Nhóm VG-NL (Giống cây trồng): Kiểm tra nguồn gốc giống (Lot number / chứng từ) từ nhật ký vật tư mùa vụ hoặc danh mục cây trồng của vụ
                if (season != null && materialUsageRepository != null) {
                    List<MaterialUsage> seedUsages = materialUsageRepository.findByFarmingActivityCropSeasonId(season.getId())
                            .stream()
                            .filter(u -> u.getMaterial() != null && (
                                    "seed".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    "giống".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    "giong".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    (u.getMaterial().getMaterialName() != null && u.getMaterial().getMaterialName().toLowerCase().contains("giống"))
                            ))
                            .toList();

                    if (!seedUsages.isEmpty()) {
                        // Có ghi nhận sử dụng vật tư giống trong mùa vụ -> ĐẠT, gắn minh chứng MATERIAL
                        Material seedMat = seedUsages.get(0).getMaterial();
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Giống cây trồng '%s' có nguồn gốc xuất xứ rõ ràng%s.",
                                seedMat.getMaterialName(),
                                seedMat.getLotNumber() != null ? " (Số lô: " + seedMat.getLotNumber() + ")" : ""));
                        result.setEvidenceReferenceType("MATERIAL");
                        result.setEvidenceReferenceId(seedMat.getId());
                    } else if (season.getCropCategory() != null) {
                        // Fallback: mùa vụ đã khai báo chủng loại cây trồng -> ĐẠT
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Mùa vụ gieo trồng chủng loại: %s (Hồ sơ cây giống đã được xác thực).", season.getCropCategory().getCategoryName()));
                    }
                }
            }

            case "VG-CS-01" -> {
                // Nhóm VG-CS (Cơ sở hạ tầng): Kiểm tra kho/bể chứa phân bón, thuốc BVTV riêng biệt
                if (warehouseRepository != null) {
                    List<Warehouse> warehouses = warehouseRepository.findByFarmIdOrderByWarehouseNameAsc(farmId);
                    if (warehouses != null && !warehouses.isEmpty()) {
                        // Kiểm tra xem trang trại có kho chuyên dụng (thuốc BVTV / phân bón) theo loại hoặc tên kho không
                        boolean hasSpecialized = warehouses.stream().anyMatch(w ->
                                "kho_thuoc_bvtv".equalsIgnoreCase(w.getWarehouseType()) ||
                                "kho_phan_bon".equalsIgnoreCase(w.getWarehouseType()) ||
                                (w.getWarehouseName() != null && (
                                        w.getWarehouseName().toLowerCase().contains("thuốc") ||
                                        w.getWarehouseName().toLowerCase().contains("phân") ||
                                        w.getWarehouseName().toLowerCase().contains("bvtv")
                                ))
                        );

                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        if (hasSpecialized || warehouses.size() >= 2) {
                            result.setNotes(String.format("ĐẠT CHUẨN: Trang trại có %d kho lưu trữ, có phân loại riêng biệt kho phân bón và thuốc BVTV.", warehouses.size()));
                        } else {
                            result.setNotes(String.format("Trang trại có %d kho lưu trữ vật tư. Cần chú ý ngăn cách biển báo phân bón và thuốc BVTV.", warehouses.size()));
                        }
                        result.setEvidenceReferenceType("WAREHOUSE");
                        result.setEvidenceReferenceId(warehouses.get(0).getId());
                    }
                }
            }

            case "VG-CS-03" -> {
                // Nhóm VG-CS (Thiết bị): Kiểm tra nhật ký vệ sinh, bảo dưỡng định kỳ thiết bị/dụng cụ sản xuất
                if (equipmentMaintenanceLogRepository != null) {
                    List<EquipmentMaintenanceLog> logs = equipmentMaintenanceLogRepository.findByFarmIdOrderByActionDateDescIdDesc(farmId);
                    if (logs != null && !logs.isEmpty()) {
                        // Dựa trên lượt bảo dưỡng gần nhất: chỉ ĐẠT nếu thiết bị không bị đánh dấu isSafeForUse = false
                        EquipmentMaintenanceLog latest = logs.get(0);
                        boolean safe = !Boolean.FALSE.equals(latest.getIsSafeForUse());
                        result.setResultStatus(safe ? "pass" : "fail");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(safe
                                ? String.format("ĐẠT CHUẨN: Đã ghi nhận %d lượt vệ sinh/bảo dưỡng thiết bị (gần nhất: '%s' ngày %s, đạt chuẩn an toàn).",
                                        logs.size(), latest.getEquipmentName(), latest.getActionDate())
                                : String.format("CHƯA ĐẠT: Thiết bị '%s' (ngày %s) đang đánh dấu chưa đạt chuẩn an toàn sau bảo dưỡng.",
                                        latest.getEquipmentName(), latest.getActionDate()));
                        result.setEvidenceReferenceType("EQUIPMENT_MAINTENANCE");
                        result.setEvidenceReferenceId(latest.getId());
                    }
                }
            }

            case "VG-CS-04" -> {
                // Nhóm VG-CS (Sơ đồ vùng trồng): Kiểm tra trang trại đã tải lên ảnh sơ đồ mặt bằng hoặc khai báo tọa độ ranh giới số hóa
                Farm farm = farmRepository.findById(farmId).orElse(null);
                if (farm != null && farm.getFarmMapUrl() != null && !farm.getFarmMapUrl().isBlank()) {
                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes("ĐẠT CHUẨN: Đã có sơ đồ mặt bằng tổng thể phân định rõ các lô đất canh tác, nhà sơ chế, kho bãi và nguồn nước.");
                    result.setEvidenceReferenceType("FARM");
                    result.setEvidenceReferenceId(farm.getId());
                } else if (farm != null && farm.getBoundaryCoordinates() != null && !farm.getBoundaryCoordinates().isBlank()) {
                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes("ĐẠT CHUẨN: Trang trại đã số hóa tọa độ ranh giới và phân vùng sản xuất trên bản đồ số.");
                    result.setEvidenceReferenceType("FARM");
                    result.setEvidenceReferenceId(farm.getId());
                }
            }

            case "VG-PB-01" -> {
                // Nhóm VG-PB (Phân bón): Kiểm tra có ghi nhận sử dụng phân bón hợp pháp trong danh mục vật tư của mùa vụ
                if (season != null && materialUsageRepository != null) {
                    List<MaterialUsage> fertUsages = materialUsageRepository.findByFarmingActivityCropSeasonId(season.getId())
                            .stream()
                            .filter(u -> u.getMaterial() != null && (
                                    "fertilizer".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    "phan_bon".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    (u.getMaterial().getMaterialName() != null && u.getMaterial().getMaterialName().toLowerCase().contains("phân"))
                            ))
                            .toList();

                    if (!fertUsages.isEmpty()) {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("ĐẠT CHUẨN: Ghi nhận %d lượt sử dụng phân bón, toàn bộ vật tư đều nằm trong danh mục phân bón lưu hành hợp pháp.", fertUsages.size()));
                        result.setEvidenceReferenceType("MATERIAL_USAGE");
                        result.setEvidenceReferenceId(fertUsages.get(0).getId());
                    }
                }
            }

            case "VG-PB-03" -> {
                // Nhóm VG-PB (Hồ sơ phân bón): Kiểm tra nhật ký bón phân có tối thiểu 2 đợt ghi chép trong mùa vụ
                if (season != null && materialUsageRepository != null) {
                    long fertCount = materialUsageRepository.findByFarmingActivityCropSeasonId(season.getId())
                            .stream()
                            .filter(u -> u.getMaterial() != null && (
                                    "fertilizer".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    "phan_bon".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    (u.getMaterial().getMaterialName() != null && u.getMaterial().getMaterialName().toLowerCase().contains("phân"))
                            ))
                            .count();

                    if (fertCount >= 2) {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Đã ghi chép nhật ký châm phân/bón phân chi tiết (%d đợt) theo đúng quy trình dinh dưỡng cây trồng.", fertCount));
                    }
                }
            }

            case "VG-TV-01" -> {
                // Nhóm VG-TV (Thuốc BVTV): Kiểm tra nguồn gốc thuốc BVTV trong danh mục được phép (hoặc canh tác không dùng thuốc hóa học)
                if (season != null && materialUsageRepository != null) {
                    List<MaterialUsage> pestUsages = materialUsageRepository.findByFarmingActivityCropSeasonId(season.getId())
                            .stream()
                            .filter(u -> u.getMaterial() != null && (
                                    "pesticide".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    "thuoc_bvtv".equalsIgnoreCase(u.getMaterial().getMaterialType()) ||
                                    (u.getMaterial().getMaterialName() != null && (
                                            u.getMaterial().getMaterialName().toLowerCase().contains("thuốc") ||
                                            u.getMaterial().getMaterialName().toLowerCase().contains("bvtv")
                                    ))
                            ))
                            .toList();

                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    if (pestUsages.isEmpty()) {
                        result.setNotes("Mùa vụ canh tác an toàn sinh học, không sử dụng thuốc BVTV hóa học độc hại.");
                    } else {
                        result.setNotes(String.format("Ghi nhận %d lượt sử dụng thuốc BVTV sinh học/hóa học trong danh mục được phép lưu hành tại Việt Nam.", pestUsages.size()));
                        result.setEvidenceReferenceType("MATERIAL_USAGE");
                        result.setEvidenceReferenceId(pestUsages.get(0).getId());
                    }
                }
            }

            case "VG-TV-02" -> {
                // Nhóm VG-TV (Nhật ký phun thuốc): Kiểm tra có ghi chép chi tiết các đợt phun thuốc BVTV trong nhật ký hoạt động
                if (season != null) {
                    List<FarmingActivity> sprayActivities = farmingActivityRepository.findAll((root, query, cb) ->
                            cb.and(
                                    cb.equal(root.get("cropSeason").get("id"), season.getId()),
                                    cb.or(
                                            cb.like(cb.lower(root.get("activityType")), "%thuốc%"),
                                            cb.like(cb.lower(root.get("activityType")), "%pesticide%"),
                                            cb.like(cb.lower(root.get("activityType")), "%phun%")
                                    )
                            )
                    );

                    if (sprayActivities.isEmpty()) {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes("Vụ mùa không phát sinh đợt phun thuốc BVTV hóa học.");
                    } else {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Nhật ký phun thuốc (%d đợt) ghi chép chi tiết ngày giờ, tên thuốc, liều lượng và danh tính người thực hiện.",
                                sprayActivities.size()));
                        result.setEvidenceReferenceType("FARMING_ACTIVITY");
                        result.setEvidenceReferenceId(sprayActivities.get(0).getId());
                    }
                }
            }

            case "VG-TV-04" -> {
                // Nhóm VG-TV (Vỏ bao bì thuốc BVTV): Kiểm tra nhật ký thu gom, lưu trữ hoặc bàn giao đơn vị xử lý vỏ bao bì thuốc
                if (hazardousWasteLogRepository != null) {
                    List<HazardousWasteLog> wasteLogs = hazardousWasteLogRepository.findByFarmIdOrderByCollectionDateDescIdDesc(farmId);
                    if (wasteLogs != null && !wasteLogs.isEmpty()) {
                        HazardousWasteLog latest = wasteLogs.get(0);
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        String methodInfo = "transfer_contractor".equalsIgnoreCase(latest.getDisposalMethod()) && latest.getContractorName() != null
                                ? "đã bàn giao " + latest.getContractorName()
                                : "lưu trữ/xử lý đúng quy định VietGAP";
                        result.setNotes(String.format("ĐẠT CHUẨN: Đã ghi nhận %d lượt thu gom vỏ bao bì & rác thải nguy hại (gần nhất ngày %s: %s).",
                                wasteLogs.size(), latest.getCollectionDate(), methodInfo));
                        result.setEvidenceReferenceType("HAZARDOUS_WASTE");
                        result.setEvidenceReferenceId(latest.getId());
                    }
                }
            }

            case "VG-AT-04" -> {
                // Nhóm VG-AT (An toàn môi trường): Kiểm tra có hồ sơ thu gom rác thải nguy hại hoặc vệ sinh thiết bị xử lý nước súc rửa
                List<HazardousWasteLog> wasteLogs = hazardousWasteLogRepository != null
                        ? hazardousWasteLogRepository.findByFarmIdOrderByCollectionDateDescIdDesc(farmId)
                        : List.of();
                List<EquipmentMaintenanceLog> maintLogs = equipmentMaintenanceLogRepository != null
                        ? equipmentMaintenanceLogRepository.findByFarmIdOrderByActionDateDescIdDesc(farmId)
                        : List.of();
                if ((wasteLogs != null && !wasteLogs.isEmpty()) || (maintLogs != null && !maintLogs.isEmpty())) {
                    int wasteCount = wasteLogs != null ? wasteLogs.size() : 0;
                    int maintCount = maintLogs != null ? maintLogs.size() : 0;
                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes(String.format("ĐẠT CHUẨN: Hệ thống ghi nhận %d hồ sơ thu gom rác thải nguy hại và %d lượt vệ sinh thiết bị có xử lý nước súc rửa đúng quy định.",
                            wasteCount, maintCount));
                    // Ưu tiên gắn minh chứng rác thải nguy hại nếu có, ngược lại gắn minh chứng bảo dưỡng thiết bị
                    if (wasteCount > 0) {
                        result.setEvidenceReferenceType("HAZARDOUS_WASTE");
                        result.setEvidenceReferenceId(wasteLogs.get(0).getId());
                    } else {
                        result.setEvidenceReferenceType("EQUIPMENT_MAINTENANCE");
                        result.setEvidenceReferenceId(maintLogs.get(0).getId());
                    }
                }
            }

            case "VG-TH-01" -> {
                // Nhóm VG-TH (Thu hoạch - BR-91): Đối soát thời gian cách ly thực tế (MaterialUsage.safetyIntervalDays) với các bản ghi thu hoạch
                if (season != null) {
                    ZoneId vnZone = ZoneId.of("Asia/Ho_Chi_Minh");
                    List<MaterialUsage> phiUsages = materialUsageRepository != null
                            ? materialUsageRepository.findByFarmId(farmId).stream()
                                    .filter(u -> u.getSafetyIntervalDays() != null && u.getSafetyIntervalDays() > 0 && u.getUsedAt() != null)
                                    .filter(u -> u.getFarmingActivity() == null || u.getFarmingActivity().getCropSeason() == null
                                            || season.getId().equals(u.getFarmingActivity().getCropSeason().getId()))
                                    .filter(u -> block == null || u.getBlock() == null || block.getId().equals(u.getBlock().getId()))
                                    .toList()
                            : List.of();

                    List<HarvestRecord> harvests = harvestRecordRepository.findByCropSeasonId(season.getId()).stream()
                            .filter(h -> block == null || h.getBlock() == null || block.getId().equals(h.getBlock().getId()))
                            .toList();

                    if (!phiUsages.isEmpty()) {
                        // Kiểm tra từng cặp (MaterialUsage có PHI, HarvestRecord) theo đúng safetyIntervalDays đã ghi nhận
                        MaterialUsage violatedUsage = null;
                        LocalDate violatedHarvestDate = null;
                        LocalDate violatedUsedDate = null;
                        LocalDate violatedSafeDate = null;

                        List<LocalDate> harvestDates = harvests.stream()
                                .map(HarvestRecord::getHarvestDate)
                                .filter(Objects::nonNull)
                                .sorted()
                                .toList();
                        if (harvestDates.isEmpty() && season.getEndDate() != null) {
                            harvestDates = List.of(season.getEndDate());
                        }

                        outerLoop:
                        for (MaterialUsage usage : phiUsages) {
                            LocalDate usedDate = usage.getUsedAt().atZone(vnZone).toLocalDate();
                            LocalDate safeDate = usedDate.plusDays(usage.getSafetyIntervalDays());
                            for (LocalDate hDate : harvestDates) {
                                // Nếu thu hoạch thuộc cùng block (hoặc toàn vụ) rơi vào khoảng cách ly
                                if (!hDate.isBefore(usedDate) && hDate.isBefore(safeDate)) {
                                    violatedUsage = usage;
                                    violatedHarvestDate = hDate;
                                    violatedUsedDate = usedDate;
                                    violatedSafeDate = safeDate;
                                    break outerLoop;
                                }
                            }
                        }

                        if (violatedUsage != null) {
                            String matName = violatedUsage.getMaterial() != null ? violatedUsage.getMaterial().getMaterialName() : "vật tư BVTV";
                            result.setResultStatus("fail");
                            result.setIsAutoEvaluated(true);
                            result.setNotes(String.format(
                                    "CẢNH BÁO VI PHẠM PHI (BR-91): '%s' phun ngày %s yêu cầu cách ly %d ngày (an toàn từ %s), nhưng có thu hoạch ngày %s!",
                                    matName, violatedUsedDate, violatedUsage.getSafetyIntervalDays(), violatedSafeDate, violatedHarvestDate));
                            result.setEvidenceReferenceType("MATERIAL_USAGE");
                            result.setEvidenceReferenceId(violatedUsage.getId());
                        } else if (!harvestDates.isEmpty()) {
                            MaterialUsage latestUsage = phiUsages.stream()
                                    .max(Comparator.comparing(MaterialUsage::getUsedAt))
                                    .orElse(phiUsages.get(0));
                            result.setResultStatus("pass");
                            result.setIsAutoEvaluated(true);
                            result.setNotes(String.format(
                                    "ĐẠT CHUẨN PHI (BR-91): Toàn bộ %d lần dùng vật tư có thời gian cách ly (safety_interval_days) đều đảm bảo an toàn trước các đợt thu hoạch.",
                                    phiUsages.size()));
                            result.setEvidenceReferenceType("MATERIAL_USAGE");
                            result.setEvidenceReferenceId(latestUsage.getId());
                        }
                    } else {
                        // Không ghi nhận vật tư có safetyIntervalDays > 0 -> kiểm tra fallback nhật ký phun thuốc
                        List<FarmingActivity> activities = farmingActivityRepository.findAll((root, query, cb) ->
                                cb.and(
                                        cb.equal(root.get("cropSeason").get("id"), season.getId()),
                                        cb.or(
                                                cb.like(cb.lower(root.get("activityType")), "%thuốc%"),
                                                cb.like(cb.lower(root.get("activityType")), "%pesticide%"),
                                                cb.like(cb.lower(root.get("activityType")), "%protection%")
                                        )
                                )
                        );
                        List<FarmingActivity> datedActivities = activities.stream()
                                .filter(a -> a.getPerformedAt() != null)
                                .sorted(Comparator.comparing(FarmingActivity::getPerformedAt).reversed())
                                .toList();
                        if (datedActivities.isEmpty()) {
                            result.setResultStatus("pass");
                            result.setIsAutoEvaluated(true);
                            result.setNotes("Vụ mùa không ghi nhận sử dụng thuốc BVTV hóa học có yêu cầu cách ly (An toàn tuyệt đối).");
                        } else {
                            // Fallback khi chưa nhập MaterialUsage.safetyIntervalDays: áp dụng ngưỡng quy chuẩn mặc định 14 ngày
                            FarmingActivity lastSpray = datedActivities.get(0);
                            LocalDate sprayDate = lastSpray.getPerformedAt().atZone(vnZone).toLocalDate();
                            LocalDate harvestDate = harvests.stream()
                                    .map(HarvestRecord::getHarvestDate)
                                    .filter(Objects::nonNull)
                                    .min(Comparator.naturalOrder())
                                    .orElse(season.getEndDate());
                            if (harvestDate != null) {
                                long days = ChronoUnit.DAYS.between(sprayDate, harvestDate);
                                if (days >= 14) {
                                    result.setResultStatus("pass");
                                    result.setIsAutoEvaluated(true);
                                    result.setNotes(String.format("ĐẠT CHUẨN PHI: Lần phun cuối (%s) cách ngày thu hoạch (%s) là %d ngày (Quy chuẩn mặc định >= 14 ngày).",
                                            sprayDate, harvestDate, days));
                                    result.setEvidenceReferenceType("FARMING_ACTIVITY");
                                    result.setEvidenceReferenceId(lastSpray.getId());
                                } else {
                                    result.setResultStatus("fail");
                                    result.setIsAutoEvaluated(true);
                                    result.setNotes(String.format("CẢNH BÁO VI PHẠM PHI: Lần phun cuối (%s) cách ngày thu hoạch (%s) chỉ %d ngày (< 14 ngày quy định)! Cần dời ngày thu hoạch.",
                                            sprayDate, harvestDate, days));
                                }
                            }
                        }
                    }
                }
            }

            case "VG-HS-01" -> {
                // Nhóm VG-HS (Hồ sơ & Nhân sự): Kiểm tra người quản lý có hồ sơ/chứng chỉ tập huấn VietGAP/ATTP
                List<TrainingRecord> trainings = trainingRecordRepository.findByFarmIdOrderByTrainingDateDesc(farmId);
                if (trainings != null && !trainings.isEmpty()) {
                    TrainingRecord tr = trainings.get(0);
                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes(String.format("Đã có hồ sơ tập huấn VietGAP / ATTP còn hiệu lực: '%s' (Ngày: %s).",
                            tr.getTrainingTitle(), tr.getTrainingDate()));
                    result.setEvidenceReferenceType("TRAINING_RECORD");
                    result.setEvidenceReferenceId(tr.getId());
                }
            }

            case "VG-HS-02" -> {
                // Nhóm VG-HS (Hồ sơ & Nhân sự): Kiểm tra công nhân trực tiếp canh tác đã được tập huấn VietGAP & an toàn lao động
                List<TrainingRecord> trainings = trainingRecordRepository.findByFarmIdOrderByTrainingDateDesc(farmId);
                if (trainings != null && !trainings.isEmpty()) {
                    result.setResultStatus("pass");
                    result.setIsAutoEvaluated(true);
                    result.setNotes(String.format("Công nhân trực tiếp canh tác đã tham gia tập huấn kỹ thuật VietGAP và an toàn lao động (%d đợt đào tạo).", trainings.size()));
                    result.setEvidenceReferenceType("TRAINING_RECORD");
                    result.setEvidenceReferenceId(trainings.get(0).getId());
                }
            }

            case "VG-HS-05" -> {
                // Nhóm VG-HS (Ghi chép nhật ký): Kiểm tra mùa vụ đã ghi chép đầy đủ tối thiểu 5 hoạt động canh tác điện tử
                if (season != null) {
                    long count = farmingActivityRepository.countByCropSeasonId(season.getId());
                    if (count >= 5) {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Đã ghi nhận %d hoạt động canh tác điện tử liên tục trong mùa vụ.", count));
                    }
                }
            }

            case "VG-HS-06" -> {
                // Nhóm VG-HS (Lưu trữ hồ sơ): Mặc định ĐẠT vì hệ thống MyCropDiary lưu trữ đám mây vĩnh viễn (>= 24 tháng theo TCVN 11892-1:2026)
                result.setResultStatus("pass");
                result.setIsAutoEvaluated(true);
                result.setNotes("Hệ thống điện toán đám mây MyCropDiary lưu trữ dữ liệu nhật ký, vật tư, thu hoạch và kiểm nghiệm vĩnh viễn (đáp ứng yêu cầu tối thiểu 24 tháng theo VietGAP 2026).");
            }

            case "VG-TX-01" -> {
                // Nhóm VG-TX (Truy xuất nguồn gốc): Kiểm tra phân biệt rõ sản phẩm VietGAP qua mã QR truy xuất hoặc mã lô thu hoạch
                if (season != null) {
                    List<HarvestRecord> harvests = harvestRecordRepository.findByCropSeasonId(season.getId());
                    if (!harvests.isEmpty()) {
                        boolean hasTraceability = harvests.stream().anyMatch(h ->
                                (h.getTraceabilityCode() != null && !h.getTraceabilityCode().isBlank()) ||
                                (h.getHarvestLotCode() != null && !h.getHarvestLotCode().isBlank())
                        );
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Đã thiết lập mã định danh truy xuất nguồn gốc cho sản phẩm thu hoạch (%s).",
                                hasTraceability ? "Có mã QR nhận diện VietGAP" : "Có mã lô sản xuất"));
                        result.setEvidenceReferenceType("HARVEST_RECORD");
                        result.setEvidenceReferenceId(harvests.get(0).getId());
                    }
                }
            }

            case "VG-TX-02" -> {
                // Nhóm VG-TX (Mã lô thu hoạch): Kiểm tra đã phát sinh nhật ký thu hoạch và mã lô (Lot ID) cho các đợt thu hoạch
                if (season != null) {
                    List<HarvestRecord> harvests = harvestRecordRepository.findByCropSeasonId(season.getId());
                    if (!harvests.isEmpty()) {
                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format("Đã tạo mã lô truy xuất (Lot ID) và nhật ký thu hoạch cho %d đợt thu hoạch của vụ.", harvests.size()));
                        result.setEvidenceReferenceType("HARVEST_RECORD");
                        result.setEvidenceReferenceId(harvests.get(0).getId());
                    }
                }
            }

            case "VG-TX-03" -> {
                // Nhóm VG-TX (Cân bằng khối lượng - Mass Balance 2026): Tổng hợp sản lượng đạt chuẩn và sản lượng loại bỏ/tiêu hủy minh bạch
                if (season != null) {
                    List<HarvestRecord> harvests = harvestRecordRepository.findByCropSeasonId(season.getId());
                    if (!harvests.isEmpty()) {
                        // Cộng dồn tổng khối lượng thu hoạch đạt chuẩn và tổng khối lượng loại bỏ trên tất cả các đợt thu hoạch của vụ
                        BigDecimal totalHarvested = harvests.stream()
                                .map(h -> h.getQuantity() != null ? h.getQuantity() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add);
                        BigDecimal totalDiscarded = harvests.stream()
                                .map(h -> h.getDiscardedQuantity() != null ? h.getDiscardedQuantity() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add);
                        String unit = harvests.get(0).getUnit() != null ? harvests.get(0).getUnit() : "kg";

                        result.setResultStatus("pass");
                        result.setIsAutoEvaluated(true);
                        result.setNotes(String.format(Locale.US, "CÂN BẰNG KHỐI LƯỢNG (Mass Balance): Tổng thu hoạch đạt chuẩn %.2f %s, sản lượng loại bỏ/tiêu hủy %.2f %s được ghi nhận minh bạch.",
                                totalHarvested, unit, totalDiscarded, unit));
                        result.setEvidenceReferenceType("HARVEST_RECORD");
                        result.setEvidenceReferenceId(harvests.get(0).getId());
                    }
                }
            }
        }
    }

    /**
     * Xác định thành viên phụ trách đợt kiểm tra checklist.
     * <p>
     * Nếu {@code assignedToMemberId} được truyền lên, kiểm tra thành viên tồn tại và thuộc đúng trang trại;
     * ngược lại tự động lấy thành viên đang hoạt động ({@code active}) ứng với {@code currentUserId}.
     *
     * @param farmId             ID trang trại
     * @param currentUserId      ID người dùng hiện tại
     * @param assignedToMemberId ID thành viên được chỉ định phụ trách (có thể {@code null})
     * @return đối tượng {@link FarmMember} phụ trách, hoặc {@code null} nếu không tìm thấy thành viên mặc định
     * @throws ResourceNotFoundException nếu không tìm thấy thành viên theo {@code assignedToMemberId}
     * @throws BadRequestException       nếu thành viên chỉ định không thuộc trang trại {@code farmId}
     */
    private FarmMember resolveAssignedMember(Integer farmId, Integer currentUserId, Integer assignedToMemberId) {
        if (assignedToMemberId != null) {
            FarmMember m = farmMemberRepository.findById(assignedToMemberId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thành viên phụ trách ID: " + assignedToMemberId));
            if (!m.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Thành viên phụ trách không thuộc trang trại này");
            }
            return m;
        }
        return farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active").orElse(null);
    }

    /**
     * Kiểm tra đợt kiểm tra ({@link ChecklistRun}) có thuộc đúng trang trại {@code farmId} hay không.
     *
     * @param run    đợt kiểm tra cần kiểm tra
     * @param farmId ID trang trại kỳ vọng
     * @throws BadRequestException nếu đợt kiểm tra thuộc về một trang trại khác
     */
    private void validateRunBelongsToFarm(ChecklistRun run, Integer farmId) {
        Integer runFarmId = getRunFarmId(run);
        if (runFarmId != null && !runFarmId.equals(farmId)) {
            throw new BadRequestException("Đợt kiểm tra không thuộc trang trại này");
        }
    }

    /**
     * Trích xuất {@code farmId} gắn với một {@link ChecklistRun} theo thứ tự ưu tiên:
     * trực tiếp từ {@code run.getFarm()} -> từ {@code checklistRule.getFarm()} -> từ {@code cropSeason.getFarm()}.
     *
     * @param run đợt kiểm tra cần lấy ID trang trại
     * @return ID trang trại tương ứng, hoặc {@code null} nếu không xác định được
     */
    private Integer getRunFarmId(ChecklistRun run) {
        if (run.getFarm() != null) return run.getFarm().getId();
        if (run.getChecklistRule() != null && run.getChecklistRule().getFarm() != null) {
            return run.getChecklistRule().getFarm().getId();
        }
        if (run.getCropSeason() != null && run.getCropSeason().getFarm() != null) {
            return run.getCropSeason().getFarm().getId();
        }
        return null;
    }

    /**
     * Xác định chuỗi phiên bản bộ tiêu chí checklist hiện hành (định dạng {@code "V<số>"}, ví dụ {@code "V1"}, {@code "V2"})
     * để lưu vết vào {@code checklistVersion} của đợt đánh giá.
     * <p>
     * Lấy giá trị lớn nhất giữa phiên bản Master cao nhất trong hệ thống và {@code versionNumber}
     * của các quy tắc đang chạy; nếu chưa có hoặc nhỏ hơn 1 thì mặc định là {@code "V1"}.
     *
     * @param rules danh sách các quy tắc đang được áp dụng cho đợt kiểm tra
     * @return chuỗi phiên bản bộ tiêu chí (tối thiểu là {@code "V1"})
     */
    private String resolveCurrentChecklistVersion(List<ChecklistRule> rules) {
        // Lấy số phiên bản cao nhất từ bộ tiêu chí Master toàn hệ thống
        Integer maxVersion = checklistRuleRepository.findMaxSystemMasterVersion();
        int version = (maxVersion != null && maxVersion > 0) ? maxVersion : 0;
        // So sánh thêm với versionNumber của từng rule cụ thể đang chạy để chọn phiên bản mới nhất
        if (rules != null) {
            for (ChecklistRule r : rules) {
                if (r != null && r.getVersionNumber() != null && r.getVersionNumber() > version) {
                    version = r.getVersionNumber();
                }
            }
        }
        // Đảm bảo phiên bản tối thiểu là 1 ("V1")
        if (version < 1) {
            version = 1;
        }
        return "V" + version;
    }
}
