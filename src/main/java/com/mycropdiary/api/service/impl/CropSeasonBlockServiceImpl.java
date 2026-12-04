package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.cultivation.AssignCropSeasonBlockReqDTO;
import com.mycropdiary.api.dto.cultivation.CropSeasonBlockRespDTO;
import com.mycropdiary.api.dto.cultivation.UpdateCropSeasonBlockReqDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.cultivation.CropSeasonBlock;
import com.mycropdiary.api.entity.cultivation.CropSeasonBlockId;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonBlockRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.cultivation.FarmingActivityRepository;
import com.mycropdiary.api.repository.cultivation.HarvestRecordRepository;
import com.mycropdiary.api.mapper.CropSeasonMapper;
import com.mycropdiary.api.service.cultivation.CropSeasonBlockService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Triển khai nghiệp vụ quản lý phân bổ lô đất ({@link Block}) vào mùa vụ canh tác ({@link CropSeason}).
 * <p>
 * Lớp này đảm nhiệm:
 * <ul>
 *     <li>Gán lô đất vào mùa vụ kèm diện tích gieo trồng, ngày xuống giống và ngày dự kiến thu hoạch.</li>
 *     <li>Tra cứu danh sách hoặc chi tiết lô đất đang tham gia một mùa vụ.</li>
 *     <li>Cập nhật thông tin phân bổ lô đất và gỡ lô đất khỏi mùa vụ khi chưa phát sinh dữ liệu canh tác/thu hoạch.</li>
 *     <li>Kiểm tra quy tắc nghiệp vụ chống chồng lấn lịch canh tác giữa các mùa vụ trên cùng một lô đất.</li>
 * </ul>
 */
@Service
@Transactional
public class CropSeasonBlockServiceImpl implements CropSeasonBlockService {

    // Repository thao tác bảng trung gian phân bổ lô đất - mùa vụ
    private final CropSeasonBlockRepository cropSeasonBlockRepository;
    // Repository truy vấn thông tin mùa vụ canh tác
    private final CropSeasonRepository cropSeasonRepository;
    // Repository truy vấn thông tin lô đất và diện tích thực tế của lô
    private final BlockRepository blockRepository;
    // Bộ kiểm tra quyền truy cập trang trại của người dùng
    private final FarmAccessGuard farmAccessGuard;
    // Repository kiểm tra nhật ký canh tác phát sinh tại lô đất trong mùa vụ
    private final FarmingActivityRepository farmingActivityRepository;
    // Repository kiểm tra bản ghi thu hoạch phát sinh tại lô đất trong mùa vụ
    private final HarvestRecordRepository harvestRecordRepository;

    /**
     * Khởi tạo service với các repository và bộ kiểm tra quyền cần thiết.
     */
    public CropSeasonBlockServiceImpl(CropSeasonBlockRepository cropSeasonBlockRepository,
                                      CropSeasonRepository cropSeasonRepository,
                                      BlockRepository blockRepository,
                                      FarmAccessGuard farmAccessGuard,
                                      FarmingActivityRepository farmingActivityRepository,
                                      HarvestRecordRepository harvestRecordRepository) {
        this.cropSeasonBlockRepository = cropSeasonBlockRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.blockRepository = blockRepository;
        this.farmAccessGuard = farmAccessGuard;
        this.farmingActivityRepository = farmingActivityRepository;
        this.harvestRecordRepository = harvestRecordRepository;
    }

    /**
     * Gán một lô đất vào mùa vụ canh tác cụ thể.
     *
     * @param userId       ID người dùng thực hiện (phải là chủ trang trại hoặc quản trị viên)
     * @param cropSeasonId ID mùa vụ cần gán lô đất
     * @param request      thông tin lô đất, diện tích gieo trồng và mốc thời gian canh tác
     * @return thông tin bản ghi phân bổ lô đất - mùa vụ sau khi lưu
     */
    @Override
    public CropSeasonBlockRespDTO assignBlockToSeason(Integer userId, Integer cropSeasonId, AssignCropSeasonBlockReqDTO request) {
        // Bước 1: Tìm mùa vụ và kiểm tra quyền chủ trang trại/quản trị viên
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        Integer farmId = season.getFarm().getId();
        farmAccessGuard.requireOwnerOrAdmin(userId, farmId);

        // Bước 2: Chặn gán thêm lô nếu mùa vụ đã hoàn thành hoặc đã hủy
        String seasonStatus = season.getSeasonStatus();
        if ("completed".equalsIgnoreCase(seasonStatus) || "cancelled".equalsIgnoreCase(seasonStatus)) {
            throw new BadRequestException("Không thể gán thêm lô đất cho mùa vụ đã kết thúc hoặc đã hủy.");
        }

        // Bước 3: Kiểm tra lô đất tồn tại và phải thuộc cùng trang trại với mùa vụ
        Block block = blockRepository.findById(request.blockId())
                .orElseThrow(() -> new ResourceNotFoundException("Lô đất không tồn tại ID: " + request.blockId()));

        if (!block.getZone().getFarm().getId().equals(farmId)) {
            throw new BadRequestException("Lô đất không thuộc cùng trang trại với mùa vụ này.");
        }

        // Bước 4: Đảm bảo lô đất chưa được gán trùng vào cùng mùa vụ
        if (cropSeasonBlockRepository.existsByIdCropSeasonIdAndIdBlockId(cropSeasonId, request.blockId())) {
            throw new ResourceConflictException("Lô đất '" + block.getBlockName() + "' đã được gán vào mùa vụ này rồi.");
        }

        // Bước 5: Xác định ngày xuống giống và ngày dự kiến thu hoạch (mặc định kế thừa từ mùa vụ nếu client không truyền)
        LocalDate plantedAt = request.plantedAt() != null ? request.plantedAt() : season.getStartDate();
        LocalDate expectedHarvestAt = request.expectedHarvestAt() != null ? request.expectedHarvestAt() : season.getEndDate();

        if (expectedHarvestAt != null && plantedAt != null && expectedHarvestAt.isBefore(plantedAt)) {
            throw new BadRequestException("Ngày dự kiến thu hoạch không thể trước ngày xuống giống.");
        }

        // Bước 6: Kiểm tra quy tắc nghiệp vụ không cho phép trồng chồng lấn thời gian trên cùng một lô đất giữa các mùa vụ
        validateBlockSeasonScheduleConflict(season, block, plantedAt, expectedHarvestAt);

        // Bước 7: Xác định diện tích gieo trồng & đơn vị (mặc định lấy toàn bộ diện tích lô) và chặn vượt diện tích thực tế của lô
        BigDecimal plantedArea = request.plantedArea() != null ? request.plantedArea() : block.getAreaValue();
        String areaUnit = StringUtils.hasText(request.areaUnit()) ? request.areaUnit().trim() : block.getAreaUnit();

        if (plantedArea != null && block.getAreaValue() != null && plantedArea.compareTo(block.getAreaValue()) > 0) {
            throw new BadRequestException("Diện tích gieo trồng (" + plantedArea + " " + areaUnit +
                    ") không được vượt quá diện tích thực tế của lô đất (" + block.getAreaValue() + " " + block.getAreaUnit() + ").");
        }

        // Bước 8: Tạo bản ghi liên kết, lưu DB và trả về DTO
        CropSeasonBlock csb = new CropSeasonBlock(season, block, plantedArea, areaUnit, plantedAt, expectedHarvestAt);
        CropSeasonBlock saved = cropSeasonBlockRepository.save(csb);

        return mapToResponse(saved);
    }

    /**
     * Lấy danh sách tất cả lô đất đã được phân bổ cho một mùa vụ.
     *
     * @param userId       ID người dùng yêu cầu xem
     * @param cropSeasonId ID mùa vụ cần tra cứu
     * @return danh sách DTO lô đất trong mùa vụ
     */
    @Override
    @Transactional(readOnly = true)
    public List<CropSeasonBlockRespDTO> getBlocksBySeason(Integer userId, Integer cropSeasonId) {
        // Kiểm tra mùa vụ tồn tại và người dùng là thành viên trang trại
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        farmAccessGuard.requireFarmMember(userId, season.getFarm().getId());

        // Dùng truy vấn fetch kèm chi tiết để tránh phát sinh N+1 query khi map sang DTO
        return cropSeasonBlockRepository.findByCropSeasonIdWithDetails(cropSeasonId).stream()
                .map(this::mapToResponse)
                .toList();
    }

    /**
     * Lấy thông tin chi tiết của một lô đất cụ thể trong mùa vụ.
     *
     * @param userId       ID người dùng yêu cầu xem
     * @param cropSeasonId ID mùa vụ
     * @param blockId      ID lô đất
     * @return thông tin chi tiết phân bổ lô đất trong mùa vụ
     */
    @Override
    @Transactional(readOnly = true)
    public CropSeasonBlockRespDTO getBlockInSeason(Integer userId, Integer cropSeasonId, Integer blockId) {
        // Tìm bản ghi liên kết mùa vụ - lô đất kèm thông tin chi tiết
        CropSeasonBlock csb = cropSeasonBlockRepository.findByCropSeasonIdAndBlockIdWithDetails(cropSeasonId, blockId)
                .orElseThrow(() -> new ResourceNotFoundException("Lô đất ID " + blockId + " chưa được gán vào mùa vụ ID " + cropSeasonId));

        // Chỉ thành viên trang trại mới có quyền xem
        farmAccessGuard.requireFarmMember(userId, csb.getCropSeason().getFarm().getId());

        return mapToResponse(csb);
    }

    /**
     * Cập nhật diện tích gieo trồng và mốc thời gian canh tác của một lô đất trong mùa vụ.
     *
     * @param userId       ID người dùng thực hiện cập nhật
     * @param cropSeasonId ID mùa vụ
     * @param blockId      ID lô đất trong mùa vụ
     * @param request      dữ liệu cập nhật (trường nào null sẽ giữ nguyên giá trị hiện tại)
     * @return thông tin phân bổ lô đất sau khi cập nhật
     */
    @Override
    public CropSeasonBlockRespDTO updateBlockInSeason(Integer userId, Integer cropSeasonId, Integer blockId, UpdateCropSeasonBlockReqDTO request) {
        // Bước 1: Tìm bản ghi phân bổ lô đất trong mùa vụ và kiểm tra quyền chủ/quản trị viên
        CropSeasonBlock csb = cropSeasonBlockRepository.findByCropSeasonIdAndBlockIdWithDetails(cropSeasonId, blockId)
                .orElseThrow(() -> new ResourceNotFoundException("Lô đất ID " + blockId + " chưa được gán vào mùa vụ ID " + cropSeasonId));

        Integer farmId = csb.getCropSeason().getFarm().getId();
        farmAccessGuard.requireOwnerOrAdmin(userId, farmId);

        // Bước 2: Chặn chỉnh sửa khi mùa vụ đã đóng (hoàn thành hoặc hủy)
        String seasonStatus = csb.getCropSeason().getSeasonStatus();
        if ("completed".equalsIgnoreCase(seasonStatus) || "cancelled".equalsIgnoreCase(seasonStatus)) {
            throw new BadRequestException("Không thể chỉnh sửa thông tin lô đất của mùa vụ đã kết thúc hoặc đã hủy.");
        }

        // Bước 3: Tính giá trị ngày mới (giữ nguyên giá trị cũ nếu request không truyền) và kiểm tra thứ tự thời gian
        LocalDate plantedAt = request.plantedAt() != null ? request.plantedAt() : csb.getPlantedAt();
        LocalDate expectedHarvestAt = request.expectedHarvestAt() != null ? request.expectedHarvestAt() : csb.getExpectedHarvestAt();

        if (expectedHarvestAt != null && plantedAt != null && expectedHarvestAt.isBefore(plantedAt)) {
            throw new BadRequestException("Ngày dự kiến thu hoạch không thể trước ngày xuống giống.");
        }

        Block block = csb.getBlock();

        // Bước 4: Kiểm tra lại xung đột lịch canh tác trên cùng lô đất với các mùa vụ khác sau khi đổi ngày
        validateBlockSeasonScheduleConflict(csb.getCropSeason(), block, plantedAt, expectedHarvestAt);

        // Bước 5: Cập nhật diện tích gieo trồng & đơn vị, đảm bảo không vượt diện tích thực tế của lô đất
        BigDecimal plantedArea = request.plantedArea() != null ? request.plantedArea() : csb.getPlantedArea();
        String areaUnit = StringUtils.hasText(request.areaUnit()) ? request.areaUnit().trim() : csb.getAreaUnit();

        if (plantedArea != null && block.getAreaValue() != null && plantedArea.compareTo(block.getAreaValue()) > 0) {
            throw new BadRequestException("Diện tích gieo trồng (" + plantedArea + " " + areaUnit +
                    ") không được vượt quá diện tích thực tế của lô đất (" + block.getAreaValue() + " " + block.getAreaUnit() + ").");
        }

        // Bước 6: Ghi nhận thay đổi, lưu DB và trả về DTO
        csb.setPlantedArea(plantedArea);
        csb.setAreaUnit(areaUnit);
        csb.setPlantedAt(plantedAt);
        csb.setExpectedHarvestAt(expectedHarvestAt);

        CropSeasonBlock saved = cropSeasonBlockRepository.save(csb);
        return mapToResponse(saved);
    }

    /**
     * Gỡ một lô đất khỏi mùa vụ canh tác khi chưa có nhật ký canh tác hoặc thu hoạch liên kết.
     *
     * @param userId       ID người dùng thực hiện gỡ lô
     * @param cropSeasonId ID mùa vụ
     * @param blockId      ID lô đất cần gỡ
     */
    @Override
    public void removeBlockFromSeason(Integer userId, Integer cropSeasonId, Integer blockId) {
        // Bước 1: Tìm bản ghi gán lô đất và kiểm tra quyền chủ trang trại/quản trị viên
        CropSeasonBlock csb = cropSeasonBlockRepository.findByCropSeasonIdAndBlockIdWithDetails(cropSeasonId, blockId)
                .orElseThrow(() -> new ResourceNotFoundException("Lô đất ID " + blockId + " chưa được gán vào mùa vụ ID " + cropSeasonId));

        Integer farmId = csb.getCropSeason().getFarm().getId();
        farmAccessGuard.requireOwnerOrAdmin(userId, farmId);

        // Bước 2: Chặn gỡ lô nếu mùa vụ đã kết thúc hoặc đã hủy
        String seasonStatus = csb.getCropSeason().getSeasonStatus();
        if ("completed".equalsIgnoreCase(seasonStatus) || "cancelled".equalsIgnoreCase(seasonStatus)) {
            throw new BadRequestException("Không thể gỡ lô đất của mùa vụ đã kết thúc hoặc đã hủy.");
        }

        // Bước 3: Kiểm tra xem cặp (mùa vụ, lô đất) đã phát sinh hoạt động canh tác hay thu hoạch chưa để bảo vệ dữ liệu truy xuất
        boolean hasActivities = farmingActivityRepository.existsByCropSeasonIdAndBlockId(cropSeasonId, blockId);
        boolean hasHarvests = harvestRecordRepository.existsByCropSeasonIdAndBlockId(cropSeasonId, blockId);

        if (hasActivities || hasHarvests) {
            throw new BadRequestException("Không thể gỡ lô đất khỏi mùa vụ vì đã có nhật ký canh tác hoặc thu hoạch liên kết tại lô này.");
        }

        // Bước 4: Xóa liên kết lô đất khỏi mùa vụ
        cropSeasonBlockRepository.delete(csb);
    }

    /**
     * Kiểm tra xem khoảng thời gian canh tác dự kiến trên một lô đất có bị trùng lặp
     * với bất kỳ mùa vụ nào khác (chưa bị hủy) đang sử dụng cùng lô đất đó hay không.
     *
     * @param currentSeason mùa vụ hiện tại đang thao tác
     * @param block         lô đất cần kiểm tra lịch sử dụng
     * @param newStart      ngày bắt đầu canh tác dự kiến tại lô (fallback sang ngày bắt đầu mùa vụ nếu null)
     * @param newEnd        ngày kết thúc canh tác dự kiến tại lô (fallback sang ngày kết thúc mùa vụ nếu null)
     */
    private void validateBlockSeasonScheduleConflict(CropSeason currentSeason, Block block, LocalDate newStart, LocalDate newEnd) {
        // Nếu không có mốc ngày riêng của lô thì lấy mốc thời gian chung của mùa vụ hiện tại
        if (newStart == null) {
            newStart = currentSeason.getStartDate();
        }
        if (newEnd == null) {
            newEnd = currentSeason.getEndDate();
        }

        // Lấy toàn bộ lịch sử phân bổ của lô đất để đối chiếu từng mùa vụ khác
        List<CropSeasonBlock> existingAssignments = cropSeasonBlockRepository.findByBlockIdWithDetails(block.getId());
        for (CropSeasonBlock csb : existingAssignments) {
            CropSeason otherSeason = csb.getCropSeason();
            // Bỏ qua nếu dữ liệu mùa vụ rỗng hoặc trùng chính mùa vụ đang thao tác (trường hợp cập nhật)
            if (otherSeason == null || otherSeason.getId().equals(currentSeason.getId())) {
                continue;
            }

            // Mùa vụ đã hủy không còn chiếm dụng lô đất nên được bỏ qua
            String status = otherSeason.getSeasonStatus();
            if ("cancelled".equalsIgnoreCase(status)) {
                continue;
            }

            // Xác định khoảng thời gian chiếm dụng thực tế của mùa vụ khác (ưu tiên ngày trên lô, fallback ngày mùa vụ)
            LocalDate otherStart = csb.getPlantedAt() != null ? csb.getPlantedAt() : otherSeason.getStartDate();
            LocalDate otherEnd = csb.getExpectedHarvestAt() != null ? csb.getExpectedHarvestAt() : otherSeason.getEndDate();

            // Nếu mùa vụ khác hoàn toàn không có mốc thời gian nào thì bỏ qua so sánh
            if (otherStart == null && otherEnd == null) {
                continue;
            }

            // Kiểm tra giao nhau giữa hai khoảng thời gian [newStart, newEnd] và [otherStart, otherEnd]
            boolean overlap;
            if (newStart == null && newEnd == null) {
                // Khoảng mới không xác định ngày -> mặc định coi là trùng để tránh xung đột ngầm
                overlap = true;
            } else if (newStart != null && newEnd != null && otherStart != null && otherEnd != null) {
                // Cả hai khoảng đều đóng: giao nhau khi newStart <= otherEnd và otherStart <= newEnd
                overlap = !newStart.isAfter(otherEnd) && !otherStart.isAfter(newEnd);
            } else if (newStart != null && newEnd == null) {
                // Khoảng mới kéo dài mở (chưa có ngày kết thúc): trùng nếu mùa vụ kia cũng mở hoặc newStart <= otherEnd
                overlap = otherEnd == null || !newStart.isAfter(otherEnd);
            } else if (newStart != null && otherEnd == null) {
                // Mùa vụ kia kéo dài mở (chưa có ngày kết thúc): trùng nếu khoảng mới cũng mở hoặc otherStart <= newEnd
                overlap = newEnd == null || !otherStart.isAfter(newEnd);
            } else {
                // Các trường hợp thiếu mốc bắt đầu khác -> mặc định coi là trùng cho an toàn
                overlap = true;
            }

            // Nếu phát hiện trùng lịch, định dạng thông báo thời gian rõ ràng và ném ngoại lệ nghiệp vụ
            if (overlap) {
                String otherTimeStr = (otherStart != null ? otherStart.toString() : "Chưa xác định") +
                        " đến " + (otherEnd != null ? otherEnd.toString() : "Đang diễn ra");
                String newTimeStr = (newStart != null ? newStart.toString() : "Chưa xác định") +
                        " đến " + (newEnd != null ? newEnd.toString() : "Đang diễn ra");

                throw new BadRequestException("Lô đất '" + block.getBlockName() + "' đã được phân bổ cho mùa vụ '" +
                        otherSeason.getSeasonName() + "' (" + otherTimeStr +
                        "). Không thể gán vào mùa vụ trùng thời gian (" + newTimeStr + ").");
            }
        }
    }

    // Mapper nội bộ dùng để chuyển đổi entity CropSeasonBlock sang CropSeasonBlockRespDTO
    private final CropSeasonMapper cropSeasonMapper = new CropSeasonMapper();

    /**
     * Chuyển đổi entity {@link CropSeasonBlock} sang {@link CropSeasonBlockRespDTO}.
     */
    private CropSeasonBlockRespDTO mapToResponse(CropSeasonBlock csb) {
        return cropSeasonMapper.toBlockResponse(csb);
    }
}
