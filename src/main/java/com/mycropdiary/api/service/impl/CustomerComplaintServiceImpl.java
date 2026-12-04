package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.compliance.CreateComplaintReqDTO;
import com.mycropdiary.api.dto.compliance.CustomerComplaintRespDTO;
import com.mycropdiary.api.dto.compliance.RecallProductReqDTO;
import com.mycropdiary.api.dto.compliance.ResolveComplaintReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.compliance.CustomerComplaintLog;
import com.mycropdiary.api.entity.cultivation.HarvestRecord;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.CustomerComplaintMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.compliance.CustomerComplaintLogRepository;
import com.mycropdiary.api.repository.cultivation.HarvestRecordRepository;
import com.mycropdiary.api.service.compliance.CustomerComplaintService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * Service nghiệp vụ cho UC-48: Quản lý tiếp nhận, xử lý khiếu nại khách hàng & Thu hồi sản phẩm
 * (đáp ứng Mục 4.10 VietGAP, quy tắc nghiệp vụ BR-100).
 *
 * <p>Phân quyền thao tác:
 * <ul>
 *     <li>Staff + Owner: Ghi nhận khiếu nại mới và xem danh sách hồ sơ khiếu nại của trang trại.</li>
 *     <li>Chỉ Owner: Giải quyết/cập nhật trạng thái khiếu nại (UC-48.4), phát lệnh thu hồi sản phẩm (UC-48.5) và xóa hồ sơ khiếu nại.</li>
 * </ul>
 */
@Service
@Transactional
public class CustomerComplaintServiceImpl implements CustomerComplaintService {

    /**
     * Tập hợp các phân loại vấn đề khiếu nại hợp lệ:
     * {@code quality_defect} (lỗi chất lượng), {@code chemical_residue_suspect} (nghi ngờ dư lượng hóa chất/thuốc BVTV),
     * {@code packaging_damage} (hư hỏng bao bì), {@code other} (nguyên nhân khác).
     */
    private static final Set<String> VALID_ISSUE_TYPES = Set.of("quality_defect", "chemical_residue_suspect", "packaging_damage", "other");

    /**
     * Tập hợp các mức độ nghiêm trọng của khiếu nại:
     * {@code low} (thấp), {@code medium} (trung bình), {@code critical} (nghiêm trọng/khẩn cấp).
     */
    private static final Set<String> VALID_SEVERITIES = Set.of("low", "medium", "critical");

    /**
     * Tập hợp các trạng thái cho phép chuyển đổi trong luồng xử lý khiếu nại thông thường (UC-48.4):
     * {@code investigating} (đang xác minh/điều tra), {@code resolved} (đã giải quyết xong).
     */
    private static final Set<String> VALID_RESOLVE_STATUSES = Set.of("investigating", "resolved");

    /** Repository truy vấn thông tin trang trại. */
    private final FarmRepository farmRepository;

    /** Repository truy vấn bản ghi lô thu hoạch để liên kết truy xuất nguồn gốc và đối chiếu sản lượng thu hồi. */
    private final HarvestRecordRepository harvestRecordRepository;

    /** Repository lưu trữ và truy vấn hồ sơ khiếu nại khách hàng. */
    private final CustomerComplaintLogRepository complaintRepository;

    /** Tiện ích kiểm tra quyền truy cập trang trại (Owner / Staff). */
    private final FarmAccessGuard accessGuard;

    /** Mapper chuyển đổi giữa entity {@link CustomerComplaintLog} và DTO phản hồi. */
    private final CustomerComplaintMapper mapper;

    /**
     * Khởi tạo {@link CustomerComplaintServiceImpl} với các dependency cần thiết.
     *
     * @param farmRepository          repository trang trại
     * @param harvestRecordRepository repository lô thu hoạch
     * @param complaintRepository     repository hồ sơ khiếu nại khách hàng
     * @param accessGuard             bộ kiểm tra quyền truy cập trang trại
     * @param mapper                  mapper chuyển đổi entity sang DTO
     */
    public CustomerComplaintServiceImpl(FarmRepository farmRepository,
                                        HarvestRecordRepository harvestRecordRepository,
                                        CustomerComplaintLogRepository complaintRepository,
                                        FarmAccessGuard accessGuard,
                                        CustomerComplaintMapper mapper) {
        this.farmRepository = farmRepository;
        this.harvestRecordRepository = harvestRecordRepository;
        this.complaintRepository = complaintRepository;
        this.accessGuard = accessGuard;
        this.mapper = mapper;
    }

    /**
     * Lấy danh sách toàn bộ hồ sơ khiếu nại khách hàng của một trang trại
     * (sắp xếp theo ngày tiếp nhận mới nhất).
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại cần xem danh sách khiếu nại
     * @return danh sách DTO hồ sơ khiếu nại
     */
    @Override
    @Transactional(readOnly = true)
    public List<CustomerComplaintRespDTO> getComplaints(Integer currentUserId, Integer farmId) {
        // Kiểm tra quyền truy cập trang trại (Owner hoặc Staff)
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Truy vấn hồ sơ khiếu nại theo ngày tiếp nhận giảm dần, sau đó theo ID giảm dần
        return complaintRepository.findByFarmIdOrderByReceivedDateDescIdDesc(farmId)
                .stream()
                .map(mapper::toResponse)
                .toList();
    }

    /**
     * Tiếp nhận và ghi nhận mới một hồ sơ khiếu nại từ khách hàng.
     * Hỗ trợ liên kết trực tiếp với lô thu hoạch để phục vụ truy xuất nguồn gốc và thu hồi nếu cần.
     *
     * @param currentUserId ID người dùng hiện tại (Staff hoặc Owner)
     * @param farmId        ID trang trại tiếp nhận khiếu nại
     * @param request       dữ liệu chi tiết khiếu nại khách hàng
     * @return DTO hồ sơ khiếu nại sau khi lưu thành công
     */
    @Override
    public CustomerComplaintRespDTO createComplaint(Integer currentUserId, Integer farmId, CreateComplaintReqDTO request) {
        // Staff + Owner đều có quyền tiếp nhận và ghi nhận khiếu nại mới
        accessGuard.requireFarmAccess(currentUserId, farmId);
        // Xác nhận trang trại tồn tại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID=" + farmId));

        // Kiểm tra phân loại vấn đề khiếu nại hợp lệ
        String issueType = request.issueType().trim().toLowerCase();
        if (!VALID_ISSUE_TYPES.contains(issueType)) {
            throw new BadRequestException("Phân loại vấn đề khiếu nại không hợp lệ.");
        }
        // Kiểm tra mức độ nghiêm trọng hợp lệ
        String severity = request.severity().trim().toLowerCase();
        if (!VALID_SEVERITIES.contains(severity)) {
            throw new BadRequestException("Mức độ nghiêm trọng không hợp lệ (chấp nhận: low, medium, critical).");
        }

        // Xử lý liên kết lô thu hoạch (nếu người dùng chọn lô thu hoạch liên quan)
        HarvestRecord harvestRecord = null;
        String resolvedLotCode = request.lotCode() != null && !request.lotCode().isBlank() ? request.lotCode().trim() : null;

        if (request.harvestRecordId() != null) {
            // Tìm bản ghi lô thu hoạch trong CSDL
            harvestRecord = harvestRecordRepository.findById(request.harvestRecordId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lô thu hoạch ID=" + request.harvestRecordId()));
            // Xác định farmId của lô thu hoạch (ưu tiên trực tiếp từ harvestRecord, fallback qua cropSeason)
            Integer hrFarmId = harvestRecord.getFarm() != null ? harvestRecord.getFarm().getId()
                    : (harvestRecord.getCropSeason() != null && harvestRecord.getCropSeason().getFarm() != null
                    ? harvestRecord.getCropSeason().getFarm().getId() : null);
            // Ngăn chặn liên kết chéo lô thu hoạch của trang trại khác
            if (!farmId.equals(hrFarmId)) {
                throw new BusinessRuleException("Lô thu hoạch được chọn không thuộc trang trại hiện tại.");
            }
            // Nếu client không tự nhập mã lô, tự động điền mã lô từ bản ghi thu hoạch
            if (resolvedLotCode == null) {
                resolvedLotCode = harvestRecord.getHarvestLotCode();
            }
        }

        // Khởi tạo hồ sơ khiếu nại mới với trạng thái ban đầu là "received" và chưa yêu cầu thu hồi
        CustomerComplaintLog log = new CustomerComplaintLog();
        log.setFarm(farm);
        log.setHarvestRecord(harvestRecord);
        log.setLotCode(resolvedLotCode);
        log.setCustomerName(request.customerName().trim());
        log.setCustomerPhone(request.customerPhone() != null ? request.customerPhone().trim() : null);
        log.setReceivedDate(request.receivedDate());
        log.setIssueType(issueType);
        log.setIssueDescription(request.issueDescription().trim());
        log.setSeverity(severity);
        log.setStatus("received");
        log.setIsRecallRequired(false);

        // Lưu hồ sơ khiếu nại và trả về DTO
        return mapper.toResponse(complaintRepository.save(log));
    }

    /**
     * Cập nhật tiến độ điều tra hoặc phương án giải quyết khiếu nại khách hàng (UC-48.4, chỉ Owner).
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param complaintId   ID hồ sơ khiếu nại cần xử lý
     * @param request       trạng thái mới ({@code investigating} hoặc {@code resolved}) và ghi chú xử lý
     * @return DTO hồ sơ khiếu nại sau khi cập nhật
     */
    @Override
    public CustomerComplaintRespDTO resolveComplaint(Integer currentUserId, Integer complaintId, ResolveComplaintReqDTO request) {
        // UC-48.4: Chỉ Owner được giải quyết / cập nhật phương án xử lý khiếu nại
        CustomerComplaintLog log = complaintRepository.findById(complaintId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hồ sơ khiếu nại ID=" + complaintId));
        accessGuard.requireFarmOwner(currentUserId, log.getFarm().getId());

        // Xác thực trạng thái xử lý đích nằm trong tập cho phép
        String nextStatus = request.status().trim().toLowerCase();
        if (!VALID_RESOLVE_STATUSES.contains(nextStatus)) {
            throw new BadRequestException("Trạng thái xử lý không hợp lệ (chấp nhận: investigating, resolved).");
        }

        // Cập nhật trạng thái và nội dung phương án khắc phục/giải quyết
        log.setStatus(nextStatus);
        log.setResolutionNotes(request.resolutionNotes().trim());
        return mapper.toResponse(complaintRepository.save(log));
    }

    /**
     * Ghi nhận lệnh thu hồi sản phẩm đối với một hồ sơ khiếu nại nghiêm trọng (UC-48.5, chỉ Owner).
     * Áp dụng quy tắc BR-100 để đảm bảo sản lượng thu hồi không vượt quá sản lượng thực tế của lô thu hoạch liên kết.
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param complaintId   ID hồ sơ khiếu nại cần phát lệnh thu hồi
     * @param request       thông tin số lượng thu hồi và biên bản/ghi chú xử lý thu hồi
     * @return DTO hồ sơ khiếu nại sau khi cập nhật trạng thái {@code recalled}
     */
    @Override
    public CustomerComplaintRespDTO recordProductRecall(Integer currentUserId, Integer complaintId, RecallProductReqDTO request) {
        // UC-48.5: Chỉ Owner được phát lệnh thu hồi sản phẩm (BR-100)
        CustomerComplaintLog log = complaintRepository.findById(complaintId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hồ sơ khiếu nại ID=" + complaintId));
        accessGuard.requireFarmOwner(currentUserId, log.getFarm().getId());

        // BR-100: Đối chiếu số lượng thu hồi không được vượt quá tổng sản lượng của lô thu hoạch liên kết
        HarvestRecord hr = log.getHarvestRecord();
        if (hr != null && hr.getQuantity() != null && request.recalledQuantity().compareTo(hr.getQuantity()) > 0) {
            throw new BusinessRuleException(
                    "Số lượng thu hồi (" + request.recalledQuantity() + ") không được vượt quá sản lượng thu hoạch của lô "
                            + hr.getHarvestLotCode() + " (" + hr.getQuantity() + " " + hr.getUnit() + ") theo quy tắc BR-100.");
        }

        // Đánh dấu bắt buộc thu hồi, ghi nhận sản lượng thu hồi, chuyển trạng thái sang "recalled" và lưu ghi chú xử lý
        log.setIsRecallRequired(true);
        log.setRecalledQuantity(request.recalledQuantity());
        log.setStatus("recalled");
        log.setResolutionNotes(request.resolutionNotes().trim());

        return mapper.toResponse(complaintRepository.save(log));
    }

    /**
     * Xóa một hồ sơ khiếu nại khách hàng khỏi hệ thống (chỉ Owner được phép thực hiện).
     *
     * @param currentUserId ID người dùng hiện tại (phải là Owner)
     * @param complaintId   ID hồ sơ khiếu nại cần xóa
     */
    @Override
    public void deleteComplaint(Integer currentUserId, Integer complaintId) {
        // Tìm hồ sơ khiếu nại và xác thực quyền Owner trên trang trại chủ quản
        CustomerComplaintLog log = complaintRepository.findById(complaintId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hồ sơ khiếu nại ID=" + complaintId));
        accessGuard.requireFarmOwner(currentUserId, log.getFarm().getId());
        // Thực hiện xóa hồ sơ khỏi CSDL
        complaintRepository.delete(log);
    }
}
