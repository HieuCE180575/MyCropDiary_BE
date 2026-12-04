package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.warehouse.InventoryRespDTO;
import com.mycropdiary.api.dto.warehouse.StockInReqDTO;
import com.mycropdiary.api.dto.warehouse.UpdateInventoryReqDTO;
import com.mycropdiary.api.entity.cultivation.Inventory;
import com.mycropdiary.api.entity.cultivation.Material;
import com.mycropdiary.api.entity.cultivation.Warehouse;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.InventoryMapper;
import com.mycropdiary.api.repository.cultivation.InventoryRepository;
import com.mycropdiary.api.repository.cultivation.MaterialRepository;
import com.mycropdiary.api.repository.cultivation.WarehouseRepository;
import com.mycropdiary.api.service.cultivation.InventoryService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý và kiểm kê tồn kho vật tư ({@link InventoryService}).
 * <p>
 * Cung cấp các chức năng tra cứu, lọc tồn kho theo nông trại/kho/từ khóa, khởi tạo bản ghi tồn kho
 * ban đầu cho vật tư trong kho, điều chỉnh số lượng tồn & ngưỡng cảnh báo (reorder level), và xóa bản ghi tồn kho.
 */
@Service
@Transactional
public class InventoryServiceImpl implements InventoryService {

    /** Repository thao tác dữ liệu tồn kho. */
    private final InventoryRepository inventoryRepository;
    /** Repository thao tác dữ liệu kho hàng. */
    private final WarehouseRepository warehouseRepository;
    /** Repository thao tác dữ liệu vật tư. */
    private final MaterialRepository materialRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ nông trại. */
    private final FarmAccessGuard accessGuard;
    /** Mapper chuyển đổi entity {@link Inventory} sang DTO phản hồi. */
    private final InventoryMapper inventoryMapper;

    /**
     * Khởi tạo {@code InventoryServiceImpl} với đầy đủ repository, guard và mapper (ưu tiên inject từ Spring).
     *
     * @param inventoryRepository repository tồn kho
     * @param warehouseRepository repository kho hàng
     * @param materialRepository  repository vật tư
     * @param accessGuard         bộ kiểm soát quyền truy cập nông trại
     * @param inventoryMapper     mapper tồn kho (tự khởi tạo mặc định nếu null)
     */
    @Autowired
    public InventoryServiceImpl(
            InventoryRepository inventoryRepository,
            WarehouseRepository warehouseRepository,
            MaterialRepository materialRepository,
            FarmAccessGuard accessGuard,
            InventoryMapper inventoryMapper) {
        this.inventoryRepository = inventoryRepository;
        this.warehouseRepository = warehouseRepository;
        this.materialRepository = materialRepository;
        this.accessGuard = accessGuard;
        this.inventoryMapper = inventoryMapper != null ? inventoryMapper : new InventoryMapper();
    }

    /**
     * Constructor rút gọn (thường dùng cho unit test) tự khởi tạo mặc định {@link InventoryMapper}.
     *
     * @param inventoryRepository repository tồn kho
     * @param warehouseRepository repository kho hàng
     * @param materialRepository  repository vật tư
     * @param accessGuard         bộ kiểm soát quyền truy cập nông trại
     */
    public InventoryServiceImpl(
            InventoryRepository inventoryRepository,
            WarehouseRepository warehouseRepository,
            MaterialRepository materialRepository,
            FarmAccessGuard accessGuard) {
        this(inventoryRepository, warehouseRepository, materialRepository, accessGuard, new InventoryMapper());
    }

    /**
     * Lấy danh sách bản ghi tồn kho của một nông trại, hỗ trợ lọc theo kho cụ thể và từ khóa tìm kiếm.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param farmId      ID nông trại cần tra cứu tồn kho
     * @param warehouseId ID kho hàng cần lọc (tùy chọn; nếu null sẽ lấy toàn bộ tồn kho của nông trại)
     * @param keyword     từ khóa tìm kiếm theo tên vật tư hoặc tên kho (tùy chọn)
     * @return danh sách {@link InventoryRespDTO} thỏa mãn điều kiện lọc
     */
    @Override
    @Transactional(readOnly = true)
    public List<InventoryRespDTO> getInventoriesByFarm(Integer userId, Integer farmId, Integer warehouseId, String keyword) {
        // Kiểm tra quyền truy cập nông trại
        accessGuard.requireFarmAccess(userId, farmId);
        // Nếu có warehouseId thì lấy tồn kho theo kho đó, ngược lại lấy toàn bộ tồn kho của nông trại
        List<Inventory> list = (warehouseId != null)
                ? inventoryRepository.findByWarehouseId(warehouseId)
                : inventoryRepository.findByFarmId(farmId);

        // Lọc bổ sung trong bộ nhớ theo từ khóa khớp tên vật tư hoặc tên kho (không phân biệt hoa/thường)
        if (keyword != null && !keyword.trim().isEmpty()) {
            String q = keyword.trim().toLowerCase();
            list = list.stream()
                    .filter(i -> (i.getMaterial() != null
                            && i.getMaterial().getMaterialName().toLowerCase().contains(q))
                            || (i.getWarehouse() != null
                            && i.getWarehouse().getWarehouseName().toLowerCase().contains(q)))
                    .toList();
        }

        return inventoryMapper.toResponseList(list);
    }

    /**
     * Lấy thông tin chi tiết một bản ghi tồn kho theo ID.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param inventoryId ID bản ghi tồn kho cần xem
     * @return {@link InventoryRespDTO} chi tiết bản ghi tồn kho
     */
    @Override
    @Transactional(readOnly = true)
    public InventoryRespDTO getInventoryDetails(Integer userId, Integer inventoryId) {
        // Tìm bản ghi tồn kho; báo lỗi 404 nếu không tồn tại
        Inventory inventory = inventoryRepository.findById(inventoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi tồn kho ID=" + inventoryId + " không tồn tại."));
        // Xác thực quyền truy cập nông trại thông qua kho chứa bản ghi tồn kho này
        accessGuard.requireFarmAccess(userId, inventory.getWarehouse().getFarm().getId());
        return inventoryMapper.toResponse(inventory);
    }

    /**
     * Tạo mới một bản ghi tồn kho (nhập tồn đầu kỳ) cho một vật tư trong một kho cụ thể.
     * Mỗi cặp (kho, vật tư) chỉ được tồn tại duy nhất một bản ghi tồn kho.
     *
     * @param userId  ID người dùng đang thực hiện yêu cầu
     * @param farmId  ID nông trại thực hiện thao tác
     * @param request dữ liệu nhập kho gồm ID kho, ID vật tư, số lượng tồn và mức cảnh báo
     * @return {@link InventoryRespDTO} của bản ghi tồn kho vừa tạo
     */
    @Override
    public InventoryRespDTO createInventory(Integer userId, Integer farmId, StockInReqDTO request) {
        // Chỉ chủ nông trại mới được phép khởi tạo bản ghi tồn kho trực tiếp
        accessGuard.requireFarmOwner(userId, farmId);

        // Kiểm tra kho hàng tồn tại và thuộc đúng nông trại
        Warehouse warehouse = warehouseRepository.findById(request.warehouseId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Kho hàng ID=" + request.warehouseId() + " không tồn tại."));
        if (!warehouse.getFarm().getId().equals(farmId)) {
            throw new BadRequestException("Kho hàng không thuộc trang trại này.");
        }

        // Kiểm tra vật tư tồn tại trong danh mục của nông trại
        Material material = materialRepository.findByIdAndFarmId(request.materialId(), farmId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Vật tư ID=" + request.materialId() + " không tồn tại trong trang trại."));

        // Đảm bảo không tạo trùng bản ghi tồn kho cho cùng một vật tư trong cùng một kho
        if (inventoryRepository.findByWarehouseIdAndMaterialId(request.warehouseId(), request.materialId()).isPresent()) {
            throw new BadRequestException(
                    "Vật tư này đã tồn tại trong kho. Hãy cập nhật số lượng tồn thay vì thêm mới.");
        }

        // Khởi tạo và lưu bản ghi tồn kho mới
        Inventory inventory = new Inventory(
                warehouse,
                material,
                request.quantityOnHand(),
                request.reorderLevel());
        Inventory saved = inventoryRepository.save(inventory);
        return inventoryMapper.toResponse(saved);
    }

    /**
     * Điều chỉnh/kiểm kê số lượng tồn thực tế và mức cảnh báo nhập lại (reorder level) của một bản ghi tồn kho.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param inventoryId ID bản ghi tồn kho cần cập nhật
     * @param request     dữ liệu số lượng tồn và ngưỡng cảnh báo mới
     * @return {@link InventoryRespDTO} sau khi cập nhật
     */
    @Override
    public InventoryRespDTO updateInventory(Integer userId, Integer inventoryId, UpdateInventoryReqDTO request) {
        // Tìm bản ghi tồn kho và xác thực quyền chủ nông trại
        Inventory inventory = inventoryRepository.findById(inventoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi tồn kho ID=" + inventoryId + " không tồn tại."));
        accessGuard.requireFarmOwner(userId, inventory.getWarehouse().getFarm().getId());

        // Ghi đè số lượng tồn kho và mức tồn tối thiểu theo số liệu kiểm kê mới
        inventory.setQuantityOnHand(request.quantityOnHand());
        inventory.setReorderLevel(request.reorderLevel());
        Inventory saved = inventoryRepository.save(inventory);
        return inventoryMapper.toResponse(saved);
    }

    /**
     * Xóa một bản ghi tồn kho khỏi kho hàng.
     *
     * @param userId      ID người dùng đang thực hiện yêu cầu
     * @param inventoryId ID bản ghi tồn kho cần xóa
     */
    @Override
    public void deleteInventory(Integer userId, Integer inventoryId) {
        // Tìm bản ghi tồn kho và xác thực quyền chủ nông trại trước khi xóa
        Inventory inventory = inventoryRepository.findById(inventoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Bản ghi tồn kho ID=" + inventoryId + " không tồn tại."));
        accessGuard.requireFarmOwner(userId, inventory.getWarehouse().getFarm().getId());
        inventoryRepository.delete(inventory);
    }
}
