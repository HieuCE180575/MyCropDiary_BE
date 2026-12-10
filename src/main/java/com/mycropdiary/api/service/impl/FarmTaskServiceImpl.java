package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.cultivation.*;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.entity.cultivation.*;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.repository.cultivation.*;
import com.mycropdiary.api.mapper.FarmTaskMapper;
import com.mycropdiary.api.service.cultivation.FarmTaskService;
import com.mycropdiary.api.util.FarmAccessGuard;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Triển khai nghiệp vụ quản lý công việc nông trại ({@link FarmTask}) và phân công nhân công ({@link TaskAssignment}).
 * <p>
 * Lớp này đảm nhiệm:
 * <ul>
 *     <li>Lọc danh sách công việc theo nhiều tiêu chí có phân trang và xem chi tiết công việc.</li>
 *     <li>Tạo mới, cập nhật thông tin công việc, liên kết mùa vụ/khu vực/lô đất và phân công nhân công thực hiện.</li>
 *     <li>Cập nhật nhanh trạng thái tiến độ và xóa công việc cùng các bản ghi phân công liên quan.</li>
 * </ul>
 */
@Service
@Transactional
public class FarmTaskServiceImpl implements FarmTaskService {

    // Repository thao tác dữ liệu công việc nông trại
    private final FarmTaskRepository farmTaskRepository;
    // Repository thao tác bảng phân công nhân công cho từng công việc
    private final TaskAssignmentRepository taskAssignmentRepository;
    // Repository truy vấn thông tin trang trại
    private final FarmRepository farmRepository;
    // Repository truy vấn thông tin người tạo / người phân công công việc
    private final UserRepository userRepository;
    // Repository truy vấn danh sách nhân công thuộc trang trại
    private final FarmWorkerRepository farmWorkerRepository;
    // Repository truy vấn mùa vụ canh tác liên kết với công việc
    private final CropSeasonRepository cropSeasonRepository;
    // Repository truy vấn khu vực (zone) liên kết với công việc
    private final ZoneRepository zoneRepository;
    // Repository truy vấn thửa/lô đất (block) liên kết với công việc
    private final BlockRepository blockRepository;
    // Bộ kiểm tra quyền thành viên trang trại
    private final FarmAccessGuard farmAccessGuard;

    /**
     * Khởi tạo service với đầy đủ các repository và bộ kiểm tra quyền cần thiết.
     */
    public FarmTaskServiceImpl(
            FarmTaskRepository farmTaskRepository,
            TaskAssignmentRepository taskAssignmentRepository,
            FarmRepository farmRepository,
            UserRepository userRepository,
            FarmWorkerRepository farmWorkerRepository,
            CropSeasonRepository cropSeasonRepository,
            ZoneRepository zoneRepository,
            BlockRepository blockRepository,
            FarmAccessGuard farmAccessGuard) {
        this.farmTaskRepository = farmTaskRepository;
        this.taskAssignmentRepository = taskAssignmentRepository;
        this.farmRepository = farmRepository;
        this.userRepository = userRepository;
        this.farmWorkerRepository = farmWorkerRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.zoneRepository = zoneRepository;
        this.blockRepository = blockRepository;
        this.farmAccessGuard = farmAccessGuard;
    }

    /**
     * Tra cứu và lọc danh sách công việc của trang trại có phân trang.
     *
     * @param userId       ID người dùng yêu cầu
     * @param farmId       ID trang trại cần lấy danh sách công việc
     * @param cropSeasonId lọc theo mùa vụ canh tác (tùy chọn)
     * @param zoneId       lọc theo khu vực (tùy chọn)
     * @param status       lọc theo trạng thái, bỏ qua nếu rỗng hoặc "all" (tùy chọn)
     * @param priority     lọc theo mức độ ưu tiên, bỏ qua nếu rỗng hoặc "all" (tùy chọn)
     * @param keyword      từ khóa tìm kiếm mờ theo tên hoặc mô tả công việc (tùy chọn)
     * @param pageable     thông tin phân trang và sắp xếp
     * @return trang danh sách công việc dạng {@link PageResp}
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<FarmTaskRespDTO> getFarmTasks(
            Integer userId,
            Integer farmId,
            Integer cropSeasonId,
            Integer zoneId,
            String status,
            String priority,
            String keyword,
            Pageable pageable) {

        // Bước 1: Xác thực người dùng là thành viên của trang trại
        farmAccessGuard.requireFarmMember(userId, farmId);

        // Bước 2: Xây dựng điều kiện lọc động (JPA Specification) theo các tham số được truyền vào
        Specification<FarmTask> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            // Điều kiện bắt buộc: giới hạn phạm vi công việc trong đúng trang trại
            predicates.add(cb.equal(root.get("farm").get("id"), farmId));

            // Lọc theo mùa vụ nếu có chỉ định
            if (cropSeasonId != null) {
                predicates.add(cb.equal(root.get("cropSeason").get("id"), cropSeasonId));
            }
            // Lọc theo khu vực nếu có chỉ định
            if (zoneId != null) {
                predicates.add(cb.equal(root.get("zone").get("id"), zoneId));
            }
            // Lọc theo trạng thái (bỏ qua nếu rỗng hoặc "all")
            if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status.trim())) {
                predicates.add(cb.equal(cb.lower(root.get("status")), status.trim().toLowerCase()));
            }
            // Lọc theo độ ưu tiên (bỏ qua nếu rỗng hoặc "all")
            if (priority != null && !priority.isBlank() && !"all".equalsIgnoreCase(priority.trim())) {
                predicates.add(cb.equal(cb.lower(root.get("priority")), priority.trim().toLowerCase()));
            }
            // Tìm kiếm mờ không phân biệt hoa/thường trên tên công việc hoặc mô tả
            if (keyword != null && !keyword.isBlank()) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate nameMatch = cb.like(cb.lower(root.get("taskName")), pattern);
                Predicate descMatch = cb.like(cb.lower(root.get("description")), pattern);
                predicates.add(cb.or(nameMatch, descMatch));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // Bước 3: Thực thi truy vấn phân trang và ánh xạ sang DTO phản hồi
        Page<FarmTask> page = farmTaskRepository.findAll(spec, pageable);
        return PageResp.map(page, this::mapToResponse);
    }

    /**
     * Lấy thông tin chi tiết của một công việc theo ID.
     *
     * @param userId ID người dùng yêu cầu xem
     * @param taskId ID công việc cần tra cứu
     * @return thông tin chi tiết công việc
     */
    @Override
    @Transactional(readOnly = true)
    public FarmTaskRespDTO getTaskById(Integer userId, Integer taskId) {
        // Tìm công việc theo ID và xác thực quyền thành viên trang trại sở hữu công việc
        FarmTask task = farmTaskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Công việc không tồn tại ID: " + taskId));

        farmAccessGuard.requireFarmMember(userId, task.getFarm().getId());
        return mapToResponse(task);
    }

    /**
     * Tạo mới một công việc nông trại và phân công nhân công thực hiện (nếu có).
     *
     * @param userId  ID người dùng tạo công việc
     * @param farmId  ID trang trại chứa công việc
     * @param request dữ liệu đầu vào tạo công việc
     * @return thông tin công việc vừa tạo kèm danh sách phân công
     */
    @Override
    public FarmTaskRespDTO createTask(Integer userId, Integer farmId, CreateFarmTaskReqDTO request) {
        // Bước 1: Kiểm tra quyền thành viên và sự tồn tại của trang trại
        farmAccessGuard.requireFarmMember(userId, farmId);

        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại ID: " + farmId));

        // Bước 2: Kiểm tra hạn hoàn thành không được nhỏ hơn thời gian bắt đầu
        if (request.startsAt() != null && request.dueAt() != null && request.dueAt().isBefore(request.startsAt())) {
            throw new BadRequestException("Hạn hoàn thành không thể trước thời gian bắt đầu.");
        }

        // Lấy thông tin người tạo công việc để lưu vết audit và làm người giao việc trong TaskAssignment
        User creator = userRepository.findById(userId).orElse(null);

        // Bước 3: Khởi tạo entity FarmTask với các giá trị văn bản, độ ưu tiên và trạng thái đã được chuẩn hóa
        FarmTask task = new FarmTask();
        task.setFarm(farm);
        task.setTaskName(request.taskName().trim());
        task.setTaskType(cleanText(request.taskType()));
        task.setPriority(normalizePriority(request.priority()));
        task.setStatus(normalizeStatus(request.status()));
        task.setStartsAt(request.startsAt());
        task.setDueAt(request.dueAt());
        task.setDescription(cleanText(request.description()));
        task.setCreatedBy(creator);

        // Bước 4: Gán liên kết mùa vụ (nếu có), đảm bảo mùa vụ thuộc cùng trang trại và đang mở (BR-66)
        if (request.cropSeasonId() != null) {
            CropSeason season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ không tồn tại ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này.");
            }
            String st = season.getSeasonStatus();
            if ("completed".equalsIgnoreCase(st) || "cancelled".equalsIgnoreCase(st) || "archived".equalsIgnoreCase(st)) {
                throw new BadRequestException("Không thể gán công việc mới vào mùa vụ đã hoàn thành, đã hủy hoặc đã lưu trữ (BR-66).");
            }
            task.setCropSeason(season);
        }

        // Bước 5: Gán liên kết khu vực (nếu có) và đảm bảo khu vực thuộc cùng trang trại
        if (request.zoneId() != null) {
            Zone zone = zoneRepository.findById(request.zoneId())
                    .orElseThrow(() -> new ResourceNotFoundException("Khu vực không tồn tại ID: " + request.zoneId()));
            if (!zone.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Khu vực không thuộc trang trại này.");
            }
            task.setZone(zone);
        }

        // Bước 6: Gán liên kết thửa/lô đất (nếu có), đảm bảo thuộc cùng trang trại và khu vực đã chọn (BR-66)
        if (request.blockId() != null) {
            Block block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Thửa đất không tồn tại ID: " + request.blockId()));
            if (block.getZone() != null && block.getZone().getFarm() != null
                    && !block.getZone().getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Thửa đất không thuộc trang trại này (BR-66).");
            }
            if (task.getZone() != null && (block.getZone() == null || !block.getZone().getId().equals(task.getZone().getId()))) {
                throw new BadRequestException("Thửa đất không thuộc khu vực đã chọn (BR-66).");
            }
            task.setBlock(block);
            if (task.getZone() == null && block.getZone() != null) {
                task.setZone(block.getZone());
            }
        }

        // Bước 7: Lưu công việc trước để sinh ID cho việc tạo bản ghi phân công nhân công
        FarmTask savedTask = farmTaskRepository.save(task);

        // Bước 8: Tạo bản ghi phân công cho các nhân công hợp lệ thuộc cùng trang trại
        if (request.assignedWorkerIds() != null && !request.assignedWorkerIds().isEmpty()) {
            List<FarmWorker> workers = farmWorkerRepository.findByIdInAndFarmId(request.assignedWorkerIds(), farmId);
            for (FarmWorker worker : workers) {
                TaskAssignment assignment = new TaskAssignment(savedTask, worker, creator, "assigned");
                TaskAssignment managed = taskAssignmentRepository.save(assignment);
                savedTask.addAssignment(managed != null ? managed : assignment);
            }
        }

        return mapToResponse(savedTask);
    }

    /**
     * Cập nhật toàn bộ thông tin công việc và đồng bộ lại danh sách nhân công được phân công.
     *
     * @param userId  ID người dùng thực hiện cập nhật
     * @param taskId  ID công việc cần sửa
     * @param request dữ liệu cập nhật mới
     * @return thông tin công việc sau khi cập nhật
     */
    @Override
    public FarmTaskRespDTO updateTask(Integer userId, Integer taskId, UpdateFarmTaskReqDTO request) {
        // Bước 1: Tìm công việc và xác thực quyền thành viên trang trại
        FarmTask task = farmTaskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Công việc không tồn tại ID: " + taskId));

        Integer farmId = task.getFarm().getId();
        farmAccessGuard.requireFarmMember(userId, farmId);

        // Bước 2: Kiểm tra hạn hoàn thành không được trước thời gian bắt đầu
        if (request.startsAt() != null && request.dueAt() != null && request.dueAt().isBefore(request.startsAt())) {
            throw new BadRequestException("Hạn hoàn thành không thể trước thời gian bắt đầu.");
        }

        // Bước 3: Cập nhật các trường thông tin cơ bản của công việc
        task.setTaskName(request.taskName().trim());
        task.setTaskType(cleanText(request.taskType()));
        task.setPriority(normalizePriority(request.priority()));
        task.setStatus(normalizeStatus(request.status()));
        task.setStartsAt(request.startsAt());
        task.setDueAt(request.dueAt());
        task.setDescription(cleanText(request.description()));

        // Bước 4: Cập nhật hoặc gỡ bỏ (nếu null) các liên kết mùa vụ, khu vực và thửa đất kèm kiểm tra cùng trang trại (BR-66)
        if (request.cropSeasonId() != null) {
            CropSeason season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ không tồn tại ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này.");
            }
            String st = season.getSeasonStatus();
            if ("completed".equalsIgnoreCase(st) || "cancelled".equalsIgnoreCase(st) || "archived".equalsIgnoreCase(st)) {
                throw new BadRequestException("Không thể gán công việc vào mùa vụ đã hoàn thành, đã hủy hoặc đã lưu trữ (BR-66).");
            }
            task.setCropSeason(season);
        } else {
            task.setCropSeason(null);
        }

        if (request.zoneId() != null) {
            Zone zone = zoneRepository.findById(request.zoneId())
                    .orElseThrow(() -> new ResourceNotFoundException("Khu vực không tồn tại ID: " + request.zoneId()));
            if (!zone.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Khu vực không thuộc trang trại này.");
            }
            task.setZone(zone);
        } else {
            task.setZone(null);
        }

        if (request.blockId() != null) {
            Block block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Thửa đất không tồn tại ID: " + request.blockId()));
            if (block.getZone() != null && block.getZone().getFarm() != null
                    && !block.getZone().getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Thửa đất không thuộc trang trại này (BR-66).");
            }
            if (task.getZone() != null && (block.getZone() == null || !block.getZone().getId().equals(task.getZone().getId()))) {
                throw new BadRequestException("Thửa đất không thuộc khu vực đã chọn (BR-66).");
            }
            task.setBlock(block);
        } else {
            task.setBlock(null);
        }

        // Bước 5: Xóa sạch phân công cũ trong bộ nhớ lẫn DB và flush ngay để tránh trùng khóa khi chèn lại danh sách mới
        task.getAssignments().clear();
        taskAssignmentRepository.deleteByFarmTaskId(taskId);
        taskAssignmentRepository.flush();

        FarmTask updated = farmTaskRepository.save(task);

        // Bước 6: Tạo lại danh sách phân công nhân công mới (chỉ lấy nhân công thuộc đúng trang trại)
        if (request.assignedWorkerIds() != null && !request.assignedWorkerIds().isEmpty()) {
            User currentUser = userRepository.findById(userId).orElse(null);
            List<FarmWorker> workers = farmWorkerRepository.findByIdInAndFarmId(request.assignedWorkerIds(), farmId);
            for (FarmWorker worker : workers) {
                TaskAssignment assignment = new TaskAssignment(updated, worker, currentUser, "assigned");
                TaskAssignment managed = taskAssignmentRepository.save(assignment);
                updated.addAssignment(managed != null ? managed : assignment);
            }
        }

        return mapToResponse(updated);
    }

    /**
     * Cập nhật nhanh trạng thái thực hiện của công việc.
     *
     * @param userId  ID người dùng thực hiện cập nhật
     * @param taskId  ID công việc
     * @param request DTO chứa trạng thái mới
     * @return thông tin công việc sau khi đổi trạng thái
     */
    @Override
    public FarmTaskRespDTO updateTaskStatus(Integer userId, Integer taskId, UpdateFarmTaskStatusReqDTO request) {
        // Tìm công việc, kiểm tra quyền thành viên và lưu trạng thái đã chuẩn hóa
        FarmTask task = farmTaskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Công việc không tồn tại ID: " + taskId));

        farmAccessGuard.requireFarmMember(userId, task.getFarm().getId());
        task.setStatus(normalizeStatus(request.status()));

        FarmTask saved = farmTaskRepository.save(task);
        return mapToResponse(saved);
    }

    /**
     * Xóa công việc cùng toàn bộ bản ghi phân công nhân công liên quan.
     *
     * @param userId ID người dùng thực hiện xóa
     * @param taskId ID công việc cần xóa
     */
    @Override
    public void deleteTask(Integer userId, Integer taskId) {
        // Bước 1: Tìm công việc và kiểm tra quyền thành viên trang trại
        FarmTask task = farmTaskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Công việc không tồn tại ID: " + taskId));

        farmAccessGuard.requireFarmMember(userId, task.getFarm().getId());
        // Bước 2: Xóa và flush các bản ghi phân công trước để tránh lỗi ràng buộc khóa ngoại khi xóa công việc
        taskAssignmentRepository.deleteByFarmTaskId(taskId);
        taskAssignmentRepository.flush();
        farmTaskRepository.delete(task);
    }

    /**
     * Chuẩn hóa chuỗi mức độ ưu tiên (hỗ trợ cả tiếng Anh và tiếng Việt) về tập giá trị chuẩn:
     * {@code urgent}, {@code high}, {@code low} hoặc mặc định {@code normal}.
     */
    private String normalizePriority(String priority) {
        if (priority == null || priority.isBlank()) return "normal";
        String p = priority.trim().toLowerCase();
        if (p.contains("urgent") || p.contains("khẩn")) return "urgent";
        if (p.contains("high") || p.contains("cao")) return "high";
        if (p.contains("low") || p.contains("thấp")) return "low";
        return "normal";
    }

    /**
     * Chuẩn hóa chuỗi trạng thái công việc (hỗ trợ cả tiếng Anh và tiếng Việt) về tập giá trị chuẩn:
     * {@code in_progress}, {@code completed}, {@code cancelled} hoặc mặc định {@code planned}.
     */
    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) return "planned";
        String s = status.trim().toLowerCase();
        if (s.contains("doing") || s.contains("progress") || s.contains("đang")) return "in_progress";
        if (s.contains("done") || s.contains("complete") || s.contains("hoàn")) return "completed";
        if (s.contains("cancel") || s.contains("hủy")) return "cancelled";
        return "planned";
    }

    /**
     * Cắt khoảng trắng hai đầu chuỗi văn bản; trả về {@code null} nếu chuỗi rỗng để tránh lưu chuỗi trắng vào DB.
     */
    private String cleanText(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    // Mapper nội bộ dùng để chuyển đổi entity FarmTask sang FarmTaskRespDTO
    private final FarmTaskMapper farmTaskMapper = new FarmTaskMapper();

    /**
     * Chuyển đổi entity {@link FarmTask} sang {@link FarmTaskRespDTO}.
     */
    private FarmTaskRespDTO mapToResponse(FarmTask t) {
        return farmTaskMapper.toResponse(t);
    }
}

