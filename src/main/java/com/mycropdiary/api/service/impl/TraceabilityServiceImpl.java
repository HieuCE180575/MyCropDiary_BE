package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.cultivation.LotTraceabilityRespDTO;
import com.mycropdiary.api.entity.cultivation.HarvestRecord;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.TraceabilityMapper;
import com.mycropdiary.api.repository.cultivation.TraceabilityRepository;
import com.mycropdiary.api.service.cultivation.TraceabilityService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dịch vụ hiện thực hóa nghiệp vụ truy xuất nguồn gốc cho từng lô thu hoạch (Lot Traceability).
 * <p>
 * Cung cấp thông tin nguồn gốc nông sản gắn với bản ghi thu hoạch ({@link HarvestRecord}),
 * bao gồm dữ liệu trang trại, mùa vụ, lô đất và thông tin mã truy xuất/QR do mapper tổng hợp.
 * Mặc định chạy trong giao dịch chỉ đọc ({@code readOnly = true}).
 */
@Service
@Transactional(readOnly = true)
public class TraceabilityServiceImpl implements TraceabilityService {

    /** Repository truy vấn bản ghi thu hoạch phục vụ truy xuất nguồn gốc. */
    private final TraceabilityRepository traceabilityRepository;

    /** Bộ kiểm tra quyền truy cập trang trại của người dùng hiện tại. */
    private final FarmAccessGuard accessGuard;

    /** Mapper chuyển đổi thực thể thu hoạch sang DTO truy xuất nguồn gốc lô hàng. */
    private final TraceabilityMapper traceabilityMapper;

    /**
     * Khởi tạo {@code TraceabilityServiceImpl} với các dependency cần thiết.
     *
     * @param traceabilityRepository repository truy vấn dữ liệu truy xuất nguồn gốc theo lô thu hoạch
     * @param accessGuard            bộ kiểm tra quyền truy cập trang trại
     * @param traceabilityMapper     mapper chuyển đổi sang {@link LotTraceabilityRespDTO};
     *                               nếu truyền {@code null} sẽ tự khởi tạo mặc định
     */
    @Autowired
    public TraceabilityServiceImpl(
            TraceabilityRepository traceabilityRepository,
            FarmAccessGuard accessGuard,
            TraceabilityMapper traceabilityMapper) {
        this.traceabilityRepository = traceabilityRepository;
        this.accessGuard = accessGuard;
        // Đảm bảo luôn có sẵn mapper hợp lệ kể cả khi khởi tạo thủ công không qua Spring container
        this.traceabilityMapper = traceabilityMapper != null ? traceabilityMapper : new TraceabilityMapper();
    }

    /**
     * Lấy thông tin truy xuất nguồn gốc chi tiết của một lô thu hoạch theo ID.
     *
     * @param userId ID người dùng đang thực hiện yêu cầu
     * @param lotId  ID bản ghi thu hoạch (mã định danh lô thu hoạch)
     * @return {@link LotTraceabilityRespDTO} chứa thông tin truy xuất nguồn gốc và mã truy xuất của lô hàng
     * @throws ResourceNotFoundException nếu không tìm thấy lô thu hoạch theo {@code lotId}
     */
    @Override
    public LotTraceabilityRespDTO getLotTraceability(Integer userId, Integer lotId) {
        // 1. Tìm bản ghi thu hoạch tương ứng với mã lô; báo lỗi 404 nếu không tồn tại
        HarvestRecord record = traceabilityRepository.findById(lotId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lô thu hoạch ID=" + lotId));

        // 2. Xác thực người dùng có quyền truy cập trang trại sở hữu lô thu hoạch này
        if (record.getFarm() != null) {
            accessGuard.requireFarmAccess(userId, record.getFarm().getId());
        }

        // 3. Chuyển đổi dữ liệu bản ghi thu hoạch sang DTO truy xuất nguồn gốc để trả về cho client
        return traceabilityMapper.toResponse(record);
    }
}
