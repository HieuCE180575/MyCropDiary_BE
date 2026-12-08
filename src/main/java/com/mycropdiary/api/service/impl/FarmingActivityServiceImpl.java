package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.cultivation.*;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.*;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ForbiddenException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.StaffZoneAssignmentRepository;
import com.mycropdiary.api.repository.cultivation.*;
import com.mycropdiary.api.mapper.FarmingActivityMapper;
import com.mycropdiary.api.service.cultivation.FarmingActivityService;
import jakarta.persistence.criteria.Predicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Dịch vụ hiện thực hóa nghiệp vụ quản lý nhật ký hoạt động canh tác ({@link FarmingActivity}).
 * <p>
 * Hỗ trợ ghi nhận, tìm kiếm/lọc, xem chi tiết, cập nhật và xóa nhật ký hoạt động canh tác theo mùa vụ,
 * bao gồm xác thực quyền thành viên trang trại, ràng buộc thời gian thực hiện, phân bổ lô đất và quản lý
 * danh sách công nhân tham gia cùng số giờ công.
 */
@Service
public class FarmingActivityServiceImpl implements FarmingActivityService {

    /** Repository thao tác với bảng nhật ký hoạt động canh tác. */
    private final FarmingActivityRepository farmingActivityRepository;

    /** Repository thao tác với bảng phân công công nhân cho từng hoạt động canh tác. */
    private final ActivityWorkerRepository activityWorkerRepository;

    /** Repository truy vấn thông tin mùa vụ canh tác. */
    private final CropSeasonRepository cropSeasonRepository;

    /** Repository kiểm tra tư cách thành viên đang hoạt động trong trang trại. */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository truy vấn danh sách công nhân thuộc trang trại. */
    private final FarmWorkerRepository farmWorkerRepository;

    /** Repository truy vấn phân công nhân sự theo khu vực canh tác. */
    private final StaffZoneAssignmentRepository staffZoneAssignmentRepository;

    /** Repository truy vấn thông tin lô đất canh tác (tùy chọn khi khởi tạo tối giản). */
    private final BlockRepository blockRepository;

    /** Repository kiểm tra lô đất đã được phân bổ cho mùa vụ hay chưa. */
    private final CropSeasonBlockRepository cropSeasonBlockRepository;

    /**
     * Khởi tạo đầy đủ {@code FarmingActivityServiceImpl} với tất cả các repository phụ thuộc.
     *
     * @param farmingActivityRepository     repository nhật ký hoạt động canh tác
     * @param activityWorkerRepository      repository công nhân tham gia hoạt động
     * @param cropSeasonRepository          repository mùa vụ canh tác
     * @param farmMemberRepository          repository thành viên trang trại
     * @param farmWorkerRepository          repository công nhân trang trại
     * @param staffZoneAssignmentRepository repository phân công khu vực nhân sự
     * @param blockRepository               repository lô đất canh tác
     * @param cropSeasonBlockRepository     repository liên kết mùa vụ - lô đất
     */
    @Autowired
    public FarmingActivityServiceImpl(FarmingActivityRepository farmingActivityRepository,
                                      ActivityWorkerRepository activityWorkerRepository,
                                      CropSeasonRepository cropSeasonRepository,
                                      FarmMemberRepository farmMemberRepository,
                                      FarmWorkerRepository farmWorkerRepository,
                                      StaffZoneAssignmentRepository staffZoneAssignmentRepository,
                                      BlockRepository blockRepository,
                                      CropSeasonBlockRepository cropSeasonBlockRepository) {
        this.farmingActivityRepository = farmingActivityRepository;
        this.activityWorkerRepository = activityWorkerRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.farmWorkerRepository = farmWorkerRepository;
        this.staffZoneAssignmentRepository = staffZoneAssignmentRepository;
        this.blockRepository = blockRepository;
        this.cropSeasonBlockRepository = cropSeasonBlockRepository;
    }

    /**
     * Constructor rút gọn không yêu cầu {@link BlockRepository} và {@link CropSeasonBlockRepository},
     * phục vụ tương thích ngược hoặc khởi tạo trong unit test.
     *
     * @param farmingActivityRepository     repository nhật ký hoạt động canh tác
     * @param activityWorkerRepository      repository công nhân tham gia hoạt động
     * @param cropSeasonRepository          repository mùa vụ canh tác
     * @param farmMemberRepository          repository thành viên trang trại
     * @param farmWorkerRepository          repository công nhân trang trại
     * @param staffZoneAssignmentRepository repository phân công khu vực nhân sự
     */
    public FarmingActivityServiceImpl(FarmingActivityRepository farmingActivityRepository,
                                      ActivityWorkerRepository activityWorkerRepository,
                                      CropSeasonRepository cropSeasonRepository,
                                      FarmMemberRepository farmMemberRepository,
                                      FarmWorkerRepository farmWorkerRepository,
                                      StaffZoneAssignmentRepository staffZoneAssignmentRepository) {
        this(farmingActivityRepository, activityWorkerRepository, cropSeasonRepository,
                farmMemberRepository, farmWorkerRepository, staffZoneAssignmentRepository, null, null);
    }

    /**
     * Xác thực người dùng hiện tại là thành viên đang hoạt động ({@code "active"}) của trang trại
     * sở hữu mùa vụ canh tác.
     *
     * @param userId     ID người dùng đang thao tác
     * @param cropSeason mùa vụ canh tác cần kiểm tra quyền
     * @return bản ghi {@link FarmMember} đang hoạt động của người dùng
     * @throws ForbiddenException nếu người dùng không thuộc trang trại hoặc không ở trạng thái {@code "active"}
     */
    private FarmMember validateAndGetActiveMember(Integer userId, CropSeason cropSeason) {
        Farm farm = cropSeason.getFarm();
        return farmMemberRepository.findByFarmIdAndUserIdAndStatus(farm.getId(), userId, "active")
                .orElseThrow(() -> new ForbiddenException("Bạn không có quyền truy cập hoặc ghi nhật ký cho mùa vụ của trang trại này."));
    }

    /**
     * Tạo mới một bản ghi nhật ký hoạt động canh tác cho mùa vụ, kèm liên kết lô đất/khu vực và danh sách công nhân.
     *
     * @param currentUserId ID người dùng đang ghi nhận hoạt động
     * @param request       dữ liệu yêu cầu tạo hoạt động canh tác
     * @return {@link FarmingActivityRespDTO} chứa thông tin chi tiết hoạt động vừa tạo và danh sách công nhân
     * @throws ResourceNotFoundException nếu mùa vụ hoặc lô đất không tồn tại
     * @throws BadRequestException       nếu mùa vụ đã đóng/hủy, thời gian không hợp lệ, lô đất không thuộc mùa vụ
     *                                   hoặc dữ liệu công nhân sai quy tắc
     * @throws ForbiddenException        nếu người dùng không có quyền hoặc phân công công nhân từ trang trại khác
     */
    @Override
    @Transactional
    public FarmingActivityRespDTO createActivity(Integer currentUserId, CreateFarmActivityReqDTO request) {
        // 1. Tìm mùa vụ canh tác tương ứng; báo lỗi 404 nếu không tồn tại
        CropSeason cropSeason = cropSeasonRepository.findById(request.cropSeasonId())
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));

        // 2. Chặn tạo nhật ký mới nếu mùa vụ đã hoàn thành, đã bị hủy hoặc đã lưu trữ (BR-69)
        if ("completed".equalsIgnoreCase(cropSeason.getSeasonStatus())
                || "cancelled".equalsIgnoreCase(cropSeason.getSeasonStatus())
                || "archived".equalsIgnoreCase(cropSeason.getSeasonStatus())) {
            throw new BadRequestException("Không thể tạo nhật ký canh tác cho mùa vụ đã hoàn thành, đã bị hủy hoặc đã lưu trữ.");
        }

        // 3. Kiểm tra tính hợp lệ của thời gian bắt đầu (không vượt quá 1 ngày trong tương lai) và thời gian kết thúc
        if (request.startedAt() != null && request.startedAt().isAfter(LocalDateTime.now().plusDays(1))) {
            throw new BadRequestException("Thời gian bắt đầu hoạt động canh tác không được vượt quá 1 ngày trong tương lai.");
        }

        if (request.endedAt() != null && request.endedAt().isBefore(request.startedAt())) {
            throw new BadRequestException("Thời gian kết thúc không thể trước thời gian bắt đầu.");
        }

        // 4. Xác thực người ghi nhật ký là thành viên đang hoạt động của trang trại
        FarmMember supervisor = validateAndGetActiveMember(currentUserId, cropSeason);

        // 5. Khởi tạo thực thể hoạt động canh tác và gán các thông tin cơ bản
        FarmingActivity activity = new FarmingActivity();
        activity.setFarm(cropSeason.getFarm());
        activity.setCropSeason(cropSeason);
        activity.setCreatedBy(supervisor.getUser());
        activity.setActivityType(request.activityType().trim());
        activity.setActivityName(request.activityName().trim());
        activity.setStartedAt(request.startedAt());
        activity.setEndedAt(request.endedAt());

        // 6. Chuẩn hóa mô tả và ghi chú kết quả: nếu cả hai đều có nội dung khác nhau thì gộp chung vào description
        String desc = request.description() != null ? request.description().trim() : "";
        String resNotes = request.resultNotes() != null ? request.resultNotes().trim() : "";
        if (!desc.isEmpty() && !resNotes.isEmpty() && !desc.equals(resNotes)) {
            activity.setDescription(desc + " | Kết quả: " + resNotes);
        } else if (!desc.isEmpty()) {
            activity.setDescription(desc);
        } else if (!resNotes.isEmpty()) {
            activity.setResultNotes(resNotes);
        }

        activity.setWeatherNotes(request.weatherNotes() != null ? request.weatherNotes().trim() : null);
        activity.setFarmTaskId(request.farmTaskId());

        // 7. Nếu có chỉ định lô đất, kiểm tra lô đất có thuộc danh sách lô đã phân bổ cho mùa vụ không và tự động gắn khu vực (Zone)
        if (request.blockId() != null && blockRepository != null) {
            if (cropSeasonBlockRepository != null) {
                List<CropSeasonBlock> assignedBlocks = cropSeasonBlockRepository.findByCropSeasonIdWithDetails(cropSeason.getId());
                if (!assignedBlocks.isEmpty() && !cropSeasonBlockRepository.existsByIdCropSeasonIdAndIdBlockId(cropSeason.getId(), request.blockId())) {
                    throw new BadRequestException("Lô đất được chọn chưa được phân bổ vào mùa vụ canh tác này.");
                }
            }
            Block block = blockRepository.findById(request.blockId())
                    .orElseThrow(() -> new ResourceNotFoundException("Lô đất canh tác không tồn tại."));
            if (cropSeason.getFarm() != null && block.getZone() != null && block.getZone().getFarm() != null
                    && !cropSeason.getFarm().getId().equals(block.getZone().getFarm().getId())) {
                throw new BadRequestException("Lô đất canh tác không thuộc trang trại của mùa vụ này (BR-70).");
            }
            activity.setBlock(block);
            if (block.getZone() != null) {
                activity.setZone(block.getZone());
            }
        }

        // 8. Lưu bản ghi hoạt động canh tác xuống cơ sở dữ liệu
        FarmingActivity savedActivity = farmingActivityRepository.save(activity);

        // 9. Xác thực và lưu danh sách công nhân tham gia hoạt động
        List<ActivityWorkerRespDTO> workerResponses = saveValidatedActivityWorkers(
                savedActivity, cropSeason.getFarm().getId(), request.workers());

        // 10. Ánh xạ sang DTO chi tiết để trả về cho client
        return mapToResponse(savedActivity, workerResponses, supervisor);
    }

    /**
     * Xác thực và lưu danh sách công nhân tham gia một hoạt động canh tác.
     * <p>
     * Kiểm tra số giờ công nằm trong khoảng {@code [0, 24]} giờ/ngày và đảm bảo tất cả công nhân
     * đều tồn tại trong đúng trang trại của mùa vụ.
     *
     * @param savedActivity hoạt động canh tác đã được lưu trong DB
     * @param farmId        ID trang trại sở hữu mùa vụ
     * @param workers       danh sách công nhân và số giờ công từ request
     * @return danh sách {@link ActivityWorkerRespDTO} tương ứng với các công nhân đã lưu
     * @throws BadRequestException nếu số giờ công ngoài phạm vi 0..24 hoặc có công nhân không tồn tại
     * @throws ForbiddenException  nếu phát hiện công nhân thuộc trang trại khác
     */
    private List<ActivityWorkerRespDTO> saveValidatedActivityWorkers(
            FarmingActivity savedActivity,
            Integer farmId,
            List<ActivityWorkerReqDTO> workers) {
        List<ActivityWorkerRespDTO> workerResponses = new ArrayList<>();
        // Không có công nhân nào được chỉ định thì trả về danh sách rỗng
        if (workers == null || workers.isEmpty()) {
            return workerResponses;
        }
        // Kiểm tra giới hạn số giờ làm việc hợp lệ trong ngày (0 đến 24 giờ)
        BigDecimal maxDailyHours = new BigDecimal("24.00");
        for (ActivityWorkerReqDTO w : workers) {
            if (w.workHours() != null && (w.workHours().compareTo(BigDecimal.ZERO) < 0 || w.workHours().compareTo(maxDailyHours) > 0)) {
                throw new BadRequestException("Số giờ làm việc của công nhân phải nằm trong khoảng 0 đến 24 giờ/ngày.");
            }
        }

        // Gom tập ID công nhân duy nhất để truy vấn hàng loạt theo trang trại
        List<Integer> workerIds = workers.stream()
                .map(ActivityWorkerReqDTO::workerId)
                .distinct()
                .toList();

        List<FarmWorker> farmWorkers = farmWorkerRepository.findByIdInAndFarmId(workerIds, farmId);
        // Nếu số công nhân khớp trang trại ít hơn yêu cầu, phân biệt lỗi khác trang trại (403) và không tồn tại (400)
        if (farmWorkers.size() != workerIds.size()) {
            for (Integer wid : workerIds) {
                FarmWorker existing = farmWorkerRepository.findById(wid).orElse(null);
                if (existing != null && existing.getFarm() != null
                        && !existing.getFarm().getId().equals(farmId)) {
                    throw new ForbiddenException("Không có quyền phân công công nhân từ trang trại khác.");
                }
            }
            throw new BadRequestException("Một hoặc nhiều công nhân không tồn tại hoặc không thuộc trang trại của mùa vụ này.");
        }

        // Lập bản đồ ID -> FarmWorker để tra cứu nhanh khi tạo thực thể liên kết
        Map<Integer, FarmWorker> workerMap = farmWorkers.stream()
                .collect(Collectors.toMap(FarmWorker::getId, w -> w));

        // Tạo danh sách thực thể ActivityWorker và DTO phản hồi tương ứng
        List<ActivityWorker> activityWorkers = new ArrayList<>();
        for (ActivityWorkerReqDTO workerReq : workers) {
            FarmWorker fw = workerMap.get(workerReq.workerId());
            ActivityWorker aw = new ActivityWorker(savedActivity, fw, workerReq.workHours(), workerReq.notes());
            activityWorkers.add(aw);
            workerResponses.add(new ActivityWorkerRespDTO(
                    fw.getId(),
                    fw.getWorkerCode(),
                    fw.getFullName(),
                    workerReq.workHours(),
                    workerReq.notes()
            ));
        }
        // Lưu hàng loạt danh sách công nhân tham gia hoạt động
        activityWorkerRepository.saveAll(activityWorkers);
        return workerResponses;
    }

    /**
     * Lấy danh sách phân trang toàn bộ hoạt động canh tác của một mùa vụ (không áp dụng bộ lọc).
     *
     * @param currentUserId ID người dùng đang truy vấn
     * @param cropSeasonId  ID mùa vụ canh tác
     * @param pageable      thông tin phân trang và sắp xếp
     * @return kết quả phân trang chứa các {@link FarmingActivitySummaryRespDTO}
     */
    @Override
    @Transactional
    public PageResp<FarmingActivitySummaryRespDTO> getActivitiesByCropSeason(Integer currentUserId, Integer cropSeasonId, Pageable pageable) {
        // Ủy quyền sang phương thức tìm kiếm tổng quát với các tham số lọc bằng null
        return searchAndFilterActivities(currentUserId, cropSeasonId, null, null, null, null, pageable);
    }

    /**
     * Tìm kiếm và lọc danh sách hoạt động canh tác trong một mùa vụ theo từ khóa, loại hoạt động và khoảng thời gian.
     *
     * @param currentUserId ID người dùng đang truy vấn
     * @param cropSeasonId  ID mùa vụ canh tác
     * @param keyword       từ khóa tìm tương đối theo tên hoạt động hoặc ghi chú hoạt động
     * @param activityType  loại hoạt động canh tác cần lọc chính xác (không phân biệt hoa thường)
     * @param fromDate      mốc thời gian thực hiện từ (bao gồm)
     * @param toDate        mốc thời gian thực hiện đến (bao gồm)
     * @param pageable      thông tin phân trang và sắp xếp
     * @return kết quả phân trang chứa danh sách tóm tắt {@link FarmingActivitySummaryRespDTO}
     * @throws ResourceNotFoundException nếu mùa vụ không tồn tại
     * @throws ForbiddenException        nếu người dùng không thuộc trang trại của mùa vụ
     */
    @Override
    @Transactional
    public PageResp<FarmingActivitySummaryRespDTO> searchAndFilterActivities(
            Integer currentUserId,
            Integer cropSeasonId,
            String keyword,
            String activityType,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {
        // 1. Tải mùa vụ và xác thực người dùng là thành viên hoạt động của trang trại
        CropSeason cropSeason = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));

        FarmMember member = validateAndGetActiveMember(currentUserId, cropSeason);

        // 2. Xây dựng tiêu chí lọc động (JPA Specification) theo mùa vụ và các điều kiện tùy chọn
        Specification<FarmingActivity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("cropSeason").get("id"), cropSeasonId));

            // Lọc từ khóa không phân biệt hoa thường trên tên hoạt động và ghi chú hoạt động
            if (keyword != null && !keyword.trim().isEmpty()) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate nameMatch = cb.like(cb.lower(root.get("activityName")), pattern);
                Predicate descMatch = cb.like(cb.lower(root.get("activityNotes")), pattern);
                predicates.add(cb.or(nameMatch, descMatch));
            }

            // Lọc theo loại hoạt động canh tác
            if (activityType != null && !activityType.trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("activityType")), activityType.trim().toLowerCase()));
            }

            // Lọc theo mốc thời gian bắt đầu (quy đổi LocalDateTime sang Instant theo múi giờ hệ thống)
            if (fromDate != null) {
                Instant fromInstant = fromDate.atZone(ZoneId.systemDefault()).toInstant();
                predicates.add(cb.greaterThanOrEqualTo(root.get("performedAt"), fromInstant));
            }

            // Lọc theo mốc thời gian kết thúc
            if (toDate != null) {
                Instant toInstant = toDate.atZone(ZoneId.systemDefault()).toInstant();
                predicates.add(cb.lessThanOrEqualTo(root.get("performedAt"), toInstant));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // 3. Thực thi truy vấn phân trang và ánh xạ từng hoạt động sang DTO tóm tắt
        Page<FarmingActivity> page = farmingActivityRepository.findAll(spec, pageable);
        return PageResp.map(page, act -> mapToSummaryResponse(act, member));
    }

    /**
     * Cập nhật thông tin một bản ghi nhật ký hoạt động canh tác và (nếu có truyền) thay thế danh sách công nhân tham gia.
     *
     * @param currentUserId ID người dùng thực hiện cập nhật
     * @param activityId    ID bản ghi hoạt động canh tác cần sửa
     * @param request       dữ liệu cập nhật hoạt động
     * @return {@link FarmingActivityRespDTO} sau khi lưu cập nhật
     * @throws ResourceNotFoundException nếu nhật ký canh tác không tồn tại
     * @throws BadRequestException       nếu mùa vụ đã hoàn thành/hủy hoặc thời gian/công nhân không hợp lệ
     * @throws ForbiddenException        nếu người dùng không có quyền hoặc chọn công nhân từ trang trại khác
     */
    @Override
    @Transactional
    public FarmingActivityRespDTO updateActivity(Integer currentUserId, Integer activityId, UpdateFarmingActivityReqDTO request) {
        // 1. Tải bản ghi hoạt động canh tác cần cập nhật
        FarmingActivity activity = farmingActivityRepository.findById(activityId)
                .orElseThrow(() -> new ResourceNotFoundException("Nhật ký canh tác không tồn tại."));

        // 2. Chặn chỉnh sửa nếu mùa vụ gắn với hoạt động đã hoàn thành, bị hủy hoặc đã lưu trữ (BR-69)
        CropSeason cropSeason = activity.getCropSeason();
        if (cropSeason != null && ("completed".equalsIgnoreCase(cropSeason.getSeasonStatus())
                || "cancelled".equalsIgnoreCase(cropSeason.getSeasonStatus())
                || "archived".equalsIgnoreCase(cropSeason.getSeasonStatus()))) {
            throw new BadRequestException("Không thể chỉnh sửa nhật ký canh tác của mùa vụ đã hoàn thành, đã bị hủy hoặc đã lưu trữ.");
        }

        // 3. Kiểm tra ràng buộc thời gian bắt đầu và kết thúc
        if (request.startedAt() != null && request.startedAt().isAfter(LocalDateTime.now().plusDays(1))) {
            throw new BadRequestException("Thời gian bắt đầu hoạt động canh tác không được vượt quá 1 ngày trong tương lai.");
        }

        if (request.endedAt() != null && request.endedAt().isBefore(request.startedAt())) {
            throw new BadRequestException("Thời gian kết thúc không thể trước thời gian bắt đầu.");
        }

        // 4. Xác thực người dùng là thành viên hoạt động của trang trại
        FarmMember supervisor = validateAndGetActiveMember(currentUserId, cropSeason);

        // 5. Cập nhật thông tin chính của hoạt động canh tác
        activity.setActivityType(request.activityType().trim());
        activity.setActivityName(request.activityName().trim());
        activity.setStartedAt(request.startedAt());
        activity.setEndedAt(request.endedAt());

        // Cập nhật mô tả hoặc ghi chú kết quả nếu có dữ liệu hợp lệ
        String desc = request.description() != null ? request.description().trim() : "";
        String resNotes = request.resultNotes() != null ? request.resultNotes().trim() : "";
        if (!desc.isEmpty()) {
            activity.setDescription(desc);
        } else if (!resNotes.isEmpty()) {
            activity.setResultNotes(resNotes);
        }

        activity.setWeatherNotes(request.weatherNotes() != null ? request.weatherNotes().trim() : null);
        activity.setFarmTaskId(request.farmTaskId());

        // 6. Lưu bản ghi hoạt động đã chỉnh sửa
        FarmingActivity savedActivity = farmingActivityRepository.save(activity);

        List<ActivityWorkerRespDTO> workerResponses = new ArrayList<>();

        // 7. Đồng bộ danh sách công nhân: nếu request có gửi trường workers thì xóa cũ và thay mới; ngược lại giữ nguyên danh sách hiện tại
        if (request.workers() != null) {
            activityWorkerRepository.deleteByFarmingActivityId(savedActivity.getId());
            // Flush ngay để tránh xung đột ràng buộc duy nhất trước khi chèn lại công nhân mới
            activityWorkerRepository.flush();
            workerResponses = saveValidatedActivityWorkers(
                    savedActivity, cropSeason.getFarm().getId(), request.workers());
        } else {
            List<ActivityWorker> existingWorkers = activityWorkerRepository.findByFarmingActivityId(savedActivity.getId());
            for (ActivityWorker aw : existingWorkers) {
                workerResponses.add(new ActivityWorkerRespDTO(
                        aw.getFarmWorker().getId(),
                        aw.getFarmWorker().getWorkerCode(),
                        aw.getFarmWorker().getFullName(),
                        aw.getWorkHours(),
                        aw.getNotes()
                ));
            }
        }

        // 8. Ánh xạ và trả về DTO chi tiết sau khi cập nhật
        return mapToResponse(savedActivity, workerResponses, supervisor);
    }

    /**
     * Lấy thông tin chi tiết một bản ghi nhật ký hoạt động canh tác kèm danh sách công nhân tham gia.
     *
     * @param currentUserId ID người dùng đang truy vấn
     * @param activityId    ID bản ghi hoạt động canh tác
     * @return {@link FarmingActivityRespDTO} chứa đầy đủ thông tin hoạt động và công nhân
     * @throws ResourceNotFoundException nếu hoạt động không tồn tại
     * @throws ForbiddenException        nếu người dùng không thuộc trang trại của mùa vụ
     */
    @Override
    @Transactional(readOnly = true)
    public FarmingActivityRespDTO getActivityDetail(Integer currentUserId, Integer activityId) {
        // 1. Tìm hoạt động canh tác theo ID
        FarmingActivity activity = farmingActivityRepository.findById(activityId)
                .orElseThrow(() -> new ResourceNotFoundException("Nhật ký canh tác không tồn tại."));

        // 2. Xác thực quyền truy cập của người dùng đối với trang trại chứa mùa vụ
        FarmMember member = validateAndGetActiveMember(currentUserId, activity.getCropSeason());

        // 3. Tải danh sách công nhân tham gia hoạt động và chuyển sang DTO
        List<ActivityWorker> workers = activityWorkerRepository.findByFarmingActivityId(activityId);
        List<ActivityWorkerRespDTO> workerResponses = workers.stream()
                .map(aw -> new ActivityWorkerRespDTO(
                        aw.getFarmWorker().getId(),
                        aw.getFarmWorker().getWorkerCode(),
                        aw.getFarmWorker().getFullName(),
                        aw.getWorkHours(),
                        aw.getNotes()
                ))
                .toList();

        // 4. Trả về DTO chi tiết của hoạt động
        return mapToResponse(activity, workerResponses, member);
    }

    /**
     * Xóa một bản ghi nhật ký hoạt động canh tác.
     * <p>
     * Quy tắc nghiệp vụ: chỉ cho phép xóa khi mùa vụ chưa đóng/hủy và hoạt động <strong>chưa bắt đầu</strong>
     * (thời điểm {@code startedAt} nằm ở tương lai so với thời điểm hiện tại).
     *
     * @param currentUserId ID người dùng thực hiện xóa
     * @param activityId    ID bản ghi hoạt động cần xóa
     * @throws ResourceNotFoundException nếu nhật ký canh tác không tồn tại
     * @throws ForbiddenException        nếu người dùng không có quyền trên trang trại
     * @throws BadRequestException       nếu mùa vụ đã hoàn thành/hủy hoặc hoạt động đã bắt đầu
     */
    @Override
    @Transactional
    public void deleteActivity(Integer currentUserId, Integer activityId) {
        // 1. Tìm hoạt động canh tác cần xóa
        FarmingActivity activity = farmingActivityRepository.findById(activityId)
                .orElseThrow(() -> new ResourceNotFoundException("Nhật ký canh tác không tồn tại."));

        // 2. Xác thực quyền thành viên hoạt động trên trang trại của mùa vụ
        CropSeason cropSeason = activity.getCropSeason();
        validateAndGetActiveMember(currentUserId, cropSeason);

        // 3. Chặn xóa nhật ký thuộc mùa vụ đã hoàn thành hoặc đã hủy
        if (cropSeason != null && ("completed".equalsIgnoreCase(cropSeason.getSeasonStatus())
                || "cancelled".equalsIgnoreCase(cropSeason.getSeasonStatus()))) {
            throw new BadRequestException("Không thể xóa nhật ký canh tác của mùa vụ đã hoàn thành hoặc đã bị hủy.");
        }

        // 4. Chỉ cho phép xóa hoạt động chưa bắt đầu (startedAt phải khác null và lớn hơn thời điểm hiện tại)
        LocalDateTime startedAt = activity.getStartedAt();
        if (startedAt == null || !startedAt.isAfter(LocalDateTime.now())) {
            throw new BadRequestException("Chỉ có thể xóa hoạt động canh tác chưa bắt đầu.");
        }

        // 5. Xóa các bản ghi phân công công nhân liên kết trước (kèm flush) để tránh lỗi khóa ngoại, sau đó xóa hoạt động
        activityWorkerRepository.deleteByFarmingActivityId(activityId);
        activityWorkerRepository.flush();
        farmingActivityRepository.delete(activity);
    }

    /** Mapper chuyển đổi thực thể {@link FarmingActivity} sang DTO chi tiết và tóm tắt. */
    private final FarmingActivityMapper farmingActivityMapper = new FarmingActivityMapper();

    /**
     * Chuyển đổi thực thể hoạt động canh tác cùng danh sách công nhân và người giám sát sang DTO chi tiết.
     *
     * @param act        thực thể hoạt động canh tác
     * @param workers    danh sách công nhân tham gia
     * @param supervisor thành viên trang trại phụ trách/truy vấn
     * @return {@link FarmingActivityRespDTO}
     */
    private FarmingActivityRespDTO mapToResponse(FarmingActivity act, List<ActivityWorkerRespDTO> workers, FarmMember supervisor) {
        return farmingActivityMapper.toResponse(act, workers, supervisor);
    }

    /**
     * Chuyển đổi thực thể hoạt động canh tác sang DTO tóm tắt (bao gồm số lượng công nhân tham gia).
     *
     * @param act        thực thể hoạt động canh tác
     * @param supervisor thành viên trang trại phụ trách/truy vấn
     * @return {@link FarmingActivitySummaryRespDTO}
     */
    private FarmingActivitySummaryRespDTO mapToSummaryResponse(FarmingActivity act, FarmMember supervisor) {
        // Truy vấn danh sách công nhân của hoạt động để đếm tổng số nhân công hiển thị trên dòng tóm tắt
        List<ActivityWorker> workers = activityWorkerRepository.findByFarmingActivityId(act.getId());
        return farmingActivityMapper.toSummaryResponse(act, supervisor, workers.size());
    }
}
