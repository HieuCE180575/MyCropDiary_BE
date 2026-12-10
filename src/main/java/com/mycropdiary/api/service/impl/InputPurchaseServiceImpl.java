package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.procurement.*;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.InputPurchase;
import com.mycropdiary.api.entity.cultivation.InputPurchaseItem;
import com.mycropdiary.api.entity.cultivation.Inventory;
import com.mycropdiary.api.entity.cultivation.Material;
import com.mycropdiary.api.entity.cultivation.Supplier;
import com.mycropdiary.api.entity.cultivation.Warehouse;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.InputPurchaseItemRepository;
import com.mycropdiary.api.repository.cultivation.InputPurchaseRepository;
import com.mycropdiary.api.repository.cultivation.InventoryRepository;
import com.mycropdiary.api.repository.cultivation.MaterialRepository;
import com.mycropdiary.api.repository.cultivation.MaterialUsageRepository;
import com.mycropdiary.api.repository.cultivation.SupplierRepository;
import com.mycropdiary.api.repository.cultivation.WarehouseRepository;
import com.mycropdiary.api.service.cultivation.InputPurchaseService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý phiếu mua/nhập vật tư đầu vào ({@link InputPurchaseService}).
 * <p>
 * Hỗ trợ tra cứu, tìm kiếm, ghi nhận, cập nhật, xóa và liên kết số phiếu nhập kho cho hóa đơn mua vật tư.
 * Khi ghi nhận/cập nhật/xóa phiếu mua, hệ thống tự động:
 * <ul>
 *     <li>Tự động tìm hoặc tạo mới vật tư trong danh mục nếu người dùng nhập {@code materialName} mới.</li>
 *     <li>Tính tổng tiền hóa đơn từ danh sách các dòng vật tư (số lượng × đơn giá).</li>
 *     <li>Tự động cộng/hoàn trả số lượng tồn kho trong {@link Inventory} (đảm bảo tồn kho không âm).</li>
 *     <li>Bảo vệ tính toàn vẹn dữ liệu VietGAP: không cho xóa phiếu mua nếu vật tư đã được ghi nhận xuất dùng.</li>
 * </ul>
 */
@Service
@Transactional
public class InputPurchaseServiceImpl implements InputPurchaseService {

    /** Repository thao tác dữ liệu phiếu mua vật tư. */
    private final InputPurchaseRepository inputPurchaseRepository;
    /** Repository thao tác các dòng chi tiết vật tư trong phiếu mua. */
    private final InputPurchaseItemRepository inputPurchaseItemRepository;
    /** Repository thao tác dữ liệu nhà cung cấp. */
    private final SupplierRepository supplierRepository;
    /** Repository thao tác danh mục vật tư. */
    private final MaterialRepository materialRepository;
    /** Repository nhật ký sử dụng vật tư, dùng để kiểm tra điều kiện xóa phiếu mua theo chuẩn VietGAP. */
    private final MaterialUsageRepository materialUsageRepository;
    /** Repository thao tác dữ liệu nông trại. */
    private final FarmRepository farmRepository;
    /** Repository thành viên nông trại để xác định người thực hiện mua hàng. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ nông trại. */
    private final FarmAccessGuard accessGuard;

    /** Repository tồn kho (tùy chọn, dùng để tự động cộng/trừ tồn kho khi nhập/sửa/xóa phiếu mua). */
    @Autowired(required = false)
    private InventoryRepository inventoryRepository;

    /** Repository kho hàng (tùy chọn, dùng để chọn kho mặc định khi cần tạo mới bản ghi tồn kho). */
    @Autowired(required = false)
    private WarehouseRepository warehouseRepository;

    /**
     * Khởi tạo {@code InputPurchaseServiceImpl} với các dependency bắt buộc.
     *
     * @param inputPurchaseRepository     repository phiếu mua vật tư
     * @param inputPurchaseItemRepository repository chi tiết dòng vật tư mua
     * @param supplierRepository          repository nhà cung cấp
     * @param materialRepository          repository vật tư
     * @param materialUsageRepository     repository nhật ký sử dụng vật tư
     * @param farmRepository              repository nông trại
     * @param farmMemberRepository        repository thành viên nông trại
     * @param accessGuard                 bộ kiểm soát quyền truy cập nông trại
     */
    public InputPurchaseServiceImpl(InputPurchaseRepository inputPurchaseRepository,
                                    InputPurchaseItemRepository inputPurchaseItemRepository,
                                    SupplierRepository supplierRepository,
                                    MaterialRepository materialRepository,
                                    MaterialUsageRepository materialUsageRepository,
                                    FarmRepository farmRepository,
                                    FarmMemberRepository farmMemberRepository,
                                    FarmAccessGuard accessGuard) {
        this.inputPurchaseRepository = inputPurchaseRepository;
        this.inputPurchaseItemRepository = inputPurchaseItemRepository;
        this.supplierRepository = supplierRepository;
        this.materialRepository = materialRepository;
        this.materialUsageRepository = materialUsageRepository;
        this.farmRepository = farmRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Lấy toàn bộ danh sách phiếu mua vật tư của một nông trại theo thứ tự ngày mua mới nhất.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần tra cứu
     * @return danh sách {@link InputPurchaseRespDTO} kèm danh sách dòng vật tư của từng phiếu
     */
    @Override
    @Transactional(readOnly = true)
    public List<InputPurchaseRespDTO> getInputPurchases(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Lấy danh sách phiếu mua giảm dần theo ngày mua
        List<InputPurchase> list = inputPurchaseRepository.findByFarmIdOrderByPurchaseDateDesc(farmId);
        // Kèm theo danh sách chi tiết vật tư cho từng phiếu mua
        return list.stream().map(p -> {
            List<PurchaseItemRespDTO> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(p.getId())
                    .stream().map(PurchaseItemRespDTO::fromEntity).toList();
            return InputPurchaseRespDTO.fromEntity(p, items);
        }).toList();
    }

    /**
     * Lấy thông tin chi tiết của một phiếu mua vật tư theo ID.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param purchaseId    ID phiếu mua vật tư cần xem
     * @return {@link InputPurchaseRespDTO} chứa thông tin phiếu và các dòng vật tư chi tiết
     */
    @Override
    @Transactional(readOnly = true)
    public InputPurchaseRespDTO getInputPurchaseDetails(Integer currentUserId, Integer purchaseId) {
        // Tìm phiếu mua theo ID; báo lỗi 404 nếu không tồn tại
        InputPurchase purchase = inputPurchaseRepository.findById(purchaseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiếu mua vật tư ID: " + purchaseId));
        // Xác thực người dùng có quyền truy cập nông trại sở hữu phiếu mua này
        accessGuard.requireFarmAccess(currentUserId, purchase.getFarm().getId());
        // Lấy danh sách dòng vật tư đi kèm và chuyển sang DTO phản hồi
        List<PurchaseItemRespDTO> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(purchase.getId())
                .stream().map(PurchaseItemRespDTO::fromEntity).toList();
        return InputPurchaseRespDTO.fromEntity(purchase, items);
    }

    /**
     * Tìm kiếm và lọc danh sách phiếu mua vật tư theo từ khóa, nhà cung cấp và khoảng thời gian.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần tìm kiếm
     * @param keyword       từ khóa tìm kiếm (số chứng từ, ghi chú, ...)
     * @param supplierId    ID nhà cung cấp cần lọc (tùy chọn)
     * @param fromDate      ngày bắt đầu khoảng lọc (tùy chọn)
     * @param toDate        ngày kết thúc khoảng lọc (tùy chọn)
     * @return danh sách {@link InputPurchaseRespDTO} phù hợp điều kiện lọc
     */
    @Override
    @Transactional(readOnly = true)
    public List<InputPurchaseRespDTO> searchInputPurchases(Integer currentUserId, Integer farmId, String keyword,
                                                        Integer supplierId, LocalDate fromDate, LocalDate toDate) {
        // Kiểm tra quyền truy cập nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Chuẩn hóa từ khóa (coi chuỗi rỗng/khoảng trắng như null để bỏ qua bộ lọc từ khóa)
        String trimmedKeyword = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;
        List<InputPurchase> list = inputPurchaseRepository.searchPurchases(farmId, trimmedKeyword, supplierId, fromDate, toDate);
        // Nạp chi tiết dòng vật tư cho từng phiếu mua tìm được
        return list.stream().map(p -> {
            List<PurchaseItemRespDTO> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(p.getId())
                    .stream().map(PurchaseItemRespDTO::fromEntity).toList();
            return InputPurchaseRespDTO.fromEntity(p, items);
        }).toList();
    }

    /**
     * Ghi nhận một phiếu mua/nhập vật tư mới cho nông trại.
     * <p>
     * Luồng xử lý gồm: xác thực quyền và nhà cung cấp, lưu phiếu mua ban đầu, duyệt từng dòng vật tư
     * (tự tìm hoặc tạo vật tư mới theo {@code materialName}, lưu chi tiết dòng, tự động cộng tồn kho),
     * sau đó cộng dồn và cập nhật lại tổng tiền hóa đơn.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại ghi nhận phiếu mua
     * @param request       dữ liệu phiếu mua và danh sách vật tư nhập
     * @return {@link InputPurchaseRespDTO} của phiếu mua vừa lưu kèm các dòng vật tư
     */
    @Override
    public InputPurchaseRespDTO recordInputPurchase(Integer currentUserId, Integer farmId, CreatePurchaseReqDTO request) {
        // 1. Xác thực quyền truy cập và tồn tại của nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nông trại ID: " + farmId));

        // 2. Nếu có chỉ định nhà cung cấp, kiểm tra nhà cung cấp tồn tại và thuộc cùng nông trại
        Supplier supplier = null;
        if (request.supplierId() != null) {
            supplier = supplierRepository.findById(request.supplierId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhà cung cấp ID: " + request.supplierId()));
            if (!supplier.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Nhà cung cấp không thuộc nông trại này.");
            }
        }

        // 3. Lấy thông tin thành viên đang hoạt động (active) làm người mua hàng
        FarmMember purchaser = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active")
                .orElse(null);

        // 4. Khởi tạo và lưu bản ghi phiếu mua trước (tổng tiền tạm đặt bằng 0) để lấy ID gắn cho các dòng chi tiết
        InputPurchase purchase = new InputPurchase(
                farm,
                supplier,
                purchaser,
                request.purchaseDate() != null ? request.purchaseDate() : LocalDate.now(),
                request.referenceNo() != null ? request.referenceNo().trim() : null,
                BigDecimal.ZERO,
                request.receiptImageUrl(),
                request.notes() != null ? request.notes().trim() : null
        );
        if (request.warehouseReceiptNo() != null) {
            purchase.setWarehouseReceiptNo(request.warehouseReceiptNo().trim());
        }

        InputPurchase savedPurchase = inputPurchaseRepository.save(purchase);

        // 5. Duyệt từng dòng vật tư: tìm hoặc tạo mới vật tư, lưu dòng chi tiết, cộng tồn kho và cộng dồn tổng tiền
        BigDecimal calculatedTotal = BigDecimal.ZERO;
        List<InputPurchaseItem> savedItems = new ArrayList<>();

        for (PurchaseItemReqDTO itemReq : request.items()) {
            // Tìm vật tư theo ID hoặc tự động tạo mới trong danh mục nếu người dùng nhập tên mới
            Material material = resolveOrCreateMaterial(farm, itemReq);

            InputPurchaseItem item = new InputPurchaseItem(
                    savedPurchase,
                    material,
                    itemReq.warehouseId(),
                    itemReq.quantity(),
                    itemReq.unitCost()
            );
            InputPurchaseItem persistedItem = inputPurchaseItemRepository.save(item);
            savedItems.add(persistedItem);

            // Tự động cộng số lượng vừa nhập vào tồn kho tương ứng
            adjustInventoryStock(farmId, material, itemReq.warehouseId(), itemReq.quantity());

            // Cộng dồn thành tiền (số lượng * đơn giá) vào tổng giá trị phiếu mua
            calculatedTotal = calculatedTotal.add(itemReq.quantity().multiply(itemReq.unitCost()));
        }

        // 6. Cập nhật lại tổng tiền chính xác cho phiếu mua và lưu vào cơ sở dữ liệu
        savedPurchase.setTotalAmount(calculatedTotal);
        savedPurchase = inputPurchaseRepository.save(savedPurchase);

        List<PurchaseItemRespDTO> itemResps = savedItems.stream().map(PurchaseItemRespDTO::fromEntity).toList();
        return InputPurchaseRespDTO.fromEntity(savedPurchase, itemResps);
    }

    /**
     * Cập nhật thông tin và/hoặc danh sách dòng vật tư của một phiếu mua hiện có.
     * <p>
     * Chỉ chủ nông trại mới được phép chỉnh sửa. Nếu có thay đổi danh sách vật tư, hệ thống sẽ hoàn trừ
     * tồn kho của các dòng cũ, xóa dòng cũ, tạo lại các dòng mới, cộng tồn kho mới và tính lại tổng tiền.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param purchaseId    ID phiếu mua cần cập nhật
     * @param request       dữ liệu cập nhật phiếu mua
     * @return {@link InputPurchaseRespDTO} sau khi cập nhật
     */
    @Override
    public InputPurchaseRespDTO updateInputPurchase(Integer currentUserId, Integer purchaseId, UpdatePurchaseReqDTO request) {
        // Tìm phiếu mua hiện tại và xác thực quyền chủ nông trại
        InputPurchase purchase = inputPurchaseRepository.findById(purchaseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiếu mua vật tư ID: " + purchaseId));
        Integer farmId = purchase.getFarm().getId();
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Nếu có thay đổi nhà cung cấp, kiểm tra tồn tại và thuộc cùng nông trại
        if (request.supplierId() != null) {
            Supplier supplier = supplierRepository.findById(request.supplierId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhà cung cấp ID: " + request.supplierId()));
            if (!supplier.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Nhà cung cấp không thuộc nông trại này.");
            }
            purchase.setSupplier(supplier);
        }

        // Cập nhật các thông tin chung của phiếu mua nếu được truyền lên
        if (request.purchaseDate() != null) purchase.setPurchaseDate(request.purchaseDate());
        if (request.referenceNo() != null) purchase.setReferenceNo(request.referenceNo().trim());
        if (request.receiptImageUrl() != null) purchase.setReceiptImageUrl(request.receiptImageUrl());
        if (request.warehouseReceiptNo() != null) purchase.setWarehouseReceiptNo(request.warehouseReceiptNo().trim());
        if (request.notes() != null) purchase.setNotes(request.notes().trim());

        // Nếu có cập nhật danh sách dòng vật tư: hoàn trừ tồn kho cũ -> thay thế dòng mới -> cộng tồn kho mới
        if (request.items() != null && !request.items().isEmpty()) {
            // Bước A: Hoàn trừ (trừ ngược) số lượng tồn kho đã cộng từ các dòng vật tư cũ
            List<InputPurchaseItem> oldItems = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(purchaseId);
            for (InputPurchaseItem oldItem : oldItems) {
                if (oldItem.getMaterial() != null && oldItem.getQuantity() != null) {
                    adjustInventoryStock(farmId, oldItem.getMaterial(), oldItem.getWarehouseId(), oldItem.getQuantity().negate());
                }
            }

            // Bước B: Xóa toàn bộ dòng vật tư cũ của phiếu mua
            inputPurchaseItemRepository.deleteByInputPurchaseId(purchaseId);
            BigDecimal newTotal = BigDecimal.ZERO;
            List<InputPurchaseItem> newItems = new ArrayList<>();

            // Bước C: Lưu từng dòng vật tư mới (hỗ trợ cả materialId hoặc tạo nhanh theo tên), kiểm tra thuộc cùng nông trại (BR-80), cộng lại tồn kho và tính lại tổng tiền hóa đơn
            for (PurchaseItemReqDTO itemReq : request.items()) {
                Material material = resolveOrCreateMaterial(purchase.getFarm(), itemReq);
                if (material.getFarm() != null && !farmId.equals(material.getFarm().getId())) {
                    throw new BadRequestException("Vật tư ID " + material.getId() + " không thuộc trang trại này (BR-80).");
                }
                if (itemReq.warehouseId() != null && warehouseRepository != null) {
                    Warehouse wh = warehouseRepository.findById(itemReq.warehouseId())
                            .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy kho hàng ID: " + itemReq.warehouseId()));
                    if (wh.getFarm() != null && !farmId.equals(wh.getFarm().getId())) {
                        throw new BadRequestException("Kho hàng ID " + itemReq.warehouseId() + " không thuộc trang trại này (BR-80).");
                    }
                }

                InputPurchaseItem item = new InputPurchaseItem(
                        purchase,
                        material,
                        itemReq.warehouseId(),
                        itemReq.quantity(),
                        itemReq.unitCost()
                );
                newItems.add(inputPurchaseItemRepository.save(item));
                adjustInventoryStock(farmId, material, itemReq.warehouseId(), itemReq.quantity());
                newTotal = newTotal.add(itemReq.quantity().multiply(itemReq.unitCost()));
            }
            purchase.setTotalAmount(newTotal);
        }

        // Lưu phiếu mua sau cập nhật và nạp lại danh sách chi tiết để trả về
        InputPurchase updated = inputPurchaseRepository.save(purchase);
        List<PurchaseItemRespDTO> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(updated.getId())
                .stream().map(PurchaseItemRespDTO::fromEntity).toList();
        return InputPurchaseRespDTO.fromEntity(updated, items);
    }

    /**
     * Xóa một phiếu mua vật tư khỏi hệ thống.
     * <p>
     * Kiểm tra quy tắc VietGAP: nếu bất kỳ vật tư nào trong phiếu đã có lịch sử xuất dùng
     * ({@code MaterialUsage}) thì từ chối xóa. Nếu hợp lệ, tự động hoàn trừ tồn kho trước khi xóa phiếu và các dòng chi tiết.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param purchaseId    ID phiếu mua cần xóa
     */
    @Override
    public void deleteInputPurchase(Integer currentUserId, Integer purchaseId) {
        // Tìm phiếu mua và yêu cầu quyền chủ nông trại
        InputPurchase purchase = inputPurchaseRepository.findById(purchaseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiếu mua vật tư ID: " + purchaseId));
        accessGuard.requireFarmOwner(currentUserId, purchase.getFarm().getId());

        // Business Rule: Delete Eligible Input Purchase - Kiểm tra xem vật tư trong phiếu mua đã xuất dùng chưa
        List<InputPurchaseItem> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(purchaseId);
        for (InputPurchaseItem item : items) {
            boolean isUsed = materialUsageRepository.existsByMaterialId(item.getMaterial().getId());
            if (isUsed) {
                throw new BadRequestException("Phiếu mua vật tư '" + (purchase.getReferenceNo() != null ? purchase.getReferenceNo() : "#" + purchaseId)
                        + "' không đủ điều kiện xóa vì vật tư '" + item.getMaterial().getMaterialName()
                        + "' đã được ghi nhận xuất dùng trong nhật ký canh tác (Material Usage). Nhằm bảo toàn nhật ký VietGAP, không được phép xóa phiếu này.");
            }
        }

        // Hoàn trừ số lượng tồn kho đã cộng khi lập phiếu mua trước đây
        Integer farmId = purchase.getFarm().getId();
        for (InputPurchaseItem item : items) {
            if (item.getMaterial() != null && item.getQuantity() != null) {
                adjustInventoryStock(farmId, item.getMaterial(), item.getWarehouseId(), item.getQuantity().negate());
            }
        }

        // Xóa các dòng chi tiết trước rồi xóa phiếu mua chính
        inputPurchaseItemRepository.deleteByInputPurchaseId(purchaseId);
        inputPurchaseRepository.delete(purchase);
    }

    /**
     * Điều chỉnh số lượng tồn kho cho một vật tư theo độ biến thiên {@code delta} (dương để cộng kho, âm để hoàn trừ).
     * <p>
     * Ưu tiên tìm bản ghi tồn kho theo đúng {@code warehouseId}; nếu không có sẽ tìm bản ghi tồn kho đầu tiên
     * của vật tư đó trong nông trại. Khi trừ kho, tồn kho tối thiểu được chặn ở mức 0 (không để âm).
     * Khi cộng kho mà chưa có bản ghi tồn kho, hệ thống tự tạo bản ghi tồn kho mới ở kho chỉ định hoặc kho đầu tiên của nông trại.
     *
     * @param farmId      ID nông trại
     * @param material    vật tư cần điều chỉnh tồn kho
     * @param warehouseId ID kho chỉ định (có thể null)
     * @param delta       số lượng thay đổi (> 0 là nhập thêm, < 0 là hoàn trừ)
     */
    private void adjustInventoryStock(Integer farmId, Material material, Integer warehouseId, BigDecimal delta) {
        // Bỏ qua nếu thiếu dependency tồn kho hoặc dữ liệu đầu vào không hợp lệ / không có thay đổi
        if (inventoryRepository == null || farmId == null || material == null || delta == null || delta.compareTo(BigDecimal.ZERO) == 0) {
            return;
        }

        // Ưu tiên tìm bản ghi tồn kho theo đúng kho được chỉ định
        Inventory targetInventory = null;
        if (warehouseId != null) {
            targetInventory = inventoryRepository.findByWarehouseIdAndMaterialId(warehouseId, material.getId()).orElse(null);
        }
        // Chỉ fallback sang kho khác trong farm nếu không chỉ định warehouseId (hoặc đang hoàn trừ delta < 0).
        // Khi nhập thêm (delta > 0) vào một kho cụ thể (warehouseId != null) mà kho đó chưa có vật tư này,
        // phải tạo mới bản ghi tồn kho ngay tại đúng kho đích thay vì cộng nhầm sang kho cũ.
        if (targetInventory == null && (warehouseId == null || delta.compareTo(BigDecimal.ZERO) < 0)) {
            targetInventory = inventoryRepository.findByFarmId(farmId).stream()
                    .filter(inv -> inv.getMaterial() != null && material.getId().equals(inv.getMaterial().getId()))
                    .findFirst()
                    .orElse(null);
        }

        if (targetInventory != null) {
            // Đã có bản ghi tồn kho: cộng/trừ số lượng và chặn dưới ở 0 để không phát sinh tồn âm
            BigDecimal current = targetInventory.getQuantityOnHand() != null ? targetInventory.getQuantityOnHand() : BigDecimal.ZERO;
            BigDecimal updated = current.add(delta);
            if (updated.compareTo(BigDecimal.ZERO) < 0) {
                updated = BigDecimal.ZERO;
            }
            targetInventory.setQuantityOnHand(updated);
            inventoryRepository.save(targetInventory);
        } else if (delta.compareTo(BigDecimal.ZERO) > 0 && warehouseRepository != null) {
            // Chưa có bản ghi tồn kho và đang nhập thêm (delta > 0): xác định kho đích để tự động khởi tạo tồn kho
            Warehouse targetWarehouse = null;
            if (warehouseId != null) {
                targetWarehouse = warehouseRepository.findById(warehouseId)
                        .filter(w -> w.getFarm() != null && farmId.equals(w.getFarm().getId()))
                        .orElse(null);
            }
            // Nếu không chỉ định kho hoặc kho không hợp lệ, chọn kho đầu tiên của nông trại theo thứ tự tên
            if (targetWarehouse == null) {
                List<Warehouse> warehouses = warehouseRepository.findByFarmIdOrderByWarehouseNameAsc(farmId);
                if (!warehouses.isEmpty()) {
                    targetWarehouse = warehouses.get(0);
                }
            }
            // Tạo bản ghi tồn kho mới với số lượng bằng delta và ngưỡng cảnh báo mặc định là 0
            if (targetWarehouse != null) {
                Inventory newInv = new Inventory(targetWarehouse, material, delta, BigDecimal.ZERO);
                inventoryRepository.save(newInv);
            }
        }
    }

    /**
     * Liên kết số phiếu nhập kho ({@code warehouseReceiptNo}) và nối thêm ghi chú nhập kho vào phiếu mua vật tư.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param purchaseId    ID phiếu mua cần liên kết phiếu nhập kho
     * @param request       dữ liệu số phiếu nhập kho và ghi chú bổ sung
     * @return {@link InputPurchaseRespDTO} sau khi cập nhật
     */
    @Override
    public InputPurchaseRespDTO linkWarehouseReceipt(Integer currentUserId, Integer purchaseId, LinkWarehouseReceiptReqDTO request) {
        // Tìm phiếu mua và kiểm tra quyền truy cập nông trại
        InputPurchase purchase = inputPurchaseRepository.findById(purchaseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiếu mua vật tư ID: " + purchaseId));
        accessGuard.requireFarmAccess(currentUserId, purchase.getFarm().getId());

        // Gán số phiếu nhập kho và nối thêm ghi chú (nếu có) theo tiền tố "[Nhập kho]:"
        purchase.setWarehouseReceiptNo(request.warehouseReceiptNo().trim());
        if (request.notes() != null && !request.notes().isBlank()) {
            String combinedNotes = (purchase.getNotes() != null ? purchase.getNotes() + "; " : "") + "[Nhập kho]: " + request.notes().trim();
            purchase.setNotes(combinedNotes);
        }

        // Lưu cập nhật và trả về DTO kèm danh sách dòng vật tư
        InputPurchase updated = inputPurchaseRepository.save(purchase);
        List<PurchaseItemRespDTO> items = inputPurchaseItemRepository.findByInputPurchaseIdWithMaterial(updated.getId())
                .stream().map(PurchaseItemRespDTO::fromEntity).toList();
        return InputPurchaseRespDTO.fromEntity(updated, items);
    }

    /**
     * Xác định vật tư cho một dòng mua hàng: tra cứu theo {@code materialId} nếu đã chọn sẵn,
     * hoặc tìm theo {@code materialName} (không phân biệt hoa/thường) và tự động tạo vật tư mới nếu chưa có.
     *
     * @param farm    nông trại sở hữu vật tư
     * @param itemReq dữ liệu dòng vật tư trong yêu cầu nhập hàng
     * @return entity {@link Material} hợp lệ thuộc nông trại
     */
    private Material resolveOrCreateMaterial(Farm farm, PurchaseItemReqDTO itemReq) {
        // Trường hợp 1: Người dùng chọn vật tư có sẵn theo ID -> kiểm tra tồn tại và thuộc cùng nông trại
        if (itemReq.materialId() != null && itemReq.materialId() > 0) {
            Material material = materialRepository.findById(itemReq.materialId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy vật tư ID: " + itemReq.materialId()));
            if (!material.getFarm().getId().equals(farm.getId())) {
                throw new BadRequestException("Vật tư '" + material.getMaterialName() + "' không thuộc nông trại này.");
            }
            return material;
        }
        // Trường hợp 2: Người dùng nhập tay tên vật tư -> tái sử dụng nếu đã có tên trùng, ngược lại tạo mới với loại/đơn vị mặc định
        String typedName = itemReq.materialName() != null ? itemReq.materialName().trim() : "";
        if (!typedName.isEmpty()) {
            return materialRepository.findByFarmIdAndMaterialNameIgnoreCase(farm.getId(), typedName)
                    .orElseGet(() -> materialRepository.save(new Material(farm, typedName, "Vật tư nông nghiệp", "kg")));
        }
        // Không có cả ID lẫn tên vật tư -> báo lỗi dữ liệu đầu vào
        throw new BadRequestException("Vui lòng chọn vật tư hoặc nhập tên vật tư mới.");
    }
}

