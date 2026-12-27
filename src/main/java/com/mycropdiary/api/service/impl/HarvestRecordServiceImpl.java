package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.cultivation.CreateHarvestRecordReqDTO;
import com.mycropdiary.api.dto.cultivation.HarvestRecordRespDTO;
import com.mycropdiary.api.dto.cultivation.UpdateHarvestRecordReqDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.cultivation.CropSeasonBlock;
import com.mycropdiary.api.entity.cultivation.HarvestRecord;
import com.mycropdiary.api.entity.cultivation.MaterialUsage;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ForbiddenException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonBlockRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.cultivation.HarvestRecordRepository;
import com.mycropdiary.api.repository.cultivation.MaterialUsageRepository;
import com.mycropdiary.api.mapper.HarvestRecordMapper;
import com.mycropdiary.api.service.cultivation.HarvestRecordService;
import jakarta.persistence.criteria.Predicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Dịch vụ hiện thực hóa nghiệp vụ quản lý bản ghi thu hoạch (UC-26).
 * <p>
 * Hỗ trợ ghi nhận sản lượng thu hoạch, cập nhật, xem chi tiết và tìm kiếm/lọc theo mùa vụ hoặc toàn trang trại.
 * Kiểm soát chặt chẽ trạng thái mùa vụ, tính hợp lệ của sản lượng (kể cả trường hợp mất trắng 0 kg cần giải trình),
 * và mốc thời gian thu hoạch so với ngày bắt đầu mùa vụ cũng như ngày xuống giống tại từng lô đất.
 * Mặc định chạy trong giao dịch chỉ đọc ({@code readOnly = true}).
 */
@Service
@Transactional(readOnly = true)
public class HarvestRecordServiceImpl implements HarvestRecordService {

    /** Repository thao tác với bảng bản ghi thu hoạch. */
    private final HarvestRecordRepository harvestRecordRepository;

    /** Repository truy vấn thông tin mùa vụ canh tác. */
    private final CropSeasonRepository cropSeasonRepository;

    /** Repository xác thực tư cách thành viên đang hoạt động trong trang trại. */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository truy vấn lô đất canh tác (tùy chọn khi khởi tạo rút gọn). */
    private final BlockRepository blockRepository;

    /** Repository truy vấn chi tiết phân bổ lô đất trong mùa vụ (chứa ngày xuống giống {@code plantedAt}). */
    private final CropSeasonBlockRepository cropSeasonBlockRepository;

    /** Repository truy vấn lịch sử sử dụng vật tư/thuốc BVTV để đối soát thời gian cách ly PHI (BR-91). */
    private final MaterialUsageRepository materialUsageRepository;

    /**
     * Khởi tạo đầy đủ {@code HarvestRecordServiceImpl} với tất cả repository phụ thuộc.
     */
    @Autowired
    public HarvestRecordServiceImpl(
            HarvestRecordRepository harvestRecordRepository,
            CropSeasonRepository cropSeasonRepository,
            FarmMemberRepository farmMemberRepository,
            BlockRepository blockRepository,
            CropSeasonBlockRepository cropSeasonBlockRepository,
            @Autowired(required = false) MaterialUsageRepository materialUsageRepository) {
        this.harvestRecordRepository = harvestRecordRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.blockRepository = blockRepository;
        this.cropSeasonBlockRepository = cropSeasonBlockRepository;
        this.materialUsageRepository = materialUsageRepository;
    }

    /**
     * Constructor tương thích ngược không kèm {@link MaterialUsageRepository}.
     */
    public HarvestRecordServiceImpl(
            HarvestRecordRepository harvestRecordRepository,
            CropSeasonRepository cropSeasonRepository,
            FarmMemberRepository farmMemberRepository,
            BlockRepository blockRepository,
            CropSeasonBlockRepository cropSeasonBlockRepository) {
        this(harvestRecordRepository, cropSeasonRepository, farmMemberRepository, blockRepository, cropSeasonBlockRepository, null);
    }

    /**
     * Constructor rút gọn không kèm {@link CropSeasonBlockRepository} (phục vụ kiểm thử hoặc tương thích ngược).
     *
     * @param harvestRecordRepository repository bản ghi thu hoạch
     * @param cropSeasonRepository    repository mùa vụ canh tác
     * @param farmMemberRepository    repository thành viên trang trại
     * @param blockRepository         repository lô đất canh tác
     */
    public HarvestRecordServiceImpl(
            HarvestRecordRepository harvestRecordRepository,
            CropSeasonRepository cropSeasonRepository,
            FarmMemberRepository farmMemberRepository,
            BlockRepository blockRepository) {
        this(harvestRecordRepository, cropSeasonRepository, farmMemberRepository, blockRepository, null);
    }

    /**
     * Constructor tối giản chỉ gồm các repository cốt lõi (không có {@link BlockRepository} và {@link CropSeasonBlockRepository}).
     *
     * @param harvestRecordRepository repository bản ghi thu hoạch
     * @param cropSeasonRepository    repository mùa vụ canh tác
     * @param farmMemberRepository    repository thành viên trang trại
     */
    public HarvestRecordServiceImpl(
            HarvestRecordRepository harvestRecordRepository,
            CropSeasonRepository cropSeasonRepository,
            FarmMemberRepository farmMemberRepository) {
        this(harvestRecordRepository, cropSeasonRepository, farmMemberRepository, null, null);
    }

    /**
     * Ghi nhận một bản ghi thu hoạch mới cho mùa vụ canh tác.
     *
     * @param userId  ID người dùng đang ghi nhận thu hoạch
     * @param request dữ liệu yêu cầu tạo bản ghi thu hoạch (sản lượng, đơn vị, phân loại, ngày thu hoạch, lô đất, ghi chú)
     * @return {@link HarvestRecordRespDTO} của bản ghi thu hoạch vừa được lưu
     * @throws ResourceNotFoundException nếu mùa vụ không tồn tại
     * @throws ForbiddenException        nếu người dùng không phải thành viên đang hoạt động của trang trại
     * @throws BadRequestException       nếu mùa vụ đã đóng/hủy, sản lượng/đơn vị không hợp lệ,
     *                                   hoặc ngày thu hoạch sớm hơn ngày bắt đầu mùa vụ / ngày xuống giống
     */
    @Override
    @Transactional
    public HarvestRecordRespDTO createHarvestRecord(Integer userId, CreateHarvestRecordReqDTO request) {
        // 1. Tìm mùa vụ canh tác và xác thực quyền thành viên hoạt động của người ghi nhận
        CropSeason season = cropSeasonRepository.findById(request.cropSeasonId())
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));

        FarmMember recordedByMember = validateAndGetActiveMember(userId, season);

        // 2. Chặn ghi nhận thu hoạch nếu mùa vụ chưa bắt đầu (planned) hoặc đã hoàn thành/hủy/lưu trữ
        String seasonStatus = season.getSeasonStatus();
        if (seasonStatus != null && "planned".equalsIgnoreCase(seasonStatus)) {
            throw new BadRequestException("Không thể ghi nhận thu hoạch cho mùa vụ chưa bắt đầu (planned). Vui lòng kích hoạt mùa vụ trước.");
        }
        if (seasonStatus != null && ("completed".equalsIgnoreCase(seasonStatus)
                || "cancelled".equalsIgnoreCase(seasonStatus)
                || "archived".equalsIgnoreCase(seasonStatus))) {
            throw new BadRequestException("Không thể ghi nhận thu hoạch cho mùa vụ đã đóng hoặc đã hủy.");
        }

        // 3. Kiểm tra tính hợp lệ của sản lượng thu hoạch (DF-013: cho phép 0 kg mất trắng khi có giải trình) và sản lượng loại bỏ (BR-76)
        if (request.quantity() == null || request.quantity().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Sản lượng thu hoạch không được âm.");
        }
        if (request.quantity().compareTo(BigDecimal.ZERO) == 0 && (request.notes() == null || request.notes().isBlank())) {
            throw new BadRequestException("Sản lượng thu hoạch phải lớn hơn 0, hoặc phải có ghi chú giải trình khi mất trắng (0 kg).");
        }
        BigDecimal discardedQty = request.discardedQuantity() != null ? request.discardedQuantity() : BigDecimal.ZERO;
        if (discardedQty.compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Sản lượng loại bỏ không được âm.");
        }
        if (discardedQty.compareTo(request.quantity()) > 0) {
            throw new BadRequestException("Sản lượng loại bỏ không được vượt quá sản lượng thu hoạch (BR-76).");
        }

        // 4. Kiểm tra đơn vị tính không được bỏ trống
        if (request.unit() == null || request.unit().trim().isEmpty()) {
            throw new BadRequestException("Đơn vị tính không được để trống.");
        }

        // 5. Xác định ngày thu hoạch (mặc định là ngày hiện tại) và đối chiếu với ngày bắt đầu mùa vụ
        LocalDate harvestDate = request.harvestedAt() != null ? request.harvestedAt().toLocalDate() : LocalDate.now();
        if (season.getStartDate() != null && harvestDate.isBefore(season.getStartDate())) {
            throw new BadRequestException("Ngày thu hoạch (" + harvestDate + ") không thể trước ngày bắt đầu mùa vụ (" + season.getStartDate() + ").");
        }

        // 6. Nếu có chỉ định lô đất, bắt buộc lô đất đó đã được phân bổ vào mùa vụ này và ngày thu hoạch không trước ngày xuống giống (plantedAt)
        if (request.blockId() != null && cropSeasonBlockRepository != null) {
            CropSeasonBlock csb = cropSeasonBlockRepository.findByCropSeasonIdAndBlockIdWithDetails(season.getId(), request.blockId())
                    .orElseThrow(() -> new BadRequestException("Lô đất được chọn chưa được phân bổ vào mùa vụ canh tác này."));
            if (csb.getPlantedAt() != null && harvestDate.isBefore(csb.getPlantedAt())) {
                throw new BadRequestException("Ngày thu hoạch (" + harvestDate + ") không thể trước ngày xuống giống tại lô đất (" + csb.getPlantedAt() + ").");
            }
        }

        // 7. Kiểm tra thời gian cách ly an toàn (PHI - BR-91) từ nhật ký sử dụng vật tư/thuốc BVTV
        validatePhiCompliance(season.getFarm(), season, request.blockId(), harvestDate, request.quantity(), discardedQty);

        // 8. Khởi tạo thực thể HarvestRecord và gán đầy đủ thông tin thu hoạch
        HarvestRecord record = new HarvestRecord();
        record.setFarm(season.getFarm());
        record.setCropSeason(season);
        record.setRecordedBy(recordedByMember);
        record.setHarvestDate(harvestDate);
        record.setQuantity(request.quantity());
        record.setDiscardedQuantity(discardedQty);
        record.setUnit(request.unit().trim());
        record.setQualityGrade(request.qualityGrade() != null ? request.qualityGrade().trim() : null);
        record.setNotes(request.notes() != null ? request.notes().trim() : null);

        // Gắn lô đất canh tác nếu có blockId hợp lệ và thuộc đúng trang trại
        if (request.blockId() != null && blockRepository != null) {
            Block block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Khu đất canh tác không tồn tại."));
            if (season.getFarm() != null && block.getZone() != null && block.getZone().getFarm() != null
                    && !season.getFarm().getId().equals(block.getZone().getFarm().getId())) {
                throw new BadRequestException("Lô đất canh tác không thuộc trang trại của mùa vụ này.");
            }
            record.setBlock(block);
        }

        // 8. Lưu bản ghi xuống cơ sở dữ liệu và trả về DTO phản hồi
        HarvestRecord savedRecord = harvestRecordRepository.save(record);
        return mapToResponse(savedRecord);
    }

    /**
     * Cập nhật một phần hoặc toàn bộ thông tin của bản ghi thu hoạch hiện có.
     *
     * @param userId          ID người dùng thực hiện cập nhật
     * @param harvestRecordId ID bản ghi thu hoạch cần chỉnh sửa
     * @param request         dữ liệu cập nhật (các trường {@code null} sẽ được giữ nguyên)
     * @return {@link HarvestRecordRespDTO} sau khi cập nhật thành công
     * @throws ResourceNotFoundException nếu bản ghi thu hoạch hoặc lô đất mới không tồn tại
     * @throws ForbiddenException        nếu người dùng không thuộc trang trại của mùa vụ
     * @throws BadRequestException       nếu mùa vụ đã đóng/hủy hoặc dữ liệu cập nhật vi phạm quy tắc nghiệp vụ
     */
    @Override
    @Transactional
    public HarvestRecordRespDTO updateHarvestRecord(Integer userId, Integer harvestRecordId, UpdateHarvestRecordReqDTO request) {
        // 1. Tìm bản ghi thu hoạch và xác thực quyền thành viên hoạt động
        HarvestRecord record = harvestRecordRepository.findById(harvestRecordId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi thu hoạch không tồn tại."));

        CropSeason season = record.getCropSeason();
        if (season == null) {
            throw new BadRequestException("Bản ghi thu hoạch không gắn với mùa vụ canh tác hợp lệ.");
        }
        validateAndGetActiveMember(userId, season);

        // 2. Chặn chỉnh sửa bản ghi thuộc mùa vụ chưa bắt đầu (planned) hoặc đã đóng/hủy/lưu trữ
        if (season != null) {
            String seasonStatus = season.getSeasonStatus();
            if (seasonStatus != null && "planned".equalsIgnoreCase(seasonStatus)) {
                throw new BadRequestException("Không thể chỉnh sửa bản ghi thu hoạch cho mùa vụ chưa bắt đầu (planned).");
            }
            if (seasonStatus != null && ("completed".equalsIgnoreCase(seasonStatus)
                    || "cancelled".equalsIgnoreCase(seasonStatus)
                    || "archived".equalsIgnoreCase(seasonStatus))) {
                throw new BadRequestException("Không thể chỉnh sửa bản ghi thu hoạch cho mùa vụ đã đóng hoặc đã hủy.");
            }
        }

        // 3. Kiểm tra và cập nhật sản lượng thu hoạch (BR-76 & DF-013)
        BigDecimal nextQuantity = request.quantity() != null ? request.quantity() : record.getQuantity();
        if (request.quantity() != null) {
            if (request.quantity().compareTo(BigDecimal.ZERO) < 0) {
                throw new BadRequestException("Sản lượng thu hoạch không được âm.");
            }
            String effectiveNotes = request.notes() != null ? request.notes() : record.getNotes();
            if (request.quantity().compareTo(BigDecimal.ZERO) == 0 && (effectiveNotes == null || effectiveNotes.isBlank())) {
                throw new BadRequestException("Sản lượng thu hoạch phải lớn hơn 0, hoặc phải có ghi chú giải trình khi mất trắng (0 kg).");
            }
            record.setQuantity(request.quantity());
        }

        // 4. Kiểm tra và cập nhật sản lượng loại bỏ (0 <= discardedQuantity <= quantity, BR-76)
        BigDecimal nextDiscarded = request.discardedQuantity() != null
                ? request.discardedQuantity()
                : (record.getDiscardedQuantity() != null ? record.getDiscardedQuantity() : BigDecimal.ZERO);
        if (nextDiscarded.compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Sản lượng loại bỏ không được âm.");
        }
        if (nextQuantity != null && nextDiscarded.compareTo(nextQuantity) > 0) {
            throw new BadRequestException("Sản lượng loại bỏ không được vượt quá sản lượng thu hoạch (BR-76).");
        }
        if (request.discardedQuantity() != null) {
            record.setDiscardedQuantity(request.discardedQuantity());
        }

        // 5. Cập nhật đơn vị tính nếu có truyền chuỗi không rỗng
        if (request.unit() != null && !request.unit().trim().isEmpty()) {
            record.setUnit(request.unit().trim());
        }

        // 6. Xác định ngày thu hoạch dự kiến sau cập nhật và kiểm tra không trước ngày bắt đầu mùa vụ
        LocalDate nextHarvestDate = request.harvestedAt() != null ? request.harvestedAt().toLocalDate() : record.getHarvestDate();
        if (season != null && season.getStartDate() != null && nextHarvestDate != null && nextHarvestDate.isBefore(season.getStartDate())) {
            throw new BadRequestException("Ngày thu hoạch (" + nextHarvestDate + ") không thể trước ngày bắt đầu mùa vụ (" + season.getStartDate() + ").");
        }

        // 7. Bắt buộc lô đất được chỉ định phải đã phân bổ vào mùa vụ này và kiểm tra ngày thu hoạch so với ngày xuống giống
        Integer nextBlockId = request.blockId() != null ? request.blockId() : (record.getBlock() != null ? record.getBlock().getId() : null);
        if (season != null && nextBlockId != null && cropSeasonBlockRepository != null) {
            CropSeasonBlock csb = cropSeasonBlockRepository.findByCropSeasonIdAndBlockIdWithDetails(season.getId(), nextBlockId)
                    .orElseThrow(() -> new BadRequestException("Lô đất được chọn chưa được phân bổ vào mùa vụ canh tác này."));
            if (nextHarvestDate != null && csb.getPlantedAt() != null && nextHarvestDate.isBefore(csb.getPlantedAt())) {
                throw new BadRequestException("Ngày thu hoạch (" + nextHarvestDate + ") không thể trước ngày xuống giống tại lô đất (" + csb.getPlantedAt() + ").");
            }
        }

        // 7b. Kiểm tra thời gian cách ly an toàn (PHI - BR-91) cho ngày/lô thu hoạch sau cập nhật
        validatePhiCompliance(season != null ? season.getFarm() : record.getFarm(), season, nextBlockId, nextHarvestDate, nextQuantity, nextDiscarded);

        // 8. Áp dụng các thay đổi về ngày thu hoạch, phân loại chất lượng, ghi chú và lô đất
        if (request.harvestedAt() != null) {
            record.setHarvestDate(nextHarvestDate);
        }

        if (request.qualityGrade() != null) {
            record.setQualityGrade(request.qualityGrade().trim());
        }

        if (request.notes() != null) {
            record.setNotes(request.notes().trim());
        }

        if (request.blockId() != null && blockRepository != null) {
            Block block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Khu đất canh tác không tồn tại."));
            Farm ownerFarm = season != null ? season.getFarm() : record.getFarm();
            if (ownerFarm != null && block.getZone() != null && block.getZone().getFarm() != null
                    && !ownerFarm.getId().equals(block.getZone().getFarm().getId())) {
                throw new BadRequestException("Lô đất canh tác không thuộc trang trại của mùa vụ này.");
            }
            record.setBlock(block);
        }

        // 9. Lưu cập nhật xuống cơ sở dữ liệu và trả về DTO
        HarvestRecord savedRecord = harvestRecordRepository.save(record);
        return mapToResponse(savedRecord);
    }

    /**
     * Đối soát thời gian cách ly an toàn (Pre-Harvest Interval - PHI, BR-91) ở tầng Backend.
     * Nếu lô thu hoạch thương phẩm ({@code discardedQuantity < quantity}) có ngày thu hoạch rơi vào khoảng
     * thời gian cách ly ({@code usedDate <= harvestDate < usedDate + safetyIntervalDays}) của vật tư/thuốc BVTV
     * đã sử dụng trên cùng lô (hoặc toàn trang trại), hệ thống từ chối lưu với thông báo ngày an toàn sớm nhất.
     */
    private void validatePhiCompliance(
            Farm farm,
            CropSeason season,
            Integer blockId,
            LocalDate harvestDate,
            BigDecimal quantity,
            BigDecimal discardedQuantity) {
        if (materialUsageRepository == null || farm == null || farm.getId() == null || harvestDate == null) {
            return;
        }
        // Cho phép ghi nhận các lô thu gom tiêu hủy 100% (không đưa ra thị trường)
        if (quantity != null && discardedQuantity != null && discardedQuantity.compareTo(quantity) >= 0) {
            return;
        }
        List<MaterialUsage> usages = materialUsageRepository.findByFarmId(farm.getId());
        if (usages == null || usages.isEmpty()) {
            return;
        }
        ZoneId vnZone = ZoneId.of("Asia/Ho_Chi_Minh");
        for (MaterialUsage usage : usages) {
            if (usage.getUsedAt() == null) {
                continue;
            }
            // Nếu lần dùng vật tư gắn với mùa vụ khác thì bỏ qua
            if (season != null && season.getId() != null
                    && usage.getFarmingActivity() != null
                    && usage.getFarmingActivity().getCropSeason() != null
                    && !season.getId().equals(usage.getFarmingActivity().getCropSeason().getId())) {
                continue;
            }
            // Nếu có chỉ định blockId và vật tư gắn cho một lô cụ thể khác thì bỏ qua
            if (blockId != null && usage.getBlock() != null && !blockId.equals(usage.getBlock().getId())) {
                continue;
            }
            LocalDate usedDate = usage.getUsedAt().atZone(vnZone).toLocalDate();
            String materialName = usage.getMaterial() != null ? usage.getMaterial().getMaterialName() : "vật tư BVTV";

            // BR-11: Không được bỏ qua bản ghi thuốc BVTV bị thiếu PHI (null) hoặc PHI = 0 nhưng thiếu lý do hợp lệ
            if (isPesticideMaterial(usage.getMaterial()) && !harvestDate.isBefore(usedDate)) {
                if (usage.getSafetyIntervalDays() == null) {
                    throw new BadRequestException(
                            "Không thể xác minh thời gian cách ly thuốc (PHI - BR-11): '" + materialName
                                    + "' sử dụng ngày " + usedDate
                                    + " chưa khai báo thời gian cách ly (PHI). Vui lòng bổ sung PHI trước khi ghi nhận thu hoạch.");
                }
                if (usage.getSafetyIntervalDays() == 0 && (usage.getNotes() == null || usage.getNotes().trim().isEmpty())) {
                    throw new BadRequestException(
                            "Không thể xác minh thời gian cách ly thuốc (PHI - BR-11): '" + materialName
                                    + "' sử dụng ngày " + usedDate
                                    + " khai báo PHI = 0 ngày nhưng thiếu lý do hợp lệ trong ghi chú.");
                }
            }

            if (usage.getSafetyIntervalDays() == null || usage.getSafetyIntervalDays() <= 0) {
                continue;
            }
            LocalDate earliestSafeDate = usedDate.plusDays(usage.getSafetyIntervalDays());
            if (!harvestDate.isBefore(usedDate) && harvestDate.isBefore(earliestSafeDate)) {
                throw new BadRequestException(
                        "Vi phạm thời gian cách ly thuốc (PHI - BR-91): '" + materialName + "' sử dụng ngày "
                                + usedDate + " yêu cầu cách ly " + usage.getSafetyIntervalDays()
                                + " ngày. Ngày thu hoạch an toàn sớm nhất là " + earliestSafeDate + ".");
            }
        }
    }

    /**
     * Kiểm tra vật tư có thuộc nhóm thuốc bảo vệ thực vật (BVTV) cần đối soát bắt buộc theo BR-11 hay không.
     */
    private boolean isPesticideMaterial(com.mycropdiary.api.entity.cultivation.Material material) {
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
     * Lấy danh sách phân trang toàn bộ bản ghi thu hoạch của một mùa vụ (không áp dụng bộ lọc).
     *
     * @param userId       ID người dùng đang truy vấn
     * @param cropSeasonId ID mùa vụ canh tác
     * @param pageable     thông tin phân trang và sắp xếp
     * @return kết quả phân trang chứa danh sách {@link HarvestRecordRespDTO}
     */
    @Override
    public PageResp<HarvestRecordRespDTO> getHarvestRecordsBySeason(Integer userId, Integer cropSeasonId, Pageable pageable) {
        // Ủy quyền sang phương thức lọc tổng quát với các tiêu chí lọc để trống
        return searchAndFilterHarvestRecords(userId, cropSeasonId, null, null, null, null, pageable);
    }

    /**
     * Tìm kiếm và lọc danh sách bản ghi thu hoạch trong phạm vi một mùa vụ canh tác.
     *
     * @param userId       ID người dùng đang truy vấn
     * @param cropSeasonId ID mùa vụ canh tác
     * @param keyword      từ khóa tìm kiếm theo ghi chú, phân loại chất lượng hoặc mã lô/ID
     * @param qualityGrade phân loại chất lượng cần lọc chính xác (không phân biệt hoa thường)
     * @param fromDate     mốc ngày thu hoạch từ (bao gồm)
     * @param toDate       mốc ngày thu hoạch đến (bao gồm)
     * @param pageable     thông tin phân trang và sắp xếp
     * @return kết quả phân trang chứa danh sách {@link HarvestRecordRespDTO}
     * @throws ResourceNotFoundException nếu mùa vụ không tồn tại
     * @throws ForbiddenException        nếu người dùng không thuộc trang trại của mùa vụ
     */
    @Override
    public PageResp<HarvestRecordRespDTO> searchAndFilterHarvestRecords(
            Integer userId,
            Integer cropSeasonId,
            String keyword,
            String qualityGrade,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        // 1. Tải mùa vụ và xác thực quyền thành viên hoạt động của người dùng
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));

        validateAndGetActiveMember(userId, season);

        // 2. Xây dựng bộ lọc động (JPA Specification) theo mùa vụ và các tham số truy vấn
        Specification<HarvestRecord> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("cropSeason").get("id"), cropSeasonId));

            // Lọc theo từ khóa: hỗ trợ bóc tách tiền tố mã lô (LOT-, GAP-VN-, GAP-) để khớp theo ID bản ghi
            if (keyword != null && !keyword.trim().isEmpty()) {
                String cleanKw = keyword.trim().replace("LOT-", "").replace("GAP-VN-", "").replace("GAP-", "");
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                String cleanPattern = "%" + cleanKw.toLowerCase() + "%";
                Predicate notesMatch = cb.like(cb.lower(root.get("notes")), pattern);
                Predicate qualityMatch = cb.like(cb.lower(root.get("qualityGrade")), pattern);
                Predicate idMatch = cb.like(root.get("id").as(String.class), cleanPattern);
                predicates.add(cb.or(notesMatch, qualityMatch, idMatch));
            }

            // Lọc theo phân loại chất lượng (không phân biệt hoa thường)
            if (qualityGrade != null && !qualityGrade.trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("qualityGrade")), qualityGrade.trim().toLowerCase()));
            }

            // Lọc theo khoảng ngày thu hoạch
            if (fromDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("harvestDate"), fromDate.toLocalDate()));
            }

            if (toDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("harvestDate"), toDate.toLocalDate()));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // 3. Thực thi truy vấn phân trang và ánh xạ sang DTO phản hồi
        Page<HarvestRecord> page = harvestRecordRepository.findAll(spec, pageable);
        return PageResp.map(page, this::mapToResponse);
    }


    /**
     * Tìm kiếm và lọc danh sách bản ghi thu hoạch trên toàn phạm vi một trang trại,
     * có hỗ trợ thu hẹp theo mùa vụ, lô đất, từ khóa, phân loại chất lượng và khoảng ngày.
     *
     * @param userId       ID người dùng đang truy vấn
     * @param farmId       ID trang trại cần tra cứu
     * @param cropSeasonId ID mùa vụ tùy chọn
     * @param blockId      ID lô đất tùy chọn
     * @param keyword      từ khóa tìm kiếm theo ghi chú, chất lượng hoặc mã lô/ID
     * @param qualityGrade phân loại chất lượng tùy chọn
     * @param fromDate     mốc ngày thu hoạch từ (bao gồm)
     * @param toDate       mốc ngày thu hoạch đến (bao gồm)
     * @param pageable     thông tin phân trang và sắp xếp
     * @return kết quả phân trang chứa danh sách {@link HarvestRecordRespDTO}
     * @throws ForbiddenException nếu người dùng không phải thành viên đang hoạt động của trang trại
     */
    @Override
    public PageResp<HarvestRecordRespDTO> searchFarmHarvestRecords(
            Integer userId,
            Integer farmId,
            Integer cropSeasonId,
            Integer blockId,
            String keyword,
            String qualityGrade,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        // 1. Xác thực người dùng có quyền truy cập trang trại ở trạng thái hoạt động
        farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập thông tin trang trại này."));

        // 2. Xây dựng bộ lọc động trên cấp toàn trang trại kèm các điều kiện tùy chọn
        Specification<HarvestRecord> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("farm").get("id"), farmId));

            // Thu hẹp theo mùa vụ nếu được chỉ định
            if (cropSeasonId != null) {
                predicates.add(cb.equal(root.get("cropSeason").get("id"), cropSeasonId));
            }

            // Thu hẹp theo lô đất nếu được chỉ định
            if (blockId != null) {
                predicates.add(cb.equal(root.get("block").get("id"), blockId));
            }

            // Lọc từ khóa theo ghi chú, phân loại chất lượng hoặc mã lô (đã bỏ tiền tố LOT-/GAP-VN-/GAP-)
            if (keyword != null && !keyword.trim().isEmpty()) {
                String cleanKw = keyword.trim().replace("LOT-", "").replace("GAP-VN-", "").replace("GAP-", "");
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                String cleanPattern = "%" + cleanKw.toLowerCase() + "%";
                Predicate notesMatch = cb.like(cb.lower(root.get("notes")), pattern);
                Predicate qualityMatch = cb.like(cb.lower(root.get("qualityGrade")), pattern);
                Predicate idMatch = cb.like(root.get("id").as(String.class), cleanPattern);
                predicates.add(cb.or(notesMatch, qualityMatch, idMatch));
            }

            // Lọc theo phân loại chất lượng
            if (qualityGrade != null && !qualityGrade.trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("qualityGrade")), qualityGrade.trim().toLowerCase()));
            }

            // Lọc theo khoảng ngày thu hoạch
            if (fromDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("harvestDate"), fromDate.toLocalDate()));
            }

            if (toDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("harvestDate"), toDate.toLocalDate()));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // 3. Thực thi truy vấn phân trang và ánh xạ sang DTO phản hồi
        Page<HarvestRecord> page = harvestRecordRepository.findAll(spec, pageable);
        return PageResp.map(page, this::mapToResponse);
    }

    /**
     * Lấy thông tin chi tiết một bản ghi thu hoạch theo ID.
     *
     * @param userId          ID người dùng đang truy vấn
     * @param harvestRecordId ID bản ghi thu hoạch
     * @return {@link HarvestRecordRespDTO} chứa thông tin chi tiết bản ghi thu hoạch
     * @throws ResourceNotFoundException nếu bản ghi thu hoạch không tồn tại
     * @throws ForbiddenException        nếu người dùng không thuộc trang trại sở hữu mùa vụ
     */
    @Override
    public HarvestRecordRespDTO getHarvestRecordById(Integer userId, Integer harvestRecordId) {
        // 1. Tìm bản ghi thu hoạch theo ID
        HarvestRecord record = harvestRecordRepository.findById(harvestRecordId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi thu hoạch không tồn tại."));

        // 2. Xác thực quyền truy cập của người dùng đối với trang trại chứa mùa vụ
        validateAndGetActiveMember(userId, record.getCropSeason());

        // 3. Chuyển đổi và trả về DTO
        return mapToResponse(record);
    }

    /**
     * Xác thực người dùng là thành viên đang hoạt động ({@code "active"}) của trang trại sở hữu mùa vụ.
     *
     * @param userId ID người dùng cần kiểm tra
     * @param season mùa vụ canh tác
     * @return bản ghi {@link FarmMember} đang hoạt động
     * @throws ForbiddenException nếu người dùng không có quyền trên trang trại này
     */
    private FarmMember validateAndGetActiveMember(Integer userId, CropSeason season) {
        Farm farm = season.getFarm();
        return farmMemberRepository.findByFarmIdAndUserIdAndStatus(farm.getId(), userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhận thu hoạch cho mùa vụ của trang trại này."));
    }

    /** Mapper chuyển đổi thực thể {@link HarvestRecord} sang {@link HarvestRecordRespDTO}. */
    private final HarvestRecordMapper harvestRecordMapper = new HarvestRecordMapper();

    /**
     * Chuyển đổi thực thể {@link HarvestRecord} sang DTO phản hồi.
     *
     * @param record thực thể bản ghi thu hoạch
     * @return {@link HarvestRecordRespDTO}
     */
    private HarvestRecordRespDTO mapToResponse(HarvestRecord record) {
        return harvestRecordMapper.toResponse(record);
    }
}
