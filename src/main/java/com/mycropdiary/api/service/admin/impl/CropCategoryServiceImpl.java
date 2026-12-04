package com.mycropdiary.api.service.admin.impl;

import com.mycropdiary.api.dto.cultivation.CreateCropCategoryReqDTO;
import com.mycropdiary.api.dto.cultivation.CropCategoryRespDTO;
import com.mycropdiary.api.dto.cultivation.UpdateCropCategoryReqDTO;
import com.mycropdiary.api.dto.cultivation.UpdateCropCategoryStatusReqDTO;
import com.mycropdiary.api.entity.cultivation.CropCategory;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.CropCategoryMapper;
import com.mycropdiary.api.repository.cultivation.CropCategoryRepository;
import com.mycropdiary.api.service.admin.CropCategoryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Triển khai dịch vụ quản lý danh mục nhóm cây trồng (Crop Category) dành cho quản trị viên (Admin).
 * <p>
 * Cung cấp các thao tác xem danh sách, tạo mới, cập nhật thông tin và thay đổi trạng thái hoạt động
 * của các danh mục cây trồng dùng chung trên toàn hệ thống.
 */
@Service
@Transactional
public class CropCategoryServiceImpl implements CropCategoryService {

    /** Repository thao tác với bảng danh mục cây trồng trong cơ sở dữ liệu. */
    private final CropCategoryRepository cropCategoryRepository;

    /** Mapper chuyển đổi giữa entity {@link CropCategory} và DTO phản hồi {@link CropCategoryRespDTO}. */
    private final CropCategoryMapper cropCategoryMapper;

    /**
     * Constructor chính do Spring tiêm phụ thuộc.
     *
     * @param cropCategoryRepository repository quản lý danh mục cây trồng
     * @param cropCategoryMapper     mapper chuyển đổi dữ liệu; nếu {@code null} sẽ tự khởi tạo mặc định
     */
    @Autowired
    public CropCategoryServiceImpl(CropCategoryRepository cropCategoryRepository, CropCategoryMapper cropCategoryMapper) {
        this.cropCategoryRepository = cropCategoryRepository;
        // Đảm bảo mapper luôn sẵn sàng ngay cả khi khởi tạo thủ công không truyền bean mapper
        this.cropCategoryMapper = cropCategoryMapper != null ? cropCategoryMapper : new CropCategoryMapper();
    }

    /**
     * Constructor rút gọn chỉ cần {@link CropCategoryRepository}, thuận tiện cho việc viết unit test.
     *
     * @param cropCategoryRepository repository quản lý danh mục cây trồng
     */
    public CropCategoryServiceImpl(CropCategoryRepository cropCategoryRepository) {
        this(cropCategoryRepository, new CropCategoryMapper());
    }

    /**
     * Lấy toàn bộ danh sách danh mục cây trồng hiện có trong hệ thống.
     *
     * @return danh sách {@link CropCategoryRespDTO}
     */
    @Override
    @Transactional(readOnly = true)
    public List<CropCategoryRespDTO> getCropCategories() {
        // Truy vấn tất cả danh mục từ DB và ánh xạ sang danh sách DTO phản hồi
        return cropCategoryMapper.toResponseList(cropCategoryRepository.findAll());
    }

    /**
     * Tạo mới một danh mục cây trồng.
     *
     * @param request dữ liệu tên, mô tả, ảnh đại diện và trạng thái ban đầu (tùy chọn)
     * @return {@link CropCategoryRespDTO} của danh mục vừa được lưu
     */
    @Override
    public CropCategoryRespDTO createCropCategory(CreateCropCategoryReqDTO request) {
        // Khởi tạo entity danh mục mới với tên và mô tả bắt buộc
        CropCategory category = new CropCategory(request.categoryName(), request.description());
        // Gán đường dẫn ảnh đại diện nếu có
        category.setImageUrl(request.imageUrl());
        // Chỉ ghi đè trạng thái mặc định của entity nếu request có truyền trạng thái hợp lệ
        if (request.status() != null && !request.status().isBlank()) {
            category.setStatus(request.status());
        }
        // Lưu xuống DB và chuyển sang DTO phản hồi
        CropCategory saved = cropCategoryRepository.save(category);
        return cropCategoryMapper.toResponse(saved);
    }

    /**
     * Cập nhật thông tin chi tiết của một danh mục cây trồng theo ID.
     *
     * @param id      mã định danh danh mục cần cập nhật
     * @param request dữ liệu mới cho danh mục
     * @return {@link CropCategoryRespDTO} sau khi cập nhật
     * @throws ResourceNotFoundException nếu không tìm thấy danh mục theo {@code id}
     */
    @Override
    public CropCategoryRespDTO updateCropCategory(Integer id, UpdateCropCategoryReqDTO request) {
        // Tìm danh mục cần sửa; ném lỗi 404 nếu không tồn tại
        CropCategory category = cropCategoryRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy danh mục ID: " + id));
        // Cập nhật tên, mô tả và ảnh đại diện mới
        category.setCategoryName(request.categoryName());
        category.setDescription(request.description());
        category.setImageUrl(request.imageUrl());
        // Chỉ cập nhật trạng thái khi người dùng truyền giá trị không rỗng
        if (request.status() != null && !request.status().isBlank()) {
            category.setStatus(request.status());
        }
        CropCategory saved = cropCategoryRepository.save(category);
        return cropCategoryMapper.toResponse(saved);
    }

    /**
     * Thay đổi nhanh trạng thái hoạt động (ví dụ: {@code ACTIVE} / {@code INACTIVE}) của danh mục cây trồng.
     *
     * @param id      mã định danh danh mục
     * @param request đối tượng chứa trạng thái mới; nếu {@code null} sẽ mặc định chuyển về {@code ACTIVE}
     * @return {@link CropCategoryRespDTO} sau khi cập nhật trạng thái
     * @throws ResourceNotFoundException nếu không tìm thấy danh mục theo {@code id}
     */
    @Override
    public CropCategoryRespDTO updateCropCategoryStatus(Integer id, UpdateCropCategoryStatusReqDTO request) {
        // Tìm danh mục theo ID; báo lỗi 404 nếu không tồn tại
        CropCategory category = cropCategoryRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy danh mục ID: " + id));
        // Áp dụng trạng thái mới (mặc định "ACTIVE" nếu request null)
        category.setStatus(request != null ? request.status() : "ACTIVE");
        CropCategory saved = cropCategoryRepository.save(category);
        return cropCategoryMapper.toResponse(saved);
    }
}
