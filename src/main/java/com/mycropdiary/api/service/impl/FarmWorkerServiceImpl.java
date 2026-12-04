package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.worker.CreateWorkerReqDTO;
import com.mycropdiary.api.dto.worker.UpdateWorkerReqDTO;
import com.mycropdiary.api.dto.worker.FarmWorkerRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.FarmWorker;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.FarmWorkerMapper;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.FarmWorkerRepository;
import com.mycropdiary.api.service.cultivation.FarmWorkerService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Lớp triển khai nghiệp vụ quản lý hồ sơ công nhân lao động ({@link FarmWorker}) trong trang trại.
 * <p>
 * Hỗ trợ quản lý hai nhóm lao động:
 * <ul>
 *     <li>Công nhân có liên kết tài khoản thành viên trang trại ({@link FarmMember}) — quan hệ 1-1.</li>
 *     <li>Công nhân thời vụ/lao động trực tiếp không cần tài khoản đăng nhập hệ thống (chỉ lưu họ tên, SĐT, mã công nhân).</li>
 * </ul>
 */
@Service
@Transactional
public class FarmWorkerServiceImpl implements FarmWorkerService {

    /** Repository thao tác với bảng hồ sơ công nhân (FarmWorker). */
    private final FarmWorkerRepository farmWorkerRepository;
    /** Repository tra cứu thành viên trang trại khi liên kết hồ sơ công nhân với tài khoản có sẵn. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập của người dùng trên trang trại. */
    private final FarmAccessGuard accessGuard;
    /** Mapper chuyển đổi giữa entity {@link FarmWorker} và {@link FarmWorkerRespDTO}. */
    private final FarmWorkerMapper farmWorkerMapper = new FarmWorkerMapper();

    /**
     * Repository trang trại (tùy chọn), dùng để tải entity {@link Farm} khi tạo công nhân
     * không liên kết với {@link FarmMember}.
     */
    @Autowired(required = false)
    private FarmRepository farmRepository;

    /**
     * Khởi tạo service quản lý công nhân với các dependency cốt lõi.
     */
    public FarmWorkerServiceImpl(FarmWorkerRepository farmWorkerRepository,
                                 FarmMemberRepository farmMemberRepository,
                                 FarmAccessGuard accessGuard) {
        this.farmWorkerRepository = farmWorkerRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Lấy danh sách hồ sơ công nhân của một trang trại, có hỗ trợ lọc theo trạng thái làm việc và từ khóa.
     *
     * @param userId  ID người dùng đang đăng nhập
     * @param farmId  ID trang trại
     * @param status  trạng thái làm việc cần lọc (tùy chọn, ví dụ: active, inactive)
     * @param keyword từ khóa tìm theo họ tên, mã công nhân hoặc chức danh (tùy chọn)
     * @return danh sách DTO hồ sơ công nhân
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmWorkerRespDTO> getWorkersByFarm(Integer userId, Integer farmId, String status, String keyword) {
        // Bước 1: Kiểm tra quyền truy cập trang trại và tải toàn bộ công nhân của trang trại
        accessGuard.requireFarmAccess(userId, farmId);
        List<FarmWorker> workers = farmWorkerRepository.findByFarmId(farmId);

        // Bước 2: Lọc theo trạng thái làm việc (không phân biệt hoa/thường) nếu người dùng có chọn
        if (status != null && !status.isBlank()) {
            String s = status.trim().toLowerCase();
            workers = workers.stream()
                    .filter(w -> w.getEmploymentStatus() != null && w.getEmploymentStatus().equalsIgnoreCase(s))
                    .toList();
        }

        // Bước 3: Lọc theo từ khóa trên 3 trường: họ tên, mã công nhân và chức danh công việc
        if (keyword != null && !keyword.isBlank()) {
            String q = keyword.trim().toLowerCase();
            workers = workers.stream()
                    .filter(w -> (w.getFullName() != null && w.getFullName().toLowerCase().contains(q))
                            || (w.getWorkerCode() != null && w.getWorkerCode().toLowerCase().contains(q))
                            || (w.getJobTitle() != null && w.getJobTitle().toLowerCase().contains(q)))
                    .toList();
        }

        return farmWorkerMapper.toResponseList(workers);
    }

    /**
     * Xem chi tiết một hồ sơ công nhân theo ID trong phạm vi trang trại.
     *
     * @param userId   ID người dùng đang đăng nhập
     * @param farmId   ID trang trại
     * @param workerId ID hồ sơ công nhân
     * @return DTO chi tiết công nhân
     */
    @Override
    @Transactional(readOnly = true)
    public FarmWorkerRespDTO getWorkerById(Integer userId, Integer farmId, Integer workerId) {
        accessGuard.requireFarmAccess(userId, farmId);
        // Truy vấn kết hợp workerId và farmId để ngăn truy cập chéo dữ liệu giữa các trang trại
        FarmWorker worker = farmWorkerRepository.findByIdAndFarmMemberFarmId(workerId, farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ công nhân ID=" + workerId + " không tồn tại."));
        return farmWorkerMapper.toResponse(worker);
    }

    /**
     * Tạo mới hồ sơ công nhân cho trang trại (hỗ trợ gắn với thành viên có sẵn hoặc tạo công nhân ngoài hệ thống).
     *
     * @param userId ID người dùng thực hiện tạo
     * @param farmId ID trang trại
     * @param req    dữ liệu khởi tạo hồ sơ công nhân
     * @return DTO hồ sơ công nhân vừa tạo
     */
    @Override
    public FarmWorkerRespDTO createWorker(Integer userId, Integer farmId, CreateWorkerReqDTO req) {
        // Bước 1: Kiểm tra quyền truy cập trang trại
        accessGuard.requireFarmAccess(userId, farmId);

        // Bước 2: Xác định nguồn thông tin thành viên (member) và trang trại (farm) theo 2 chế độ
        FarmMember member = null;
        Farm farm = null;
        if (req.farmMemberId() != null && req.farmMemberId() > 0) {
            // Chế độ 1: Liên kết với tài khoản thành viên trang trại có sẵn
            member = farmMemberRepository.findById(req.farmMemberId())
                    .orElseThrow(() -> new ResourceNotFoundException("Thành viên trang trại ID=" + req.farmMemberId() + " không tồn tại."));

            // Đảm bảo thành viên thuộc đúng trang trại hiện tại
            if (!member.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Thành viên không thuộc trang trại này.");
            }

            // Ràng buộc 1-1: mỗi thành viên trang trại chỉ có tối đa một hồ sơ công nhân
            if (farmWorkerRepository.findByFarmMemberId(req.farmMemberId()).isPresent()) {
                throw new BadRequestException("Thành viên này đã có hồ sơ công nhân lao động.");
            }
            farm = member.getFarm();
        } else {
            // Chế độ 2: Công nhân thời vụ/không có tài khoản -> bắt buộc phải nhập họ tên
            if (req.fullName() == null || req.fullName().isBlank()) {
                throw new BadRequestException("Vui lòng nhập họ tên công nhân hoặc chọn thành viên trang trại.");
            }
            if (farmRepository != null) {
                farm = farmRepository.findById(farmId)
                        .orElseThrow(() -> new ResourceNotFoundException("Trang trại ID=" + farmId + " không tồn tại."));
            }
        }

        // Bước 3: Kiểm tra tính duy nhất của mã công nhân (workerCode) trong phạm vi trang trại
        String code = req.workerCode().trim();
        if (farmWorkerRepository.existsByFarmMemberFarmIdAndWorkerCodeIgnoreCase(farmId, code)) {
            throw new BadRequestException("Mã công nhân '" + code + "' đã tồn tại trong trang trại.");
        }

        // Bước 4: Tự động kế thừa họ tên và số điện thoại từ tài khoản User của thành viên nếu request không ghi đè
        String resolvedFullName = (req.fullName() != null && !req.fullName().isBlank())
                ? req.fullName().trim()
                : (member != null && member.getUser() != null ? member.getUser().getFullName() : null);
        String resolvedPhone = (req.phoneNumber() != null && !req.phoneNumber().isBlank())
                ? req.phoneNumber().trim()
                : (member != null && member.getUser() != null ? member.getUser().getPhone() : null);

        // Bước 5: Khởi tạo entity FarmWorker (mặc định trạng thái "active" nếu không truyền) và lưu DB
        FarmWorker worker = new FarmWorker(
                farm,
                member,
                resolvedFullName,
                resolvedPhone,
                code,
                req.jobTitle() != null ? req.jobTitle().trim() : null,
                req.employmentStatus() != null ? req.employmentStatus().trim() : "active",
                req.hiredAt(),
                req.notes() != null ? req.notes().trim() : null
        );

        FarmWorker saved = farmWorkerRepository.save(worker);
        return farmWorkerMapper.toResponse(saved);
    }

    /**
     * Cập nhật thông tin hồ sơ công nhân trong trang trại.
     *
     * @param userId   ID người dùng thực hiện cập nhật
     * @param farmId   ID trang trại
     * @param workerId ID hồ sơ công nhân cần sửa
     * @param req      dữ liệu cập nhật
     * @return DTO hồ sơ công nhân sau khi lưu
     */
    @Override
    public FarmWorkerRespDTO updateWorker(Integer userId, Integer farmId, Integer workerId, UpdateWorkerReqDTO req) {
        // Bước 1: Kiểm tra quyền truy cập và tìm hồ sơ công nhân thuộc đúng trang trại
        accessGuard.requireFarmAccess(userId, farmId);

        FarmWorker worker = farmWorkerRepository.findByIdAndFarmMemberFarmId(workerId, farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ công nhân ID=" + workerId + " không tồn tại."));

        // Bước 2: Nếu mã công nhân bị thay đổi, kiểm tra mã mới không trùng với công nhân khác trong trang trại
        String code = req.workerCode().trim();
        if (!worker.getWorkerCode().equalsIgnoreCase(code)
                && farmWorkerRepository.existsByFarmMemberFarmIdAndWorkerCodeIgnoreCase(farmId, code)) {
            throw new BadRequestException("Mã công nhân '" + code + "' đã tồn tại trong trang trại.");
        }

        // Bước 3: Cập nhật các trường thông tin hồ sơ
        if (req.fullName() != null && !req.fullName().isBlank()) {
            worker.setFullName(req.fullName().trim());
        }
        if (req.phoneNumber() != null) {
            worker.setPhoneNumber(req.phoneNumber().isBlank() ? null : req.phoneNumber().trim());
        }
        worker.setWorkerCode(code);
        worker.setJobTitle(req.jobTitle() != null ? req.jobTitle().trim() : null);
        if (req.employmentStatus() != null) {
            worker.setEmploymentStatus(req.employmentStatus().trim());
        }
        worker.setHiredAt(req.hiredAt());
        worker.setNotes(req.notes() != null ? req.notes().trim() : null);

        FarmWorker saved = farmWorkerRepository.save(worker);
        return farmWorkerMapper.toResponse(saved);
    }

    /**
     * Xóa hồ sơ công nhân khỏi trang trại.
     *
     * @param userId   ID người dùng thực hiện xóa
     * @param farmId   ID trang trại
     * @param workerId ID hồ sơ công nhân cần xóa
     */
    @Override
    public void deleteWorker(Integer userId, Integer farmId, Integer workerId) {
        // Bước 1: Kiểm tra quyền truy cập và tìm hồ sơ công nhân thuộc đúng trang trại
        accessGuard.requireFarmAccess(userId, farmId);

        FarmWorker worker = farmWorkerRepository.findByIdAndFarmMemberFarmId(workerId, farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ công nhân ID=" + workerId + " không tồn tại."));

        // Bước 2: Xóa bản ghi khỏi cơ sở dữ liệu
        farmWorkerRepository.delete(worker);
    }
}
