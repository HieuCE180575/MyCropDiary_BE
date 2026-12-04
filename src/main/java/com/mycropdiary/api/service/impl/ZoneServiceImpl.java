package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.assignment.AssignedZoneRespDTO;
import com.mycropdiary.api.dto.block.BlockRespDTO;
import com.mycropdiary.api.dto.farm.CreateZoneReqDTO;
import com.mycropdiary.api.dto.farm.UpdateZoneReqDTO;
import com.mycropdiary.api.dto.farm.ZoneDetailRespDTO;
import com.mycropdiary.api.dto.farm.ZoneRespDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.service.ZoneAssignmentService;
import com.mycropdiary.api.mapper.BlockMapper;
import com.mycropdiary.api.mapper.ZoneMapper;
import com.mycropdiary.api.service.ZoneService;
import com.mycropdiary.api.util.FarmAccessGuard;
import com.mycropdiary.api.util.GeoAreaUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý Phân khu sản xuất (Zone) trong trang trại.
 * Đảm nhận các thao tác CRUD phân khu, tìm kiếm theo phân quyền (Owner/Admin/Staff)
 * và kiểm soát ràng buộc sức chứa diện tích giữa Trang trại (Farm) - Phân khu (Zone) - Lô đất (Block).
 */
@Service
@Transactional
public class ZoneServiceImpl implements ZoneService {
    /** Repository thao tác dữ liệu bảng phân khu (Zone). */
    private final ZoneRepository zoneRepository;
    /** Repository truy vấn thông tin trang trại (Farm) để kiểm tra tồn tại và ranh giới diện tích. */
    private final FarmRepository farmRepository;
    /** Repository truy vấn các lô đất (Block) trực thuộc để kiểm tra ràng buộc diện tích và điều kiện xóa. */
    private final BlockRepository blockRepository;
    /** Repository truy vấn danh sách phân công nhân viên theo phân khu (dùng lọc phạm vi xem cho Staff). */
    private final StaffZoneAssignmentRepository staffZoneAssignmentRepository;
    /** Service phụ trách nghiệp vụ phân công phân khu cho nhân viên. */
    private final ZoneAssignmentService zoneAssignmentService;
    /** Thành phần bảo vệ phân quyền truy cập tài nguyên (Farm/Zone/Block) theo vai trò thành viên. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo ZoneServiceImpl với đầy đủ các dependency cần thiết qua Constructor Injection.
     */
    public ZoneServiceImpl(ZoneRepository zoneRepository,
                           FarmRepository farmRepository,
                           BlockRepository blockRepository,
                           StaffZoneAssignmentRepository staffZoneAssignmentRepository,
                           ZoneAssignmentService zoneAssignmentService,
                           FarmAccessGuard accessGuard) {
        this.zoneRepository = zoneRepository;
        this.farmRepository = farmRepository;
        this.blockRepository = blockRepository;
        this.staffZoneAssignmentRepository = staffZoneAssignmentRepository;
        this.zoneAssignmentService = zoneAssignmentService;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo mới một phân khu (Zone) trong trang trại.
     * Chỉ chủ trang trại (Owner) hoặc quản trị viên (Admin) mới có quyền thực hiện.
     */
    @Override
    public ZoneRespDTO createZone(Integer currentUserId, Integer farmId, CreateZoneReqDTO request) {
        // Bước 1: Kiểm tra trang trại đích có tồn tại không trước khi kiểm tra quyền
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId));

        // Bước 2: Chặn nhân viên thường tự ý tạo phân khu — chỉ cho phép Owner hoặc Admin
        accessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 3: Chuẩn hóa tên phân khu và kiểm tra trùng tên (không phân biệt hoa/thường) trong cùng trang trại
        String zoneName = request.zoneName().trim();
        if (zoneRepository.existsByFarmIdAndZoneNameIgnoreCase(farmId, zoneName)) {
            throw new ResourceConflictException("Tên phân khu (Zone) '" + zoneName + "' đã tồn tại trong trang trại này");
        }
        // Bước 4: Đảm bảo diện tích nhập vào (nếu có) phải là số dương và không vượt quá tổng diện tích trang trại
        if (request.areaValue() != null && request.areaValue().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessRuleException("Diện tích phân khu phải lớn hơn 0.");
        }
        // Truyền excludeZoneId = null vì đây là phân khu mới, chưa tồn tại trong DB
        validateFarmAreaCapacity(farm, request.areaValue(), request.areaUnit(), null);

        // Bước 5: Khởi tạo entity Zone, bổ sung đơn vị diện tích và ảnh đại diện nếu client gửi lên
        Zone zone = new Zone(farm, zoneName, request.areaValue(), request.description());
        if (request.areaUnit() != null) {
            zone.setAreaUnit(request.areaUnit());
        }
        if (request.imageUrl() != null) {
            zone.setImageUrl(request.imageUrl());
        }

        // Bước 6: Lưu xuống cơ sở dữ liệu và chuyển đổi sang DTO phản hồi
        Zone saved = zoneRepository.save(zone);
        return toZoneResponse(saved);
    }

    /**
     * Cập nhật thông tin phân khu (tên, mô tả, ảnh, diện tích, đơn vị).
     * Kiểm tra đồng thời hai chiều ràng buộc diện tích:
     * - Chiều lên: Tổng diện tích các Zone không vượt quá diện tích Farm.
     * - Chiều xuống: Diện tích Zone mới không nhỏ hơn tổng diện tích các Block đang trực thuộc.
     */
    @Override
    public ZoneRespDTO updateZone(Integer currentUserId, Integer zoneId, UpdateZoneReqDTO request) {
        // Bước 1: Kiểm tra tồn tại phân khu và xác thực quyền Owner/Admin trên trang trại chủ quản
        Zone zone = accessGuard.requireZoneAccess(currentUserId, zoneId);
        accessGuard.requireOwnerOrAdmin(currentUserId, zone.getFarm().getId());

        // Bước 2: Chuẩn hóa tên mới và kiểm tra trùng tên với các phân khu khác (loại trừ chính zoneId đang sửa)
        String zoneName = request.zoneName().trim();
        if (zoneRepository.existsByFarmIdAndZoneNameIgnoreCaseAndIdNot(zone.getFarm().getId(), zoneName, zoneId)) {
            throw new ResourceConflictException("Tên phân khu (Zone) '" + zoneName + "' đã được sử dụng bởi phân khu khác");
        }

        // Bước 3: Kiểm tra giá trị diện tích phải lớn hơn 0 nếu được cung cấp
        if (request.areaValue() != null && request.areaValue().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessRuleException("Diện tích phân khu phải lớn hơn 0.");
        }

        // Bước 4: Xác định đơn vị diện tích hiệu lực (ưu tiên đơn vị mới, fallback về đơn vị cũ của zone)
        // và kiểm tra tổng diện tích các phân khu không vượt quá sức chứa trang trại (loại trừ chính zoneId)
        String effectiveUnit = request.areaUnit() != null ? request.areaUnit() : zone.getAreaUnit();
        validateFarmAreaCapacity(zone.getFarm(), request.areaValue(), effectiveUnit, zoneId);

        // Bước 5: Quy tắc nghiệp vụ chiều xuống — Diện tích phân khu mới không được nhỏ hơn tổng diện tích các lô đất hiện có trực thuộc (quy đổi về m²)
        if (request.areaValue() != null && request.areaValue().compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal newZoneAreaM2 = GeoAreaUtils.toSquareMeters(request.areaValue(), effectiveUnit);
            List<Block> existingBlocks = blockRepository.findByZoneId(zoneId);
            // Tính tổng diện tích các lô đất hiện tại thuộc phân khu sau khi chuẩn hóa về m²
            BigDecimal currentBlocksTotalM2 = existingBlocks != null
                    ? existingBlocks.stream()
                        .map(b -> GeoAreaUtils.toSquareMeters(b.getAreaValue(), b.getAreaUnit()))
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                    : BigDecimal.ZERO;
            if (currentBlocksTotalM2.compareTo(newZoneAreaM2) > 0) {
                throw new BusinessRuleException("Diện tích phân khu mới (" + newZoneAreaM2.stripTrailingZeros().toPlainString()
                        + " m²) không được nhỏ hơn tổng diện tích các lô đất hiện có (" + currentBlocksTotalM2.stripTrailingZeros().toPlainString() + " m²).");
            }
        }

        // Bước 6: Cập nhật các trường thông tin vào entity, lưu DB và trả về DTO
        zone.setZoneName(zoneName);
        zone.setDescription(request.description());
        zone.setImageUrl(request.imageUrl());
        zone.setAreaValue(request.areaValue());
        if (request.areaUnit() != null) {
            zone.setAreaUnit(request.areaUnit());
        }

        Zone saved = zoneRepository.save(zone);
        return toZoneResponse(saved);
    }

    /**
     * Xóa một phân khu khỏi trang trại.
     * Chặn xóa nếu phân khu vẫn còn lô đất (Block) trực thuộc để bảo toàn tính toàn vẹn dữ liệu canh tác.
     */
    @Override
    public void deleteZone(Integer currentUserId, Integer zoneId) {
        // Bước 1: Kiểm tra phân khu tồn tại và yêu cầu quyền Owner/Admin
        Zone zone = accessGuard.requireZoneAccess(currentUserId, zoneId);
        accessGuard.requireOwnerOrAdmin(currentUserId, zone.getFarm().getId());

        // Bước 2: Kiểm tra nếu phân khu còn chứa lô đất (Block) thì không cho xóa để tránh dữ liệu con bị mồ côi
        List<Block> blocks = blockRepository.findByZoneId(zoneId);
        if (!blocks.isEmpty()) {
            throw new BusinessRuleException("Không thể xóa phân khu (Zone) vì vẫn còn " + blocks.size() + " lô đất (Block) trực thuộc.");
        }

        // Bước 3: Thực hiện xóa phân khu khi đã đủ điều kiện an toàn
        zoneRepository.delete(zone);
    }

    /**
     * Lấy thông tin chi tiết của một phân khu kèm danh sách các lô đất (Block) trực thuộc.
     */
    @Override
    @Transactional(readOnly = true)
    public ZoneDetailRespDTO getZoneById(Integer currentUserId, Integer zoneId) {
        // Kiểm tra quyền truy cập phân khu (Owner/Admin hoặc Staff được phân công phụ trách phân khu này)
        Zone zone = accessGuard.requireZoneAccess(currentUserId, zoneId);
        // Tải toàn bộ lô đất thuộc phân khu và chuyển sang DTO
        List<Block> blocks = blockRepository.findByZoneId(zoneId);
        List<BlockRespDTO> blockResps = blocks.stream().map(this::toBlockResponse).toList();

        // Đóng gói thông tin phân khu cùng tổng số lô đất và danh sách chi tiết lô đất
        return new ZoneDetailRespDTO(
                zone.getId(),
                zone.getFarm().getId(),
                zone.getZoneName(),
                zone.getAreaValue(),
                zone.getAreaUnit(),
                zone.getDescription(),
                zone.getImageUrl(),
                "active",
                zone.getCreatedAt(),
                zone.getCreatedAt(),
                blockResps.size(),
                blockResps
        );
    }

    /**
     * Tìm kiếm danh sách phân khu trong một trang trại theo từ khóa.
     * Tự động áp dụng phạm vi dữ liệu theo vai trò: Owner/Admin thấy toàn bộ, Staff chỉ thấy phân khu được phân công.
     */
    @Override
    @Transactional(readOnly = true)
    public List<ZoneRespDTO> searchZones(Integer currentUserId, Integer farmId, String keyword, String status) {
        // Bước 1: Xác nhận người dùng là thành viên hợp lệ của trang trại và lấy vai trò tương ứng
        FarmMember member = accessGuard.requireFarmMember(currentUserId, farmId);
        String role = accessGuard.getUserRoleInFarm(currentUserId, farmId);

        // Chuẩn hóa từ khóa tìm kiếm (đưa về null nếu chuỗi rỗng để query bỏ qua điều kiện lọc)
        String trimmedKeyword = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;
        List<Zone> zones;

        // Bước 2: Phân nhánh truy vấn theo vai trò thành viên
        if ("owner".equalsIgnoreCase(role) || "admin".equalsIgnoreCase(role)) {
            // Chủ trang trại / Quản trị viên: được phép tìm kiếm toàn bộ phân khu trong trang trại
            zones = zoneRepository.searchZones(farmId, trimmedKeyword);
        } else {
            // Nhân viên: chỉ lấy những phân khu đang được phân công hiệu lực (endedAt == null) và lọc theo tên
            List<StaffZoneAssignment> assignments = staffZoneAssignmentRepository.findByFarmMemberIdAndEndedAtIsNull(member.getId());
            zones = assignments.stream()
                    .map(StaffZoneAssignment::getZone)
                    .filter(z -> trimmedKeyword == null || z.getZoneName().toLowerCase().contains(trimmedKeyword.toLowerCase()))
                    .toList();
        }

        // Bước 3: Chuyển danh sách entity Zone sang DTO trả về
        return zones.stream().map(this::toZoneResponse).toList();
    }

    /**
     * Lấy danh sách các phân khu đang được phân công cho nhân viên hiện tại trong trang trại.
     */
    @Override
    @Transactional(readOnly = true)
    public List<AssignedZoneRespDTO> getAssignedZones(Integer currentUserId, Integer farmId) {
        return zoneAssignmentService.getAssignedZonesForCurrentStaff(currentUserId, farmId);
    }

    /**
     * Xem chi tiết phân khu được phân công cho nhân viên hiện tại.
     * Tái sử dụng getZoneById vì hàm này đã tích hợp sẵn kiểm tra quyền truy cập phân khu.
     */
    @Override
    @Transactional(readOnly = true)
    public ZoneDetailRespDTO getAssignedZoneDetail(Integer currentUserId, Integer zoneId) {
        return getZoneById(currentUserId, zoneId);
    }

    /**
     * Kiểm tra sức chứa diện tích của trang trại khi thêm mới hoặc cập nhật diện tích một phân khu.
     * Quy đổi toàn bộ diện tích về đơn vị chuẩn (m²) để đảm bảo tổng diện tích các phân khu
     * không vượt quá diện tích đa giác ranh giới của trang trại.
     *
     * @param farm          Trang trại cần kiểm tra
     * @param newZoneArea   Diện tích mới của phân khu
     * @param newZoneUnit   Đơn vị diện tích của phân khu
     * @param excludeZoneId ID phân khu cần loại trừ khỏi tổng cũ (dùng khi cập nhật để tránh cộng trùng)
     */
    private void validateFarmAreaCapacity(Farm farm, BigDecimal newZoneArea, String newZoneUnit, Integer excludeZoneId) {
        // Bỏ qua kiểm tra nếu không có thông tin trang trại hoặc diện tích phân khu mới không hợp lệ
        if (farm == null || newZoneArea == null || newZoneArea.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        // Tính diện tích thực tế (m²) từ tọa độ đa giác ranh giới của trang trại; nếu chưa vẽ bản đồ (<= 0) thì bỏ qua
        double farmAreaM2 = GeoAreaUtils.calculatePolygonAreaM2(farm.getBoundaryCoordinates());
        if (farmAreaM2 <= 0.0) {
            return;
        }
        // Tính tổng diện tích (m²) của các phân khu hiện có trong trang trại, loại trừ phân khu đang sửa (nếu có)
        List<Zone> farmZones = zoneRepository.findByFarmId(farm.getId());
        BigDecimal existingZonesM2 = farmZones != null
                ? farmZones.stream()
                    .filter(z -> excludeZoneId == null || !excludeZoneId.equals(z.getId()))
                    .map(z -> GeoAreaUtils.toSquareMeters(z.getAreaValue(), z.getAreaUnit()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                : BigDecimal.ZERO;
        // Quy đổi diện tích phân khu mới về m² và cộng dồn để so sánh với diện tích trang trại
        BigDecimal newZoneM2 = GeoAreaUtils.toSquareMeters(newZoneArea, newZoneUnit);
        BigDecimal totalZonesM2 = existingZonesM2.add(newZoneM2);
        if (totalZonesM2.compareTo(BigDecimal.valueOf(farmAreaM2)) > 0) {
            throw new BusinessRuleException("Tổng diện tích các phân khu (" + totalZonesM2.stripTrailingZeros().toPlainString()
                    + " m²) không được vượt quá diện tích trang trại (" + Math.round(farmAreaM2) + " m²).");
        }
    }

    /** Mapper chuyển đổi entity Zone sang ZoneRespDTO. */
    private final ZoneMapper zoneMapper = new ZoneMapper();
    /** Mapper chuyển đổi entity Block sang BlockRespDTO khi trả về chi tiết phân khu. */
    private final BlockMapper blockMapper = new BlockMapper();

    /** Chuyển đổi entity Zone sang DTO phản hồi. */
    private ZoneRespDTO toZoneResponse(Zone zone) {
        return zoneMapper.toZoneResponse(zone);
    }

    /** Chuyển đổi entity Block sang DTO phản hồi. */
    private BlockRespDTO toBlockResponse(Block b) {
        return blockMapper.toBlockResponse(b);
    }
}
