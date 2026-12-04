package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.block.BlockConRespDTO;
import com.mycropdiary.api.dto.block.BlockRespDTO;
import com.mycropdiary.api.dto.block.CreateBlockReqDTO;
import com.mycropdiary.api.dto.block.RecordBlockConReqDTO;
import com.mycropdiary.api.dto.block.UpdateBlockReqDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.BlockCondition;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.repository.BlockConditionRepository;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.mapper.BlockMapper;
import com.mycropdiary.api.service.BlockService;
import com.mycropdiary.api.entity.cultivation.CropSeasonBlock;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.repository.cultivation.CropSeasonBlockRepository;
import com.mycropdiary.api.util.FarmAccessGuard;
import com.mycropdiary.api.util.GeoAreaUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Service xử lý nghiệp vụ quản lý Lô / Thửa đất (Block) và ghi nhận tình trạng lô đất (BlockCondition) - UC-17.
 * Đảm nhận CRUD lô đất, kiểm soát phân quyền truy cập theo phân khu được giao, kiểm tra sức chứa diện tích
 * của phân khu chứa lô đất và bảo vệ dữ liệu mùa vụ khi xóa lô đất.
 */
@Service
@Transactional
public class BlockServiceImpl implements BlockService {
    /** Repository thao tác dữ liệu bảng lô đất (Block). */
    private final BlockRepository blockRepository;
    /** Repository truy vấn thông tin phân khu (Zone). */
    private final ZoneRepository zoneRepository;
    /** Repository truy vấn lịch sử phân công nhân viên vào phân khu để giới hạn phạm vi tìm kiếm cho Staff. */
    private final StaffZoneAssignmentRepository assignmentRepository;
    /** Repository lưu trữ và truy vấn các bản ghi quan sát tình trạng thực tế của lô đất. */
    private final BlockConditionRepository conditionObservationRepository;
    /** Repository truy vấn hồ sơ thành viên trang trại (dùng gắn người ghi nhận tình trạng lô đất). */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập Farm/Zone/Block theo vai trò người dùng. */
    private final FarmAccessGuard accessGuard;
    /** Repository kiểm tra liên kết giữa lô đất và mùa vụ (CropSeasonBlock) nhằm chặn xóa lô đang canh tác. */
    private final CropSeasonBlockRepository cropSeasonBlockRepository;
    /** Mapper chuyển đổi entity Block và BlockCondition sang DTO phản hồi. */
    private final BlockMapper blockMapper = new BlockMapper();

    /**
     * Constructor 6 tham số hỗ trợ tương thích ngược (ví dụ cho các unit test không khởi tạo CropSeasonBlockRepository).
     */
    public BlockServiceImpl(BlockRepository blockRepository,
                            ZoneRepository zoneRepository,
                            StaffZoneAssignmentRepository assignmentRepository,
                            BlockConditionRepository conditionObservationRepository,
                            FarmMemberRepository farmMemberRepository,
                            FarmAccessGuard accessGuard) {
        this(blockRepository, zoneRepository, assignmentRepository, conditionObservationRepository, farmMemberRepository, accessGuard, null);
    }

    /**
     * Constructor chính được Spring tự động tiêm (DI) đầy đủ toàn bộ dependency.
     */
    @Autowired
    public BlockServiceImpl(BlockRepository blockRepository,
                            ZoneRepository zoneRepository,
                            StaffZoneAssignmentRepository assignmentRepository,
                            BlockConditionRepository conditionObservationRepository,
                            FarmMemberRepository farmMemberRepository,
                            FarmAccessGuard accessGuard,
                            CropSeasonBlockRepository cropSeasonBlockRepository) {
        this.cropSeasonBlockRepository = cropSeasonBlockRepository;
        this.blockRepository = blockRepository;
        this.zoneRepository = zoneRepository;
        this.assignmentRepository = assignmentRepository;
        this.conditionObservationRepository = conditionObservationRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo mới một lô / thửa đất (Block) trong phân khu chỉ định.
     */
    @Override
    public BlockRespDTO createBlock(Integer currentUserId, Integer zoneId, CreateBlockReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập khu vực (chỉ Owner/Admin hoặc Staff được phân công khu vực này)
        Zone zone = accessGuard.requireZoneAccess(currentUserId, zoneId);

        // Bước 2: Chuẩn hóa tên và kiểm tra tính duy nhất của tên lô đất trong cùng phân khu
        String blockName = request.blockName().trim();
        if (blockRepository.existsByZoneIdAndBlockNameIgnoreCase(zoneId, blockName)) {
            throw new ResourceConflictException("Tên lô / thửa đất '" + blockName + "' đã tồn tại trong khu vực sản xuất này");
        }

        // Bước 3: Kiểm tra tính hợp lệ của cặp tọa độ GPS (nếu có nhập thì phải đủ cả vĩ độ và kinh độ)
        validateCoordinates(request.latitude(), request.longitude());

        // Bước 4: Kiểm tra diện tích lô đất > 0, không vượt quá diện tích phân khu và tổng các lô không vượt sức chứa phân khu
        validateZoneCapacity(zone, request.areaValue(), request.areaUnit(), null);

        // Bước 5: Khởi tạo entity Block, gán đơn vị diện tích mặc định "m2" nếu client không truyền
        Block block = new Block();
        block.setZone(zone);
        block.setBlockName(blockName);
        block.setDescription(request.description());
        block.setImageUrl(request.imageUrl());
        block.setAreaValue(request.areaValue());
        block.setAreaUnit(request.areaUnit() != null ? request.areaUnit() : "m2");
        block.setSoilType(request.soilType());

        // Bước 6: Lưu lô đất mới vào DB và trả về DTO
        Block saved = blockRepository.save(block);
        return toBlockResponse(saved);
    }

    /**
     * Cập nhật thông tin một lô / thửa đất hiện có.
     */
    @Override
    public BlockRespDTO updateBlock(Integer currentUserId, Integer blockId, UpdateBlockReqDTO request) {
        // Bước 1: Kiểm tra tồn tại và quyền truy cập thửa đất của người dùng hiện tại
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);
        Zone zone = block.getZone();

        // Bước 2: Chuẩn hóa tên mới và kiểm tra trùng tên trong cùng phân khu (loại trừ chính blockId đang sửa)
        String blockName = request.blockName().trim();
        if (blockRepository.existsByZoneIdAndBlockNameIgnoreCaseAndIdNot(zone.getId(), blockName, blockId)) {
            throw new ResourceConflictException("Tên lô / thửa đất '" + blockName + "' đã tồn tại trong khu vực sản xuất này");
        }

        // Bước 3: Kiểm tra cặp tọa độ GPS (nếu có)
        validateCoordinates(request.latitude(), request.longitude());

        // Bước 4: Kiểm tra sức chứa diện tích phân khu (ưu tiên đơn vị mới, fallback về đơn vị hiện tại của lô, loại trừ chính blockId)
        validateZoneCapacity(zone, request.areaValue(), request.areaUnit() != null ? request.areaUnit() : block.getAreaUnit(), blockId);

        // Bước 5: Cập nhật các trường thông tin vào entity Block
        block.setBlockName(blockName);
        block.setDescription(request.description());
        block.setImageUrl(request.imageUrl());
        block.setAreaValue(request.areaValue());
        if (request.areaUnit() != null) {
            block.setAreaUnit(request.areaUnit());
        }
        if (request.soilType() != null) {
            block.setSoilType(request.soilType());
        }

        // Bước 6: Lưu thay đổi xuống DB và trả về DTO
        Block saved = blockRepository.save(block);
        return toBlockResponse(saved);
    }

    /**
     * Lấy thông tin chi tiết một lô đất theo ID.
     */
    @Override
    @Transactional(readOnly = true)
    public BlockRespDTO getBlockById(Integer currentUserId, Integer blockId) {
        // Kiểm tra quyền truy cập thửa đất trước khi trả dữ liệu
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);
        return toBlockResponse(block);
    }

    /**
     * Tìm kiếm danh sách lô đất theo trang trại, phân khu và từ khóa.
     * Với nhân viên (Staff), tự động giới hạn kết quả trong phạm vi các phân khu đang được phân công.
     */
    @Override
    @Transactional(readOnly = true)
    public List<BlockRespDTO> searchBlocks(Integer currentUserId, Integer farmId, Integer zoneId, String status, String keyword) {
        // Bước 1: Kiểm tra người dùng là thành viên hợp lệ của trang trại
        FarmMember currentMember = accessGuard.requireFarmMember(currentUserId, farmId);

        // Tập ID phân khu được phép truy cập (null nghĩa là không giới hạn — áp dụng cho Owner)
        Set<Integer> allowedZoneIds = null;
        // Bước 2: Chặn truy cập trái quyền đối với nhân viên không phải Owner
        if (currentMember != null && !currentMember.isOwner()) {
            List<StaffZoneAssignment> staffAssignments = assignmentRepository.findActiveAssignmentsByMemberId(currentMember.getId());
            allowedZoneIds = staffAssignments.stream()
                    .map(a -> a.getZone().getId())
                    .collect(Collectors.toSet());

            if (zoneId != null) {
                // Nếu nhân viên chủ động lọc theo một phân khu cụ thể không nằm trong danh sách được giao -> từ chối truy cập
                if (!allowedZoneIds.contains(zoneId)) {
                    throw new org.springframework.security.access.AccessDeniedException(
                            "Nhân viên không có quyền truy cập thửa đất thuộc khu vực này");
                }
            } else {
                // Nếu nhân viên chưa được phân công phân khu nào -> trả về danh sách rỗng ngay, tránh truy vấn DB không cần thiết
                if (allowedZoneIds.isEmpty()) {
                    return List.of();
                }
            }
        }

        // Bước 3: Chuẩn hóa từ khóa và truy vấn danh sách lô đất khớp điều kiện trong phạm vi cho phép
        String trimmedKeyword = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;
        List<Block> blocks = blockRepository.searchBlocks(farmId, zoneId, trimmedKeyword, allowedZoneIds);

        return blocks.stream().map(this::toBlockResponse).toList();
    }

    /**
     * Xóa một lô đất nếu đủ điều kiện an toàn.
     * Chặn xóa lô đang thuộc mùa vụ đang hoạt động / đang canh tác / đã lên kế hoạch;
     * dọn dẹp liên kết của các mùa vụ đã kết thúc/hủy trước khi xóa lô đất.
     */
    @Override
    public void deleteBlock(Integer currentUserId, Integer blockId) {
        // Kiểm tra quyền truy cập và sự tồn tại của lô đất
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);

        // Bước 1: Kiểm tra phân bổ mùa vụ — Không được xóa lô đang trong mùa vụ hoạt động / canh tác / đã lên kế hoạch
        List<CropSeasonBlock> seasonBlocks = cropSeasonBlockRepository != null ? cropSeasonBlockRepository.findByIdBlockId(blockId) : List.of();
        for (CropSeasonBlock csb : seasonBlocks) {
            String status = csb.getCropSeason() != null ? csb.getCropSeason().getSeasonStatus() : null;
            if (status != null && (status.equalsIgnoreCase("active") || status.equalsIgnoreCase("in_progress") || status.equalsIgnoreCase("planned"))) {
                throw new BadRequestException("Lô đất '" + block.getBlockName() + "' không đủ điều kiện xóa vì đang được phân bổ trong mùa vụ '" + csb.getCropSeason().getSeasonName() + "' (trạng thái: " + status + "). Vui lòng gỡ lô đất hoặc hoàn thành mùa vụ trước.");
            }
        }

        // Bước 2: Dọn sạch các bản ghi liên kết mùa vụ đã kết thúc hoặc đã hủy để tránh vi phạm ràng buộc khóa ngoại
        for (CropSeasonBlock csb : seasonBlocks) {
            cropSeasonBlockRepository.delete(csb);
        }

        // Bước 3: Tiến hành xóa lô đất sau khi đã vượt qua toàn bộ kiểm tra an toàn
        blockRepository.delete(block);
    }

    /**
     * Ghi nhận một bản ghi quan sát tình trạng thực tế của lô đất (ngập úng, sâu bệnh, nứt nẻ, v.v.).
     */
    @Override
    public BlockConRespDTO recordBlockCondition(Integer currentUserId, Integer blockId, RecordBlockConReqDTO request) {
        // Bước 1: Chặn thời điểm quan sát ở tương lai (cho phép sai số 60 giây để bù chênh lệch đồng hồ client - server)
        if (request.observedAt() != null && request.observedAt().isAfter(Instant.now().plusSeconds(60))) {
            throw new BusinessRuleException("Thời điểm quan sát tình trạng lô đất không được ở tương lai.");
        }
        // Bước 2: Kiểm tra quyền truy cập lô đất và tìm hồ sơ thành viên đang hoạt động để gắn người ghi nhận
        Block block = accessGuard.requireBlockAccess(currentUserId, blockId);
        Integer farmId = block.getZone().getFarm().getId();
        FarmMember recorder = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active").orElse(null);

        // Bước 3: Khởi tạo bản ghi tình trạng lô đất (mặc định thời điểm hiện tại nếu không truyền observedAt)
        BlockCondition observation = new BlockCondition(
                block,
                recorder,
                request.conditionType(),
                request.description(),
                request.imageUrl(),
                request.observedAt() != null ? request.observedAt() : Instant.now()
        );

        // Bước 4: Lưu bản ghi xuống DB và chuyển sang DTO phản hồi
        BlockCondition saved = conditionObservationRepository.save(observation);
        return toBlockConditionResponse(saved);
    }

    /**
     * Lấy lịch sử ghi nhận tình trạng thực tế của một lô đất, sắp xếp mới nhất lên đầu.
     */
    @Override
    @Transactional(readOnly = true)
    public List<BlockConRespDTO> getBlockConditions(Integer currentUserId, Integer blockId) {
        // Kiểm tra quyền truy cập lô đất trước khi truy xuất lịch sử
        accessGuard.requireBlockAccess(currentUserId, blockId);
        List<BlockCondition> list = conditionObservationRepository.findByBlockIdOrderByObservedAtDesc(blockId);
        return list.stream().map(this::toBlockConditionResponse).toList();
    }

    /**
     * Kiểm tra tính đầy đủ của cặp tọa độ GPS: nếu nhập vĩ độ hoặc kinh độ thì bắt buộc phải nhập đủ cả hai.
     */
    private void validateCoordinates(BigDecimal latitude, BigDecimal longitude) {
        if ((latitude != null && longitude == null) || (latitude == null && longitude != null)) {
            throw new BusinessRuleException("Tọa độ phải bao gồm đầy đủ cả Vĩ độ (Latitude) và Kinh độ (Longitude)");
        }
    }

    /**
     * Kiểm tra ràng buộc diện tích của lô đất so với sức chứa của phân khu (Zone).
     * Đảm bảo: (1) diện tích lô > 0, (2) diện tích lô đơn lẻ <= diện tích phân khu,
     * và (3) tổng diện tích tất cả các lô trong phân khu (quy đổi m²) <= diện tích phân khu.
     *
     * @param zone           Phân khu chứa lô đất
     * @param newBlockArea   Diện tích lô đất mới / sau cập nhật
     * @param newBlockUnit   Đơn vị diện tích của lô đất
     * @param excludeBlockId ID lô đất cần loại trừ khỏi tổng hiện có (dùng khi cập nhật để không cộng trùng)
     */
    private void validateZoneCapacity(Zone zone, BigDecimal newBlockArea, String newBlockUnit, Integer excludeBlockId) {
        // Kiểm tra diện tích lô đất phải là số dương (nếu có cung cấp)
        if (newBlockArea != null && newBlockArea.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessRuleException("Diện tích lô đất phải lớn hơn 0.");
        }
        // Chỉ thực hiện kiểm tra sức chứa khi phân khu đã khai báo diện tích lớn hơn 0
        if (zone.getAreaValue() != null && zone.getAreaValue().compareTo(BigDecimal.ZERO) > 0) {
            // Quy đổi cả diện tích phân khu và lô đất về cùng đơn vị m² để so sánh chính xác dù khác đơn vị
            BigDecimal zoneAreaM2 = GeoAreaUtils.toSquareMeters(zone.getAreaValue(), zone.getAreaUnit());
            BigDecimal newBlockAreaM2 = GeoAreaUtils.toSquareMeters(newBlockArea, newBlockUnit);
            // Kiểm tra đơn lẻ: một lô đất không thể lớn hơn toàn bộ phân khu chứa nó
            if (newBlockAreaM2.compareTo(zoneAreaM2) > 0) {
                throw new BusinessRuleException("Diện tích lô đất (" + newBlockAreaM2.stripTrailingZeros().toPlainString()
                        + " m²) không được lớn hơn diện tích của phân khu (" + zoneAreaM2.stripTrailingZeros().toPlainString() + " m²).");
            }
            // Tính tổng diện tích (m²) của các lô đất hiện có trong phân khu (loại trừ lô đang sửa nếu có)
            List<Block> existingBlocks = blockRepository.findByZoneId(zone.getId());
            BigDecimal currentTotalM2;
            if (existingBlocks != null && !existingBlocks.isEmpty()) {
                currentTotalM2 = existingBlocks.stream()
                        .filter(b -> excludeBlockId == null || !excludeBlockId.equals(b.getId()))
                        .map(b -> GeoAreaUtils.toSquareMeters(b.getAreaValue(), b.getAreaUnit()))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
            } else {
                // Fallback tính tổng qua câu truy vấn aggregate (hỗ trợ trường hợp danh sách rỗng hoặc mock trong unit test)
                BigDecimal fallbackSum = blockRepository.sumAreaValueByZoneId(zone.getId(), excludeBlockId);
                currentTotalM2 = GeoAreaUtils.toSquareMeters(fallbackSum, zone.getAreaUnit());
            }
            // Cộng dồn diện tích lô mới và kiểm tra không vượt quá giới hạn diện tích phân khu
            BigDecimal totalWithNewM2 = currentTotalM2.add(newBlockAreaM2);
            if (totalWithNewM2.compareTo(zoneAreaM2) > 0) {
                throw new BusinessRuleException("Tổng diện tích các thửa đất (" + totalWithNewM2.stripTrailingZeros().toPlainString()
                        + " m²) vượt quá diện tích của khu vực sản xuất (" + zoneAreaM2.stripTrailingZeros().toPlainString() + " m²).");
            }
        }
    }

    /** Chuyển đổi entity Block sang DTO phản hồi. */
    private BlockRespDTO toBlockResponse(Block b) {
        return blockMapper.toBlockResponse(b);
    }

    /** Chuyển đổi entity BlockCondition sang DTO phản hồi. */
    private BlockConRespDTO toBlockConditionResponse(BlockCondition obs) {
        return blockMapper.toBlockConditionResponse(obs);
    }
}
