package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.common.PageResp;
import com.mycropdiary.api.dto.cultivation.CreateCropSeasonReqDTO;
import com.mycropdiary.api.dto.cultivation.CropCategoryRespDTO;
import com.mycropdiary.api.dto.cultivation.CropSeasonRespDTO;
import com.mycropdiary.api.dto.cultivation.UpdateCropSeasonReqDTO;
import com.mycropdiary.api.dto.cultivation.UpdateCropSeasonStatusReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.User;
import com.mycropdiary.api.entity.cultivation.CropCategory;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceConflictException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.cultivation.CropCategoryRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.cultivation.FarmingActivityRepository;
import com.mycropdiary.api.repository.cultivation.HarvestRecordRepository;
import com.mycropdiary.api.mapper.CropSeasonMapper;
import com.mycropdiary.api.service.cultivation.CropSeasonService;
import com.mycropdiary.api.util.FarmAccessGuard;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Triển khai nghiệp vụ quản lý mùa vụ canh tác ({@link CropSeason}) trong trang trại.
 * <p>
 * Lớp này chịu trách nhiệm:
 * <ul>
 *     <li>Tạo mới, cập nhật thông tin, chuyển trạng thái và xóa mùa vụ canh tác.</li>
 *     <li>Tra cứu chi tiết và lọc danh sách mùa vụ có phân trang theo nhiều tiêu chí.</li>
 *     <li>Cung cấp danh mục loại cây trồng phục vụ thiết lập mùa vụ.</li>
 * </ul>
 * Toàn bộ phương thức ghi mặc định chạy trong giao dịch ({@code @Transactional}) để đảm bảo tính toàn vẹn dữ liệu.
 */
@Service
@Transactional
public class CropSeasonServiceImpl implements CropSeasonService {

    // Repository thao tác dữ liệu mùa vụ canh tác
    private final CropSeasonRepository cropSeasonRepository;
    // Repository thao tác danh mục loại cây trồng
    private final CropCategoryRepository cropCategoryRepository;
    // Repository kiểm tra và truy vấn thông tin trang trại
    private final FarmRepository farmRepository;
    // Repository truy vấn thông tin người dùng tạo mùa vụ
    private final UserRepository userRepository;
    // Bộ kiểm tra quyền truy cập trang trại (chủ trang trại, quản trị viên, thành viên)
    private final FarmAccessGuard farmAccessGuard;
    // Repository kiểm tra nhật ký hoạt động canh tác liên kết trước khi cho phép xóa mùa vụ
    private final FarmingActivityRepository farmingActivityRepository;
    // Repository kiểm tra bản ghi thu hoạch liên kết trước khi cho phép xóa mùa vụ
    private final HarvestRecordRepository harvestRecordRepository;

    /**
     * Khởi tạo service với đầy đủ các repository và bộ kiểm tra quyền cần thiết.
     */
    public CropSeasonServiceImpl(CropSeasonRepository cropSeasonRepository,
                                 CropCategoryRepository cropCategoryRepository,
                                 FarmRepository farmRepository,
                                 UserRepository userRepository,
                                 FarmAccessGuard farmAccessGuard,
                                 FarmingActivityRepository farmingActivityRepository,
                                 HarvestRecordRepository harvestRecordRepository) {
        this.cropSeasonRepository = cropSeasonRepository;
        this.cropCategoryRepository = cropCategoryRepository;
        this.farmRepository = farmRepository;
        this.userRepository = userRepository;
        this.farmAccessGuard = farmAccessGuard;
        this.farmingActivityRepository = farmingActivityRepository;
        this.harvestRecordRepository = harvestRecordRepository;
    }

    /**
     * Tạo mới một mùa vụ canh tác cho trang trại.
     *
     * @param userId  ID người dùng thực hiện thao tác (phải là chủ trang trại hoặc quản trị viên)
     * @param farmId  ID trang trại sở hữu mùa vụ
     * @param request dữ liệu đầu vào để tạo mùa vụ
     * @return thông tin mùa vụ vừa được tạo dưới dạng DTO
     */
    @Override
    public CropSeasonRespDTO createCropSeason(Integer userId, Integer farmId, CreateCropSeasonReqDTO request) {
        // Bước 1: Kiểm tra quyền chủ trang trại trước khi cho phép tạo mùa vụ mới (BR-61)
        farmAccessGuard.requireFarmOwner(userId, farmId);

        // Bước 2: Đảm bảo trang trại tồn tại trong hệ thống
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại ID: " + farmId));

        // Bước 3: Kiểm tra tính hợp lệ của mốc thời gian mùa vụ (không bắt đầu trong quá khứ, không kết thúc trước ngày bắt đầu)
        if (request.startDate() != null && request.startDate().isBefore(LocalDate.now())) {
            throw new BadRequestException("Ngày bắt đầu mùa vụ không được chọn trong quá khứ.");
        }
        if (request.endDate() != null && request.startDate() != null && request.endDate().isBefore(request.startDate())) {
            throw new BadRequestException("Ngày kết thúc vụ không thể trước ngày bắt đầu vụ.");
        }

        // Bước 4: Chuẩn hóa tên mùa vụ và kiểm tra trùng tên (không phân biệt hoa/thường) trong phạm vi trang trại
        String trimmedName = request.seasonName().trim();
        if (cropSeasonRepository.existsByFarmIdAndSeasonNameIgnoreCase(farmId, trimmedName)) {
            throw new ResourceConflictException("Tên mùa vụ '" + trimmedName + "' đã tồn tại trong nông trại này.");
        }

        // Bước 5: Xác thực loại cây trồng (hỗ trợ cả cropCategoryId hoặc cropCategoryName) và kiểm tra đang hoạt động (BR-05)
        CropCategory category = resolveCategory(request.cropCategoryId(), request.cropCategoryName());
        if (!"ACTIVE".equalsIgnoreCase(category.getStatus())) {
            throw new BadRequestException("Loại cây trồng '" + category.getCategoryName() + "' đang tạm ngưng hoạt động, không thể chọn cho mùa vụ mới (BR-05).");
        }

        // Lấy thực thể người tạo để lưu vết audit (cho phép null nếu không tìm thấy bản ghi user)
        User creator = userRepository.findById(userId).orElse(null);

        // Bước 6: Xác định trạng thái khởi tạo của mùa vụ
        // Nếu client truyền trạng thái thì chuẩn hóa chữ thường; ngược lại tự suy luận theo ngày bắt đầu so với hôm nay
        String initialStatus;
        if (StringUtils.hasText(request.seasonStatus())) {
            initialStatus = request.seasonStatus().trim().toLowerCase();
        } else {
            initialStatus = (request.startDate() == null || !request.startDate().isAfter(LocalDate.now())) ? "active" : "planned";
        }

        // Bước 7: Khởi tạo entity CropSeason, lưu xuống cơ sở dữ liệu và chuyển đổi sang DTO phản hồi
        CropSeason season = new CropSeason();
        season.setFarm(farm);
        season.setCropCategory(category);
        season.setSeasonName(trimmedName);
        season.setStartDate(request.startDate());
        season.setEndDate(request.endDate());
        season.setSeasonStatus(initialStatus);
        season.setNotes(request.notes() != null ? request.notes().trim() : null);
        season.setCreatedBy(creator);

        CropSeason saved = cropSeasonRepository.save(season);
        return mapToResponse(saved);
    }

    /**
     * Cập nhật thông tin mùa vụ canh tác (chỉ áp dụng cho mùa vụ chưa đi vào hoạt động/chưa đóng).
     *
     * @param userId       ID người dùng thực hiện cập nhật
     * @param cropSeasonId ID mùa vụ cần chỉnh sửa
     * @param request      dữ liệu cập nhật mới
     * @return thông tin mùa vụ sau khi cập nhật
     */
    @Override
    public CropSeasonRespDTO updateCropSeason(Integer userId, Integer cropSeasonId, UpdateCropSeasonReqDTO request) {
        // Bước 1: Tìm mùa vụ cần sửa
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        // Bước 2: Lấy ID trang trại chứa mùa vụ và kiểm tra quyền chủ trang trại (BR-61)
        Integer farmId = season.getFarm().getId();
        farmAccessGuard.requireFarmOwner(userId, farmId);

        // Bước 3: Chặn chỉnh sửa nếu mùa vụ đang diễn ra, đã kết thúc hoặc đã hủy nhằm bảo toàn lịch sử canh tác
        String currentStatus = season.getSeasonStatus();
        if ("active".equalsIgnoreCase(currentStatus)
                || "completed".equalsIgnoreCase(currentStatus)
                || "cancelled".equalsIgnoreCase(currentStatus)) {
            throw new BadRequestException("Không thể chỉnh sửa mùa vụ đang diễn ra, đã kết thúc hoặc đã hủy.");
        }

        // Bước 4: Kiểm tra lại thời gian; chỉ chặn ngày quá khứ khi người dùng thay đổi ngày bắt đầu sang giá trị khác
        if (request.startDate() != null && !request.startDate().equals(season.getStartDate()) && request.startDate().isBefore(LocalDate.now())) {
            throw new BadRequestException("Ngày bắt đầu mùa vụ không được chọn trong quá khứ.");
        }
        if (request.endDate() != null && request.startDate() != null && request.endDate().isBefore(request.startDate())) {
            throw new BadRequestException("Ngày kết thúc vụ không thể trước ngày bắt đầu vụ.");
        }

        // Bước 5: Kiểm tra trùng tên mùa vụ trong cùng trang trại nhưng loại trừ chính bản ghi hiện tại
        String trimmedName = request.seasonName().trim();
        if (cropSeasonRepository.existsByFarmIdAndSeasonNameIgnoreCaseAndIdNot(farmId, trimmedName, cropSeasonId)) {
            throw new ResourceConflictException("Tên mùa vụ '" + trimmedName + "' đã tồn tại trong nông trại này.");
        }

        // Bước 6: Kiểm tra loại cây trồng mới (hỗ trợ cả cropCategoryId hoặc cropCategoryName) và đang hoạt động (BR-05)
        CropCategory category = resolveCategory(request.cropCategoryId(), request.cropCategoryName());
        if (!"ACTIVE".equalsIgnoreCase(category.getStatus())) {
            throw new BadRequestException("Loại cây trồng '" + category.getCategoryName() + "' đang tạm ngưng hoạt động, không thể chọn cho mùa vụ (BR-05).");
        }

        // Bước 7: Cập nhật các trường thông tin và lưu xuống cơ sở dữ liệu
        season.setSeasonName(trimmedName);
        season.setCropCategory(category);
        season.setStartDate(request.startDate());
        season.setEndDate(request.endDate());
        season.setNotes(request.notes() != null ? request.notes().trim() : null);

        CropSeason saved = cropSeasonRepository.save(season);
        return mapToResponse(saved);
    }

    /**
     * Chuyển đổi trạng thái vòng đời của mùa vụ (ví dụ: planned -> active -> completed/cancelled).
     *
     * @param userId       ID người dùng thực hiện thay đổi
     * @param cropSeasonId ID mùa vụ cần đổi trạng thái
     * @param request      DTO chứa trạng thái mới
     * @return thông tin mùa vụ sau khi đổi trạng thái
     */
    @Override
    public CropSeasonRespDTO updateCropSeasonStatus(Integer userId, Integer cropSeasonId, UpdateCropSeasonStatusReqDTO request) {
        // Bước 1: Tìm mùa vụ và xác thực quyền chủ trang trại/quản trị viên
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        farmAccessGuard.requireFarmOwner(userId, season.getFarm().getId());

        // Bước 2: Chuẩn hóa trạng thái mới; BR-23: chỉ cho phép lưu trữ (archived) từ trạng thái completed/cancelled
        String newStatus = request.status().trim().toLowerCase();
        String currentStatus = season.getSeasonStatus();
        if ("archived".equalsIgnoreCase(newStatus)
                && !"completed".equalsIgnoreCase(currentStatus)
                && !"cancelled".equalsIgnoreCase(currentStatus)) {
            throw new BadRequestException("Chỉ có thể lưu trữ (archived) mùa vụ đã hoàn thành hoặc đã hủy (BR-23).");
        }
        if ("completed".equalsIgnoreCase(newStatus) && season.getEndDate() == null) {
            season.setEndDate(LocalDate.now());
        }

        // Bước 3: Lưu trạng thái mới và trả về DTO
        season.setSeasonStatus(newStatus);
        CropSeason saved = cropSeasonRepository.save(season);
        return mapToResponse(saved);
    }

    /**
     * Lấy thông tin chi tiết của một mùa vụ canh tác theo ID.
     *
     * @param userId       ID người dùng yêu cầu xem
     * @param cropSeasonId ID mùa vụ cần tra cứu
     * @return thông tin chi tiết mùa vụ
     */
    @Override
    @Transactional(readOnly = true)
    public CropSeasonRespDTO getCropSeasonById(Integer userId, Integer cropSeasonId) {
        // Tìm mùa vụ theo ID
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        // Chỉ cho phép thành viên thuộc trang trại xem chi tiết mùa vụ
        farmAccessGuard.requireFarmMember(userId, season.getFarm().getId());

        return mapToResponse(season);
    }

    /**
     * Tìm kiếm và lọc danh sách mùa vụ của trang trại có phân trang.
     *
     * @param userId         ID người dùng yêu cầu
     * @param farmId         ID trang trại cần lấy danh sách mùa vụ
     * @param keyword        từ khóa tìm kiếm mờ theo tên mùa vụ hoặc ghi chú (tùy chọn)
     * @param status         trạng thái mùa vụ cần lọc, bỏ qua nếu rỗng hoặc "all" (tùy chọn)
     * @param cropCategoryId ID loại cây trồng cần lọc (tùy chọn)
     * @param pageable       thông tin phân trang và sắp xếp
     * @return trang kết quả mùa vụ dạng {@link PageResp}
     */
    @Override
    @Transactional(readOnly = true)
    public PageResp<CropSeasonRespDTO> getCropSeasons(Integer userId, Integer farmId, String keyword, String status, Integer cropCategoryId, Pageable pageable) {
        // Bước 1: Kiểm tra người dùng có phải thành viên của trang trại hay không
        farmAccessGuard.requireFarmMember(userId, farmId);

        // Bước 2: Xây dựng truy vấn động (JPA Specification) theo các tiêu chí lọc được truyền vào
        Specification<CropSeason> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            // Điều kiện bắt buộc: chỉ lấy mùa vụ thuộc đúng trang trại đang truy vấn
            predicates.add(cb.equal(root.get("farm").get("id"), farmId));

            // Lọc theo trạng thái nếu có truyền và khác "all"
            if (StringUtils.hasText(status) && !"all".equalsIgnoreCase(status.trim())) {
                predicates.add(cb.equal(cb.lower(root.get("seasonStatus")), status.trim().toLowerCase()));
            }

            // Lọc theo loại cây trồng nếu có chỉ định
            if (cropCategoryId != null) {
                predicates.add(cb.equal(root.get("cropCategory").get("id"), cropCategoryId));
            }

            // Tìm kiếm mờ không phân biệt hoa/thường trên tên mùa vụ hoặc ghi chú
            if (StringUtils.hasText(keyword)) {
                String pattern = "%" + keyword.trim().toLowerCase() + "%";
                Predicate nameLike = cb.like(cb.lower(root.get("seasonName")), pattern);
                Predicate notesLike = cb.like(cb.lower(root.get("notes")), pattern);
                predicates.add(cb.or(nameLike, notesLike));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };

        // Bước 3: Thực thi truy vấn phân trang, chuyển đổi từng entity sang DTO và đóng gói kết quả
        Page<CropSeasonRespDTO> page = cropSeasonRepository.findAll(spec, pageable)
                .map(this::mapToResponse);

        return PageResp.from(page);
    }

    /**
     * Xóa cứng một mùa vụ canh tác khi mùa vụ không còn hoạt động và chưa phát sinh dữ liệu liên kết.
     *
     * @param userId       ID người dùng thực hiện xóa
     * @param cropSeasonId ID mùa vụ cần xóa
     */
    @Override
    public void deleteCropSeason(Integer userId, Integer cropSeasonId) {
        // Bước 1: Tìm mùa vụ và kiểm tra quyền chủ trang trại/quản trị viên
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại ID: " + cropSeasonId));

        farmAccessGuard.requireFarmOwner(userId, season.getFarm().getId());

        // Bước 2: Chặn xóa nếu mùa vụ đang diễn ra để tránh gián đoạn vận hành
        String status = season.getSeasonStatus();
        if ("active".equalsIgnoreCase(status) || "in_progress".equalsIgnoreCase(status)) {
            throw new BadRequestException("Không thể xóa mùa vụ đang diễn ra. Vui lòng hoàn thành hoặc hủy mùa vụ trước.");
        }

        // Bước 3: Kiểm tra dữ liệu nhật ký canh tác và thu hoạch đã phát sinh hay chưa để tránh mất dữ liệu truy xuất nguồn gốc
        boolean hasActivities = farmingActivityRepository.existsByCropSeasonId(cropSeasonId);
        boolean hasHarvests = harvestRecordRepository.existsByCropSeasonId(cropSeasonId);

        if (hasActivities || hasHarvests) {
            throw new BadRequestException("Không thể xóa mùa vụ vì đã có nhật ký canh tác hoặc thu hoạch liên kết. Bạn có thể chuyển trạng thái sang đã hủy (cancelled).");
        }

        // Bước 4: Xóa bản ghi mùa vụ khỏi cơ sở dữ liệu
        cropSeasonRepository.delete(season);
    }

    /**
     * Lấy toàn bộ danh mục loại cây trồng hiện có trong hệ thống.
     *
     * @return danh sách DTO loại cây trồng
     */
    @Override
    @Transactional(readOnly = true)
    public List<CropCategoryRespDTO> getCropCategories() {
        // Truy vấn tất cả danh mục cây trồng và ánh xạ sang DTO trả về cho client
        return cropCategoryRepository.findAll().stream()
                .map(c -> new CropCategoryRespDTO(c.getId(), c.getCategoryName(), c.getDescription(), c.getImageUrl(), c.getStatus()))
                .toList();
    }

    // Mapper nội bộ dùng để chuyển đổi entity CropSeason sang CropSeasonRespDTO
    private final CropSeasonMapper cropSeasonMapper = new CropSeasonMapper();

    /**
     * Chuyển đổi entity {@link CropSeason} sang {@link CropSeasonRespDTO}.
     */
    private CropSeasonRespDTO mapToResponse(CropSeason cs) {
        return cropSeasonMapper.toResponse(cs);
    }

    /**
     * Phương thức hỗ trợ xác định loại cây trồng theo ID hoặc tên (tự tạo mới nếu chưa tồn tại theo tên).
     *
     * @param categoryId   ID loại cây trồng (ưu tiên tìm trước nếu hợp lệ)
     * @param categoryName tên loại cây trồng dùng làm phương án dự phòng khi không có ID
     * @return thực thể {@link CropCategory} tìm thấy hoặc vừa được tạo mới
     */
    private CropCategory resolveCategory(Integer categoryId, String categoryName) {
        // Ưu tiên tìm theo ID nếu người dùng cung cấp ID dương hợp lệ
        if (categoryId != null && categoryId > 0) {
            CropCategory found = cropCategoryRepository.findById(categoryId).orElse(null);
            if (found != null) return found;
        }
        // Nếu không tìm thấy theo ID thì tìm theo tên (không phân biệt hoa/thường), chưa có sẽ tự tạo mới với mô tả mặc định
        if (StringUtils.hasText(categoryName)) {
            String trimmed = categoryName.trim();
            return cropCategoryRepository.findByCategoryNameIgnoreCase(trimmed)
                    .orElseGet(() -> {
                        CropCategory newCat = new CropCategory(trimmed, "Cây ngắn ngày canh tác theo quy trình VietGAP");
                        return cropCategoryRepository.save(newCat);
                    });
        }
        // Báo lỗi chi tiết tùy theo việc người dùng truyền ID không tồn tại hay bỏ trống cả ID lẫn tên
        if (categoryId != null) {
            throw new ResourceNotFoundException("Loại cây trồng không tồn tại ID: " + categoryId);
        }
        throw new BadRequestException("Vui lòng chọn hoặc nhập tên loại cây trồng hợp lệ.");
    }

}
