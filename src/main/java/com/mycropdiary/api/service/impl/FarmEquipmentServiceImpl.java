package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.compliance.EquipmentMaintenanceReqDTO;
import com.mycropdiary.api.dto.compliance.EquipmentMaintenanceRespDTO;
import com.mycropdiary.api.dto.compliance.FarmEquipmentReqDTO;
import com.mycropdiary.api.dto.compliance.FarmEquipmentRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.compliance.EquipmentMaintenanceLog;
import com.mycropdiary.api.entity.compliance.FarmEquipment;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.FarmEquipmentMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.compliance.EquipmentMaintenanceLogRepository;
import com.mycropdiary.api.repository.compliance.FarmEquipmentRepository;
import com.mycropdiary.api.service.compliance.FarmEquipmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * Service nghiệp vụ cho UC-46: Quản lý trang thiết bị nông nghiệp & Nhật ký vệ sinh/bảo trì/hiệu chuẩn
 * (đáp ứng tiêu chí VietGAP {@code VG-CS-03}, Mục 4.9 VietGAP, BR-99).
 *
 * <p>Phân quyền thao tác:
 * <ul>
 *     <li>Chủ trang trại (Owner): Tạo, cập nhật, xóa danh mục thiết bị và xóa nhật ký bảo trì.</li>
 *     <li>Chủ trang trại & Nhân viên (Owner + Staff): Xem danh mục thiết bị, xem và ghi nhận nhật ký vệ sinh/bảo trì/hiệu chuẩn.</li>
 * </ul>
 * Ngoài ra, áp dụng quy tắc BR-20: thiết bị đã có nhật ký bảo trì tham chiếu sẽ được chuyển trạng thái {@code INACTIVE} thay vì xóa cứng.
 */
@Service
@Transactional
public class FarmEquipmentServiceImpl implements FarmEquipmentService {

    /**
     * Tập hợp các loại hoạt động hợp lệ trên thiết bị theo tiêu chí VG-CS-03:
     * {@code rinse_cleaning} (vệ sinh/súc rửa), {@code maintenance_repair} (bảo trì/sửa chữa),
     * {@code calibration} (hiệu chuẩn bình phun, cân, thiết bị đo).
     */
    private static final Set<String> VALID_ACTION_TYPES = Set.of("rinse_cleaning", "maintenance_repair", "calibration");

    /**
     * Tập hợp các phương pháp xử lý nước rửa thiết bị (như bình phun thuốc BVTV) hợp lệ theo VietGAP:
     * {@code holding_tank} (bể chứa), {@code diluted_field} (pha loãng phun lại trên ruộng),
     * {@code special_pit} (hố xử lý chuyên dụng).
     */
    private static final Set<String> VALID_RINSE_HANDLING = Set.of("holding_tank", "diluted_field", "special_pit");

    /** Repository truy vấn thông tin trang trại. */
    private final FarmRepository farmRepository;

    /** Repository quản lý danh mục trang thiết bị của trang trại. */
    private final FarmEquipmentRepository equipmentRepository;

    /** Repository lưu trữ và truy vấn nhật ký vệ sinh/bảo trì/hiệu chuẩn thiết bị. */
    private final EquipmentMaintenanceLogRepository maintenanceLogRepository;

    /** Tiện ích kiểm tra quyền truy cập trang trại (Owner / Staff). */
    private final FarmAccessGuard accessGuard;

    /** Mapper chuyển đổi giữa entity thiết bị/nhật ký bảo trì và DTO phản hồi. */
    private final FarmEquipmentMapper mapper;

    /**
     * Khởi tạo {@link FarmEquipmentServiceImpl} với các dependency cần thiết.
     *
     * @param farmRepository           repository trang trại
     * @param equipmentRepository      repository danh mục thiết bị
     * @param maintenanceLogRepository repository nhật ký bảo trì/hiệu chuẩn thiết bị
     * @param accessGuard              bộ kiểm tra quyền truy cập trang trại
     * @param mapper                   mapper chuyển đổi entity sang DTO
     */
    public FarmEquipmentServiceImpl(FarmRepository farmRepository,
                                    FarmEquipmentRepository equipmentRepository,
                                    EquipmentMaintenanceLogRepository maintenanceLogRepository,
                                    FarmAccessGuard accessGuard,
                                    FarmEquipmentMapper mapper) {
        this.farmRepository = farmRepository;
        this.equipmentRepository = equipmentRepository;
        this.maintenanceLogRepository = maintenanceLogRepository;
        this.accessGuard = accessGuard;
        this.mapper = mapper;
    }

    /**
     * Lấy danh sách toàn bộ trang thiết bị của một trang trại (sắp xếp mới nhất trước).
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại cần truy vấn
     * @return danh sách DTO thông tin trang thiết bị
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmEquipmentRespDTO> getEquipments(Integer currentUserId, Integer farmId) {
        // Kiểm tra người dùng hiện tại có quyền truy cập trang trại (Owner hoặc Staff)
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Truy vấn danh sách thiết bị theo thời gian tạo giảm dần và ánh xạ sang DTO
        return equipmentRepository.findByFarmIdOrderByCreatedAtDesc(farmId)
                .stream()
                .map(mapper::toEquipmentResponse)
                .toList();
    }

    /**
     * Tạo mới một trang thiết bị trong danh mục của trang trại (chỉ Owner được phép thực hiện).
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param farmId        ID trang trại sở hữu thiết bị
     * @param request       dữ liệu yêu cầu tạo mới thiết bị
     * @return DTO thiết bị sau khi lưu thành công
     */
    @Override
    public FarmEquipmentRespDTO createEquipment(Integer currentUserId, Integer farmId, FarmEquipmentReqDTO request) {
        // UC-46: Chỉ chủ trang trại (Owner) mới được phép thêm/sửa/xóa danh mục thiết bị
        accessGuard.requireFarmOwner(currentUserId, farmId);
        // Tải thông tin trang trại; báo lỗi 404 nếu không tồn tại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID=" + farmId));

        // Chuẩn hóa mã thiết bị và kiểm tra tính duy nhất trong phạm vi trang trại (không phân biệt hoa/thường)
        String code = request.equipmentCode().trim();
        if (equipmentRepository.existsByFarmIdAndEquipmentCodeIgnoreCase(farmId, code)) {
            throw new ResourceConflictException("Mã thiết bị '" + code + "' đã tồn tại trong trang trại này.");
        }

        // Khởi tạo entity thiết bị và gán các trường dữ liệu đã chuẩn hóa
        FarmEquipment equipment = new FarmEquipment();
        equipment.setFarm(farm);
        equipment.setEquipmentCode(code);
        equipment.setEquipmentName(request.equipmentName().trim());
        equipment.setEquipmentType(request.equipmentType().trim());
        // Mặc định trạng thái là ACTIVE nếu client không truyền hoặc truyền chuỗi rỗng
        equipment.setStatus(request.status() != null && !request.status().isBlank() ? request.status().trim().toUpperCase() : "ACTIVE");
        equipment.setNotes(request.notes());

        // Lưu thiết bị vào CSDL và trả về DTO phản hồi
        return mapper.toEquipmentResponse(equipmentRepository.save(equipment));
    }

    /**
     * Cập nhật thông tin một trang thiết bị đã có (chỉ Owner được phép thực hiện).
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param equipmentId   ID thiết bị cần cập nhật
     * @param request       dữ liệu cập nhật thiết bị
     * @return DTO thiết bị sau khi cập nhật
     */
    @Override
    public FarmEquipmentRespDTO updateEquipment(Integer currentUserId, Integer equipmentId, FarmEquipmentReqDTO request) {
        // Tìm thiết bị cần cập nhật; báo lỗi 404 nếu không tồn tại
        FarmEquipment equipment = equipmentRepository.findById(equipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thiết bị ID=" + equipmentId));
        // Xác định trang trại chủ quản và kiểm tra quyền Owner
        Integer farmId = equipment.getFarm().getId();
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Kiểm tra trùng mã thiết bị với các thiết bị khác trong cùng trang trại
        String code = request.equipmentCode().trim();
        if (equipmentRepository.existsByFarmIdAndEquipmentCodeIgnoreCaseAndIdNot(farmId, code, equipmentId)) {
            throw new ResourceConflictException("Mã thiết bị '" + code + "' đã tồn tại trong trang trại này.");
        }

        // Cập nhật các thuộc tính của thiết bị
        equipment.setEquipmentCode(code);
        equipment.setEquipmentName(request.equipmentName().trim());
        equipment.setEquipmentType(request.equipmentType().trim());
        // Chỉ ghi đè trạng thái khi người dùng có truyền giá trị hợp lệ
        if (request.status() != null && !request.status().isBlank()) {
            equipment.setStatus(request.status().trim().toUpperCase());
        }
        equipment.setNotes(request.notes());

        // Lưu thay đổi và trả về DTO
        return mapper.toEquipmentResponse(equipmentRepository.save(equipment));
    }

    /**
     * Xóa hoặc ngừng kích hoạt một trang thiết bị (chỉ Owner được phép thực hiện).
     * <p>Nếu thiết bị đã có nhật ký bảo trì/hiệu chuẩn liên kết, áp dụng BR-20 để chuyển sang {@code INACTIVE}
     * nhằm bảo toàn hồ sơ truy xuất VietGAP thay vì xóa cứng khỏi CSDL.
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param equipmentId   ID thiết bị cần xóa
     */
    @Override
    public void deleteEquipment(Integer currentUserId, Integer equipmentId) {
        // Tìm thiết bị và kiểm tra quyền Owner trên trang trại chứa thiết bị đó
        FarmEquipment equipment = equipmentRepository.findById(equipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thiết bị ID=" + equipmentId));
        accessGuard.requireFarmOwner(currentUserId, equipment.getFarm().getId());

        // Kiểm tra xem thiết bị đã phát sinh nhật ký bảo trì/hiệu chuẩn nào chưa
        if (maintenanceLogRepository.existsByEquipmentId(equipmentId)) {
            // BR-20: Dữ liệu danh mục đã được tham chiếu chỉ chuyển sang INACTIVE (xóa mềm), không xóa cứng
            equipment.setStatus("INACTIVE");
            equipmentRepository.save(equipment);
            return;
        }
        // Trường hợp chưa có nhật ký liên kết -> cho phép xóa cứng khỏi CSDL
        equipmentRepository.delete(equipment);
    }

    /**
     * Lấy danh sách nhật ký vệ sinh, bảo trì và hiệu chuẩn thiết bị của trang trại
     * (phục vụ kiểm tra tiêu chí VG-CS-03).
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại cần xem nhật ký
     * @return danh sách DTO nhật ký bảo trì, sắp xếp theo ngày thực hiện mới nhất
     */
    @Override
    @Transactional(readOnly = true)
    public List<EquipmentMaintenanceRespDTO> getMaintenanceLogs(Integer currentUserId, Integer farmId) {
        // Yêu cầu quyền truy cập trang trại (Owner hoặc Staff)
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Lấy lịch sử bảo trì/hiệu chuẩn theo ngày thực hiện giảm dần, sau đó theo ID giảm dần
        return maintenanceLogRepository.findByFarmIdOrderByActionDateDescIdDesc(farmId)
                .stream()
                .map(mapper::toMaintenanceResponse)
                .toList();
    }

    /**
     * Ghi nhận một bản ghi nhật ký vệ sinh, bảo trì hoặc hiệu chuẩn thiết bị nông nghiệp (tiêu chí VG-CS-03).
     * Hỗ trợ liên kết với thiết bị trong danh mục hoặc nhập tay tên/mã thiết bị phát sinh ngoài danh mục.
     *
     * @param currentUserId ID người dùng hiện tại (Owner hoặc Staff)
     * @param farmId        ID trang trại ghi nhận nhật ký
     * @param request       dữ liệu chi tiết hoạt động bảo trì/vệ sinh/hiệu chuẩn
     * @return DTO nhật ký bảo trì sau khi lưu thành công
     */
    @Override
    public EquipmentMaintenanceRespDTO recordMaintenanceLog(Integer currentUserId, Integer farmId, EquipmentMaintenanceReqDTO request) {
        // UC-46: Cả Staff và Owner đều có quyền ghi nhận vệ sinh/bảo dưỡng/hiệu chuẩn thiết bị
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Xác thực trang trại tồn tại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID=" + farmId));

        // Kiểm tra loại hoạt động bảo trì/hiệu chuẩn nằm trong danh sách hợp lệ (VG-CS-03)
        String actionType = request.actionType().trim().toLowerCase();
        if (!VALID_ACTION_TYPES.contains(actionType)) {
            throw new BadRequestException("Loại hoạt động thiết bị không hợp lệ (chấp nhận: rinse_cleaning, maintenance_repair, calibration).");
        }
        // Kiểm tra phương pháp xử lý nước rửa thiết bị hợp lệ theo yêu cầu bảo vệ môi trường VietGAP
        String rinseHandling = request.rinseWaterHandling().trim().toLowerCase();
        if (!VALID_RINSE_HANDLING.contains(rinseHandling)) {
            throw new BadRequestException("Phương pháp xử lý nước rửa không hợp lệ (chấp nhận: holding_tank, diluted_field, special_pit).");
        }

        // Xử lý thông tin thiết bị: ưu tiên lấy theo equipmentId trong danh mục nếu có
        FarmEquipment equipment = null;
        String resolvedName = request.equipmentName() != null ? request.equipmentName().trim() : "";
        String resolvedCode = request.equipmentCode() != null ? request.equipmentCode().trim() : null;

        if (request.equipmentId() != null) {
            // Tải thiết bị từ danh mục và xác nhận thiết bị thuộc đúng trang trại hiện tại
            equipment = equipmentRepository.findById(request.equipmentId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thiết bị ID=" + request.equipmentId()));
            if (!equipment.getFarm().getId().equals(farmId)) {
                throw new BusinessRuleException("Thiết bị không thuộc trang trại hiện tại.");
            }
            // Đồng bộ snapshot tên và mã thiết bị từ danh mục để giữ lịch sử chính xác
            resolvedName = equipment.getEquipmentName();
            resolvedCode = equipment.getEquipmentCode();
        } else if (resolvedName.isBlank()) {
            // Nếu không chọn từ danh mục thì bắt buộc người dùng phải nhập tên thiết bị
            throw new BadRequestException("Vui lòng chọn thiết bị từ danh mục hoặc nhập tên thiết bị.");
        }

        // Tạo bản ghi nhật ký bảo trì/hiệu chuẩn mới và gán đầy đủ thông tin
        EquipmentMaintenanceLog log = new EquipmentMaintenanceLog();
        log.setFarm(farm);
        log.setEquipment(equipment);
        log.setEquipmentName(resolvedName);
        log.setEquipmentCode(resolvedCode);
        log.setActionType(actionType);
        log.setActionDate(request.actionDate());
        log.setPerformerName(request.performerName().trim());
        log.setRinseWaterHandling(rinseHandling);
        // Mặc định đánh dấu thiết bị an toàn để sử dụng nếu không chỉ định rõ
        log.setIsSafeForUse(request.isSafeForUse() != null ? request.isSafeForUse() : true);
        log.setNotes(request.notes());

        // Lưu nhật ký vào CSDL và trả về DTO phản hồi
        return mapper.toMaintenanceResponse(maintenanceLogRepository.save(log));
    }

    /**
     * Xóa một bản ghi nhật ký bảo trì/hiệu chuẩn thiết bị (chỉ Owner được phép thực hiện).
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param maintenanceId ID bản ghi nhật ký bảo trì cần xóa
     */
    @Override
    public void deleteMaintenanceLog(Integer currentUserId, Integer maintenanceId) {
        // Tìm bản ghi nhật ký bảo trì; báo lỗi 404 nếu không tồn tại
        EquipmentMaintenanceLog log = maintenanceLogRepository.findById(maintenanceId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nhật ký bảo dưỡng ID=" + maintenanceId));
        // Chỉ chủ trang trại mới được phép xóa nhật ký bảo trì đã ghi nhận
        accessGuard.requireFarmOwner(currentUserId, log.getFarm().getId());
        maintenanceLogRepository.delete(log);
    }
}
