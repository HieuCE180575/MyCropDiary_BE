package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.procurement.CreateSupplierReqDTO;
import com.mycropdiary.api.dto.procurement.SupplierRespDTO;
import com.mycropdiary.api.dto.procurement.UpdateSupplierReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.cultivation.Supplier;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.SupplierMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.InputPurchaseRepository;
import com.mycropdiary.api.repository.cultivation.SupplierRepository;
import com.mycropdiary.api.service.cultivation.SupplierService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Service triển khai nghiệp vụ quản lý nhà cung cấp vật tư nông nghiệp ({@link SupplierService}).
 * <p>
 * Cung cấp các thao tác tra cứu, tìm kiếm, tạo mới, cập nhật và xóa nhà cung cấp trong phạm vi từng nông trại,
 * đồng thời đảm bảo quy tắc bảo toàn dữ liệu truy xuất nguồn gốc VietGAP (không xóa nhà cung cấp đã có hóa đơn).
 */
@Service
@Transactional
public class SupplierServiceImpl implements SupplierService {

    /** Repository thao tác dữ liệu nhà cung cấp. */
    private final SupplierRepository supplierRepository;
    /** Repository phiếu mua vật tư, dùng để đếm và kiểm tra ràng buộc hóa đơn của nhà cung cấp. */
    private final InputPurchaseRepository inputPurchaseRepository;
    /** Repository thao tác dữ liệu nông trại. */
    private final FarmRepository farmRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ sở hữu trên nông trại. */
    private final FarmAccessGuard accessGuard;
    /** Mapper chuyển đổi entity {@link Supplier} sang DTO phản hồi. */
    private final SupplierMapper supplierMapper = new SupplierMapper();

    /**
     * Khởi tạo {@code SupplierServiceImpl} với các dependency cần thiết.
     *
     * @param supplierRepository      repository quản lý nhà cung cấp
     * @param inputPurchaseRepository repository quản lý phiếu mua vật tư
     * @param farmRepository          repository quản lý nông trại
     * @param accessGuard             bộ kiểm soát quyền truy cập nông trại
     */
    public SupplierServiceImpl(SupplierRepository supplierRepository,
                               InputPurchaseRepository inputPurchaseRepository,
                               FarmRepository farmRepository,
                               FarmAccessGuard accessGuard) {
        this.supplierRepository = supplierRepository;
        this.inputPurchaseRepository = inputPurchaseRepository;
        this.farmRepository = farmRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Lấy danh sách nhà cung cấp của một nông trại, có hỗ trợ lọc theo từ khóa tìm kiếm.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần tra cứu nhà cung cấp
     * @param keyword       từ khóa tìm kiếm (tùy chọn; nếu rỗng sẽ lấy toàn bộ theo thứ tự mới nhất)
     * @return danh sách {@link SupplierRespDTO} kèm tổng số phiếu mua vật tư tương ứng
     */
    @Override
    @Transactional(readOnly = true)
    public List<SupplierRespDTO> getSuppliers(Integer currentUserId, Integer farmId, String keyword) {
        // Kiểm tra người dùng có quyền truy cập vào nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Nếu có từ khóa hợp lệ thì tìm kiếm theo từ khóa, ngược lại lấy toàn bộ theo thời gian tạo mới nhất
        List<Supplier> list = (keyword != null && !keyword.isBlank())
                ? supplierRepository.searchSuppliers(farmId, keyword.trim())
                : supplierRepository.findByFarmIdOrderByCreatedAtDesc(farmId);

        // Chuyển từng nhà cung cấp sang DTO kèm số lượng phiếu nhập hàng đã phát sinh
        return list.stream().map(s -> {
            Long count = inputPurchaseRepository.countBySupplierId(s.getId());
            return supplierMapper.toResponse(s, count);
        }).toList();
    }

    /**
     * Lấy thông tin chi tiết của một nhà cung cấp theo ID.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param supplierId    ID nhà cung cấp cần xem chi tiết
     * @return {@link SupplierRespDTO} chứa thông tin nhà cung cấp và số lượng phiếu mua liên quan
     */
    @Override
    @Transactional(readOnly = true)
    public SupplierRespDTO getSupplierDetails(Integer currentUserId, Integer supplierId) {
        // Tìm nhà cung cấp theo ID; báo lỗi 404 nếu không tồn tại
        Supplier supplier = supplierRepository.findById(supplierId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhà cung cấp ID: " + supplierId));
        // Kiểm tra quyền truy cập nông trại sở hữu nhà cung cấp này
        accessGuard.requireFarmAccess(currentUserId, supplier.getFarm().getId());
        // Đếm tổng số phiếu mua vật tư gắn với nhà cung cấp để trả về cho giao diện
        Long count = inputPurchaseRepository.countBySupplierId(supplier.getId());
        return supplierMapper.toResponse(supplier, count);
    }

    /**
     * Tạo mới một nhà cung cấp vật tư trong nông trại.
     * Chỉ chủ nông trại (Farm Owner) mới có quyền thực hiện và tên nhà cung cấp không được trùng lặp.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần thêm nhà cung cấp
     * @param request       dữ liệu tạo mới nhà cung cấp
     * @return {@link SupplierRespDTO} của nhà cung cấp vừa được lưu (với số phiếu mua ban đầu bằng 0)
     */
    @Override
    public SupplierRespDTO createSupplier(Integer currentUserId, Integer farmId, CreateSupplierReqDTO request) {
        // Xác thực quyền chủ sở hữu nông trại
        accessGuard.requireFarmOwner(currentUserId, farmId);
        // Kiểm tra nông trại tồn tại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nông trại ID: " + farmId));

        // Chuẩn hóa tên và kiểm tra trùng tên nhà cung cấp (không phân biệt hoa/thường) trong cùng nông trại
        String trimmedName = request.supplierName().trim();
        if (supplierRepository.existsByFarmIdAndSupplierNameIgnoreCase(farmId, trimmedName)) {
            throw new ResourceConflictException("Nhà cung cấp có tên '" + trimmedName + "' đã tồn tại trong nông trại");
        }

        // Khởi tạo entity nhà cung cấp mới và loại bỏ khoảng trắng thừa ở các trường văn bản
        Supplier supplier = new Supplier(
                farm,
                trimmedName,
                request.contactName() != null ? request.contactName().trim() : null,
                request.phone() != null ? request.phone().trim() : null,
                request.email() != null ? request.email().trim() : null,
                request.address() != null ? request.address().trim() : null,
                request.notes() != null ? request.notes().trim() : null
        );

        // Lưu nhà cung cấp vào cơ sở dữ liệu và trả về DTO với số phiếu nhập bằng 0
        Supplier saved = supplierRepository.save(supplier);
        return supplierMapper.toResponse(saved, 0L);
    }

    /**
     * Cập nhật thông tin một nhà cung cấp hiện có.
     * Chỉ chủ nông trại mới được phép chỉnh sửa và tên mới không được trùng với nhà cung cấp khác trong nông trại.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param supplierId    ID nhà cung cấp cần cập nhật
     * @param request       dữ liệu cập nhật nhà cung cấp
     * @return {@link SupplierRespDTO} sau khi cập nhật kèm tổng số phiếu mua vật tư
     */
    @Override
    public SupplierRespDTO updateSupplier(Integer currentUserId, Integer supplierId, UpdateSupplierReqDTO request) {
        // Tìm nhà cung cấp hiện tại; báo lỗi nếu không tồn tại
        Supplier supplier = supplierRepository.findById(supplierId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhà cung cấp ID: " + supplierId));
        Integer farmId = supplier.getFarm().getId();
        // Yêu cầu quyền chủ nông trại để chỉnh sửa
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Kiểm tra tên mới có bị trùng với nhà cung cấp khác trong cùng nông trại hay không
        String trimmedName = request.supplierName().trim();
        if (supplierRepository.existsByFarmIdAndSupplierNameIgnoreCaseAndIdNot(farmId, trimmedName, supplierId)) {
            throw new ResourceConflictException("Nhà cung cấp có tên '" + trimmedName + "' đã tồn tại trong nông trại");
        }

        // Cập nhật tên và các thông tin liên hệ/ghi chú nếu được truyền lên
        supplier.setSupplierName(trimmedName);
        if (request.contactName() != null) supplier.setContactName(request.contactName().trim());
        if (request.phone() != null) supplier.setPhone(request.phone().trim());
        if (request.email() != null) supplier.setEmail(request.email().trim());
        if (request.address() != null) supplier.setAddress(request.address().trim());
        if (request.notes() != null) supplier.setNotes(request.notes().trim());

        // Lưu thay đổi và truy vấn lại số phiếu mua liên quan để trả về
        Supplier updated = supplierRepository.save(supplier);
        Long count = inputPurchaseRepository.countBySupplierId(updated.getId());
        return supplierMapper.toResponse(updated, count);
    }

    /**
     * Xóa một nhà cung cấp khỏi hệ thống.
     * Áp dụng quy tắc VietGAP: chỉ cho phép xóa nếu nhà cung cấp chưa từng phát sinh hóa đơn mua vật tư.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param supplierId    ID nhà cung cấp cần xóa
     */
    @Override
    public void deleteSupplier(Integer currentUserId, Integer supplierId) {
        // Tìm nhà cung cấp cần xóa và xác thực quyền chủ nông trại
        Supplier supplier = supplierRepository.findById(supplierId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhà cung cấp ID: " + supplierId));
        accessGuard.requireFarmOwner(currentUserId, supplier.getFarm().getId());

        // Business Rule: Delete Eligible Supplier - Chỉ xóa nhà cung cấp hợp lệ (chưa phát sinh hóa đơn)
        if (inputPurchaseRepository.existsBySupplierId(supplierId)) {
            throw new BadRequestException("Nhà cung cấp '" + supplier.getSupplierName()
                    + "' không đủ điều kiện xóa vì đã phát sinh hóa đơn mua vật tư. Để bảo toàn hồ sơ truy xuất VietGAP, không được phép xóa nhà cung cấp này.");
        }

        // Thực hiện xóa nhà cung cấp khi đã thỏa mãn điều kiện ràng buộc
        supplierRepository.delete(supplier);
    }
}

