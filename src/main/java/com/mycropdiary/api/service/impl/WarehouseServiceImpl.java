package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.warehouse.CreateWarehouseReqDTO;
import com.mycropdiary.api.dto.warehouse.InventoryRespDTO;
import com.mycropdiary.api.dto.warehouse.UpdateWarehouseReqDTO;
import com.mycropdiary.api.dto.warehouse.WarehouseOverviewRespDTO;
import com.mycropdiary.api.dto.warehouse.WarehouseRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.cultivation.Inventory;
import com.mycropdiary.api.entity.cultivation.Warehouse;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.InventoryMapper;
import com.mycropdiary.api.mapper.WarehouseMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.InventoryRepository;
import com.mycropdiary.api.repository.cultivation.MaterialRepository;
import com.mycropdiary.api.repository.cultivation.WarehouseRepository;
import com.mycropdiary.api.service.cultivation.WarehouseService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý kho vật tư nông nghiệp ({@link WarehouseService}).
 * <p>
 * Hỗ trợ CRUD kho hàng theo từng nông trại (kiểm tra trùng tên, gán loại kho mặc định),
 * dọn dẹp tồn kho liên quan khi xóa kho, và tổng hợp báo cáo tổng quan tình trạng tồn kho
 * (tổng mặt hàng, sắp hết hàng, hết hàng, vật tư cập nhật gần đây).
 */
@Service
@Transactional
public class WarehouseServiceImpl implements WarehouseService {

    /** Repository thao tác dữ liệu kho hàng. */
    private final WarehouseRepository warehouseRepository;
    /** Repository thao tác dữ liệu tồn kho theo từng kho. */
    private final InventoryRepository inventoryRepository;
    /** Repository thao tác dữ liệu danh mục vật tư. */
    private final MaterialRepository materialRepository;
    /** Repository thao tác dữ liệu nông trại. */
    private final FarmRepository farmRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ nông trại. */
    private final FarmAccessGuard accessGuard;
    /** Mapper chuyển đổi entity {@link Warehouse} sang DTO phản hồi. */
    private final WarehouseMapper warehouseMapper;
    /** Mapper chuyển đổi entity {@link Inventory} sang DTO phản hồi. */
    private final InventoryMapper inventoryMapper;

    /**
     * Khởi tạo {@code WarehouseServiceImpl} với đầy đủ repository, guard và mapper (ưu tiên inject từ Spring).
     *
     * @param warehouseRepository repository kho hàng
     * @param inventoryRepository repository tồn kho
     * @param materialRepository  repository vật tư
     * @param farmRepository      repository nông trại
     * @param accessGuard         bộ kiểm soát quyền truy cập nông trại
     * @param warehouseMapper     mapper kho hàng (tự khởi tạo mặc định nếu null)
     * @param inventoryMapper     mapper tồn kho (tự khởi tạo mặc định nếu null)
     */
    @Autowired
    public WarehouseServiceImpl(
            WarehouseRepository warehouseRepository,
            InventoryRepository inventoryRepository,
            MaterialRepository materialRepository,
            FarmRepository farmRepository,
            FarmAccessGuard accessGuard,
            WarehouseMapper warehouseMapper,
            InventoryMapper inventoryMapper) {
        this.warehouseRepository = warehouseRepository;
        this.inventoryRepository = inventoryRepository;
        this.materialRepository = materialRepository;
        this.farmRepository = farmRepository;
        this.accessGuard = accessGuard;
        this.warehouseMapper = warehouseMapper != null ? warehouseMapper : new WarehouseMapper();
        this.inventoryMapper = inventoryMapper != null ? inventoryMapper : new InventoryMapper();
    }

    /**
     * Constructor rút gọn (thường dùng cho unit test) tự khởi tạo mặc định {@link WarehouseMapper} và {@link InventoryMapper}.
     *
     * @param warehouseRepository repository kho hàng
     * @param inventoryRepository repository tồn kho
     * @param materialRepository  repository vật tư
     * @param farmRepository      repository nông trại
     * @param accessGuard         bộ kiểm soát quyền truy cập nông trại
     */
    public WarehouseServiceImpl(
            WarehouseRepository warehouseRepository,
            InventoryRepository inventoryRepository,
            MaterialRepository materialRepository,
            FarmRepository farmRepository,
            FarmAccessGuard accessGuard) {
        this(warehouseRepository, inventoryRepository, materialRepository, farmRepository, accessGuard, new WarehouseMapper(), new InventoryMapper());
    }

    /**
     * Lấy danh sách tất cả kho hàng thuộc một nông trại, sắp xếp tăng dần theo tên kho.
     *
     * @param userId ID người dùng đang thực hiện yêu cầu
     * @param farmId ID nông trại cần lấy danh sách kho
     * @return danh sách {@link WarehouseRespDTO}
     */
    @Override
    @Transactional(readOnly = true)
    public List<WarehouseRespDTO> getWarehousesByFarm(Integer userId, Integer farmId) {
        // Kiểm tra quyền truy cập nông trại của người dùng
        accessGuard.requireFarmAccess(userId, farmId);
        // Truy vấn danh sách kho sắp xếp theo tên tăng dần và chuyển đổi sang DTO
        List<Warehouse> list = warehouseRepository.findByFarmIdOrderByWarehouseNameAsc(farmId);
        return warehouseMapper.toResponseList(list);
    }

    /**
     * Lấy thông tin chi tiết của một kho hàng theo ID.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param warehouseId ID kho hàng cần xem chi tiết
     * @return {@link WarehouseRespDTO} chứa thông tin kho hàng
     */
    @Override
    @Transactional(readOnly = true)
    public WarehouseRespDTO getWarehouseDetails(Integer userId, Integer warehouseId) {
        // Tìm kho hàng theo ID; báo lỗi 404 nếu không tồn tại
        Warehouse warehouse = warehouseRepository.findById(warehouseId)
                .orElseThrow(() -> new ResourceNotFoundException("Kho hàng ID=" + warehouseId + " không tồn tại."));
        // Xác thực người dùng có quyền truy cập nông trại chứa kho này
        accessGuard.requireFarmAccess(userId, warehouse.getFarm().getId());
        return warehouseMapper.toResponse(warehouse);
    }

    /**
     * Tạo mới một kho hàng trong nông trại.
     * Yêu cầu quyền chủ nông trại và tên kho không được trùng trong phạm vi nông trại.
     *
     * @param userId  ID người dùng đang thực hiện yêu cầu
     * @param farmId  ID nông trại tạo kho mới
     * @param request dữ liệu tạo kho hàng
     * @return {@link WarehouseRespDTO} của kho hàng vừa được tạo
     */
    @Override
    public WarehouseRespDTO createWarehouse(Integer userId, Integer farmId, CreateWarehouseReqDTO request) {
        // Chỉ chủ nông trại mới có quyền tạo mới kho hàng
        accessGuard.requireFarmOwner(userId, farmId);
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại."));

        // Kiểm tra trùng tên kho (không phân biệt hoa/thường) trong cùng nông trại
        if (warehouseRepository.existsByFarmIdAndWarehouseNameIgnoreCase(farmId, request.warehouseName().trim())) {
            throw new BadRequestException("Tên kho hàng đã tồn tại trong trang trại.");
        }

        // Khởi tạo đối tượng kho hàng mới và chuẩn hóa các chuỗi đầu vào
        Warehouse warehouse = new Warehouse(
                farm,
                request.warehouseName().trim(),
                request.address() != null ? request.address().trim() : null,
                request.imageUrl() != null ? request.imageUrl().trim() : null);
        // Gán loại kho; nếu không truyền hoặc rỗng thì dùng mặc định "kho_chung"
        warehouse.setWarehouseType(
                request.warehouseType() != null && !request.warehouseType().isBlank()
                        ? request.warehouseType().trim()
                        : "kho_chung");

        // Lưu vào cơ sở dữ liệu và trả về DTO
        Warehouse saved = warehouseRepository.save(warehouse);
        return warehouseMapper.toResponse(saved);
    }

    /**
     * Cập nhật thông tin một kho hàng hiện có.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param warehouseId ID kho hàng cần cập nhật
     * @param request     dữ liệu cập nhật kho hàng
     * @return {@link WarehouseRespDTO} sau khi cập nhật
     */
    @Override
    public WarehouseRespDTO updateWarehouse(Integer userId, Integer warehouseId, UpdateWarehouseReqDTO request) {
        // Tìm kho hàng cần sửa và xác thực quyền chủ nông trại
        Warehouse warehouse = warehouseRepository.findById(warehouseId)
                .orElseThrow(() -> new ResourceNotFoundException("Kho hàng ID=" + warehouseId + " không tồn tại."));
        accessGuard.requireFarmOwner(userId, warehouse.getFarm().getId());

        // Nếu đổi tên kho, kiểm tra tên mới có trùng với kho khác trong cùng nông trại hay không
        String newName = request.warehouseName().trim();
        if (!warehouse.getWarehouseName().equalsIgnoreCase(newName) &&
                warehouseRepository.existsByFarmIdAndWarehouseNameIgnoreCase(warehouse.getFarm().getId(), newName)) {
            throw new BadRequestException("Tên kho hàng đã tồn tại trong trang trại.");
        }

        // Cập nhật tên, địa chỉ, ảnh đại diện và loại kho (nếu có truyền lên)
        warehouse.setWarehouseName(newName);
        warehouse.setAddress(request.address() != null ? request.address().trim() : null);
        warehouse.setImageUrl(request.imageUrl() != null ? request.imageUrl().trim() : null);
        if (request.warehouseType() != null && !request.warehouseType().isBlank()) {
            warehouse.setWarehouseType(request.warehouseType().trim());
        }

        // Lưu thay đổi và trả về DTO
        Warehouse saved = warehouseRepository.save(warehouse);
        return warehouseMapper.toResponse(saved);
    }

    /**
     * Xóa một kho hàng và toàn bộ bản ghi tồn kho trực thuộc kho đó.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param warehouseId ID kho hàng cần xóa
     */
    @Override
    public void deleteWarehouse(Integer userId, Integer warehouseId) {
        // Tìm kho hàng và xác thực quyền chủ nông trại
        Warehouse warehouse = warehouseRepository.findById(warehouseId)
                .orElseThrow(() -> new ResourceNotFoundException("Kho hàng ID=" + warehouseId + " không tồn tại."));
        accessGuard.requireFarmOwner(userId, warehouse.getFarm().getId());

        // Xóa toàn bộ bản ghi tồn kho thuộc kho này trước khi xóa kho để tránh vi phạm khóa ngoại
        List<Inventory> inventories = inventoryRepository.findByWarehouseId(warehouseId);
        if (!inventories.isEmpty()) {
            inventoryRepository.deleteAll(inventories);
        }
        warehouseRepository.delete(warehouse);
    }

    /**
     * Lấy dữ liệu tổng quan (dashboard) của một kho hàng.
     * Thống kê tổng số mặt hàng, số mặt hàng hết hàng, số mặt hàng dưới mức tồn tối thiểu (sắp hết),
     * cùng danh sách tối đa 5 vật tư được cập nhật gần đây nhất.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param warehouseId   ID kho hàng cần xem tổng quan
     * @return {@link WarehouseOverviewRespDTO} chứa các chỉ số thống kê và danh sách vật tư gần đây
     */
    @Override
    @Transactional(readOnly = true)
    public WarehouseOverviewRespDTO getWarehouseOverview(Integer currentUserId, Integer warehouseId) {
        // Tìm kho hàng và kiểm tra quyền truy cập nông trại
        Warehouse warehouse = warehouseRepository.findById(warehouseId)
                .orElseThrow(() -> new ResourceNotFoundException("Kho hàng ID=" + warehouseId + " không tồn tại."));

        accessGuard.requireFarmAccess(currentUserId, warehouse.getFarm().getId());

        // Lấy toàn bộ bản ghi tồn kho hiện có trong kho
        List<Inventory> inventories = inventoryRepository.findByWarehouseId(warehouseId);

        int totalItemCount = inventories.size();
        int lowStockCount = 0;
        int outOfStockCount = 0;

        // Duyệt từng mặt hàng để phân loại trạng thái: hết hàng (<= 0) hoặc sắp hết (<= mức cảnh báo nhập lại)
        for (Inventory inventory : inventories) {
            BigDecimal quantityOnHand = inventory.getQuantityOnHand() != null ? inventory.getQuantityOnHand() : BigDecimal.ZERO;
            BigDecimal reorderLevel = inventory.getReorderLevel() != null ? inventory.getReorderLevel() : BigDecimal.ZERO;

            if (quantityOnHand.compareTo(BigDecimal.ZERO) <= 0) {
                outOfStockCount++;
            } else if (quantityOnHand.compareTo(reorderLevel) <= 0) {
                lowStockCount++;
            }
        }

        // Lấy 5 bản ghi tồn kho được cập nhật gần đây nhất (đẩy bản ghi có updatedAt = null xuống cuối)
        List<InventoryRespDTO> recentMaterials = inventories.stream()
                .sorted(Comparator.comparing(Inventory::getUpdatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(5)
                .map(inventoryMapper::toResponse)
                .toList();

        // Đóng gói và trả về DTO tổng quan kho
        return new WarehouseOverviewRespDTO(
                warehouse.getId(),
                warehouse.getWarehouseName(),
                warehouse.getFarm().getFarmName(),
                warehouse.getAddress(),
                totalItemCount,
                lowStockCount,
                outOfStockCount,
                recentMaterials);
    }
}
