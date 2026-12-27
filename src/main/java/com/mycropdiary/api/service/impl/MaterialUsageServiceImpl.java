package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.cultivation.*;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.*;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ForbiddenException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.*;
import com.mycropdiary.api.mapper.MaterialUsageMapper;
import com.mycropdiary.api.service.cultivation.MaterialUsageService;
import jakarta.persistence.criteria.Predicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service triển khai nghiệp vụ nhật ký sử dụng vật tư canh tác (UC-25, {@link MaterialUsageService}).
 * <p>
 * Đảm nhận toàn bộ luồng ghi nhận, cập nhật, tra cứu/lọc động (JPA Specification) và xóa nhật ký xuất dùng vật tư
 * gắn với hoạt động canh tác ({@link FarmingActivity}):
 * <ul>
 *     <li>Kiểm tra quyền thành viên đang hoạt động, trạng thái mùa vụ (không cho ghi/sửa/xóa khi mùa vụ đã đóng/hủy/lưu trữ).</li>
 *     <li>Kiểm tra tính tương thích và tự động quy đổi đơn vị đo lường (ml ↔ L, g ↔ kg ↔ tạ ↔ tấn) về đơn vị chuẩn của vật tư.</li>
 *     <li>Xác thực thời gian cách ly an toàn (PHI - {@code safetyIntervalDays}), diện tích và số cây áp dụng.</li>
 *     <li>Tự động trừ tồn kho (ưu tiên kho có tồn lớn nhất, đảm bảo tồn không âm) và hoàn trả tồn kho khi sửa/xóa bản ghi.</li>
 *     <li>Quản lý danh mục vật tư nông trại, bao gồm tự khởi tạo bộ vật tư mẫu chuẩn VietGAP khi nông trại chưa có dữ liệu.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class MaterialUsageServiceImpl implements MaterialUsageService {

    /** Repository thao tác nhật ký sử dụng vật tư. */
    private final MaterialUsageRepository materialUsageRepository;
    /** Repository thao tác danh mục vật tư. */
    private final MaterialRepository materialRepository;
    /** Repository thao tác hoạt động canh tác. */
    private final FarmingActivityRepository farmingActivityRepository;
    /** Repository thành viên nông trại để xác thực quyền truy cập và người sử dụng vật tư. */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository mùa vụ canh tác. */
    private final CropSeasonRepository cropSeasonRepository;
    /** Repository nông trại (tùy chọn, dùng khi tạo vật tư mới hoặc khởi tạo danh mục mặc định). */
    private final FarmRepository farmRepository;

    /** Repository tồn kho (tùy chọn, dùng để tự động trừ và hoàn trả tồn kho khi sử dụng vật tư). */
    @Autowired(required = false)
    private InventoryRepository inventoryRepository;

    /** Repository lịch sử biến động tồn kho (tùy chọn, lưu vết phân bổ trừ/hoàn kho thực tế theo từng kho — DF-028/DF-029). */
    @Autowired(required = false)
    private InventoryTransactionRepository inventoryTransactionRepository;

    private static final String REF_TYPE_MATERIAL_USAGE = "material_usage";

    /**
     * Bản ghi nội bộ lưu chính xác lượng đã thực sự trừ tại từng kho cho một bản ghi {@link MaterialUsage}
     * (dùng kèm {@link InventoryTransactionRepository} để xử lý trường hợp tồn kho bằng 0 hoặc môi trường unit test không inject transaction repo).
     */
    private record DeductionAllocation(Integer inventoryId, Integer warehouseId, Integer materialId, BigDecimal deductedQuantity) {}

    private final Map<Integer, List<DeductionAllocation>> deductionAllocations = new ConcurrentHashMap<>();

    /**
     * Constructor rút gọn (không yêu cầu {@link FarmRepository}, thường dùng cho unit test).
     *
     * @param materialUsageRepository   repository nhật ký sử dụng vật tư
     * @param materialRepository        repository vật tư
     * @param farmingActivityRepository repository hoạt động canh tác
     * @param farmMemberRepository      repository thành viên nông trại
     * @param cropSeasonRepository      repository mùa vụ
     */
    public MaterialUsageServiceImpl(
            MaterialUsageRepository materialUsageRepository,
            MaterialRepository materialRepository,
            FarmingActivityRepository farmingActivityRepository,
            FarmMemberRepository farmMemberRepository,
            CropSeasonRepository cropSeasonRepository) {
        this(materialUsageRepository, materialRepository, farmingActivityRepository, farmMemberRepository, cropSeasonRepository, null);
    }

    /**
     * Khởi tạo {@code MaterialUsageServiceImpl} với đầy đủ các dependency cần thiết (ưu tiên inject từ Spring).
     *
     * @param materialUsageRepository   repository nhật ký sử dụng vật tư
     * @param materialRepository        repository vật tư
     * @param farmingActivityRepository repository hoạt động canh tác
     * @param farmMemberRepository      repository thành viên nông trại
     * @param cropSeasonRepository      repository mùa vụ
     * @param farmRepository            repository nông trại (tùy chọn)
     */
    @Autowired
    public MaterialUsageServiceImpl(
            MaterialUsageRepository materialUsageRepository,
            MaterialRepository materialRepository,
            FarmingActivityRepository farmingActivityRepository,
            FarmMemberRepository farmMemberRepository,
            CropSeasonRepository cropSeasonRepository,
            @Autowired(required = false) FarmRepository farmRepository) {
        this.materialUsageRepository = materialUsageRepository;
        this.materialRepository = materialRepository;
        this.farmingActivityRepository = farmingActivityRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.farmRepository = farmRepository;
    }

    /**
     * Ghi nhận một bản ghi xuất/sử dụng vật tư mới gắn với hoạt động canh tác.
     * <p>
     * Thực hiện kiểm tra quyền thành viên, trạng thái mùa vụ, trạng thái hoạt động của vật tư,
     * tính hợp lệ của số lượng/thời gian/đơn vị (quy đổi về đơn vị gốc của vật tư),
     * kiểm tra thời gian cách ly PHI ({@code safetyIntervalDays}), lưu nhật ký và tự động trừ tồn kho.
     *
     * @param userId  ID người dùng đang thực hiện ghi nhận
     * @param request dữ liệu sử dụng vật tư
     * @return {@link MaterialUsageRespDTO} của bản ghi vừa tạo
     */
    @Override
    @Transactional
    public MaterialUsageRespDTO createMaterialUsage(Integer userId, CreateMaterialUsageReqDTO request) {
        // 1. Tìm hoạt động canh tác (FarmingActivity) liên kết
        FarmingActivity activity = farmingActivityRepository.findById(request.farmingActivityId())
                .orElseThrow(() -> new ResourceNotFoundException("Hoạt động canh tác không tồn tại."));

        // 2. Xác thực quyền truy cập và lấy thông tin thành viên đang hoạt động (active FarmMember)
        FarmMember recordedByMember = validateAndGetActiveMember(userId, activity);

        // 3. Kiểm tra trạng thái mùa vụ (CropSeason): không cho phép ghi nhận nếu mùa vụ đã đóng/hủy/lưu trữ
        CropSeason season = activity.getCropSeason();
        if (season != null) {
            String seasonStatus = season.getSeasonStatus();
            if (seasonStatus != null && ("completed".equalsIgnoreCase(seasonStatus)
                    || "cancelled".equalsIgnoreCase(seasonStatus)
                    || "archived".equalsIgnoreCase(seasonStatus))) {
                throw new BadRequestException("Không thể ghi nhận sử dụng vật tư cho mùa vụ đã đóng hoặc đã hủy.");
            }
        }

        // 4. Tìm vật tư trong danh mục
        Material material = materialRepository.findById(request.materialId())
                .orElseThrow(() -> new ResourceNotFoundException("Vật tư không tồn tại."));

        // 5. Kiểm tra vật tư vẫn đang kích hoạt (isActive != false)
        if (Boolean.FALSE.equals(material.getIsActive())) {
            throw new BadRequestException("Vật tư đã bị vô hiệu hóa.");
        }

        // 6. Đảm bảo vật tư thuộc đúng nông trại của hoạt động canh tác
        Farm farm = season != null ? season.getFarm() : activity.getFarm();
        if (farm == null || material.getFarm() == null || !material.getFarm().getId().equals(farm.getId())) {
            throw new BadRequestException("Vật tư không thuộc trang trại của hoạt động canh tác này.");
        }

        // 7. Kiểm tra số lượng > 0 và thời gian sử dụng không vượt quá hiện tại (cho phép sai số đồng hồ 5 phút)
        if (request.quantity() == null || request.quantity().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Số lượng sử dụng phải lớn hơn 0.");
        }
        if (request.usedAt() != null && request.usedAt().isAfter(LocalDateTime.now().plusMinutes(5))) {
            throw new BadRequestException("Thời gian sử dụng vật tư không được nằm trong tương lai.");
        }

        // 8. Kiểm tra đơn vị tính (không rỗng, tương thích với đơn vị vật tư) và quy đổi số lượng về đơn vị gốc
        if (request.unit() == null || request.unit().trim().isEmpty()) {
            throw new BadRequestException("Đơn vị tính không được để trống.");
        }
        String trimmedReqUnit = request.unit().trim();
        if (material.getUnit() != null && !isCompatibleUnit(material.getUnit(), trimmedReqUnit)) {
            throw new BadRequestException("Đơn vị tính (" + trimmedReqUnit + ") không khớp với đơn vị tính của vật tư (" + material.getUnit() + ").");
        }
        BigDecimal convertedQuantity = convertToMaterialUnit(request.quantity(), trimmedReqUnit, material.getUnit());

        // 9. Kiểm tra thời gian cách ly thuốc BVTV (BR-11), diện tích áp dụng (> 0) và số cây áp dụng (> 0)
        validatePesticidePhi(material, request.safetyIntervalDays(), request.notes());
        if (request.appliedArea() != null && request.appliedArea().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Diện tích áp dụng phải lớn hơn 0.");
        }
        if (request.appliedPlantCount() != null && request.appliedPlantCount() <= 0) {
            throw new BadRequestException("Số cây áp dụng phải lớn hơn 0.");
        }

        // Xác định dạng vật tư (lỏng, bột, hạt...) theo ưu tiên: request -> cấu hình vật tư -> suy luận tự động
        String resolvedMaterialForm = cleanText(request.materialForm());
        if (resolvedMaterialForm == null) {
            resolvedMaterialForm = cleanText(material.getMaterialForm());
        }
        if (resolvedMaterialForm == null) {
            resolvedMaterialForm = inferMaterialForm(material.getMaterialType(), material.getUnit());
        }
        // Đồng bộ ngược dạng vật tư vừa suy luận vào danh mục Material nếu trước đó chưa có
        if (material.getMaterialForm() == null && resolvedMaterialForm != null) {
            material.setMaterialForm(resolvedMaterialForm);
            materialRepository.save(material);
        }

        // 10. Khởi tạo bản ghi MaterialUsage mới, lưu vào CSDL và tự động trừ tồn kho tương ứng
        MaterialUsage usage = new MaterialUsage();
        usage.setFarm(farm);
        usage.setFarmingActivity(activity);
        usage.setMaterial(material);
        usage.setUsedBy(recordedByMember);
        usage.setUsedAt(request.usedAt());
        usage.setQuantity(convertedQuantity);
        usage.setBlock(activity.getBlock());
        usage.setNotes(request.notes() != null ? request.notes().trim() : null);
        usage.setDosage(cleanText(request.dosage()));
        usage.setMethod(cleanText(request.method()));
        usage.setMaterialForm(resolvedMaterialForm);
        usage.setAppliedArea(request.appliedArea());
        usage.setAppliedAreaUnit(request.appliedArea() != null
                ? (cleanText(request.appliedAreaUnit()) != null ? cleanText(request.appliedAreaUnit()) : "m²")
                : null);
        usage.setAppliedPlantCount(request.appliedPlantCount());
        usage.setSafetyIntervalDays(request.safetyIntervalDays());

        MaterialUsage savedUsage = materialUsageRepository.save(usage);
        // Trừ số lượng đã quy đổi khỏi tồn kho của nông trại và lưu vết phân bổ thực trừ theo từng kho (DF-028, DF-029)
        deductInventoryStock(savedUsage.getId(), farm.getId(), material.getId(), convertedQuantity, userId);
        return mapToResponse(savedUsage);
    }

    /**
     * Cập nhật một bản ghi sử dụng vật tư hiện có.
     * <p>
     * Sau khi xác thực quyền, trạng thái mùa vụ và các ràng buộc nghiệp vụ (vật tư, đơn vị, số lượng,
     * thời gian cách ly PHI...), hệ thống sẽ hoàn trả tồn kho theo số lượng/vật tư cũ rồi trừ lại
     * tồn kho theo số lượng/vật tư mới.
     *
     * @param userId          ID người dùng đang thực hiện cập nhật
     * @param materialUsageId ID bản ghi sử dụng vật tư cần sửa
     * @param request         dữ liệu cập nhật
     * @return {@link MaterialUsageRespDTO} sau khi cập nhật
     */
    @Override
    @Transactional
    public MaterialUsageRespDTO updateMaterialUsage(Integer userId, Integer materialUsageId, UpdateMaterialUsageReqDTO request) {
        // Tìm bản ghi sử dụng vật tư và đảm bảo có liên kết với hoạt động canh tác hợp lệ
        MaterialUsage usage = materialUsageRepository.findById(materialUsageId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi sử dụng vật tư không tồn tại."));

        FarmingActivity activity = usage.getFarmingActivity();
        if (activity == null) {
            throw new BadRequestException("Bản ghi sử dụng vật tư không liên kết với hoạt động canh tác hợp lệ.");
        }

        // 1. Xác thực quyền thành viên đang hoạt động trên nông trại
        validateAndGetActiveMember(userId, activity);

        // 2. Kiểm tra mùa vụ chưa đóng/hủy/lưu trữ
        CropSeason season = activity.getCropSeason();
        if (season != null) {
            String seasonStatus = season.getSeasonStatus();
            if (seasonStatus != null && ("completed".equalsIgnoreCase(seasonStatus)
                    || "cancelled".equalsIgnoreCase(seasonStatus)
                    || "archived".equalsIgnoreCase(seasonStatus))) {
                throw new BadRequestException("Không thể chỉnh sửa sử dụng vật tư cho mùa vụ đã đóng hoặc đã hủy.");
            }
        }

        // Lưu lại ID vật tư và số lượng cũ trước khi chỉnh sửa để hoàn trả tồn kho chính xác
        Farm farm = season != null ? season.getFarm() : activity.getFarm();
        Material currentMaterial = usage.getMaterial();
        Integer oldMaterialId = currentMaterial != null ? currentMaterial.getId() : null;
        BigDecimal oldQuantity = usage.getQuantity();

        // 3. Nếu đổi sang vật tư khác (materialId), kiểm tra vật tư mới tồn tại, đang hoạt động và cùng nông trại
        if (request.materialId() != null && (currentMaterial == null || !request.materialId().equals(currentMaterial.getId()))) {
            Material newMaterial = materialRepository.findById(request.materialId())
                    .orElseThrow(() -> new ResourceNotFoundException("Vật tư không tồn tại."));
            if (Boolean.FALSE.equals(newMaterial.getIsActive())) {
                throw new BadRequestException("Vật tư đã bị vô hiệu hóa.");
            }
            if (farm == null || newMaterial.getFarm() == null || !newMaterial.getFarm().getId().equals(farm.getId())) {
                throw new BadRequestException("Vật tư không thuộc trang trại của hoạt động canh tác này.");
            }
            usage.setMaterial(newMaterial);
            currentMaterial = newMaterial;
        }

        // 4. Nếu cập nhật đơn vị tính (unit) hoặc số lượng (quantity), kiểm tra tương thích và quy đổi về đơn vị gốc
        String effectiveUnit = (request.unit() != null && !request.unit().trim().isEmpty())
                ? request.unit().trim()
                : (currentMaterial != null ? currentMaterial.getUnit() : null);
        if (request.unit() != null && !request.unit().trim().isEmpty()) {
            if (currentMaterial != null && currentMaterial.getUnit() != null
                    && !isCompatibleUnit(currentMaterial.getUnit(), effectiveUnit)) {
                throw new BadRequestException("Đơn vị tính (" + effectiveUnit + ") không khớp với đơn vị tính của vật tư (" + currentMaterial.getUnit() + ").");
            }
            usage.setUnit(effectiveUnit);
        }
        if (request.quantity() != null) {
            if (request.quantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BadRequestException("Số lượng sử dụng phải lớn hơn 0.");
            }
            String targetUnit = currentMaterial != null ? currentMaterial.getUnit() : effectiveUnit;
            usage.setQuantity(convertToMaterialUnit(request.quantity(), effectiveUnit, targetUnit));
        }

        // 6. Nếu cập nhật thời gian sử dụng (usedAt), đảm bảo không nằm trong tương lai
        if (request.usedAt() != null) {
            if (request.usedAt().isAfter(LocalDateTime.now().plusMinutes(5))) {
                throw new BadRequestException("Thời gian sử dụng vật tư không được nằm trong tương lai.");
            }
            usage.setUsedAt(request.usedAt());
        }

        // 7. Kiểm tra thời gian cách ly thuốc BVTV (BR-11) và diện tích / số cây áp dụng (> 0)
        Integer effectiveSafetyIntervalDays = request.safetyIntervalDays() != null
                ? request.safetyIntervalDays()
                : usage.getSafetyIntervalDays();
        String effectiveNotes = request.notes() != null ? request.notes() : usage.getNotes();
        validatePesticidePhi(currentMaterial, effectiveSafetyIntervalDays, effectiveNotes);
        if (request.safetyIntervalDays() != null) {
            usage.setSafetyIntervalDays(request.safetyIntervalDays());
        }
        if (request.appliedArea() != null && request.appliedArea().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Diện tích áp dụng phải lớn hơn 0.");
        }
        if (request.appliedPlantCount() != null && request.appliedPlantCount() <= 0) {
            throw new BadRequestException("Số cây áp dụng phải lớn hơn 0.");
        }

        // 8. Cập nhật các thông tin kỹ thuật bổ sung (liều lượng, phương pháp, dạng vật tư, diện tích, ghi chú)
        if (request.dosage() != null) {
            usage.setDosage(cleanText(request.dosage()));
        }
        if (request.method() != null) {
            usage.setMethod(cleanText(request.method()));
        }
        if (request.materialForm() != null) {
            String form = cleanText(request.materialForm());
            usage.setMaterialForm(form != null ? form : (currentMaterial != null ? currentMaterial.getMaterialForm() : null));
        }
        usage.setAppliedArea(request.appliedArea());
        usage.setAppliedAreaUnit(request.appliedArea() != null
                ? (cleanText(request.appliedAreaUnit()) != null ? cleanText(request.appliedAreaUnit()) : "m²")
                : null);
        usage.setAppliedPlantCount(request.appliedPlantCount());

        if (request.notes() != null) {
            usage.setNotes(request.notes().trim());
        }

        // Lưu thay đổi rồi đồng bộ tồn kho: hoàn trả đúng lượng thực trừ theo từng kho cũ trước, sau đó trừ lượng mới
        MaterialUsage savedUsage = materialUsageRepository.save(usage);
        if (farm != null) {
            if (oldMaterialId != null && oldQuantity != null) {
                restoreInventoryStock(savedUsage.getId(), farm.getId(), oldMaterialId, oldQuantity, userId);
            }
            if (savedUsage.getMaterial() != null && savedUsage.getQuantity() != null) {
                deductInventoryStock(savedUsage.getId(), farm.getId(), savedUsage.getMaterial().getId(), savedUsage.getQuantity(), userId);
            }
        }
        return mapToResponse(savedUsage);
    }

    /**
     * Lấy danh sách phân trang nhật ký sử dụng vật tư theo một hoạt động canh tác cụ thể.
     *
     * @param userId            ID người dùng đang thực hiện yêu cầu
     * @param farmingActivityId ID hoạt động canh tác
     * @param pageable          thông tin phân trang và sắp xếp
     * @return trang kết quả {@link PageResp} gồm các {@link MaterialUsageRespDTO}
     */
    @Override
    public PageResp<MaterialUsageRespDTO> getMaterialUsagesByActivity(Integer userId, Integer farmingActivityId, Pageable pageable) {
        return searchAndFilterMaterialUsages(userId, null, farmingActivityId, null, null, null, null, null, pageable);
    }

    /**
     * Tìm kiếm và lọc phân trang nhật ký sử dụng vật tư theo hoạt động canh tác hoặc mùa vụ (overload không có {@code farmId}).
     *
     * @param userId            ID người dùng đang thực hiện yêu cầu
     * @param farmingActivityId ID hoạt động canh tác (tùy chọn)
     * @param cropSeasonId      ID mùa vụ (tùy chọn)
     * @param keyword           từ khóa tìm kiếm theo tên vật tư hoặc ghi chú (tùy chọn)
     * @param materialType      loại vật tư cần lọc (tùy chọn)
     * @param fromDate          mốc thời gian bắt đầu (tùy chọn)
     * @param toDate            mốc thời gian kết thúc (tùy chọn)
     * @param pageable          thông tin phân trang và sắp xếp
     * @return trang kết quả {@link PageResp} gồm các {@link MaterialUsageRespDTO}
     */
    @Override
    public PageResp<MaterialUsageRespDTO> searchAndFilterMaterialUsages(
            Integer userId,
            Integer farmingActivityId,
            Integer cropSeasonId,
            String keyword,
            String materialType,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {
        return searchAndFilterMaterialUsages(userId, null, farmingActivityId, cropSeasonId, keyword, materialType, fromDate, toDate, pageable);
    }

    /**
     * Tìm kiếm và lọc động nhật ký sử dụng vật tư bằng JPA {@link Specification}.
     * Yêu cầu cung cấp ít nhất một trong ba phạm vi: {@code farmingActivityId}, {@code cropSeasonId} hoặc {@code farmId}.
     *
     * @param userId            ID người dùng đang thực hiện yêu cầu
     * @param farmId            ID nông trại (tùy chọn)
     * @param farmingActivityId ID hoạt động canh tác (tùy chọn, ưu tiên cao nhất)
     * @param cropSeasonId      ID mùa vụ (tùy chọn, ưu tiên thứ hai)
     * @param keyword           từ khóa tìm kiếm trong tên vật tư hoặc ghi chú (tùy chọn)
     * @param materialType      loại vật tư cần lọc (tùy chọn)
     * @param fromDate          thời điểm sử dụng từ (tùy chọn)
     * @param toDate            thời điểm sử dụng đến (tùy chọn)
     * @param pageable          thông tin phân trang và sắp xếp
     * @return trang kết quả {@link PageResp} gồm các {@link MaterialUsageRespDTO}
     */
    @Override
    public PageResp<MaterialUsageRespDTO> searchAndFilterMaterialUsages(
            Integer userId,
            Integer farmId,
            Integer farmingActivityId,
            Integer cropSeasonId,
            String keyword,
            String materialType,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        // Bắt buộc có ít nhất một tiêu chí phạm vi tra cứu để đảm bảo giới hạn quyền truy cập
        if (farmingActivityId == null && cropSeasonId == null && farmId == null) {
            throw new BadRequestException("Cần cung cấp farmingActivityId hoặc cropSeasonId để tra cứu sử dụng vật tư.");
        }

        // Kiểm tra tồn tại và quyền thành viên active theo phạm vi được ưu tiên: hoạt động -> mùa vụ -> nông trại
        if (farmingActivityId != null) {
            FarmingActivity activity = farmingActivityRepository.findById(farmingActivityId)
                    .orElseThrow(() -> new ResourceNotFoundException("Hoạt động canh tác không tồn tại."));
            validateAndGetActiveMember(userId, activity);
        } else if (cropSeasonId != null) {
            CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                    .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));
            Farm farm = season.getFarm();
            farmMemberRepository.findByFarmIdAndUserIdAndStatus(farm.getId(), userId, "active")
                    .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhật ký cho mùa vụ của trang trại này."));
        } else {
            farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, userId, "active")
                    .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhật ký cho trang trại này."));
        }

        // Xây dựng câu truy vấn động (JPA Specification) theo các bộ lọc được cung cấp
        Specification<MaterialUsage> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            // Lọc theo phạm vi: hoạt động canh tác, mùa vụ hoặc toàn nông trại
            if (farmingActivityId != null) {
                predicates.add(cb.equal(root.get("farmingActivity").get("id"), farmingActivityId));
            } else if (cropSeasonId != null) {
                predicates.add(cb.equal(root.get("farmingActivity").get("cropSeason").get("id"), cropSeasonId));
            } else if (farmId != null) {
                predicates.add(cb.equal(root.get("farm").get("id"), farmId));
            }

            // Lọc theo từ khóa khớp tên vật tư hoặc nội dung ghi chú (không phân biệt hoa/thường)
            if (keyword != null && !keyword.trim().isEmpty()) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate nameMatch = cb.like(cb.lower(root.get("material").get("materialName")), pattern);
                Predicate notesMatch = cb.like(cb.lower(root.get("notes")), pattern);
                predicates.add(cb.or(nameMatch, notesMatch));
            }

            // Lọc chính xác theo loại vật tư (không phân biệt hoa/thường)
            if (materialType != null && !materialType.trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("material").get("materialType")), materialType.trim().toLowerCase()));
            }

            // Lọc theo khoảng thời gian sử dụng (quy đổi LocalDateTime sang Instant theo múi giờ hệ thống)
            if (fromDate != null) {
                Instant fromInstant = fromDate.atZone(ZoneId.systemDefault()).toInstant();
                predicates.add(cb.greaterThanOrEqualTo(root.get("usedAt"), fromInstant));
            }

            if (toDate != null) {
                Instant toInstant = toDate.atZone(ZoneId.systemDefault()).toInstant();
                predicates.add(cb.lessThanOrEqualTo(root.get("usedAt"), toInstant));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // Thực thi truy vấn phân trang và ánh xạ từng phần tử sang DTO
        Page<MaterialUsage> usagesPage = materialUsageRepository.findAll(spec, pageable);
        return PageResp.map(usagesPage, this::mapToResponse);
    }

    /**
     * Xóa một bản ghi sử dụng vật tư và tự động hoàn trả lại số lượng đã xuất dùng vào tồn kho.
     * Không cho phép xóa nếu bản ghi thuộc mùa vụ đã đóng, đã hủy hoặc đã lưu trữ.
     *
     * @param userId          ID người dùng đang thực hiện xóa
     * @param materialUsageId ID bản ghi sử dụng vật tư cần xóa
     */
    @Override
    @Transactional
    public void deleteMaterialUsage(Integer userId, Integer materialUsageId) {
        // Tìm bản ghi sử dụng vật tư cần xóa
        MaterialUsage usage = materialUsageRepository.findById(materialUsageId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi sử dụng vật tư không tồn tại."));

        // Xác thực quyền thành viên và kiểm tra trạng thái mùa vụ (nếu gắn với hoạt động canh tác)
        FarmingActivity activity = usage.getFarmingActivity();
        if (activity != null) {
            validateAndGetActiveMember(userId, activity);
            CropSeason season = activity.getCropSeason();
            if (season != null) {
                String seasonStatus = season.getSeasonStatus();
                if (seasonStatus != null && ("completed".equalsIgnoreCase(seasonStatus)
                        || "cancelled".equalsIgnoreCase(seasonStatus)
                        || "archived".equalsIgnoreCase(seasonStatus))) {
                    throw new BadRequestException("Không thể xóa sử dụng vật tư cho mùa vụ đã đóng hoặc đã hủy.");
                }
            }
        } else if (usage.getFarm() != null) {
            farmMemberRepository.findByFarmIdAndUserIdAndStatus(usage.getFarm().getId(), userId, "active")
                    .orElseThrow(() -> new ForbiddenException("Bạn không có quyền thao tác trên trang trại này."));
        }

        // Thu thập thông tin nông trại, vật tư và số lượng trước khi xóa để hoàn trả tồn kho chính xác
        Integer deletedUsageId = usage.getId();
        Integer restoreFarmId = usage.getFarm() != null
                ? usage.getFarm().getId()
                : (activity != null && activity.getCropSeason() != null && activity.getCropSeason().getFarm() != null
                        ? activity.getCropSeason().getFarm().getId()
                        : null);
        Integer restoreMaterialId = usage.getMaterial() != null ? usage.getMaterial().getId() : null;
        BigDecimal restoreQuantity = usage.getQuantity();

        // Xóa bản ghi nhật ký và hoàn trả lại chính xác số lượng thực trừ về từng kho nguồn (DF-028, DF-029)
        materialUsageRepository.delete(usage);

        if (restoreFarmId != null && restoreMaterialId != null && restoreQuantity != null) {
            restoreInventoryStock(deletedUsageId, restoreFarmId, restoreMaterialId, restoreQuantity, userId);
        }
    }

    /**
     * Trừ số lượng vật tư đã sử dụng khỏi tồn kho của nông trại và ghi nhận lượng thực trừ tại từng kho nguồn.
     * <p>
     * Sắp xếp các bản ghi tồn kho của vật tư đó theo số lượng tồn giảm dần và trừ lần lượt
     * cho đến khi đủ lượng {@code amount}; tồn kho ở từng kho được chặn ở mức 0 (không để âm).
     * Lượng thực trừ trên từng kho được lưu tách biệt với số lượng ghi nhật ký để đảm bảo khi sửa/xóa
     * chỉ hoàn đúng lượng đã thực trừ và trả về đúng kho nguồn (DF-028, DF-029).
     *
     * @param usageId         ID bản ghi {@link MaterialUsage} liên kết
     * @param farmId          ID nông trại
     * @param materialId      ID vật tư cần trừ kho
     * @param amount          số lượng cần trừ (> 0)
     * @param createdByUserId ID người thực hiện thao tác
     */
    private void deductInventoryStock(Integer usageId, Integer farmId, Integer materialId, BigDecimal amount, Integer createdByUserId) {
        if (inventoryRepository == null || farmId == null || materialId == null || amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        // Lấy tất cả bản ghi tồn kho của vật tư trong nông trại, ưu tiên trừ từ kho có số lượng lớn nhất trước
        List<Inventory> candidates = inventoryRepository.findByFarmId(farmId).stream()
                .filter(inv -> inv.getMaterial() != null && materialId.equals(inv.getMaterial().getId()))
                .sorted((a, b) -> {
                    BigDecimal qa = a.getQuantityOnHand() != null ? a.getQuantityOnHand() : BigDecimal.ZERO;
                    BigDecimal qb = b.getQuantityOnHand() != null ? b.getQuantityOnHand() : BigDecimal.ZERO;
                    return qb.compareTo(qa);
                })
                .toList();

        // Chặn giao dịch vượt tồn kho để đảm bảo số lượng ghi nhận sử dụng nhất quán tuyệt đối với tồn kho thực trừ
        BigDecimal totalAvailable = candidates.stream()
                .map(inv -> inv.getQuantityOnHand() != null ? inv.getQuantityOnHand() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (totalAvailable.compareTo(amount) < 0) {
            String materialName = candidates.stream()
                    .map(inv -> inv.getMaterial() != null ? inv.getMaterial().getMaterialName() : null)
                    .filter(name -> name != null && !name.isBlank())
                    .findFirst()
                    .orElse("ID=" + materialId);
            String unitSuffix = candidates.stream()
                    .map(inv -> inv.getMaterial() != null ? inv.getMaterial().getUnit() : null)
                    .filter(u -> u != null && !u.isBlank())
                    .findFirst()
                    .map(u -> " " + u)
                    .orElse("");
            throw new BadRequestException(
                    "Tồn kho không đủ cho vật tư '" + materialName + "': hiện còn "
                            + totalAvailable.stripTrailingZeros().toPlainString() + unitSuffix
                            + ", yêu cầu sử dụng " + amount.stripTrailingZeros().toPlainString() + unitSuffix
                            + ". Vui lòng nhập thêm kho trước khi ghi nhận.");
        }

        // Trừ dần lượng remaining qua từng kho; đảm bảo tồn kho không bao giờ giảm xuống dưới 0
        BigDecimal remaining = amount;
        List<DeductionAllocation> allocations = new ArrayList<>();
        for (Inventory inv : candidates) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) break;
            BigDecimal current = inv.getQuantityOnHand() != null ? inv.getQuantityOnHand() : BigDecimal.ZERO;
            if (current.compareTo(BigDecimal.ZERO) <= 0) continue;
            BigDecimal deducted;
            if (current.compareTo(remaining) >= 0) {
                // Kho hiện tại đủ đáp ứng phần còn lại
                deducted = remaining;
                inv.setQuantityOnHand(current.subtract(remaining));
                remaining = BigDecimal.ZERO;
            } else {
                // Kho hiện tại chỉ đáp ứng một phần -> trừ hết về 0 và tiếp tục trừ ở kho kế tiếp
                deducted = current;
                remaining = remaining.subtract(current);
                inv.setQuantityOnHand(BigDecimal.ZERO);
            }
            inventoryRepository.save(inv);
            Integer whId = inv.getWarehouse() != null ? inv.getWarehouse().getId() : null;
            allocations.add(new DeductionAllocation(inv.getId(), whId, materialId, deducted));

            if (inventoryTransactionRepository != null && usageId != null && inv.getId() != null) {
                inventoryTransactionRepository.save(new InventoryTransaction(
                        inv,
                        "usage",
                        deducted.negate(),
                        REF_TYPE_MATERIAL_USAGE,
                        usageId,
                        "Auto-deduct stock on MaterialUsage #" + usageId,
                        createdByUserId
                ));
            }
        }
        if (usageId != null) {
            deductionAllocations.put(usageId, List.copyOf(allocations));
        }
    }

    /**
     * Hoàn trả chính xác số lượng vật tư thực trừ về từng kho nguồn ban đầu (khi cập nhật hoặc xóa nhật ký sử dụng vật tư).
     * <p>
     * Thứ tự ưu tiên xác định phân bổ hoàn kho:
     * <ol>
     *     <li>Truy vấn lịch sử giao dịch {@link InventoryTransaction} gắn với {@code material_usage_id} (bền vững trong CSDL).</li>
     *     <li>Bản ghi phân bổ trong bộ nhớ {@code deductionAllocations} (xử lý trường hợp tồn kho bằng 0 khi xuất hoặc unit test).</li>
     *     <li>Fallback tương thích ngược theo {@code fallbackAmount} đối với bản ghi cũ chưa có dữ liệu phân bổ.</li>
     * </ol>
     *
     * @param usageId         ID bản ghi {@link MaterialUsage} bị cập nhật/xóa
     * @param farmId          ID nông trại
     * @param materialId      ID vật tư cần hoàn trả
     * @param fallbackAmount  số lượng nhật ký dùng làm fallback nếu không có lịch sử phân bổ (> 0)
     * @param createdByUserId ID người thực hiện thao tác
     */
    private void restoreInventoryStock(
            Integer usageId,
            Integer farmId,
            Integer materialId,
            BigDecimal fallbackAmount,
            Integer createdByUserId) {
        if (inventoryRepository == null || farmId == null || materialId == null) {
            return;
        }

        // 1. Ưu tiên đọc lịch sử phân bổ thực trừ đã lưu trong bảng [InventoryTransaction]
        if (inventoryTransactionRepository != null && usageId != null) {
            List<InventoryTransaction> txs = inventoryTransactionRepository
                    .findByReferenceTypeAndReferenceIdOrderByIdAsc(REF_TYPE_MATERIAL_USAGE, usageId);
            if (txs != null && !txs.isEmpty()) {
                deductionAllocations.remove(usageId);
                Map<Integer, BigDecimal> netDeductedByInventory = new LinkedHashMap<>();
                Map<Integer, Inventory> inventoryById = new LinkedHashMap<>();
                for (InventoryTransaction tx : txs) {
                    if (tx.getInventory() == null || tx.getInventory().getId() == null || tx.getQuantityChange() == null) {
                        continue;
                    }
                    Integer invId = tx.getInventory().getId();
                    inventoryById.putIfAbsent(invId, tx.getInventory());
                    // quantityChange âm là xuất trừ kho, dương là hoàn trả -> đảo dấu để tính lượng ròng đang bị trừ
                    netDeductedByInventory.merge(invId, tx.getQuantityChange().negate(), BigDecimal::add);
                }
                for (Map.Entry<Integer, BigDecimal> entry : netDeductedByInventory.entrySet()) {
                    BigDecimal toRestore = entry.getValue();
                    if (toRestore.compareTo(BigDecimal.ZERO) <= 0) {
                        continue;
                    }
                    Inventory inv = inventoryRepository.findById(entry.getKey()).orElse(inventoryById.get(entry.getKey()));
                    if (inv != null) {
                        BigDecimal current = inv.getQuantityOnHand() != null ? inv.getQuantityOnHand() : BigDecimal.ZERO;
                        inv.setQuantityOnHand(current.add(toRestore));
                        inventoryRepository.save(inv);
                        inventoryTransactionRepository.save(new InventoryTransaction(
                                inv,
                                "return",
                                toRestore,
                                REF_TYPE_MATERIAL_USAGE,
                                usageId,
                                "Auto-restore exact deducted stock on MaterialUsage #" + usageId,
                                createdByUserId
                        ));
                    }
                }
                return;
            }
        }

        // 2. Nếu có phân bổ thực trừ theo từng kho đã ghi nhận cho bản ghi này -> hoàn chính xác về đúng kho nguồn (DF-028, DF-029)
        List<DeductionAllocation> tracked = usageId != null ? deductionAllocations.remove(usageId) : null;
        if (tracked != null) {
            if (tracked.isEmpty()) {
                // Lúc tạo nhật ký tồn kho thực tế bằng 0 -> không hoàn trả để tránh phình tồn kho (DF-028)
                return;
            }
            List<Inventory> farmInventories = inventoryRepository.findByFarmId(farmId);
            for (DeductionAllocation alloc : tracked) {
                if (alloc.deductedQuantity() == null || alloc.deductedQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                Optional<Inventory> targetOpt = findTargetInventoryForAllocation(farmInventories, alloc);
                targetOpt.ifPresent(inv -> {
                    BigDecimal current = inv.getQuantityOnHand() != null ? inv.getQuantityOnHand() : BigDecimal.ZERO;
                    inv.setQuantityOnHand(current.add(alloc.deductedQuantity()));
                    inventoryRepository.save(inv);
                });
            }
            return;
        }

        // 3. Fallback tương thích ngược cho dữ liệu cũ chưa có lịch sử phân bổ theo kho
        if (fallbackAmount == null || fallbackAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        inventoryRepository.findByFarmId(farmId).stream()
                .filter(inv -> inv.getMaterial() != null && materialId.equals(inv.getMaterial().getId()))
                .findFirst()
                .ifPresent(inv -> {
                    BigDecimal current = inv.getQuantityOnHand() != null ? inv.getQuantityOnHand() : BigDecimal.ZERO;
                    inv.setQuantityOnHand(current.add(fallbackAmount));
                    inventoryRepository.save(inv);
                });
    }

    private Optional<Inventory> findTargetInventoryForAllocation(List<Inventory> farmInventories, DeductionAllocation alloc) {
        if (alloc.inventoryId() != null) {
            Optional<Inventory> byInvId = farmInventories.stream()
                    .filter(inv -> alloc.inventoryId().equals(inv.getId()))
                    .findFirst();
            if (byInvId.isPresent()) {
                return byInvId;
            }
        }
        if (alloc.warehouseId() != null) {
            Optional<Inventory> byWarehouse = farmInventories.stream()
                    .filter(inv -> inv.getWarehouse() != null && alloc.warehouseId().equals(inv.getWarehouse().getId())
                            && inv.getMaterial() != null && alloc.materialId().equals(inv.getMaterial().getId()))
                    .findFirst();
            if (byWarehouse.isPresent()) {
                return byWarehouse;
            }
        }
        return farmInventories.stream()
                .filter(inv -> inv.getMaterial() != null && alloc.materialId().equals(inv.getMaterial().getId()))
                .findFirst();
    }

    /**
     * Lấy danh sách vật tư đang hoạt động của một nông trại để hiển thị lựa chọn trên giao diện.
     * Nếu nông trại hoàn toàn chưa có vật tư nào, hệ thống tự động khởi tạo 6 vật tư mẫu chuẩn VietGAP.
     *
     * @param userId ID người dùng đang thực hiện yêu cầu
     * @param farmId ID nông trại
     * @return danh sách {@link MaterialOptionRespDTO}
     */
    @Override
    @Transactional
    public List<MaterialOptionRespDTO> getMaterialsByFarm(Integer userId, Integer farmId) {
        // Kiểm tra quyền thành viên đang hoạt động của nông trại
        farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập trang trại này."));

        // Lấy danh mục vật tư đang kích hoạt; nếu nông trại hoàn toàn trống thì seed sẵn bộ vật tư mẫu chuẩn VietGAP
        List<Material> materials = materialRepository.findAllByFarmIdAndIsActiveTrue(farmId);
        if (materials.isEmpty() && farmRepository != null) {
            Optional<Farm> farmOpt = farmRepository.findById(farmId);
            if (farmOpt.isPresent() && materialRepository.findAllByFarmId(farmId).isEmpty()) {
                Farm farm = farmOpt.get();
                List<Material> defaults = List.of(
                        createDefaultMaterial(farm, "Phân trùn quế Vermicompost", "Phân bón hữu cơ", "Dạng hữu cơ vi sinh", "bao", "Phân hữu cơ vi sinh giàu mùn cải tạo đất chuẩn VietGAP (Bao 50kg)"),
                        createDefaultMaterial(farm, "Phân NPK 20-20-20 Haifa", "Phân bón hòa tan", "Dạng bột", "bao", "Phân bón NPK tinh khiết tan hoàn toàn dùng cho hệ thống tưới (Bao 25kg)"),
                        createDefaultMaterial(farm, "Dung dịch thủy canh A+B GreenHydro", "Dinh dưỡng lỏng", "Dạng lỏng / dung dịch", "can", "Dinh dưỡng khoáng đa trung vi lượng đậm đặc (Can 5L)"),
                        createDefaultMaterial(farm, "Chế phẩm sinh học trừ sâu Neem Chito", "Thuốc BVTV sinh học", "Dạng nhũ dầu", "chai", "Dầu neem kết hợp chitosan phòng trừ bọ trĩ và nấm bệnh (Chai 1L)"),
                        createDefaultMaterial(farm, "Chế phẩm nấm đối kháng Trichoderma", "Chế phẩm sinh học", "Dạng bột", "gói", "Chế phẩm vi sinh ủ phân và phòng nấm bệnh rễ"),
                        createDefaultMaterial(farm, "Hạt giống dưa lưới F1 Taka Nhật Bản", "Hạt giống", "Hạt / cây giống", "gói", "Hạt giống tỷ lệ nảy mầm cao đạt chuẩn VietGAP")
                );
                materials = materialRepository.saveAll(defaults);
            }
        }
        // Tự động suy luận dạng vật tư (materialForm) nếu dữ liệu cũ bị thiếu
        for (Material m : materials) {
            if (m.getMaterialForm() == null || m.getMaterialForm().isBlank()) {
                m.setMaterialForm(inferMaterialForm(m.getMaterialType(), m.getUnit()));
            }
        }
        return materials.stream().map(MaterialOptionRespDTO::fromEntity).toList();
    }

    /**
     * Tạo nhanh một entity {@link Material} mẫu kèm mô tả chi tiết (dùng khi seed danh mục mặc định).
     *
     * @param farm        nông trại sở hữu
     * @param name        tên vật tư
     * @param type        loại vật tư
     * @param form        dạng vật tư
     * @param unit        đơn vị tính
     * @param description mô tả chi tiết
     * @return entity {@link Material} chưa lưu
     */
    private Material createDefaultMaterial(Farm farm, String name, String type, String form, String unit, String description) {
        Material m = new Material(farm, name, type, form, unit);
        m.setDescription(description);
        return m;
    }

    /**
     * Tạo mới một vật tư trong danh mục của nông trại (hoặc kích hoạt lại và cập nhật nếu tên vật tư đã tồn tại).
     *
     * @param userId  ID người dùng đang thực hiện yêu cầu
     * @param request dữ liệu tạo vật tư mới
     * @return {@link MaterialOptionRespDTO} của vật tư vừa lưu
     */
    @Override
    @Transactional
    public MaterialOptionRespDTO createMaterial(Integer userId, CreateMaterialReqDTO request) {
        // Kiểm tra quyền thành viên active trên nông trại
        farmMemberRepository.findByFarmIdAndUserIdAndStatus(request.farmId(), userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền quản lý vật tư của trang trại này."));

        // Chuẩn hóa tên, loại, đơn vị và suy luận dạng vật tư nếu người dùng không truyền
        String trimmedName = request.materialName().trim();
        String trimmedType = cleanText(request.materialType());
        String trimmedUnit = request.unit().trim();
        String resolvedForm = cleanText(request.materialForm());
        if (resolvedForm == null) {
            resolvedForm = inferMaterialForm(trimmedType, trimmedUnit);
        }

        // Nếu vật tư cùng tên đã tồn tại trong nông trại -> kích hoạt lại (isActive = true) và cập nhật thông tin
        Optional<Material> existingOpt = materialRepository.findByFarmIdAndMaterialNameIgnoreCase(request.farmId(), trimmedName);
        if (existingOpt.isPresent()) {
            Material existing = existingOpt.get();
            existing.setIsActive(true);
            if (trimmedType != null) {
                existing.setMaterialType(trimmedType);
            }
            if (resolvedForm != null) {
                existing.setMaterialForm(resolvedForm);
            }
            existing.setUnit(trimmedUnit);
            if (request.description() != null && !request.description().trim().isEmpty()) {
                existing.setDescription(request.description().trim());
            }
            if (request.lotNumber() != null) {
                existing.setLotNumber(request.lotNumber().trim());
            }
            if (request.germinationRate() != null) {
                existing.setGerminationRate(request.germinationRate());
            }
            return MaterialOptionRespDTO.fromEntity(materialRepository.save(existing));
        }

        // Nạp đối tượng nông trại (hoặc tạo tham chiếu tạm theo ID khi chạy unit test không có FarmRepository)
        Farm farm;
        if (farmRepository != null) {
            farm = farmRepository.findById(request.farmId())
                    .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại."));
        } else {
            farm = new Farm();
            farm.setId(request.farmId());
        }

        // Khởi tạo và lưu vật tư mới cùng các trường bổ sung (mô tả, số lô, tỷ lệ nảy mầm)
        Material material = new Material(
                farm,
                trimmedName,
                trimmedType,
                resolvedForm,
                trimmedUnit
        );
        if (request.description() != null) {
            material.setDescription(request.description().trim());
        }
        if (request.lotNumber() != null) {
            material.setLotNumber(request.lotNumber().trim());
        }
        if (request.germinationRate() != null) {
            material.setGerminationRate(request.germinationRate());
        }
        Material saved = materialRepository.save(material);
        return MaterialOptionRespDTO.fromEntity(saved);
    }

    /**
     * Lấy chi tiết một bản ghi sử dụng vật tư theo ID.
     *
     * @param userId          ID người dùng đang thực hiện yêu cầu
     * @param materialUsageId ID bản ghi sử dụng vật tư
     * @return {@link MaterialUsageRespDTO} chi tiết bản ghi
     */
    @Override
    public MaterialUsageRespDTO getMaterialUsageById(Integer userId, Integer materialUsageId) {
        // Tìm bản ghi sử dụng vật tư; báo lỗi 404 nếu không tồn tại
        MaterialUsage usage = materialUsageRepository.findById(materialUsageId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi sử dụng vật tư không tồn tại."));

        // Xác thực quyền truy cập theo hoạt động canh tác hoặc theo nông trại gắn trực tiếp
        if (usage.getFarmingActivity() != null) {
            validateAndGetActiveMember(userId, usage.getFarmingActivity());
        } else if (usage.getFarm() != null) {
            farmMemberRepository.findByFarmIdAndUserIdAndStatus(usage.getFarm().getId(), userId, "active")
                    .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhật ký cho mùa vụ của trang trại này."));
        }

        return mapToResponse(usage);
    }

    /**
     * Xác thực thời gian cách ly thuốc bảo vệ thực vật (PHI) theo BR-11.
     * - Mọi vật tư có khai báo PHI đều phải có {@code safetyIntervalDays >= 0}.
     * - Với thuốc BVTV ({@link #isPesticideMaterial(Material)}): bắt buộc phải có {@code safetyIntervalDays != null};
     *   trường hợp {@code safetyIntervalDays == 0} (không áp dụng PHI theo quy định, ví dụ chế phẩm sinh học)
     *   chỉ được chấp nhận khi có ghi rõ lý do hợp lệ trong phần {@code notes}.
     */
    private void validatePesticidePhi(Material material, Integer safetyIntervalDays, String notes) {
        if (safetyIntervalDays != null && safetyIntervalDays < 0) {
            throw new BadRequestException("Thời gian cách ly phải >= 0.");
        }
        if (isPesticideMaterial(material)) {
            if (safetyIntervalDays == null) {
                throw new BadRequestException("Thuốc bảo vệ thực vật bắt buộc phải khai báo thời gian cách ly (PHI - BR-11).");
            }
            if (safetyIntervalDays == 0 && (notes == null || notes.trim().isEmpty())) {
                throw new BadRequestException("Khi thời gian cách ly thuốc BVTV bằng 0 ngày (không áp dụng PHI), bắt buộc phải ghi rõ lý do hợp lệ trong ghi chú (BR-11).");
            }
        }
    }

    /**
     * Kiểm tra vật tư có thuộc nhóm thuốc bảo vệ thực vật (BVTV) cần áp dụng quy tắc PHI (BR-11) hay không.
     */
    private boolean isPesticideMaterial(Material material) {
        if (material == null || material.getMaterialType() == null) {
            return false;
        }
        String type = material.getMaterialType().trim().toLowerCase();
        return type.contains("pesticide")
                || type.contains("bvtv")
                || type.contains("bảo vệ thực vật")
                || type.contains("trừ sâu")
                || type.contains("trừ bệnh")
                || type.contains("trừ nấm")
                || type.contains("diệt cỏ")
                || type.contains("herbicide")
                || type.contains("fungicide")
                || type.contains("insecticide")
                || type.contains("plant_protection");
    }

    /**
     * Xác thực người dùng là thành viên đang hoạt động ({@code active}) của nông trại chứa hoạt động canh tác.
     *
     * @param userId   ID người dùng
     * @param activity hoạt động canh tác liên quan
     * @return entity {@link FarmMember} đang hoạt động
     */
    private FarmMember validateAndGetActiveMember(Integer userId, FarmingActivity activity) {
        CropSeason season = activity.getCropSeason();
        Farm farm = season != null ? season.getFarm() : activity.getFarm();

        return farmMemberRepository.findByFarmIdAndUserIdAndStatus(farm.getId(), userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhật ký cho mùa vụ của trang trại này."));
    }

    /**
     * Quy đổi số lượng từ đơn vị người dùng nhập ({@code fromUnit}) sang đơn vị chuẩn của vật tư ({@code toUnit}).
     * Hỗ trợ quy đổi thể tích (ml ↔ L) và khối lượng (g ↔ kg ↔ tạ ↔ tấn) làm tròn 3 chữ số thập phân.
     *
     * @param quantity số lượng đầu vào
     * @param fromUnit đơn vị đầu vào
     * @param toUnit   đơn vị đích (của vật tư)
     * @return số lượng sau quy đổi (giữ nguyên nếu cùng đơn vị hoặc không thuộc nhóm quy đổi tự động)
     */
    private BigDecimal convertToMaterialUnit(BigDecimal quantity, String fromUnit, String toUnit) {
        if (quantity == null || fromUnit == null || toUnit == null) {
            return quantity;
        }
        String from = normalizeMetricUnit(fromUnit);
        String to = normalizeMetricUnit(toUnit);
        if (from.equals(to)) {
            return quantity;
        }
        // Quy đổi đơn vị thể tích dạng lỏng (ml <-> L)
        if ("ml".equals(from) && "l".equals(to)) {
            return quantity.divide(BigDecimal.valueOf(1000), 3, RoundingMode.HALF_UP);
        }
        if ("l".equals(from) && "ml".equals(to)) {
            return quantity.multiply(BigDecimal.valueOf(1000)).setScale(3, RoundingMode.HALF_UP);
        }
        // Quy đổi đơn vị khối lượng (g <-> kg <-> tạ <-> tấn) thông qua đơn vị trung gian gram
        BigDecimal inGrams = toGrams(quantity, from);
        if (inGrams != null) {
            return fromGrams(inGrams, to);
        }
        return quantity;
    }

    /**
     * Chuẩn hóa tên đơn vị đo lường tiếng Việt/Anh về mã viết tắt chuẩn ({@code l}, {@code ml}, {@code kg}, {@code g}, {@code ta}, {@code tan}).
     *
     * @param unit tên đơn vị gốc
     * @return mã đơn vị đã chuẩn hóa
     */
    private String normalizeMetricUnit(String unit) {
        String u = unit.trim().toLowerCase();
        if (u.equals("lít") || u.equals("lit") || u.equals("l")) return "l";
        if (u.equals("milliliter") || u.equals("ml")) return "ml";
        if (u.equals("kilogram") || u.equals("kg")) return "kg";
        if (u.equals("gram") || u.equals("g")) return "g";
        if (u.equals("tấn") || u.equals("tan")) return "tan";
        if (u.equals("tạ") || u.equals("ta")) return "ta";
        return u;
    }

    /**
     * Đổi số lượng khối lượng từ đơn vị đã chuẩn hóa ({@code g}, {@code kg}, {@code ta}, {@code tan}) sang gram.
     *
     * @param qty  số lượng
     * @param unit mã đơn vị đã chuẩn hóa
     * @return giá trị quy đổi sang gram, hoặc {@code null} nếu không phải đơn vị khối lượng hỗ trợ
     */
    private BigDecimal toGrams(BigDecimal qty, String unit) {
        return switch (unit) {
            case "g" -> qty;
            case "kg" -> qty.multiply(BigDecimal.valueOf(1000));
            case "ta" -> qty.multiply(BigDecimal.valueOf(100_000));
            case "tan" -> qty.multiply(BigDecimal.valueOf(1_000_000));
            default -> null;
        };
    }

    /**
     * Đổi số lượng từ gram sang đơn vị khối lượng đích ({@code g}, {@code kg}, {@code ta}, {@code tan}), làm tròn 3 chữ số thập phân.
     *
     * @param grams      khối lượng tính bằng gram
     * @param targetUnit mã đơn vị đích đã chuẩn hóa
     * @return giá trị theo đơn vị đích
     */
    private BigDecimal fromGrams(BigDecimal grams, String targetUnit) {
        return switch (targetUnit) {
            case "g" -> grams.setScale(3, RoundingMode.HALF_UP);
            case "kg" -> grams.divide(BigDecimal.valueOf(1000), 3, RoundingMode.HALF_UP);
            case "ta" -> grams.divide(BigDecimal.valueOf(100_000), 3, RoundingMode.HALF_UP);
            case "tan" -> grams.divide(BigDecimal.valueOf(1_000_000), 3, RoundingMode.HALF_UP);
            default -> grams;
        };
    }

    /**
     * Kiểm tra tính tương thích giữa đơn vị của vật tư và đơn vị người dùng nhập khi xuất dùng.
     * Cho phép khớp tuyệt đối, cùng nhóm đơn vị chất lỏng/đóng chai, hoặc cùng nhóm đơn vị chất rắn/đóng bao.
     *
     * @param materialUnit đơn vị chuẩn của vật tư
     * @param requestUnit  đơn vị trong yêu cầu sử dụng
     * @return {@code true} nếu hai đơn vị tương thích, ngược lại {@code false}
     */
    private boolean isCompatibleUnit(String materialUnit, String requestUnit) {
        if (materialUnit == null || requestUnit == null) return true;
        String a = materialUnit.trim().toLowerCase();
        String b = requestUnit.trim().toLowerCase();
        if (a.equals(b)) return true;

        // Nhóm đơn vị chất lỏng / đóng chai (lít, ml, chai, can, thùng, lọ)
        if (isLiquidPackagingUnit(a) && isLiquidPackagingUnit(b)) return true;

        // Nhóm đơn vị chất rắn / đóng bao (kg, g, bao, tấn, tạ, gói, thùng)
        if (isSolidPackagingUnit(a) && isSolidPackagingUnit(b)) return true;

        return false;
    }

    /**
     * Kiểm tra xem đơn vị có thuộc nhóm đo lường/đóng gói chất lỏng hay không.
     *
     * @param u chuỗi đơn vị cần kiểm tra
     * @return {@code true} nếu là đơn vị chất lỏng/đóng chai
     */
    private boolean isLiquidPackagingUnit(String u) {
        if (u == null) return false;
        String s = u.toLowerCase();
        return s.equals("l") || s.equals("lít") || s.equals("lit") || s.equals("ml")
                || s.contains("chai") || s.contains("can") || s.contains("thùng") || s.contains("lọ");
    }

    /**
     * Kiểm tra xem đơn vị có thuộc nhóm đo lường/đóng gói chất rắn hay không.
     *
     * @param u chuỗi đơn vị cần kiểm tra
     * @return {@code true} nếu là đơn vị chất rắn/đóng bao
     */
    private boolean isSolidPackagingUnit(String u) {
        if (u == null) return false;
        String s = u.toLowerCase();
        return s.equals("kg") || s.equals("kilogram") || s.equals("g") || s.equals("gram")
                || s.contains("bao") || s.equals("tấn") || s.equals("tan") || s.equals("tạ") || s.equals("ta")
                || s.contains("gói") || s.contains("thùng");
    }

    /**
     * Loại bỏ khoảng trắng hai đầu chuỗi; trả về {@code null} nếu chuỗi null hoặc rỗng sau khi cắt.
     *
     * @param value chuỗi đầu vào
     * @return chuỗi đã chuẩn hóa hoặc {@code null}
     */
    private String cleanText(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Suy luận dạng bào chế/vật lý của vật tư (lỏng, nhũ dầu, bột, hữu cơ vi sinh, hạt/cây giống, viên nén, hạt)
     * dựa trên loại vật tư và đơn vị tính khi người dùng không nhập tường minh.
     *
     * @param materialType loại vật tư
     * @param unit         đơn vị tính
     * @return nhãn mô tả dạng vật tư tương ứng
     */
    private String inferMaterialForm(String materialType, String unit) {
        String type = materialType != null ? materialType.toLowerCase() : "";
        String u = unit != null ? unit.toLowerCase() : "";
        if (type.contains("lỏng") || u.equals("l") || u.equals("lít") || u.equals("ml") || u.equals("can")) {
            return "Dạng lỏng / dung dịch";
        }
        if (type.contains("bvtv") || u.equals("chai")) {
            return "Dạng nhũ dầu";
        }
        if (type.contains("hòa tan")) {
            return "Dạng bột";
        }
        if (type.contains("hữu cơ") || type.contains("sinh học")) {
            return "Dạng hữu cơ vi sinh";
        }
        if (type.contains("giống") || u.equals("hạt") || u.equals("cây") || u.equals("khay")) {
            return "Hạt / cây giống";
        }
        if (u.equals("viên")) {
            return "Dạng viên nén";
        }
        return "Dạng hạt";
    }

    /** Mapper chuyển đổi entity {@link MaterialUsage} sang {@link MaterialUsageRespDTO}. */
    private final MaterialUsageMapper materialUsageMapper = new MaterialUsageMapper();

    /**
     * Ánh xạ entity {@link MaterialUsage} sang DTO phản hồi, đồng thời bổ sung {@code materialForm}
     * theo thứ tự ưu tiên: bản ghi sử dụng -> danh mục vật tư -> suy luận tự động.
     *
     * @param usage entity nhật ký sử dụng vật tư
     * @return {@link MaterialUsageRespDTO}
     */
    private MaterialUsageRespDTO mapToResponse(MaterialUsage usage) {
        Material mat = usage.getMaterial();
        String materialForm = cleanText(usage.getMaterialForm());
        if (materialForm == null && mat != null) {
            materialForm = cleanText(mat.getMaterialForm());
            if (materialForm == null) {
                materialForm = inferMaterialForm(mat.getMaterialType(), mat.getUnit());
            }
        }
        return materialUsageMapper.toResponse(usage, materialForm);
    }
}
