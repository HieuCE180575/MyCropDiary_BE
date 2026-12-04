package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.assignment.AssignedZoneRespDTO;
import com.mycropdiary.api.dto.assignment.AssignmentRespDTO;
import com.mycropdiary.api.dto.assignment.CreateAssignmentReqDTO;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.mapper.ZoneMapper;
import com.mycropdiary.api.service.ZoneAssignmentService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.mycropdiary.api.service.NotificationService;

import java.util.logging.Logger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Lớp triển khai nghiệp vụ phân công nhân viên phụ trách phân khu sản xuất ({@link StaffZoneAssignment}).
 * <p>
 * Đảm nhận các chức năng:
 * <ul>
 *     <li>Chủ trang trại phân công nhân viên đang hoạt động vào phân khu kèm kiểm tra trùng lặp và tính hợp lệ thời gian.</li>
 *     <li>Hủy phân công theo cơ chế kết thúc mềm (ghi nhận {@code endedAt}) để bảo toàn lịch sử phụ trách.</li>
 *     <li>Tra cứu danh sách phân khu được giao cho nhân viên hiện tại (hoặc toàn bộ phân khu nếu là Chủ trang trại).</li>
 *     <li>Liệt kê lịch sử/danh sách phân công của trang trại hoặc theo từng phân khu.</li>
 * </ul>
 */
@Service
@Transactional
public class ZoneAssignmentServiceImpl implements ZoneAssignmentService {
    /** Repository thao tác với bảng phân công nhân viên - phân khu. */
    private final StaffZoneAssignmentRepository assignmentRepository;
    /** Repository tra cứu thông tin thành viên trang trại. */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository tra cứu phân khu sản xuất (Zone). */
    private final ZoneRepository zoneRepository;
    /** Repository lô trồng (Block), dùng để đếm số lượng lô trong từng phân khu khi hiển thị. */
    private final BlockRepository blockRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền Chủ trang trại. */
    private final FarmAccessGuard accessGuard;
    /** Dịch vụ gửi thông báo in-app khi nhân viên được phân công phân khu mới. */
    private final NotificationService notificationService;
    /** Logger ghi nhận các bước xử lý chính khi tạo phân công và gửi thông báo. */
    private static final Logger log = Logger.getLogger(ZoneAssignmentServiceImpl.class.getName());

    /**
     * Khởi tạo service với đầy đủ các repository, access guard và notification service.
     */
    public ZoneAssignmentServiceImpl(StaffZoneAssignmentRepository assignmentRepository,
            FarmMemberRepository farmMemberRepository,
            ZoneRepository zoneRepository,
            BlockRepository blockRepository,
            FarmAccessGuard accessGuard,
            NotificationService notificationService) {
        this.assignmentRepository = assignmentRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.zoneRepository = zoneRepository;
        this.blockRepository = blockRepository;
        this.accessGuard = accessGuard;
        this.notificationService = notificationService;
    }

    /**
     * Phân công một nhân viên trang trại phụ trách một phân khu sản xuất cụ thể.
     *
     * @param currentUserId ID chủ trang trại thực hiện phân công
     * @param farmId        ID trang trại
     * @param request       thông tin nhân viên, phân khu và thời gian bắt đầu/kết thúc phân công
     * @return DTO bản ghi phân công vừa tạo kèm thông tin người phân công
     */
    @Override
    public AssignmentRespDTO assignStaffToZone(Integer currentUserId, Integer farmId, CreateAssignmentReqDTO request) {
        System.out.println(">>> assignStaffToZone REACHED");
        // Bước 1: Business Rule — chỉ Chủ trang trại (OWNER) mới có quyền phân công khu vực
        FarmMember ownerMember = accessGuard.requireFarmOwner(currentUserId, farmId);

        // Bước 2: Kiểm tra nhân viên cần phân công có tồn tại, thuộc đúng trang trại và đang hoạt động (active) hay không
        FarmMember staffMember = farmMemberRepository.findById(request.farmMemberId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Không tìm thấy nhân viên trang trại ID: " + request.farmMemberId()));

        if (!staffMember.getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Nhân viên không thuộc trang trại này");
        }

        if (!staffMember.isActive()) {
            throw new BusinessRuleException("Nhân viên đang ở trạng thái " + staffMember.getMembershipStatus()
                    + ", không thể phân công khu vực");
        }

        // Bước 3: Xác định ID phân khu (hỗ trợ cả trường zoneId lẫn tên cũ productionAreaId để tương thích ngược)
        // và kiểm tra phân khu tồn tại, thuộc đúng trang trại
        Integer targetZoneId = request.zoneId() != null ? request.zoneId() : request.productionAreaId();
        Zone zone = zoneRepository.findById(targetZoneId)
                .orElseThrow(
                        () -> new ResourceNotFoundException("Không tìm thấy khu vực sản xuất ID: " + targetZoneId));

        if (!zone.getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Khu vực sản xuất không thuộc trang trại này");
        }

        // Bước 4: Business Rule — chặn phân công trùng nếu nhân viên đang phụ trách phân khu này (endedAt == null)
        boolean alreadyAssigned = assignmentRepository.existsByFarmMemberIdAndZoneIdAndEndedAtIsNull(
                staffMember.getId(), zone.getId());
        if (alreadyAssigned) {
            throw new ResourceConflictException("Nhân viên " + staffMember.getUser().getFullName() +
                    " đã và đang được phân công phụ trách khu vực " + zone.getZoneName());
        }

        // Bước 5: Kiểm tra tính hợp lệ của mốc thời gian phân công
        // (ngày bắt đầu mặc định là hiện tại, không được lùi quá 365 ngày; ngày kết thúc không được trước ngày bắt đầu)
        Instant now = Instant.now();
        Instant assignedAt = request.assignedAt() != null ? request.assignedAt() : now;
        if (assignedAt.isBefore(now.minus(365, ChronoUnit.DAYS))) {
            throw new BusinessRuleException("Ngày bắt đầu phân công không hợp lệ (không được lùi quá 1 năm trong quá khứ).");
        }
        if (request.endedAt() != null && request.endedAt().isBefore(assignedAt)) {
            throw new BusinessRuleException("Ngày kết thúc phân công phải sau hoặc bằng ngày bắt đầu");
        }

        // Bước 6: Khởi tạo và lưu bản ghi phân công vào cơ sở dữ liệu
        StaffZoneAssignment assignment = new StaffZoneAssignment(staffMember, zone);
        assignment.setAssignedAt(assignedAt);
        assignment.setEndedAt(request.endedAt());

        StaffZoneAssignment saved = assignmentRepository.save(assignment);

        log.info("STEP 1: Assignment saved. Assignment ID: " + saved.getId());

        // Bước 7: Gửi thông báo in-app cho nhân viên được phân công kèm đường dẫn xem phân khu của mình
        Integer recipientId = staffMember.getUser().getId();

        log.info("STEP 2: Preparing notification for user ID: " + recipientId);

        if (notificationService != null) {
            notificationService.createNotification(
                    recipientId,
                    "Zone assignment",
                    "You have been assigned to the zone: " + zone.getZoneName(),
                    "ZONE_ASSIGNED",
                    "/farms/" + farmId + "/my-assigned-zone");
        }

        log.info("STEP 3: Notification creation method completed.");

        return toAssignmentResponse(saved, ownerMember);
    }

    /**
     * Hủy (kết thúc) phân công nhân viên khỏi phân khu bằng cách ghi nhận thời điểm {@code endedAt}.
     * Giữ lại bản ghi lịch sử thay vì xóa cứng để phục vụ tra cứu và kiểm toán sau này.
     *
     * @param currentUserId ID chủ trang trại thực hiện hủy phân công
     * @param farmId        ID trang trại
     * @param assignmentId  ID bản ghi phân công cần kết thúc
     */
    @Override
    public void unassignStaffFromZone(Integer currentUserId, Integer farmId, Integer assignmentId) {
        // Bước 1: Business Rule — chỉ Chủ trang trại (OWNER) mới có quyền hủy phân công
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Bước 2: Tìm bản ghi phân công và xác minh thuộc đúng trang trại
        StaffZoneAssignment assignment = assignmentRepository.findById(assignmentId)
                .orElseThrow(
                        () -> new ResourceNotFoundException("Không tìm thấy bản ghi phân công ID: " + assignmentId));

        if (!assignment.getZone().getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Phân công không thuộc trang trại này");
        }

        // Bước 3: Chỉ cho phép hủy khi phân công đang còn hiệu lực (chưa có endedAt)
        if (!assignment.isActive()) {
            throw new BusinessRuleException("Phân công này đã kết thúc trước đó");
        }

        // Bước 4: Đánh dấu thời điểm kết thúc phân công là hiện tại và lưu lại
        assignment.setEndedAt(Instant.now());
        assignmentRepository.save(assignment);
    }

    /**
     * Lấy danh sách các phân khu sản xuất mà người dùng hiện tại đang phụ trách trong trang trại.
     * Chủ trang trại sẽ thấy toàn bộ các phân khu; nhân viên thường chỉ thấy phân khu đang được phân công.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại
     * @return danh sách DTO phân khu kèm số lượng lô (block) bên trong
     */
    @Override
    @Transactional(readOnly = true)
    public List<AssignedZoneRespDTO> getAssignedZonesForCurrentStaff(Integer currentUserId, Integer farmId) {
        // Bước 1: Kiểm tra quyền truy cập trang trại và lấy bản ghi thành viên tương ứng
        FarmMember member = accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Nếu là Chủ trang trại -> trả về toàn bộ các phân khu của trang trại
        if (member != null && member.isOwner()) {
            // Owner có quyền xem tất cả các Zone trong farm
            List<Zone> zones = zoneRepository.findByFarmId(farmId);
            return zones.stream().map(zone -> {
                // Đếm số lượng lô trồng (Block) thuộc phân khu để hiển thị tổng quan
                int count = blockRepository.findByZoneId(zone.getId()).size();
                return new AssignedZoneRespDTO(
                        zone.getId(),
                        farmId,
                        zone.getZoneName(),
                        zone.getAreaValue(),
                        null,
                        zone.getDescription(),
                        "active",
                        null,
                        null,
                        count);
            }).collect(Collectors.toList());
        }

        // Trường hợp người truy cập không có bản ghi FarmMember (ví dụ: Admin hệ thống xem trang trại) -> trả về rỗng
        if (member == null) {
            return List.of();
        }

        // Bước 3: Nếu là nhân viên thường -> chỉ lấy các phân khu có phân công đang hiệu lực
        List<StaffZoneAssignment> assignments = assignmentRepository.findActiveAssignmentsByMemberId(member.getId());
        return assignments.stream().map(a -> {
            Zone zone = a.getZone();
            int count = blockRepository.findByZoneId(zone.getId()).size();
            return new AssignedZoneRespDTO(
                    zone.getId(),
                    farmId,
                    zone.getZoneName(),
                    zone.getAreaValue(),
                    null,
                    zone.getDescription(),
                    "active",
                    a.getId(),
                    a.getAssignedAt(),
                    count);
        }).collect(Collectors.toList());
    }

    /**
     * Lấy danh sách các bản ghi phân công nhân viên của trang trại (có thể lọc theo phân khu cụ thể).
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại
     * @param zoneId        ID phân khu cần lọc (null để lấy tất cả phân khu trong trang trại)
     * @return danh sách DTO phân công
     */
    @Override
    @Transactional(readOnly = true)
    public List<AssignmentRespDTO> getZoneAssignments(Integer currentUserId, Integer farmId, Integer zoneId) {
        accessGuard.requireFarmAccess(currentUserId, farmId);
        List<StaffZoneAssignment> list = assignmentRepository.findAssignments(farmId, zoneId, null);
        return list.stream()
                .map(a -> toAssignmentResponse(a, null))
                .collect(Collectors.toList());
    }

    /** Mapper chuyển đổi từ entity phân công sang DTO phản hồi. */
    private final ZoneMapper zoneMapper = new ZoneMapper();

    /**
     * Hàm hỗ trợ chuyển đổi entity {@link StaffZoneAssignment} sang {@link AssignmentRespDTO}.
     *
     * @param a        bản ghi phân công
     * @param assigner thành viên thực hiện phân công (có thể null khi chỉ tra cứu danh sách)
     * @return DTO phân công
     */
    private AssignmentRespDTO toAssignmentResponse(StaffZoneAssignment a, FarmMember assigner) {
        return zoneMapper.toAssignmentResponse(a, assigner);
    }
}
