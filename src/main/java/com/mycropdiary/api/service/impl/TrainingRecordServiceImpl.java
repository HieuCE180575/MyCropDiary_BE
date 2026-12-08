package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.training.*;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.FarmWorker;
import com.mycropdiary.api.entity.cultivation.TrainingAttendee;
import com.mycropdiary.api.entity.cultivation.TrainingRecord;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.FarmWorkerRepository;
import com.mycropdiary.api.repository.cultivation.TrainingAttendeeRepository;
import com.mycropdiary.api.repository.cultivation.TrainingRecordRepository;
import com.mycropdiary.api.mapper.TrainingRecordMapper;
import com.mycropdiary.api.service.cultivation.TrainingRecordService;
import com.mycropdiary.api.util.FarmAccessGuard;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Lớp triển khai nghiệp vụ quản lý nhật ký đào tạo, tập huấn nhân sự VietGAP ({@link TrainingRecord}).
 * <p>
 * Hồ sơ đào tạo là minh chứng quan trọng phục vụ đánh giá tuân thủ VietGAP (các tiêu chí {@code VG-HS-01}, {@code VG-HS-02}).
 * Dịch vụ hỗ trợ tạo mới, cập nhật, xóa, xem chi tiết hồ sơ đào tạo kèm danh sách công nhân tham dự ({@link TrainingAttendee}),
 * và tra cứu lịch sử đào tạo có phân trang, lọc theo từ khóa và khoảng thời gian.
 */
@Service
@Transactional
public class TrainingRecordServiceImpl implements TrainingRecordService {

    /** Repository thao tác với bảng hồ sơ đào tạo ({@link TrainingRecord}). */
    private final TrainingRecordRepository trainingRecordRepository;
    /** Repository thao tác với bảng danh sách người tham dự đào tạo ({@link TrainingAttendee}). */
    private final TrainingAttendeeRepository attendeeRepository;
    /** Repository truy vấn thông tin trang trại ({@link Farm}). */
    private final FarmRepository farmRepository;
    /** Repository truy vấn thông tin thành viên trang trại ({@link FarmMember}) để xác định người tổ chức. */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository truy vấn thông tin công nhân nông trại ({@link FarmWorker}) tham gia tập huấn. */
    private final FarmWorkerRepository farmWorkerRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ sở hữu trang trại. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo {@link TrainingRecordServiceImpl} với các dependency cần thiết.
     *
     * @param trainingRecordRepository repository quản lý hồ sơ đào tạo
     * @param attendeeRepository       repository quản lý danh sách người tham dự
     * @param farmRepository           repository quản lý trang trại
     * @param farmMemberRepository     repository quản lý thành viên trang trại
     * @param farmWorkerRepository     repository quản lý công nhân nông trại
     * @param accessGuard              bộ kiểm tra phân quyền trang trại
     */
    public TrainingRecordServiceImpl(
            TrainingRecordRepository trainingRecordRepository,
            TrainingAttendeeRepository attendeeRepository,
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            FarmWorkerRepository farmWorkerRepository,
            FarmAccessGuard accessGuard) {
        this.trainingRecordRepository = trainingRecordRepository;
        this.attendeeRepository = attendeeRepository;
        this.farmRepository = farmRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.farmWorkerRepository = farmWorkerRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo mới một hồ sơ đào tạo/tập huấn nhân sự VietGAP cho trang trại, kèm danh sách công nhân tham dự (nếu có).
     *
     * @param currentUserId ID người dùng hiện tại đang thực hiện tạo hồ sơ
     * @param farmId        ID trang trại tổ chức đào tạo
     * @param request       dữ liệu buổi đào tạo (tiêu đề, mô tả, ngày đào tạo, ảnh minh chứng, người tổ chức, danh sách tham dự)
     * @return thông tin hồ sơ đào tạo vừa tạo (bao gồm danh sách tham dự) dưới dạng {@link TrainingRecordRespDTO}
     * @throws ResourceNotFoundException nếu trang trại, người tổ chức hoặc công nhân tham dự không tồn tại
     * @throws BadRequestException       nếu người tổ chức được chỉ định không thuộc trang trại này
     */
    @Override
    public TrainingRecordRespDTO createTrainingRecord(Integer currentUserId, Integer farmId, CreateTrainingReqDTO request) {
        // Bước 1: Kiểm tra quyền truy cập trang trại của người dùng hiện tại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Tìm trang trại theo ID
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại"));

        // Bước 3: Xác định người tổ chức buổi đào tạo (theo ID chỉ định hoặc mặc định là thành viên hiện tại đang active)
        FarmMember organizer = null;
        if (request.organizedByMemberId() != null) {
            organizer = farmMemberRepository.findById(request.organizedByMemberId())
                    .orElseThrow(() -> new ResourceNotFoundException("Thành viên tổ chức không tồn tại"));
            if (!organizer.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Người tổ chức phải thuộc trang trại này");
            }
            if (!organizer.isActive()) {
                throw new BadRequestException("Người tổ chức buổi đào tạo phải là thành viên đang hoạt động (BR-83).");
            }
        } else {
            organizer = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active").orElse(null);
        }

        // Bước 4: Khởi tạo và lưu thông tin chung của hồ sơ đào tạo
        TrainingRecord record = new TrainingRecord();
        record.setFarm(farm);
        record.setOrganizedBy(organizer);
        record.setTrainingTitle(request.trainingTitle().trim());
        record.setDescription(request.description() != null ? request.description().trim() : null);
        record.setTrainingDate(request.trainingDate());
        record.setImageUrl(request.imageUrl() != null ? request.imageUrl().trim() : null);

        TrainingRecord saved = trainingRecordRepository.save(record);

        // Bước 5: Nếu có danh sách công nhân tham dự, kiểm tra từng công nhân và gắn vào hồ sơ đào tạo
        if (request.attendees() != null && !request.attendees().isEmpty()) {
            for (TrainingAttendeeReqDTO attReq : request.attendees()) {
                FarmWorker worker = farmWorkerRepository.findById(attReq.farmWorkerId())
                        .orElseThrow(() -> new ResourceNotFoundException("Công nhân id=" + attReq.farmWorkerId() + " không tồn tại"));
                if (worker.getFarm() != null && !farmId.equals(worker.getFarm().getId())) {
                    throw new BadRequestException("Công nhân tham dự đào tạo phải thuộc trang trại này (BR-83).");
                }

                // Mặc định trạng thái điểm danh là "attended" nếu client không truyền
                TrainingAttendee attendee = new TrainingAttendee(
                        saved,
                        worker,
                        attReq.attendanceStatus() != null ? attReq.attendanceStatus().trim().toLowerCase() : "attended",
                        attReq.notes() != null ? attReq.notes().trim() : null
                );
                saved.addAttendee(attendee);
            }
            saved = trainingRecordRepository.save(saved);
        }

        // Bước 6: Trả về DTO chi tiết kèm danh sách người tham dự
        return toResponse(saved, true);
    }

    /**
     * Tra cứu lịch sử đào tạo của trang trại có phân trang, hỗ trợ lọc động theo từ khóa và khoảng ngày đào tạo.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param farmId        ID trang trại cần tra cứu
     * @param keyword       từ khóa tìm kiếm không phân biệt hoa thường theo tiêu đề hoặc mô tả (tùy chọn)
     * @param fromDate      ngày bắt đầu khoảng lọc {@code trainingDate} (bao gồm, tùy chọn)
     * @param toDate        ngày kết thúc khoảng lọc {@code trainingDate} (bao gồm, tùy chọn)
     * @param pageable      thông tin phân trang và sắp xếp
     * @return trang kết quả {@link PageResp} chứa danh sách {@link TrainingRecordRespDTO} (không nạp chi tiết attendees để tối ưu hiệu năng)
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<TrainingRecordRespDTO> getTrainingHistory(
            Integer currentUserId, Integer farmId, String keyword, LocalDate fromDate, LocalDate toDate, Pageable pageable) {
        // Bước 1: Kiểm tra quyền truy cập trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Xây dựng JPA Specification động kết hợp các điều kiện lọc
        Specification<TrainingRecord> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            // Luôn giới hạn trong phạm vi trang trại được yêu cầu
            predicates.add(cb.equal(root.get("farm").get("id"), farmId));

            // Lọc theo từ khóa trên tiêu đề hoặc mô tả (không phân biệt chữ hoa/thường)
            if (keyword != null && !keyword.trim().isEmpty()) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate titleMatch = cb.like(cb.lower(root.get("trainingTitle")), pattern);
                Predicate descMatch = cb.like(cb.lower(root.get("description")), pattern);
                predicates.add(cb.or(titleMatch, descMatch));
            }

            // Lọc từ ngày (trainingDate >= fromDate)
            if (fromDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("trainingDate"), fromDate));
            }

            // Lọc đến ngày (trainingDate <= toDate)
            if (toDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("trainingDate"), toDate));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // Bước 3: Thực thi truy vấn phân trang và ánh xạ từng bản ghi sang DTO tóm tắt
        Page<TrainingRecord> page = trainingRecordRepository.findAll(spec, pageable);
        return PageResp.map(page, r -> toResponse(r, false));
    }

    /**
     * Lấy thông tin chi tiết của một hồ sơ đào tạo theo ID, bao gồm đầy đủ danh sách công nhân tham dự.
     *
     * @param currentUserId    ID người dùng hiện tại
     * @param trainingRecordId ID hồ sơ đào tạo cần xem
     * @return chi tiết hồ sơ đào tạo dưới dạng {@link TrainingRecordRespDTO}
     * @throws ResourceNotFoundException nếu hồ sơ đào tạo không tồn tại
     */
    @Override
    @Transactional(readOnly = true)
    public TrainingRecordRespDTO getTrainingRecordDetails(Integer currentUserId, Integer trainingRecordId) {
        // Tìm hồ sơ đào tạo theo ID
        TrainingRecord record = trainingRecordRepository.findById(trainingRecordId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ đào tạo không tồn tại"));

        // Kiểm tra quyền truy cập vào trang trại sở hữu hồ sơ
        accessGuard.requireFarmAccess(currentUserId, record.getFarm().getId());

        return toResponse(record, true);
    }

    /**
     * Cập nhật thông tin một hồ sơ đào tạo hiện có (hỗ trợ cập nhật từng phần các trường được truyền
     * và thay thế toàn bộ danh sách công nhân tham dự nếu {@code attendees != null}).
     *
     * @param currentUserId    ID người dùng hiện tại
     * @param trainingRecordId ID hồ sơ đào tạo cần cập nhật
     * @param request          dữ liệu cập nhật
     * @return hồ sơ đào tạo sau khi cập nhật (bao gồm danh sách tham dự) dưới dạng {@link TrainingRecordRespDTO}
     * @throws ResourceNotFoundException nếu hồ sơ đào tạo, người tổ chức hoặc công nhân không tồn tại
     */
    @Override
    public TrainingRecordRespDTO updateTrainingRecord(Integer currentUserId, Integer trainingRecordId, UpdateTrainingReqDTO request) {
        // Bước 1: Tìm hồ sơ đào tạo và kiểm tra quyền truy cập trang trại
        TrainingRecord record = trainingRecordRepository.findById(trainingRecordId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ đào tạo không tồn tại"));

        accessGuard.requireFarmAccess(currentUserId, record.getFarm().getId());

        // Bước 2: Cập nhật các thông tin cơ bản nếu có giá trị mới được gửi lên
        if (request.trainingTitle() != null && !request.trainingTitle().trim().isEmpty()) {
            record.setTrainingTitle(request.trainingTitle().trim());
        }

        if (request.description() != null) {
            record.setDescription(request.description().trim());
        }

        if (request.trainingDate() != null) {
            record.setTrainingDate(request.trainingDate());
        }

        if (request.imageUrl() != null) {
            record.setImageUrl(request.imageUrl().trim());
        }

        // Bước 3: Cập nhật người tổ chức nếu có chỉ định mới (BR-83)
        Integer recordFarmId = record.getFarm().getId();
        if (request.organizedByMemberId() != null) {
            FarmMember organizer = farmMemberRepository.findById(request.organizedByMemberId())
                    .orElseThrow(() -> new ResourceNotFoundException("Thành viên tổ chức không tồn tại"));
            if (!organizer.getFarm().getId().equals(recordFarmId)) {
                throw new BadRequestException("Người tổ chức phải thuộc trang trại này");
            }
            if (!organizer.isActive()) {
                throw new BadRequestException("Người tổ chức buổi đào tạo phải là thành viên đang hoạt động (BR-83).");
            }
            record.setOrganizedBy(organizer);
        }

        // Bước 4: Nếu có gửi danh sách người tham dự mới, xóa danh sách cũ, flush để tránh xung đột khóa duy nhất, rồi thêm lại
        if (request.attendees() != null) {
            record.getAttendees().clear();
            trainingRecordRepository.flush();

            for (TrainingAttendeeReqDTO attReq : request.attendees()) {
                FarmWorker worker = farmWorkerRepository.findById(attReq.farmWorkerId())
                        .orElseThrow(() -> new ResourceNotFoundException("Công nhân id=" + attReq.farmWorkerId() + " không tồn tại"));
                if (worker.getFarm() != null && !recordFarmId.equals(worker.getFarm().getId())) {
                    throw new BadRequestException("Công nhân tham dự đào tạo phải thuộc trang trại này (BR-83).");
                }

                TrainingAttendee attendee = new TrainingAttendee(
                        record,
                        worker,
                        attReq.attendanceStatus() != null ? attReq.attendanceStatus().trim().toLowerCase() : "attended",
                        attReq.notes() != null ? attReq.notes().trim() : null
                );
                record.addAttendee(attendee);
            }
        }

        // Bước 5: Lưu thay đổi và trả về DTO chi tiết kèm danh sách tham dự
        TrainingRecord saved = trainingRecordRepository.save(record);
        return toResponse(saved, true);
    }

    /**
     * Xóa vĩnh viễn một hồ sơ đào tạo khỏi trang trại (chỉ chủ trang trại mới có quyền xóa).
     *
     * @param currentUserId    ID người dùng hiện tại (phải là chủ trang trại)
     * @param trainingRecordId ID hồ sơ đào tạo cần xóa
     * @throws ResourceNotFoundException nếu hồ sơ đào tạo không tồn tại
     */
    @Override
    public void deleteTrainingRecord(Integer currentUserId, Integer trainingRecordId) {
        // Tìm hồ sơ đào tạo theo ID
        TrainingRecord record = trainingRecordRepository.findById(trainingRecordId)
                .orElseThrow(() -> new ResourceNotFoundException("Hồ sơ đào tạo không tồn tại"));

        // Chỉ chủ trang trại mới được phép xóa hồ sơ đào tạo
        accessGuard.requireFarmOwner(currentUserId, record.getFarm().getId());
        trainingRecordRepository.delete(record);
    }

    /** Mapper chuyển đổi entity {@link TrainingRecord} sang DTO phản hồi {@link TrainingRecordRespDTO}. */
    private final TrainingRecordMapper trainingRecordMapper = new TrainingRecordMapper();

    /**
     * Chuyển đổi entity {@link TrainingRecord} sang {@link TrainingRecordRespDTO}.
     *
     * @param r                entity hồ sơ đào tạo
     * @param includeAttendees {@code true} để bao gồm danh sách công nhân tham dự, {@code false} cho chế độ tóm tắt danh sách
     * @return DTO phản hồi tương ứng
     */
    private TrainingRecordRespDTO toResponse(TrainingRecord r, boolean includeAttendees) {
        return trainingRecordMapper.toTrainingRecordResponse(r, includeAttendees);
    }
}

