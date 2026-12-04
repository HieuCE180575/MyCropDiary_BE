package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.compliance.HazardousWasteReqDTO;
import com.mycropdiary.api.dto.compliance.HazardousWasteRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.compliance.HazardousWasteLog;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.HazardousWasteMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.compliance.HazardousWasteLogRepository;
import com.mycropdiary.api.service.compliance.HazardousWasteService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * Service nghiệp vụ cho UC-47: Quản lý nhật ký thu gom & xử lý bao bì thuốc BVTV, rác thải nguy hại
 * (đáp ứng tiêu chí VietGAP {@code VG-TV-04}, Mục 4.8 VietGAP, quy tắc nghiệp vụ BR-98).
 *
 * <p>Cả nhân viên (Staff) và chủ trang trại (Owner) có quyền truy cập trang trại đều có thể
 * xem, ghi nhận, cập nhật và xóa nhật ký thu gom rác thải nguy hại.
 */
@Service
@Transactional
public class HazardousWasteServiceImpl implements HazardousWasteService {

    /**
     * Tập hợp các loại rác thải nguy hại hợp lệ theo tiêu chí VG-TV-04:
     * {@code pesticide_bottle} (vỏ chai/bao bì thuốc BVTV), {@code fertilizer_pack} (bao bì phân bón),
     * {@code medical} (rác thải y tế/thú y), {@code other} (rác thải nguy hại khác).
     */
    private static final Set<String> VALID_WASTE_TYPES = Set.of("pesticide_bottle", "fertilizer_pack", "medical", "other");

    /**
     * Tập hợp các phương pháp xử lý rác thải nguy hại hợp lệ:
     * {@code transfer_contractor} (bàn giao đơn vị có chức năng thu gom/xử lý),
     * {@code incinerate_farm} (tiêu hủy đúng quy định tại trang trại),
     * {@code store_holding} (lưu giữ tạm thời tại bể/kho chứa chuyên dụng).
     */
    private static final Set<String> VALID_DISPOSAL_METHODS = Set.of("transfer_contractor", "incinerate_farm", "store_holding");

    /** Repository truy vấn thông tin trang trại. */
    private final FarmRepository farmRepository;

    /** Repository lưu trữ và truy vấn nhật ký rác thải nguy hại. */
    private final HazardousWasteLogRepository wasteLogRepository;

    /** Tiện ích kiểm tra quyền truy cập trang trại của người dùng. */
    private final FarmAccessGuard accessGuard;

    /** Mapper chuyển đổi giữa entity {@link HazardousWasteLog} và DTO phản hồi. */
    private final HazardousWasteMapper mapper;

    /**
     * Khởi tạo {@link HazardousWasteServiceImpl} với các dependency cần thiết.
     *
     * @param farmRepository     repository trang trại
     * @param wasteLogRepository repository nhật ký rác thải nguy hại
     * @param accessGuard        bộ kiểm tra quyền truy cập trang trại
     * @param mapper             mapper chuyển đổi entity sang DTO
     */
    public HazardousWasteServiceImpl(FarmRepository farmRepository,
                                     HazardousWasteLogRepository wasteLogRepository,
                                     FarmAccessGuard accessGuard,
                                     HazardousWasteMapper mapper) {
        this.farmRepository = farmRepository;
        this.wasteLogRepository = wasteLogRepository;
        this.accessGuard = accessGuard;
        this.mapper = mapper;
    }

    /**
     * Lấy danh sách toàn bộ nhật ký thu gom và xử lý rác thải nguy hại của trang trại
     * (sắp xếp theo ngày thu gom mới nhất).
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại cần truy vấn
     * @return danh sách DTO nhật ký rác thải nguy hại
     */
    @Override
    @Transactional(readOnly = true)
    public List<HazardousWasteRespDTO> getWasteLogs(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập trang trại (Owner hoặc Staff)
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Truy vấn danh sách nhật ký theo ngày thu gom giảm dần, sau đó theo ID giảm dần
        return wasteLogRepository.findByFarmIdOrderByCollectionDateDescIdDesc(farmId)
                .stream()
                .map(mapper::toResponse)
                .toList();
    }

    /**
     * Ghi nhận mới một bản ghi thu gom/xử lý bao bì thuốc BVTV hoặc rác thải nguy hại (VG-TV-04).
     *
     * @param currentUserId ID người dùng hiện tại (Owner hoặc Staff)
     * @param farmId        ID trang trại ghi nhận nhật ký
     * @param request       dữ liệu chi tiết đợt thu gom và phương pháp xử lý
     * @return DTO nhật ký rác thải sau khi lưu thành công
     */
    @Override
    public HazardousWasteRespDTO createWasteLog(Integer currentUserId, Integer farmId, HazardousWasteReqDTO request) {
        // Xác thực quyền truy cập trang trại và sự tồn tại của trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID=" + farmId));

        // Kiểm tra hợp lệ loại rác thải, phương pháp xử lý và quy tắc BR-98
        validateRequest(request);

        // Khởi tạo bản ghi nhật ký mới, gán trang trại và đổ dữ liệu từ request
        HazardousWasteLog log = new HazardousWasteLog();
        log.setFarm(farm);
        applyFields(log, request);
        // Lưu vào CSDL và ánh xạ sang DTO phản hồi
        return mapper.toResponse(wasteLogRepository.save(log));
    }

    /**
     * Cập nhật thông tin một bản ghi nhật ký rác thải nguy hại đã tồn tại.
     *
     * @param currentUserId ID người dùng hiện tại (Owner hoặc Staff)
     * @param wasteLogId    ID bản ghi nhật ký rác thải cần sửa
     * @param request       dữ liệu cập nhật mới
     * @return DTO nhật ký rác thải sau khi cập nhật
     */
    @Override
    public HazardousWasteRespDTO updateWasteLog(Integer currentUserId, Integer wasteLogId, HazardousWasteReqDTO request) {
        // Tìm bản ghi nhật ký cần sửa; báo lỗi 404 nếu không tồn tại
        HazardousWasteLog log = wasteLogRepository.findById(wasteLogId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhật ký rác thải ID=" + wasteLogId));
        // Kiểm tra người dùng có quyền thao tác trên trang trại sở hữu bản ghi này
        accessGuard.requireFarmAccess(currentUserId, log.getFarm().getId());

        // Xác thực dữ liệu đầu vào và quy tắc BR-98 trước khi cập nhật
        validateRequest(request);
        // Ghi đè các trường thông tin đã chuẩn hóa lên entity
        applyFields(log, request);
        return mapper.toResponse(wasteLogRepository.save(log));
    }

    /**
     * Xóa một bản ghi nhật ký rác thải nguy hại khỏi hệ thống.
     *
     * @param currentUserId ID người dùng hiện tại (Owner hoặc Staff)
     * @param wasteLogId    ID bản ghi nhật ký rác thải cần xóa
     */
    @Override
    public void deleteWasteLog(Integer currentUserId, Integer wasteLogId) {
        // Tìm bản ghi nhật ký và kiểm tra quyền truy cập trang trại chủ quản
        HazardousWasteLog log = wasteLogRepository.findById(wasteLogId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhật ký rác thải ID=" + wasteLogId));
        accessGuard.requireFarmAccess(currentUserId, log.getFarm().getId());
        // Thực hiện xóa bản ghi khỏi CSDL
        wasteLogRepository.delete(log);
    }

    /**
     * Kiểm tra tính hợp lệ của dữ liệu nhật ký rác thải nguy hại theo tiêu chí VG-TV-04 và quy tắc BR-98.
     *
     * @param request dữ liệu yêu cầu cần kiểm tra
     */
    private void validateRequest(HazardousWasteReqDTO request) {
        // Kiểm tra loại rác thải có nằm trong danh mục cho phép hay không
        String wasteType = request.wasteType().trim().toLowerCase();
        if (!VALID_WASTE_TYPES.contains(wasteType)) {
            throw new BadRequestException("Loại rác thải không hợp lệ.");
        }
        // Kiểm tra phương pháp xử lý rác thải có hợp lệ hay không
        String disposalMethod = request.disposalMethod().trim().toLowerCase();
        if (!VALID_DISPOSAL_METHODS.contains(disposalMethod)) {
            throw new BadRequestException("Phương pháp xử lý rác thải không hợp lệ.");
        }
        // BR-98 (VG-TV-04): Khi bàn giao cho đơn vị xử lý chuyên trách, bắt buộc phải ghi rõ tên đơn vị và số biên bản bàn giao để phục vụ hậu kiểm VietGAP
        if ("transfer_contractor".equals(disposalMethod)) {
            if (request.contractorName() == null || request.contractorName().isBlank()) {
                throw new BusinessRuleException("Vui lòng nhập tên đơn vị thu gom/xử lý rác thải nguy hại (BR-98).");
            }
            if (request.handoverReceiptNo() == null || request.handoverReceiptNo().isBlank()) {
                throw new BusinessRuleException("Vui lòng nhập số biên bản bàn giao rác thải nguy hại (BR-98).");
            }
        }
    }

    /**
     * Ánh xạ và chuẩn hóa các trường dữ liệu từ {@link HazardousWasteReqDTO} vào entity {@link HazardousWasteLog}.
     *
     * @param log     entity đích cần cập nhật trường dữ liệu
     * @param request DTO chứa dữ liệu đầu vào từ client
     */
    private void applyFields(HazardousWasteLog log, HazardousWasteReqDTO request) {
        // Chuẩn hóa loại rác thải và phương pháp xử lý về chữ thường, loại bỏ khoảng trắng thừa
        log.setWasteType(request.wasteType().trim().toLowerCase());
        log.setQuantity(request.quantity());
        log.setUnit(request.unit().trim());
        log.setCollectionDate(request.collectionDate());
        log.setDisposalMethod(request.disposalMethod().trim().toLowerCase());
        // Lưu null nếu tên đơn vị xử lý hoặc số biên bản bàn giao để trống
        log.setContractorName(request.contractorName() != null && !request.contractorName().isBlank() ? request.contractorName().trim() : null);
        log.setHandoverReceiptNo(request.handoverReceiptNo() != null && !request.handoverReceiptNo().isBlank() ? request.handoverReceiptNo().trim() : null);
        log.setCollectorName(request.collectorName().trim());
        log.setNotes(request.notes());
    }
}
