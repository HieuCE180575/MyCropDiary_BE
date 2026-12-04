package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.staff.CandidateUserRespDTO;
import com.mycropdiary.api.dto.staff.FarmInvitationRespDTO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import java.util.Set;
import com.mycropdiary.api.dto.staff.CreateStaffReqDTO;
import com.mycropdiary.api.dto.staff.FarmMemberRespDTO;
import com.mycropdiary.api.dto.staff.UpdateStaffReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.mapper.FarmStaffMapper;
import com.mycropdiary.api.service.FarmStaffService;
import com.mycropdiary.api.service.NotificationService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Lớp triển khai nghiệp vụ quản lý nhân sự (thành viên/nhân viên) của trang trại.
 * <p>
 * Bao gồm các luồng chính:
 * <ul>
 *     <li>Tra cứu danh sách nhân viên kèm số lượng phân khu đang phụ trách (tối ưu tránh N+1 query).</li>
 *     <li>Mời nhân viên mới (hoặc mời lại nhân viên cũ đã rời đi), cập nhật vai trò/trạng thái, ngừng hoạt động và xóa nhân viên.</li>
 *     <li>Tìm kiếm ứng viên hợp lệ trong hệ thống để mời vào trang trại.</li>
 *     <li>Xem danh sách lời mời đang chờ và xử lý phản hồi (đồng ý/từ chối) kèm đồng bộ vai trò hệ thống ({@code systemRole}).</li>
 * </ul>
 */
@Service
@Transactional
public class FarmStaffServiceImpl implements FarmStaffService {
    /** Repository thao tác với bảng thành viên trang trại (FarmMember). */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository truy vấn thông tin trang trại (Farm). */
    private final FarmRepository farmRepository;
    /** Repository truy vấn và cập nhật tài khoản người dùng (User). */
    private final UserRepository userRepository;
    /** Repository quản lý phân công phân khu để đếm hoặc tự động kết thúc phân công khi nhân viên rời đi. */
    private final StaffZoneAssignmentRepository assignmentRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ sở hữu trên trang trại. */
    private final FarmAccessGuard accessGuard;

    /** Dịch vụ gửi thông báo in-app (tùy chọn để thuận tiện cho unit test). */
    @Autowired(required = false)
    private NotificationService notificationService;

    /**
     * Khởi tạo service với các repository và access guard bắt buộc.
     */
    public FarmStaffServiceImpl(FarmMemberRepository farmMemberRepository,
                                FarmRepository farmRepository,
                                UserRepository userRepository,
                                StaffZoneAssignmentRepository assignmentRepository,
                                FarmAccessGuard accessGuard) {
        this.farmMemberRepository = farmMemberRepository;
        this.farmRepository = farmRepository;
        this.userRepository = userRepository;
        this.assignmentRepository = assignmentRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Lấy danh sách nhân viên của trang trại có hỗ trợ lọc theo trạng thái và từ khóa.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại
     * @param status        bộ lọc trạng thái thành viên (tùy chọn: active, invited, left...)
     * @param keyword       từ khóa tìm kiếm theo tên/email/chức danh (tùy chọn)
     * @return danh sách DTO nhân viên kèm số phân công khu vực đang hoạt động
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmMemberRespDTO> getStaffList(Integer currentUserId, Integer farmId, String status, String keyword) {
        // Bước 1: Xác thực người dùng có quyền truy cập trang trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Chuẩn hóa tham số lọc (chuyển chuỗi rỗng thành null để bỏ qua điều kiện trong query)
        String trimmedKeyword = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;
        String trimmedStatus = (status != null && !status.isBlank()) ? status.trim().toLowerCase() : null;

        // Bước 3: Truy vấn danh sách thành viên khớp bộ lọc; trả về sớm nếu rỗng để tránh query đếm thừa
        List<FarmMember> members = farmMemberRepository.searchMembers(farmId, trimmedStatus, trimmedKeyword);
        if (members.isEmpty()) {
            return List.of();
        }

        // Bước 4: Đếm gộp số phân công đang hoạt động theo từng memberId trong 1 truy vấn duy nhất (tránh N+1 query)
        Map<Integer, Integer> assignmentCountMap = assignmentRepository.countActiveAssignmentsGroupedByMember(farmId)
                .stream()
                .collect(Collectors.toMap(
                        row -> (Integer) row[0],
                        row -> ((Number) row[1]).intValue(),
                        (existing, replacement) -> existing
                ));

        // Bước 5: Ánh xạ sang DTO kèm số lượng phân công tương ứng (mặc định 0 nếu chưa được giao khu nào)
        return members.stream()
                .map(member -> toResponse(member, assignmentCountMap.getOrDefault(member.getId(), 0)))
                .toList();
    }

    /**
     * Mời một tài khoản người dùng tham gia trang trại (chỉ Chủ trang trại có quyền thực hiện).
     * Hỗ trợ tìm theo email hoặc userId, và tái sử dụng bản ghi cũ nếu người dùng từng rời trang trại.
     *
     * @param currentUserId ID chủ trang trại thực hiện mời
     * @param farmId        ID trang trại
     * @param request       thông tin người được mời, vai trò và chức danh
     * @return DTO thành viên vừa được tạo/cập nhật ở trạng thái {@code invited}
     */
    @Override
    public FarmMemberRespDTO addStaff(Integer currentUserId, Integer farmId, CreateStaffReqDTO request) {
        // Bước 1: Kiểm tra quyền Chủ trang trại và sự tồn tại của trang trại
        accessGuard.requireFarmOwner(currentUserId, farmId);

        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId));

        // Bước 2: Tìm tài khoản người dùng đích — ưu tiên tìm theo email, sau đó mới đến userId
        User user;
        if (request.email() != null && !request.email().isBlank()) {
            user = userRepository.findByEmailIgnoreCase(request.email().trim())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản với email: " + request.email()));
        } else if (request.userId() != null) {
            user = userRepository.findById(request.userId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản với ID: " + request.userId()));
        } else {
            throw new BusinessRuleException("Vui lòng cung cấp email hoặc userId của nhân viên cần thêm");
        }

        // Bước 3: Chỉ cho phép mời tài khoản đang hoạt động (không bị khóa/chưa kích hoạt)
        if (!user.isActive()) {
            throw new BusinessRuleException("Tài khoản người dùng chưa được kích hoạt hoặc đang bị khóa (trạng thái: " + user.getAccountStatus() + ")");
        }

        // Chuẩn hóa vai trò thành viên về giá trị hợp lệ của hệ thống
        String role = FarmMember.normalizeMemberRole(request.farmRole());

        // Bước 4: Kiểm tra người dùng đã từng có bản ghi trong trang trại này hay chưa
        Optional<FarmMember> existingMemberOpt = farmMemberRepository.findByFarmIdAndUserId(farmId, user.getId());
        FarmMember member;
        if (existingMemberOpt.isPresent()) {
            member = existingMemberOpt.get();
            // Chặn mời trùng nếu đang là thành viên active hoặc đang có lời mời chờ xác nhận
            if (member.isActive()) {
                throw new ResourceConflictException("Người dùng (" + user.getEmail() + ") đã là thành viên active trong trang trại này");
            }
            if ("invited".equalsIgnoreCase(member.getMembershipStatus())) {
                throw new ResourceConflictException("Người dùng (" + user.getEmail() + ") đã có lời mời đang chờ xác nhận trong trang trại này");
            }
            // Trường hợp từng rời trang trại (left/inactive): tái sử dụng bản ghi cũ để tránh vi phạm unique (farm_id, user_id)
            member.setMembershipStatus("invited");
            member.setMemberRole(role);
            member.setJoinedAt(Instant.now());
        } else {
            // Chưa từng tham gia: tạo mới bản ghi thành viên ở trạng thái "invited"
            member = new FarmMember(farm, user, role, "invited");
        }
        if (request.jobTitle() != null && !request.jobTitle().isBlank()) {
            member.setJobTitle(request.jobTitle().trim());
        }

        FarmMember saved = farmMemberRepository.save(member);

        // Bước 5: Gửi thông báo lời mời đến người dùng đích
        if (notificationService != null) {
            notificationService.createNotification(
                    user.getId(),
                    "Lời mời tham gia trang trại",
                    "Bạn được mời tham gia trang trại \"" + farm.getFarmName() + "\". Vui lòng vào Quản lý trang trại để Đồng ý hoặc Từ chối.",
                    "FARM_INVITATION",
                    "/farms"
            );
        }

        // Thành viên mới được mời chưa có phân công khu vực nào nên truyền 0
        return toResponse(saved, 0);
    }

    /**
     * Cập nhật vai trò hoặc trạng thái của một thành viên trong trang trại.
     * Nếu chuyển sang trạng thái ngừng hoạt động, tự động gọi {@link #deactivateStaff} để đóng các phân công liên quan.
     *
     * @param currentUserId ID chủ trang trại thực hiện cập nhật
     * @param farmId        ID trang trại
     * @param memberId      ID thành viên cần cập nhật
     * @param request       dữ liệu vai trò và trạng thái mới
     * @return DTO thành viên sau khi cập nhật
     */
    @Override
    public FarmMemberRespDTO updateStaff(Integer currentUserId, Integer farmId, Integer memberId, UpdateStaffReqDTO request) {
        // Bước 1: Kiểm tra quyền Chủ trang trại
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Bước 2: Tìm thành viên và xác minh thuộc đúng trang trại (chống thao tác chéo farm)
        FarmMember member = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thành viên ID: " + memberId));

        if (!member.getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Thành viên không thuộc trang trại này");
        }

        // Bước 3: Kiểm tra nghiệp vụ hạ quyền — không cho hạ quyền Chủ trang trại duy nhất còn lại
        if (request.farmRole() != null && !"owner".equalsIgnoreCase(request.farmRole()) && member.isOwner()) {
            long activeOwners = farmMemberRepository.countByFarmIdAndFarmRoleAndStatus(farmId, "owner", "active");
            if (activeOwners <= 1) {
                throw new BusinessRuleException("Không thể hạ quyền Chủ trang trại duy nhất còn lại của trang trại");
            }
            member.setMemberRole(FarmMember.normalizeMemberRole(request.farmRole()));
        } else if (request.farmRole() != null) {
            member.setMemberRole(FarmMember.normalizeMemberRole(request.farmRole()));
        }

        // Bước 4: Xử lý thay đổi trạng thái; nếu chuyển sang ngừng hoạt động thì ủy quyền sang deactivateStaff
        // để đảm bảo toàn bộ phân công phân khu đang mở của nhân viên cũng được kết thúc đồng bộ
        if (request.status() != null && !request.status().equalsIgnoreCase(member.getMembershipStatus())) {
            if ("suspended".equalsIgnoreCase(request.status()) || "left".equalsIgnoreCase(request.status()) || "inactive".equalsIgnoreCase(request.status())) {
                deactivateStaff(currentUserId, farmId, memberId);
                return toResponse(member, 0);
            }
            member.setMembershipStatus(request.status().toLowerCase());
        }

        FarmMember saved = farmMemberRepository.save(member);
        return toResponse(saved, null);
    }

    /**
     * Ngừng hoạt động một thành viên (chuyển trạng thái sang {@code left}) và tự động kết thúc
     * mọi phân công phân khu đang có hiệu lực của thành viên đó.
     *
     * @param currentUserId ID chủ trang trại
     * @param farmId        ID trang trại
     * @param memberId      ID thành viên cần ngừng hoạt động
     */
    @Override
    public void deactivateStaff(Integer currentUserId, Integer farmId, Integer memberId) {
        // Bước 1: Kiểm tra quyền Chủ trang trại và xác minh thành viên thuộc đúng trang trại
        accessGuard.requireFarmOwner(currentUserId, farmId);

        FarmMember member = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thành viên ID: " + memberId));

        if (!member.getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Thành viên không thuộc trang trại này");
        }

        // Bước 2: Chặn ngừng hoạt động Chủ trang trại duy nhất để trang trại luôn có người quản lý
        if (member.isOwner()) {
            long activeOwners = farmMemberRepository.countByFarmIdAndFarmRoleAndStatus(farmId, "owner", "active");
            if (activeOwners <= 1) {
                throw new BusinessRuleException("Không thể ngừng hoạt động Chủ trang trại duy nhất của trang trại");
            }
        }

        // Bước 3: Chuyển trạng thái thành viên sang "left"
        member.setMembershipStatus("left");
        farmMemberRepository.save(member);

        // Bước 4: Đóng tất cả phân công khu vực đang mở bằng cách gán thời điểm kết thúc (endedAt)
        List<StaffZoneAssignment> activeAssignments = assignmentRepository.findActiveAssignmentsByMemberId(memberId);
        for (StaffZoneAssignment assignment : activeAssignments) {
            assignment.setEndedAt(Instant.now());
            assignmentRepository.save(assignment);
        }
    }

    /**
     * Xóa nhân viên khỏi trang trại.
     * Ưu tiên xóa cứng nếu chưa phát sinh dữ liệu ràng buộc khóa ngoại; ngược lại tự động fallback sang xóa mềm ({@code left}).
     *
     * @param currentUserId ID chủ trang trại
     * @param farmId        ID trang trại
     * @param memberId      ID thành viên cần xóa
     */
    @Override
    public void deleteStaff(Integer currentUserId, Integer farmId, Integer memberId) {
        // Bước 1: Kiểm tra quyền Owner, sự tồn tại và phạm vi trang trại
        accessGuard.requireFarmOwner(currentUserId, farmId);

        FarmMember member = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thành viên ID: " + memberId));

        if (!member.getFarm().getId().equals(farmId)) {
            throw new BusinessRuleException("Thành viên không thuộc trang trại này");
        }

        // Bước 2: Bảo vệ nghiệp vụ — không cho xóa Chủ trang trại duy nhất
        if (member.isOwner()) {
            long activeOwners = farmMemberRepository.countByFarmIdAndFarmRoleAndStatus(farmId, "owner", "active");
            if (activeOwners <= 1) {
                throw new BusinessRuleException("Không thể xóa Chủ trang trại duy nhất của trang trại");
            }
        }

        // Bước 3: Kết thúc toàn bộ phân công khu vực đang hoạt động trước khi xóa
        List<StaffZoneAssignment> activeAssignments = assignmentRepository.findActiveAssignmentsByMemberId(memberId);
        for (StaffZoneAssignment assignment : activeAssignments) {
            assignment.setEndedAt(Instant.now());
            assignmentRepository.save(assignment);
        }

        // Bước 4: Thử xóa cứng và flush ngay để bắt lỗi ràng buộc khóa ngoại (FK);
        // nếu nhân viên đã có lịch sử nhật ký/phân công thì chuyển sang xóa mềm ("left")
        try {
            farmMemberRepository.delete(member);
            farmMemberRepository.flush();
        } catch (Exception ex) {
            member.setMembershipStatus("left");
            farmMemberRepository.save(member);
        }
    }

    /**
     * Tìm kiếm danh sách tài khoản ứng viên hợp lệ trong hệ thống để mời vào trang trại.
     * Tự động loại trừ bản thân người mời và các tài khoản đang {@code active} hoặc {@code invited} trong trang trại.
     *
     * @param currentUserId ID chủ trang trại
     * @param farmId        ID trang trại
     * @param keyword       từ khóa tìm kiếm theo họ tên/email/số điện thoại (tùy chọn)
     * @return danh sách tối đa 30 ứng viên hợp lệ
     */
        @Override
    @Transactional(readOnly = true)
    public List<CandidateUserRespDTO> getCandidateUsers(Integer currentUserId, Integer farmId, String keyword) {
        // Bước 1: Chỉ chủ trang trại mới được tìm ứng viên để mời
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Bước 2: Tập hợp ID các user cần loại trừ (đã active, đang có lời mời pending, hoặc chính chủ trang trại)
        List<FarmMember> existingMembers = farmMemberRepository.findByFarmId(farmId);
        Set<Integer> excludedUserIds = existingMembers.stream()
                .filter(m -> "active".equalsIgnoreCase(m.getMembershipStatus()) || "invited".equalsIgnoreCase(m.getMembershipStatus()))
                .map(m -> m.getUser().getId())
                .collect(Collectors.toSet());
        excludedUserIds.add(currentUserId);

        // Bước 3: Tìm tối đa 30 tài khoản đang active khớp từ khóa, sắp xếp theo họ tên
        String search = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;
        Page<User> usersPage = userRepository.searchUsers("active", search, PageRequest.of(0, 30, Sort.by("fullName").ascending()));

        // Bước 4: Lọc bỏ danh sách loại trừ và map sang DTO ứng viên
        return usersPage.getContent().stream()
                .filter(u -> !excludedUserIds.contains(u.getId()))
                .map(u -> new CandidateUserRespDTO(
                        u.getId(),
                        u.getFullName(),
                        u.getEmail(),
                        u.getPhone(),
                        u.getAvatarUrl(),
                        u.getSystemRole()
                ))
                .toList();
    }

    /**
     * Lấy danh sách các lời mời tham gia trang trại đang chờ phản hồi ({@code invited}) của người dùng hiện tại.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @return danh sách DTO lời mời kèm thông tin trang trại và tên chủ trang trại
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmInvitationRespDTO> getPendingInvitations(Integer currentUserId) {
        List<FarmMember> invitations = farmMemberRepository.findByUserIdAndStatus(currentUserId, "invited");

        return invitations.stream().map(inv -> {
            Farm farm = inv.getFarm();
            // Tra cứu tên chủ trang trại đang active để hiển thị rõ người đại diện trang trại mời
            String ownerName = farmMemberRepository.findByFarmIdAndStatus(farm.getId(), "active").stream()
                    .filter(FarmMember::isOwner)
                    .map(m -> m.getUser().getFullName())
                    .findFirst()
                    .orElse("Chủ trang trại");

            return new FarmInvitationRespDTO(
                    inv.getId(),
                    farm.getId(),
                    farm.getFarmName(),
                    farm.getAddress(),
                    ownerName,
                    inv.getMemberRole(),
                    inv.getJobTitle(),
                    inv.getJoinedAt()
            );
        }).toList();
    }

    /**
     * Xử lý phản hồi lời mời tham gia trang trại của người dùng ({@code approve} hoặc {@code reject}).
     * Khi chấp nhận, tự động nâng cấp {@code systemRole} của tài khoản nếu vai trò mới cao hơn vai trò hệ thống hiện tại.
     *
     * @param currentUserId ID người dùng phản hồi lời mời
     * @param memberId      ID bản ghi lời mời (FarmMember)
     * @param action        hành động phản hồi ({@code approve} hoặc {@code reject})
     */
    @Override
    public void respondInvitation(Integer currentUserId, Integer memberId, String action) {
        // Bước 1: Tìm bản ghi lời mời
        FarmMember member = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy lời mời với ID: " + memberId));

        // Bước 2: Đảm bảo chỉ chính người được mời mới được phép phản hồi (chống duyệt hộ/IDOR)
        if (!member.getUser().getId().equals(currentUserId)) {
            throw new AccessDeniedException("Bạn không có quyền phản hồi lời mời của tài khoản khác");
        }

        // Bước 3: Chỉ cho phép phản hồi khi bản ghi đang ở trạng thái "invited"
        if (!"invited".equalsIgnoreCase(member.getMembershipStatus())) {
            throw new BusinessRuleException("Lời mời này không ở trạng thái chờ phản hồi (Trạng thái hiện tại: " + member.getMembershipStatus() + ")");
        }

        // Bước 4: Xử lý theo hành động đồng ý hoặc từ chối
        if ("approve".equalsIgnoreCase(action)) {
            member.setMembershipStatus("active");
            member.setJoinedAt(Instant.now());
            farmMemberRepository.save(member);

            // Đồng bộ nâng cấp systemRole của User để mở quyền truy cập giao diện tương ứng (không hạ quyền admin/owner)
            User user = member.getUser();
            String role = member.getMemberRole() != null ? member.getMemberRole().toLowerCase() : "member";
            String currentSysRole = user.getSystemRole() != null ? user.getSystemRole().toLowerCase() : "user";
            if ("owner".equals(role) && ("user".equals(currentSysRole) || "staff".equals(currentSysRole))) {
                user.setSystemRole("owner");
                userRepository.save(user);
            } else if (!"owner".equals(role) && "user".equals(currentSysRole)) {
                user.setSystemRole("staff");
                userRepository.save(user);
            }
        } else if ("reject".equalsIgnoreCase(action)) {
            // Từ chối lời mời -> đánh dấu "left" để có thể mời lại sau nếu cần
            member.setMembershipStatus("left");
            farmMemberRepository.save(member);
        } else {
            throw new BusinessRuleException("Hành động không hợp lệ: " + action + ". Chỉ chấp nhận 'approve' hoặc 'reject'.");
        }
    }

    /** Mapper chuyển đổi từ {@link FarmMember} sang {@link FarmMemberRespDTO}. */
    private final FarmStaffMapper farmStaffMapper = new FarmStaffMapper();

    /**
     * Chuyển đổi entity {@link FarmMember} sang DTO phản hồi kèm số lượng phân công đang hoạt động.
     *
     * @param member                entity thành viên trang trại
     * @param activeAssignmentCount số phân công đã đếm sẵn (nếu null sẽ tự truy vấn DB)
     * @return DTO thành viên trang trại
     */
    private FarmMemberRespDTO toResponse(FarmMember member, Integer activeAssignmentCount) {
        int count = (activeAssignmentCount != null)
                ? activeAssignmentCount
                : assignmentRepository.findByFarmMemberIdAndEndedAtIsNull(member.getId()).size();
        return farmStaffMapper.toStaffMemberResponse(member, count);
    }
}
