package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.farm.*;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.StaffZoneAssignment;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.Zone;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.farmregistration.FarmRegistration;
import com.mycropdiary.api.exception.BusinessRuleException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.FarmMapper;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.ZoneRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.farmregistration.FarmRegistrationRepository;
import com.mycropdiary.api.service.FarmService;
import com.mycropdiary.api.util.FarmAccessGuard;
import com.mycropdiary.api.util.GeoAreaUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.mycropdiary.api.service.NotificationService;

import java.util.logging.Logger;
import java.math.BigDecimal;
import java.util.List;

/**
 * Lớp triển khai các dịch vụ nghiệp vụ cốt lõi cho module Farm Core.
 * <p>
 * Đảm nhận các chức năng chính:
 * <ul>
 *     <li>Tạo mới, tra cứu, tìm kiếm phân trang, cập nhật và lưu trữ (xóa mềm) trang trại.</li>
 *     <li>Xác thực tọa độ GPS (WGS84) và tính hợp lệ của diện tích ranh giới đa giác so với các phân khu.</li>
 *     <li>Áp dụng quy trình phê duyệt qua {@link FarmRegistration} khi chủ trang trại (không phải Admin) chỉnh sửa thông tin trang trại.</li>
 *     <li>Quản lý thành viên trang trại, tạo phân khu (Zone) và phân công nhân viên phụ trách phân khu ở mức cơ bản.</li>
 * </ul>
 */
@Service
@Transactional
public class FarmServiceImpl implements FarmService {
    /** Repository thao tác với bảng trang trại (Farm). */
    private final FarmRepository farmRepository;
    /** Repository quản lý thành viên thuộc trang trại (FarmMember). */
    private final FarmMemberRepository farmMemberRepository;
    /** Repository truy vấn thông tin tài khoản người dùng hệ thống. */
    private final UserRepository userRepository;
    /** Repository quản lý các phân khu sản xuất (Zone) trong trang trại. */
    private final ZoneRepository zoneRepository;
    /** Repository quản lý lịch sử phân công nhân viên vào phân khu. */
    private final StaffZoneAssignmentRepository staffZoneAssignmentRepository;
    /** Mapper chuyển đổi giữa các Entity trang trại/thành viên/phân khu và DTO phản hồi. */
    private final FarmMapper farmMapper;
    /** Thành phần kiểm tra quyền truy cập và vai trò của người dùng trên trang trại. */
    private final FarmAccessGuard farmAccessGuard;
    /** Dịch vụ gửi thông báo in-app cho Admin hoặc thành viên liên quan. */
    private final NotificationService notificationService;
    /** Repository mùa vụ canh tác, dùng để chặn xóa trang trại khi còn mùa vụ đang hoạt động. */
    private final CropSeasonRepository cropSeasonRepository;

    /**
     * Repository đơn đăng ký/chỉnh sửa trang trại chờ Admin duyệt.
     * Được đánh dấu {@code required = false} để không gây lỗi khởi tạo trong các unit test độc lập.
     */
    @Autowired(required = false)
    private FarmRegistrationRepository farmRegistrationRepository;

    /**
     * Constructor 8 tham số giữ tương thích ngược (chủ yếu cho unit test không cần {@link CropSeasonRepository}).
     */
    public FarmServiceImpl(
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            UserRepository userRepository,
            ZoneRepository zoneRepository,
            StaffZoneAssignmentRepository staffZoneAssignmentRepository,
            FarmMapper farmMapper,
            FarmAccessGuard farmAccessGuard,
            NotificationService notificationService) {
        this(farmRepository, farmMemberRepository, userRepository, zoneRepository, staffZoneAssignmentRepository,
                farmMapper, farmAccessGuard, notificationService, null);
    }

    /**
     * Constructor chính được Spring IoC tự động inject đầy đủ các dependency.
     */
    @Autowired
    public FarmServiceImpl(
            FarmRepository farmRepository,
            FarmMemberRepository farmMemberRepository,
            UserRepository userRepository,
            ZoneRepository zoneRepository,
            StaffZoneAssignmentRepository staffZoneAssignmentRepository,
            FarmMapper farmMapper,
            FarmAccessGuard farmAccessGuard,
            NotificationService notificationService,
            CropSeasonRepository cropSeasonRepository) {
        this.farmRepository = farmRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.userRepository = userRepository;
        this.zoneRepository = zoneRepository;
        this.staffZoneAssignmentRepository = staffZoneAssignmentRepository;
        this.farmMapper = farmMapper;
        this.farmAccessGuard = farmAccessGuard;
        this.notificationService = notificationService;
        this.cropSeasonRepository = cropSeasonRepository;
    }

    /**
     * Kiểm tra tính hợp lệ của cặp tọa độ GPS (vĩ độ và kinh độ).
     *
     * @param latitude  vĩ độ (hợp lệ trong đoạn [-90, 90])
     * @param longitude kinh độ (hợp lệ trong đoạn [-180, 180])
     */
    private void validateCoordinates(BigDecimal latitude, BigDecimal longitude) {
        // Cho phép bỏ trống cả hai nếu trang trại chưa ghim vị trí trên bản đồ
        if (latitude == null && longitude == null) {
            return;
        }
        // Không chấp nhận trường hợp chỉ nhập 1 trong 2 giá trị tọa độ
        if (latitude == null || longitude == null) {
            throw new IllegalArgumentException("Both latitude and longitude must be provided together");
        }
        // Kiểm tra miền giá trị chuẩn WGS84 của vĩ độ và kinh độ
        if (latitude.doubleValue() < -90.0 || latitude.doubleValue() > 90.0) {
            throw new IllegalArgumentException("Latitude must be between -90 and 90 degrees");
        }
        if (longitude.doubleValue() < -180.0 || longitude.doubleValue() > 180.0) {
            throw new IllegalArgumentException("Longitude must be between -180 and 180 degrees");
        }
    }

    /**
     * Kiểm tra tính hợp lệ của chuỗi tọa độ ranh giới đa giác (polygon) của trang trại.
     * Nếu đang cập nhật trang trại đã tồn tại, đối chiếu thêm để đảm bảo diện tích trang trại
     * không nhỏ hơn tổng diện tích các phân khu (Zone) hiện có bên trong.
     *
     * @param boundaryCoordinates chuỗi JSON/GeoJSON mô tả ranh giới đa giác trang trại
     * @param existingFarmId      ID trang trại hiện có (null nếu đang tạo mới)
     */
    private void validateBoundaryArea(String boundaryCoordinates, Integer existingFarmId) {
        // Bỏ qua kiểm tra nếu người dùng không vẽ/gửi ranh giới bản đồ
        if (boundaryCoordinates == null || boundaryCoordinates.isBlank()) {
            return;
        }
        // Tính diện tích đa giác theo đơn vị mét vuông (m²)
        double areaM2 = GeoAreaUtils.calculatePolygonAreaM2(boundaryCoordinates);
        if (areaM2 <= 0.0) {
            throw new BusinessRuleException("Diện tích vùng ranh giới trang trại trên bản đồ phải lớn hơn 0 m² (cần ít nhất 3 điểm hợp lệ).");
        }
        // Khi cập nhật trang trại cũ, đảm bảo ranh giới mới vẫn bao trọn tổng diện tích các phân khu đang tồn tại
        if (existingFarmId != null) {
            List<Zone> zones = zoneRepository.findByFarmId(existingFarmId);
            // Quy đổi toàn bộ diện tích phân khu về cùng đơn vị m² trước khi cộng dồn
            BigDecimal totalZonesM2 = zones.stream()
                    .map(z -> GeoAreaUtils.toSquareMeters(z.getAreaValue(), z.getAreaUnit()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (totalZonesM2.compareTo(BigDecimal.valueOf(areaM2)) > 0) {
                throw new BusinessRuleException("Diện tích trang trại trên bản đồ (" + Math.round(areaM2)
                        + " m²) không được nhỏ hơn tổng diện tích các phân khu hiện có (" + totalZonesM2.stripTrailingZeros().toPlainString() + " m²).");
            }
        }
    }

    /**
     * Tạo mới một trang trại và tự động gán người tạo làm chủ sở hữu (owner) đang hoạt động.
     *
     * @param currentUserId ID người dùng thực hiện tạo trang trại
     * @param request       dữ liệu khởi tạo trang trại
     * @return thông tin chi tiết trang trại vừa tạo kèm vai trò {@code owner}
     */
    @Override
    public FarmRespDTO createFarm(Integer currentUserId, CreateFarmReqDTO request) {
        // Bước 1: Kiểm tra tính hợp lệ của tọa độ điểm và ranh giới đa giác
        validateCoordinates(request.latitude(), request.longitude());
        validateBoundaryArea(request.boundaryCoordinates(), null);

        // Bước 2: Tìm tài khoản người tạo trang trại
        User currentUser = userRepository.findById(currentUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + currentUserId));

        // Bước 3: Khởi tạo entity Farm với trạng thái mặc định "active"
        Farm farm = new Farm();
        farm.setFarmName(request.farmName());
        farm.setDescription(request.description());
        farm.setAddress(request.address() != null ? request.address() : "");
        farm.setLatitude(request.latitude());
        farm.setLongitude(request.longitude());
        farm.setBoundaryCoordinates(request.boundaryCoordinates());
        farm.setCoverImageUrl(request.coverImageUrl());
        farm.setFarmMapUrl(request.farmMapUrl());
        farm.setCreatedBy(currentUser);
        farm.setFarmStatus("active");

        Farm savedFarm = farmRepository.save(farm);

        // Bước 4: Tự động tạo bản ghi FarmMember vai trò "owner" (active) cho người tạo
        FarmMember ownerMember = new FarmMember(savedFarm, currentUser, "owner", "active");
        farmMemberRepository.save(ownerMember);

        // Bước 5: Chuyển đổi sang DTO phản hồi kèm vai trò chủ sở hữu
        return farmMapper.toResponse(savedFarm, "owner");
    }

    /**
     * Lấy thông tin chi tiết của một trang trại theo ID (yêu cầu người dùng là thành viên trang trại).
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại cần xem
     * @return DTO chi tiết trang trại kèm vai trò của người dùng hiện tại
     */
    @Override
    @Transactional(readOnly = true)
    public FarmRespDTO getFarmById(Integer currentUserId, Integer farmId) {
        // Bước 1: Kiểm tra trang trại có tồn tại hay không
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm not found: " + farmId));

        // Bước 2: Xác thực quyền thành viên và lấy vai trò của người dùng trong trang trại
        farmAccessGuard.requireFarmMember(currentUserId, farmId);
        String userRole = farmAccessGuard.getUserRoleInFarm(currentUserId, farmId);

        return farmMapper.toResponse(farm, userRole);
    }

    /**
     * Tìm kiếm phân trang các trang trại người dùng có quyền truy cập (phiên bản rút gọn không lọc theo diện tích).
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<FarmSummaryRespDTO> searchFarms(Integer currentUserId, String keyword, String status, String province,
            Pageable pageable) {
        // Ủy quyền về hàm tìm kiếm đầy đủ với khoảng diện tích minArea/maxArea = null
        return searchFarms(currentUserId, keyword, province, status, null, null, pageable);
    }

    /**
     * Tìm kiếm phân trang các trang trại người dùng có quyền truy cập kèm đầy đủ bộ lọc.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param keyword       từ khóa tìm theo tên/địa chỉ trang trại
     * @param province      bộ lọc tỉnh/thành phố
     * @param status        bộ lọc trạng thái trang trại
     * @param minArea       diện tích tối thiểu
     * @param maxArea       diện tích tối đa
     * @param pageable      thông tin phân trang và sắp xếp
     * @return trang kết quả {@link FarmSummaryRespDTO}
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<FarmSummaryRespDTO> searchFarms(
            Integer currentUserId,
            String keyword,
            String province,
            String status,
            BigDecimal minArea,
            BigDecimal maxArea,
            Pageable pageable) {
        // Mặc định sắp xếp tăng dần theo tên trang trại nếu client không truyền tiêu chí sort
        Pageable sortedPageable = pageable;
        if (pageable.getSort().isUnsorted()) {
            sortedPageable = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                    Sort.by("farmName").ascending());
        }

        // Truy vấn danh sách trang trại thỏa mãn quyền truy cập và các điều kiện lọc
        Page<Farm> farmPage = farmRepository.searchAccessibleFarms(
                currentUserId, keyword, province, status, minArea, maxArea, sortedPageable);

        // Chuyển đổi từng trang trại sang DTO tóm tắt gắn kèm vai trò của người dùng trong trang trại đó
        List<FarmSummaryRespDTO> content = farmPage.getContent().stream()
                .map(farm -> {
                    String role = farmAccessGuard.getUserRoleInFarm(currentUserId, farm.getId());
                    return farmMapper.toSummary(farm, role);
                })
                .toList();

        return new PageResp<>(
                content,
                farmPage.getNumber(),
                farmPage.getSize(),
                farmPage.getTotalElements(),
                farmPage.getTotalPages(),
                farmPage.isLast());
    }

    /**
     * Lấy toàn bộ danh sách trang trại mà người dùng có quyền truy cập (không phân trang, phục vụ dropdown/chuyển đổi farm).
     *
     * @param currentUserId ID người dùng hiện tại
     * @return danh sách tóm tắt trang trại kèm vai trò
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmSummaryRespDTO> findAllAccessibleFarms(Integer currentUserId) {
        List<Farm> farms = farmRepository.findAllAccessibleFarmsByUser(currentUserId);
        return farms.stream()
                .map(farm -> {
                    String role = farmAccessGuard.getUserRoleInFarm(currentUserId, farm.getId());
                    return farmMapper.toSummary(farm, role);
                })
                .toList();
    }

    /**
     * Cập nhật thông tin trang trại.
     * <p>
     * Quy tắc nghiệp vụ quan trọng:
     * <ul>
     *     <li>Nếu người thao tác là Chủ trang trại (không phải Admin hệ thống): không ghi đè trực tiếp
     *         dữ liệu trang trại đang vận hành, mà tạo/cập nhật yêu cầu {@link FarmRegistration} ở trạng thái
     *         {@code pending} để Admin kiểm duyệt trước khi áp dụng.</li>
     *     <li>Nếu người thao tác là Admin hệ thống: áp dụng cập nhật từng phần (partial update) trực tiếp lên DB.</li>
     * </ul>
     *
     * @param currentUserId ID người dùng thực hiện cập nhật
     * @param farmId        ID trang trại cần cập nhật
     * @param request       dữ liệu cập nhật
     * @return thông tin trang trại (giữ nguyên dữ liệu hiện tại nếu gửi chờ duyệt, hoặc dữ liệu mới nếu Admin sửa)
     */
    @Override
    public FarmRespDTO updateFarm(Integer currentUserId, Integer farmId, UpdateFarmReqDTO request) {
        // Bước 1: Tìm trang trại và kiểm tra quyền Chủ trang trại hoặc Admin
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm not found: " + farmId));

        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);
        // Bước 2: Kiểm tra tọa độ GPS và diện tích ranh giới mới (đối chiếu với tổng diện tích các phân khu hiện có)
        validateCoordinates(request.latitude(), request.longitude());
        if (request.boundaryCoordinates() != null && !request.boundaryCoordinates().isBlank()) {
            validateBoundaryArea(request.boundaryCoordinates(), farmId);
        }

        // Bước 3: Nếu là Chủ trang trại (không phải Admin), đẩy thay đổi vào hàng đợi duyệt FarmRegistration
        // thay vì ghi đè trực tiếp dữ liệu trang trại đang hoạt động; Admin duyệt xong mới áp dụng vào Farm.
        User actor = userRepository.findById(currentUserId).orElse(null);
        if (actor != null && !"admin".equalsIgnoreCase(actor.getSystemRole()) && farmRegistrationRepository != null) {
            // Tái sử dụng yêu cầu pending gần nhất của trang trại này nếu có, tránh tạo trùng nhiều đơn chờ duyệt
            FarmRegistration reviewReq = farmRegistrationRepository
                    .findFirstByResultingFarmIdAndRegistrationStatusIgnoreCaseOrderByIdDesc(farm.getId(), "pending")
                    .orElseGet(FarmRegistration::new);

            // Hợp nhất dữ liệu đề xuất mới với dữ liệu hiện tại của trang trại cho các trường không gửi lên
            String proposedName = (request.farmName() != null && !request.farmName().isBlank())
                    ? request.farmName().trim()
                    : farm.getFarmName();
            String proposedAddress = request.address() != null
                    ? request.address().trim()
                    : (farm.getAddress() != null ? farm.getAddress() : "");
            String proposedDesc = request.description() != null
                    ? request.description().trim()
                    : (farm.getDescription() != null ? farm.getDescription() : "");
            BigDecimal proposedLat = request.latitude() != null ? request.latitude() : farm.getLatitude();
            BigDecimal proposedLng = request.longitude() != null ? request.longitude() : farm.getLongitude();
            String proposedBoundary = request.boundaryCoordinates() != null
                    ? request.boundaryCoordinates()
                    : farm.getBoundaryCoordinates();
            String proposedDocUrl = (request.farmMapUrl() != null && !request.farmMapUrl().isBlank())
                    ? request.farmMapUrl().trim()
                    : farm.getFarmMapUrl();

            // Gán thông tin đề xuất và đặt lại trạng thái duyệt về "pending"
            reviewReq.setUser(actor);
            reviewReq.setFarmName(proposedName);
            reviewReq.setAddress(proposedAddress);
            reviewReq.setLatitude(proposedLat);
            reviewReq.setLongitude(proposedLng);
            reviewReq.setBoundaryCoordinates(proposedBoundary);
            reviewReq.setDocumentUrl(proposedDocUrl);
            reviewReq.setRegistrationNote("[Cập nhật trang trại #" + farm.getId() + "] " + proposedDesc);
            reviewReq.setRegistrationStatus("pending");
            reviewReq.setResultingFarmId(farm.getId());
            reviewReq.setReviewedBy(null);
            reviewReq.setReviewedAt(null);
            reviewReq.setRejectionReason(null);
            farmRegistrationRepository.save(reviewReq);

            // Gửi thông báo đến tất cả Admin (best-effort: không để lỗi thông báo làm rollback đơn chờ duyệt)
            if (notificationService != null) {
                try {
                    userRepository.findAll().stream()
                            .filter(u -> "admin".equalsIgnoreCase(u.getSystemRole()))
                            .forEach(admin -> notificationService.createNotification(
                                    admin.getId(),
                                    "Yêu cầu duyệt cập nhật trang trại",
                                    "Chủ trang trại " + actor.getFullName() + " vừa gửi yêu cầu chỉnh sửa thông tin trang trại \"" + proposedName + "\". Vui lòng kiểm tra và phê duyệt.",
                                    "FARM_REGISTRATION",
                                    "/admin/registrations"
                            ));
                } catch (Exception ignored) {
                    // Best-effort admin notification: bỏ qua lỗi gửi thông báo để không gián đoạn luồng chính
                }
            }

            // Trả về dữ liệu hiện hành của trang trại (chưa thay đổi cho đến khi Admin phê duyệt)
            String userRole = farmAccessGuard.getUserRoleInFarm(currentUserId, farmId);
            return farmMapper.toResponse(farm, userRole);
        }

        // Bước 4 (Nhánh Admin): Cập nhật trực tiếp từng trường có gửi trong request (partial update)
        if (request.farmName() != null && !request.farmName().isBlank()) {
            farm.setFarmName(request.farmName());
        }
        if (request.description() != null) {
            farm.setDescription(request.description());
        }
        if (request.address() != null) {
            farm.setAddress(request.address());
        }
        if (request.latitude() != null) {
            farm.setLatitude(request.latitude());
        }
        if (request.longitude() != null) {
            farm.setLongitude(request.longitude());
        }
        if (request.boundaryCoordinates() != null) {
            farm.setBoundaryCoordinates(request.boundaryCoordinates());
        }
        if (request.coverImageUrl() != null) {
            farm.setCoverImageUrl(request.coverImageUrl());
        }
        if (request.farmMapUrl() != null) {
            farm.setFarmMapUrl(request.farmMapUrl());
        }
        if (request.status() != null && !request.status().isBlank()) {
            farm.setFarmStatus(request.status());
        }

        Farm updatedFarm = farmRepository.save(farm);
        String userRole = farmAccessGuard.getUserRoleInFarm(currentUserId, farmId);
        return farmMapper.toResponse(updatedFarm, userRole);
    }

    /**
     * Xóa mềm (lưu trữ) trang trại bằng cách chuyển trạng thái sang {@code archived}.
     * Chặn thao tác nếu trang trại vẫn còn mùa vụ canh tác đang hoạt động.
     *
     * @param currentUserId ID người dùng thực hiện xóa
     * @param farmId        ID trang trại cần lưu trữ
     */
    @Override
    public void deleteFarm(Integer currentUserId, Integer farmId) {
        // Bước 1: Kiểm tra tồn tại trang trại và quyền Owner/Admin
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm not found: " + farmId));

        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 2: Ràng buộc nghiệp vụ — không cho xóa trang trại khi còn mùa vụ chưa kết thúc/hủy/lưu trữ
        if (cropSeasonRepository != null) {
            List<CropSeason> seasons = cropSeasonRepository.findByFarmId(farmId);
            boolean hasActiveSeason = seasons != null && seasons.stream().anyMatch(s -> {
                String st = s.getSeasonStatus();
                return st == null || (!"completed".equalsIgnoreCase(st)
                        && !"cancelled".equalsIgnoreCase(st)
                        && !"archived".equalsIgnoreCase(st));
            });
            if (hasActiveSeason) {
                throw new BusinessRuleException("Không thể xóa trang trại khi vẫn còn mùa vụ canh tác đang hoạt động.");
            }
        }

        // Bước 3: Xóa mềm sang trạng thái "archived" để giữ toàn vẹn dữ liệu nhật ký và truy xuất nguồn gốc
        farm.setFarmStatus("archived");
        farmRepository.save(farm);
    }

    /**
     * Mời một tài khoản người dùng tham gia trang trại thông qua email.
     * Thành viên mới được tạo ở trạng thái {@code invited} chờ người được mời xác nhận.
     *
     * @param currentUserId ID người mời (Owner hoặc Admin)
     * @param farmId        ID trang trại
     * @param request       thông tin email, vai trò và chức danh
     * @return thông tin thành viên vừa tạo ở trạng thái lời mời
     */
    @Override
    public FarmMemberRespDTO addMember(Integer currentUserId, Integer farmId, AddFarmMemberReqDTO request) {
        // Bước 1: Kiểm tra tồn tại trang trại và quyền Owner/Admin
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm not found: " + farmId));

        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 2: Kiểm tra email đầu vào hợp lệ và không vượt giới hạn cột DB (255 ký tự)
        if (request.email() == null || request.email().isBlank() || request.email().trim().length() > 255) {
            throw new IllegalArgumentException("Email thành viên phải hợp lệ và không vượt quá 255 ký tự");
        }

        // Bước 3: Chuẩn hóa vai trò (mặc định "member"); nếu là "owner" thì kiểm tra chưa có chủ sở hữu active nào khác
        String role = request.farmRole() != null ? request.farmRole().toLowerCase() : "member";
        if ("owner".equalsIgnoreCase(role)) {
            boolean hasActiveOwner = farmMemberRepository.existsByFarmIdAndFarmRoleAndStatus(farmId, "owner", "active");
            if (hasActiveOwner) {
                throw new BusinessRuleException("Trang trại đã có chủ sở hữu (Owner) đang hoạt động");
            }
        }

        // Bước 4: Tìm tài khoản người dùng theo email và kiểm tra chưa tồn tại trong danh sách thành viên trang trại
        User targetUser = userRepository.findByEmailIgnoreCase(request.email())
                .orElseThrow(() -> new ResourceNotFoundException("User not found with email: " + request.email()));

        if (farmMemberRepository.existsByFarmIdAndUserId(farmId, targetUser.getId())) {
            throw new IllegalArgumentException("User is already a member of this farm");
        }

        // Bước 5: Lưu bản ghi FarmMember với trạng thái "invited" chờ người dùng chấp nhận
        FarmMember newMember = new FarmMember(farm, targetUser, role, "invited");
        if (request.jobTitle() != null && !request.jobTitle().isBlank()) {
            newMember.setJobTitle(request.jobTitle());
        }
        FarmMember savedMember = farmMemberRepository.save(newMember);
        savedMember.setJobTitle(newMember.getJobTitle());

        // Bước 6: Gửi thông báo lời mời tham gia trang trại cho người dùng đích
        if (notificationService != null) {
            notificationService.createNotification(
                    targetUser.getId(),
                    "Lời mời tham gia trang trại",
                    "Bạn được mời tham gia trang trại \"" + farm.getFarmName() + "\". Vui lòng vào Quản lý trang trại để Đồng ý hoặc Từ chối.",
                    "FARM_INVITATION",
                    "/farms");
        }

        return farmMapper.toMemberResponse(savedMember);
    }

    /**
     * Lấy danh sách toàn bộ thành viên của một trang trại.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại
     * @return danh sách DTO thành viên trang trại
     */
    @Override
    @Transactional(readOnly = true)
    public List<FarmMemberRespDTO> getFarmMembers(Integer currentUserId, Integer farmId) {
        // Yêu cầu người xem phải là thành viên của trang trại
        farmAccessGuard.requireFarmMember(currentUserId, farmId);
        List<FarmMember> members = farmMemberRepository.findByFarmId(farmId);
        return members.stream()
                .map(farmMapper::toMemberResponse)
                .toList();
    }

    /**
     * Gỡ (xóa mềm sang trạng thái {@code left}) một thành viên khỏi trang trại.
     * Đảm bảo không thể gỡ chủ trang trại duy nhất còn đang hoạt động.
     *
     * @param currentUserId ID người thực hiện (Owner hoặc Admin)
     * @param farmId        ID trang trại
     * @param memberId      ID bản ghi thành viên cần gỡ
     */
    @Override
    public void removeMember(Integer currentUserId, Integer farmId, Integer memberId) {
        // Bước 1: Kiểm tra quyền Owner/Admin
        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 2: Tìm bản ghi thành viên và xác minh thuộc đúng trang trại (chống thao tác chéo farm)
        FarmMember member = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm member not found: " + memberId));

        if (!member.getFarm().getId().equals(farmId)) {
            throw new IllegalArgumentException("Member does not belong to this farm");
        }

        // Bước 3: Bảo vệ nghiệp vụ — không cho phép xóa chủ trang trại duy nhất để tránh farm vô chủ
        if (member.isOwner()) {
            long activeOwners = farmMemberRepository.countByFarmIdAndFarmRoleAndStatus(farmId, "owner", "active");
            if (activeOwners <= 1) {
                throw new BusinessRuleException("Không thể xóa chủ trang trại duy nhất");
            }
        }

        // Bước 4: Chuyển trạng thái thành viên sang "left" (xóa mềm) và gửi thông báo cho người bị gỡ
        member.setMembershipStatus("left");
        farmMemberRepository.save(member);

        if (notificationService != null) {
            notificationService.createNotification(
                    member.getUser().getId(),
                    "Removed from farm",
                    "You are no longer a member of the farm: "
                            + member.getFarm().getFarmName(),
                    "FARM_MEMBER_REMOVED",
                    "/dashboard");
        }
    }

    /**
     * Phân công một nhân viên trang trại phụ trách một phân khu (Zone) cụ thể.
     *
     * @param currentUserId ID người phân công (Owner hoặc Admin)
     * @param farmId        ID trang trại
     * @param memberId      ID thành viên trang trại được phân công
     * @param request       thông tin phân khu và khoảng thời gian phân công
     * @return DTO bản ghi phân công vừa tạo
     */
    @Override
    public StaffZoneAssignmentRespDTO assignStaffToZone(Integer currentUserId, Integer farmId, Integer memberId,
            AssignStaffZoneReqDTO request) {
        // Bước 1: Kiểm tra quyền Owner/Admin
        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 2: Xác minh nhân viên tồn tại và thuộc đúng trang trại
        FarmMember staffMember = farmMemberRepository.findById(memberId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm member not found: " + memberId));

        if (!staffMember.getFarm().getId().equals(farmId)) {
            throw new IllegalArgumentException("Staff member does not belong to this farm");
        }

        // Bước 3: Xác minh phân khu tồn tại và thuộc đúng trang trại (tránh gán chéo giữa các farm)
        Zone zone = zoneRepository.findById(request.zoneId())
                .orElseThrow(() -> new ResourceNotFoundException("Zone not found: " + request.zoneId()));

        if (!zone.getFarm().getId().equals(farmId)) {
            throw new IllegalArgumentException("Zone does not belong to this farm");
        }

        // Bước 4: Ngăn phân công trùng khi nhân viên đang phụ trách phân khu này (endedAt == null)
        boolean alreadyAssigned = staffZoneAssignmentRepository.existsByFarmMemberIdAndZoneIdAndEndedAtIsNull(memberId,
                request.zoneId());
        if (alreadyAssigned) {
            throw new IllegalArgumentException("Staff member is already assigned to this zone");
        }

        // Bước 5: Tạo và lưu bản ghi phân công kèm thời gian bắt đầu/kết thúc (nếu có)
        StaffZoneAssignment assignment = new StaffZoneAssignment(staffMember, zone);
        if (request.startDate() != null) {
            assignment.setAssignedAt(request.startDate());
        }
        if (request.endDate() != null) {
            assignment.setEndedAt(request.endDate());
        }
        StaffZoneAssignment saved = staffZoneAssignmentRepository.save(assignment);

        return farmMapper.toStaffZoneAssignmentResponse(saved);
    }

    /**
     * Tạo mới một phân khu sản xuất (Zone) trong trang trại.
     *
     * @param currentUserId ID người tạo (Owner hoặc Admin)
     * @param farmId        ID trang trại
     * @param request       thông tin phân khu cần tạo
     * @return DTO phân khu vừa tạo
     */
    @Override
    public ZoneRespDTO createZone(Integer currentUserId, Integer farmId, CreateZoneReqDTO request) {
        // Bước 1: Kiểm tra tồn tại trang trại và quyền Owner/Admin
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Farm not found: " + farmId));

        farmAccessGuard.requireOwnerOrAdmin(currentUserId, farmId);

        // Bước 2: Đảm bảo tên phân khu là duy nhất trong phạm vi trang trại (không phân biệt hoa/thường)
        String zoneName = request.zoneName();
        if (zoneRepository.existsByFarmIdAndZoneNameIgnoreCase(farmId, zoneName)) {
            throw new IllegalArgumentException("Zone name already exists in this farm: " + zoneName);
        }

        // Bước 3: Khởi tạo và lưu entity Zone kèm đơn vị diện tích, hình ảnh nếu có
        Zone zone = new Zone(farm, zoneName, request.areaValue(), request.description());
        if (request.areaUnit() != null) {
            zone.setAreaUnit(request.areaUnit());
        }
        if (request.imageUrl() != null) {
            zone.setImageUrl(request.imageUrl());
        }
        Zone savedZone = zoneRepository.save(zone);

        return farmMapper.toZoneResponse(savedZone);
    }

    /**
     * Lấy danh sách phân khu (Zone) của trang trại theo phạm vi quyền của người dùng:
     * Owner/Admin xem toàn bộ phân khu; nhân viên thường chỉ xem các phân khu đang được phân công.
     *
     * @param currentUserId ID người dùng đang đăng nhập
     * @param farmId        ID trang trại
     * @return danh sách DTO phân khu mà người dùng được phép xem
     */
    @Override
    @Transactional(readOnly = true)
    public List<ZoneRespDTO> getZones(Integer currentUserId, Integer farmId) {
        // Xác thực tư cách thành viên và lấy vai trò trong trang trại
        FarmMember member = farmAccessGuard.requireFarmMember(currentUserId, farmId);
        String role = farmAccessGuard.getUserRoleInFarm(currentUserId, farmId);

        // Owner hoặc Admin có toàn quyền xem tất cả phân khu trong trang trại
        if ("owner".equalsIgnoreCase(role) || "admin".equalsIgnoreCase(role)) {
            List<Zone> zones = zoneRepository.findByFarmId(farmId);
            return zones.stream()
                    .map(farmMapper::toZoneResponse)
                    .toList();
        }

        // Nhân viên thường chỉ thấy các phân khu đang có phân công hiệu lực (endedAt == null)
        List<StaffZoneAssignment> assignments = staffZoneAssignmentRepository
                .findByFarmMemberIdAndEndedAtIsNull(member.getId());
        return assignments.stream()
                .map(StaffZoneAssignment::getZone)
                .map(farmMapper::toZoneResponse)
                .toList();
    }
}
