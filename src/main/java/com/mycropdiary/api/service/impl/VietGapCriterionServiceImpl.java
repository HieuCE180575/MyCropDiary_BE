package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.vietgap.CreateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.UpdateVietGapCriterionReqDTO;
import com.mycropdiary.api.dto.vietgap.VietGapCriterionRespDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.cultivation.AssessmentCriterion;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.AssessmentCriterionRepository;
import com.mycropdiary.api.repository.cultivation.InternalAssessmentItemRepository;
import com.mycropdiary.api.mapper.VietGapCriterionMapper;
import com.mycropdiary.api.service.cultivation.VietGapCriterionService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Lớp triển khai nghiệp vụ quản lý bộ tiêu chí đánh giá VietGAP ({@link AssessmentCriterion}) cho từng trang trại.
 * <p>
 * Hỗ trợ các chức năng:
 * <ul>
 *     <li>Tra cứu danh sách và chi tiết tiêu chí đánh giá (có lọc theo trạng thái hoạt động và từ khóa).</li>
 *     <li>Tạo mới, cập nhật và xóa tiêu chí đánh giá (chỉ chủ trang trại có quyền thực hiện).</li>
 *     <li>Nhập nhanh bộ 10 tiêu chí mẫu theo tiêu chuẩn TCVN 11892-1:2017.</li>
 *     <li>Ghép và tách nội dung mô tả với phương pháp đánh giá theo định dạng chuẩn trong trường {@code description}.</li>
 * </ul>
 */
@Service
@Transactional
public class VietGapCriterionServiceImpl implements VietGapCriterionService {

    /** Repository thao tác với bảng tiêu chí đánh giá ({@link AssessmentCriterion}). */
    private final AssessmentCriterionRepository criterionRepository;
    /** Repository truy vấn thông tin trang trại ({@link Farm}). */
    private final FarmRepository farmRepository;
    /** Thành phần kiểm tra quyền truy cập và quyền chủ sở hữu trang trại. */
    private final FarmAccessGuard accessGuard;
    /** Repository kiểm tra lịch sử chấm điểm nội bộ để bảo toàn dữ liệu khi xóa tiêu chí. */
    private final InternalAssessmentItemRepository internalAssessmentItemRepository;

    /**
     * Khởi tạo đầy đủ {@link VietGapCriterionServiceImpl} với các dependency cần thiết.
     */
    @Autowired
    public VietGapCriterionServiceImpl(
            AssessmentCriterionRepository criterionRepository,
            FarmRepository farmRepository,
            FarmAccessGuard accessGuard,
            @Autowired(required = false) InternalAssessmentItemRepository internalAssessmentItemRepository) {
        this.criterionRepository = criterionRepository;
        this.farmRepository = farmRepository;
        this.accessGuard = accessGuard;
        this.internalAssessmentItemRepository = internalAssessmentItemRepository;
    }

    /**
     * Constructor tương thích ngược không kèm {@link InternalAssessmentItemRepository}.
     */
    public VietGapCriterionServiceImpl(
            AssessmentCriterionRepository criterionRepository,
            FarmRepository farmRepository,
            FarmAccessGuard accessGuard) {
        this(criterionRepository, farmRepository, accessGuard, null);
    }

    /**
     * Lấy danh sách tiêu chí đánh giá VietGAP của trang trại, hỗ trợ lọc theo trạng thái hoạt động và từ khóa tìm kiếm.
     *
     * @param currentUserId ID người dùng hiện tại đang thực hiện truy vấn
     * @param farmId        ID trang trại cần lấy danh sách tiêu chí
     * @param isActiveOnly  nếu {@code true}, chỉ lấy các tiêu chí đang kích hoạt; ngược lại lấy toàn bộ
     * @param keyword       từ khóa tìm kiếm không phân biệt hoa thường theo tên hoặc mô tả tiêu chí (có thể {@code null})
     * @return danh sách {@link VietGapCriterionRespDTO} đã được chuyển đổi
     */
    @Override
    @Transactional(readOnly = true)
    public List<VietGapCriterionRespDTO> getCriterionList(Integer currentUserId, Integer farmId, Boolean isActiveOnly, String keyword) {
        // Bước 1: Kiểm tra người dùng có quyền truy cập vào trang trại hay không
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Bước 2: Truy vấn danh sách tiêu chí theo cờ isActiveOnly, sắp xếp theo tên tăng dần
        List<AssessmentCriterion> list;
        if (Boolean.TRUE.equals(isActiveOnly)) {
            list = criterionRepository.findByFarmIdAndIsActiveOrderByCriterionNameAsc(farmId, true);
        } else {
            list = criterionRepository.findByFarmIdOrderByCriterionNameAsc(farmId);
        }

        // Bước 3: Nếu có từ khóa, lọc trong bộ nhớ theo tên tiêu chí hoặc phần mô tả
        if (keyword != null && !keyword.trim().isEmpty()) {
            String lower = keyword.trim().toLowerCase();
            list = list.stream().filter(c ->
                    (c.getCriterionName() != null && c.getCriterionName().toLowerCase().contains(lower)) ||
                    (c.getDescription() != null && c.getDescription().toLowerCase().contains(lower))
            ).toList();
        }

        // Bước 4: Ánh xạ danh sách entity sang DTO trả về
        return list.stream().map(this::toResponse).toList();
    }

    /**
     * Lấy thông tin chi tiết của một tiêu chí đánh giá VietGAP theo ID.
     *
     * @param currentUserId ID người dùng hiện tại
     * @param criterionId   ID tiêu chí cần xem chi tiết
     * @return thông tin chi tiết tiêu chí dưới dạng {@link VietGapCriterionRespDTO}
     * @throws ResourceNotFoundException nếu không tìm thấy tiêu chí theo ID
     */
    @Override
    @Transactional(readOnly = true)
    public VietGapCriterionRespDTO getCriterionDetails(Integer currentUserId, Integer criterionId) {
        // Tìm tiêu chí theo ID, ném ngoại lệ nếu không tồn tại
        AssessmentCriterion criterion = criterionRepository.findById(criterionId)
                .orElseThrow(() -> new ResourceNotFoundException("Tiêu chuẩn đánh giá không tồn tại"));

        // Kiểm tra quyền truy cập vào trang trại sở hữu tiêu chí
        accessGuard.requireFarmAccess(currentUserId, criterion.getFarm().getId());
        return toResponse(criterion);
    }

    /**
     * Tạo mới một tiêu chí đánh giá VietGAP cho trang trại (chỉ dành cho chủ trang trại).
     *
     * @param currentUserId ID người dùng hiện tại (phải là chủ trang trại)
     * @param farmId        ID trang trại
     * @param request       dữ liệu tạo tiêu chí mới (tên, mô tả, phương pháp đánh giá, điểm tối đa, trạng thái)
     * @return tiêu chí vừa được lưu dưới dạng {@link VietGapCriterionRespDTO}
     * @throws ResourceNotFoundException nếu trang trại không tồn tại
     * @throws BadRequestException       nếu tên tiêu chí đã tồn tại trong trang trại
     */
    @Override
    public VietGapCriterionRespDTO createCriterion(Integer currentUserId, Integer farmId, CreateVietGapCriterionReqDTO request) {
        // Bước 1: Chỉ chủ trang trại mới được phép thêm tiêu chí đánh giá mới
        accessGuard.requireFarmOwner(currentUserId, farmId);

        // Bước 2: Kiểm tra sự tồn tại của trang trại
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại"));

        // Bước 3: Chuẩn hóa tên tiêu chí và kiểm tra trùng lặp không phân biệt hoa thường trong phạm vi trang trại (BR-84)
        String name = request.criterionName().trim();
        if (criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(farmId, name)) {
            throw new BadRequestException("Tiêu chuẩn đánh giá '" + name + "' đã tồn tại trong trang trại");
        }

        // Bước 4: Gộp mô tả và phương pháp đánh giá, áp dụng giá trị mặc định cho điểm tối đa (100.00) và trạng thái kích hoạt (true)
        String fullDescription = combineDescriptionAndMethod(request.description(), request.evaluationMethod());
        BigDecimal maxScore = request.maxScore() != null ? request.maxScore() : new BigDecimal("100.00");
        boolean isActive = request.isActive() != null ? request.isActive() : true;

        // Bước 5: Khởi tạo entity, lưu vào cơ sở dữ liệu và trả về DTO
        AssessmentCriterion criterion = new AssessmentCriterion(farm, name, fullDescription, maxScore, isActive);
        AssessmentCriterion saved = criterionRepository.save(criterion);

        return toResponse(saved);
    }

    /**
     * Nhập tự động bộ 10 tiêu chí mẫu theo tiêu chuẩn Việt Nam TCVN 11892-1:2017 vào trang trại.
     * <p>
     * Các tiêu chí đã tồn tại (trùng tên trong cùng trang trại) sẽ tự động được bỏ qua để tránh trùng lặp dữ liệu.
     *
     * @param currentUserId ID người dùng hiện tại (phải là chủ trang trại)
     * @param farmId        ID trang trại cần nhập bộ tiêu chí chuẩn
     * @return danh sách các tiêu chí mới được thêm thành công
     * @throws ResourceNotFoundException nếu trang trại không tồn tại
     */
    @Override
    public List<VietGapCriterionRespDTO> importTcvnStandardCriteria(Integer currentUserId, Integer farmId) {
        // Bước 1: Xác thực quyền chủ trang trại và kiểm tra trang trại tồn tại
        accessGuard.requireFarmOwner(currentUserId, farmId);

        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại"));

        // Bước 2: Khởi tạo danh sách 10 tiêu chí cốt lõi theo chuẩn VietGAP TCVN 11892-1:2017
        List<StandardCriterionDef> defaults = List.of(
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Đánh giá vị trí và mối nguy khu vực sản xuất",
                        "Khu vực sản xuất không bị ô nhiễm bởi khói bụi, hóa chất nguy hại từ các nhà máy công nghiệp hoặc bãi rác. Có vùng đệm cách ly an toàn.",
                        "Kiểm tra thực địa định kỳ, xem xét bản đồ quy hoạch và kết quả phân tích mối nguy ban đầu."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quản lý đất, giá thể và kiểm soát kim loại nặng",
                        "Đất và giá thể gieo trồng không chứa dư lượng kim loại nặng (As, Pb, Cd, Hg) vượt ngưỡng giới hạn cho phép theo quy chuẩn hiện hành.",
                        "Lấy mẫu xét nghiệm thổ nhưỡng định kỳ tại các phòng kiểm nghiệm được chỉ định, lưu giữ phiếu kết quả phân tích."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quản lý nguồn nước tưới và nước sơ chế",
                        "Nguồn nước tưới đáp ứng QCVN 39:2011/BTNMT, nước rửa sơ chế đáp ứng quy chuẩn nước sinh hoạt QCVN 01-1:2018/BYT.",
                        "Kiểm tra cảm quan nguồn nước hàng ngày, định kỳ phân tích vi sinh (E. coli, Coliforms) và hóa lý."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Nguồn gốc hạt giống và vật liệu nhân giống",
                        "Giống cây trồng có xuất xứ rõ ràng, có hóa đơn chứng từ hợp pháp, hạt giống sạch sâu bệnh và xử lý đúng quy chuẩn.",
                        "Đối chiếu hóa đơn mua hàng, phiếu kiểm định chất lượng giống và nhật ký ươm trồng tại vườn ươm."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quản lý phân bón và chất bổ sung dinh dưỡng",
                        "Chỉ sử dụng phân bón trong Danh mục được phép lưu hành tại Việt Nam. Không dùng phân tươi chưa qua ủ hoai mục.",
                        "Kiểm tra kho lưu trữ phân bón, đối chiếu định mức bón với nhật ký bón phân thực tế trên lô đất."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quản lý thuốc BVTV và tuân thủ thời gian cách ly (PHI)",
                        "Áp dụng nguyên tắc 4 đúng (đúng thuốc, đúng liều, đúng lúc, đúng cách). Tuyệt đối tuân thủ thời gian cách ly (PHI) trước khi thu hoạch.",
                        "Kiểm tra tủ thuốc BVTV có khóa, sổ theo dõi xuất nhập kho thuốc và nhật ký phun xịt đối chiếu ngày thu hoạch."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quy trình thu hoạch, sơ chế và đóng gói",
                        "Dụng cụ thu hoạch sạch sẽ, nông sản thu hoạch không tiếp xúc trực tiếp với mặt đất. Bao bì ghi nhãn đầy đủ thông tin truy xuất.",
                        "Giám sát thao tác thu hái của công nhân, kiểm tra vệ sinh khu vực sơ chế và kho mát bảo quản."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Quản lý chất thải, vỏ bao gói thuốc BVTV",
                        "Vỏ bao gói phân bón và thuốc BVTV sau sử dụng phải thu gom vào bể chứa chuyên dụng có nắp đậy, không vứt bỏ bừa bãi ra đồng ruộng.",
                        "Kiểm tra số lượng và hiện trạng các bể chứa bao gói thuốc BVTV trên toàn bộ các khu vực canh tác."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: An toàn lao động, trang bị bảo hộ (PPE) và tập huấn",
                        "Người lao động được trang bị đầy đủ bảo hộ (khẩu trang, găng tay, ủng, kính) khi tiếp xúc hóa chất và được đào tạo định kỳ.",
                        "Kiểm tra cấp phát trang thiết bị bảo hộ, hồ sơ tập huấn kỹ thuật và tủ thuốc sơ cấp cứu tại chỗ."
                ),
                new StandardCriterionDef(
                        "TCVN 11892-1:2017: Ghi chép nhật ký điện tử và lưu trữ hồ sơ truy xuất",
                        "Toàn bộ các hoạt động canh tác, vật tư sử dụng, thu hoạch và xuất bán được ghi chép kịp thời, đầy đủ trong hệ thống MyCropDiary.",
                        "Truy vấn đối chiếu dữ liệu nhật ký canh tác số hóa, kiểm tra mã lô sản phẩm (Lot Code) khi xuất xưởng."
                )
        );

        // Bước 3: Duyệt từng tiêu chí mẫu, chỉ lưu những tiêu chí chưa tồn tại trong trang trại
        List<AssessmentCriterion> savedList = new ArrayList<>();
        for (StandardCriterionDef def : defaults) {
            if (!criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(farmId, def.title())) {
                String fullDesc = def.desc() + "\n[Phương pháp đánh giá]: " + def.method();
                AssessmentCriterion c = new AssessmentCriterion(farm, def.title(), fullDesc, new BigDecimal("100.00"), true);
                savedList.add(criterionRepository.save(c));
            }
        }

        // Bước 4: Trả về danh sách các tiêu chí mới được thêm
        return savedList.stream().map(this::toResponse).toList();
    }

    /**
     * Cập nhật thông tin một tiêu chí đánh giá VietGAP hiện có (chỉ cập nhật các trường không {@code null}).
     *
     * @param currentUserId ID người dùng hiện tại (phải là chủ trang trại)
     * @param criterionId   ID tiêu chí cần cập nhật
     * @param request       dữ liệu cập nhật (tên, mô tả, phương pháp đánh giá, điểm tối đa, trạng thái)
     * @return tiêu chí sau khi cập nhật dưới dạng {@link VietGapCriterionRespDTO}
     * @throws ResourceNotFoundException nếu tiêu chí không tồn tại
     * @throws BadRequestException       nếu tên mới bị trùng với tiêu chí khác trong cùng trang trại
     */
    @Override
    public VietGapCriterionRespDTO updateCriterion(Integer currentUserId, Integer criterionId, UpdateVietGapCriterionReqDTO request) {
        // Bước 1: Tìm tiêu chí và kiểm tra quyền chủ sở hữu trang trại
        AssessmentCriterion criterion = criterionRepository.findById(criterionId)
                .orElseThrow(() -> new ResourceNotFoundException("Tiêu chuẩn đánh giá không tồn tại"));

        accessGuard.requireFarmOwner(currentUserId, criterion.getFarm().getId());

        // Bước 2: Cập nhật tên tiêu chí nếu có thay đổi và đảm bảo không trùng tên trong trang trại
        if (request.criterionName() != null && !request.criterionName().trim().isEmpty()) {
            String newName = request.criterionName().trim();
            if (!newName.equalsIgnoreCase(criterion.getCriterionName()) &&
                    criterionRepository.existsByFarmIdAndCriterionNameIgnoreCase(criterion.getFarm().getId(), newName)) {
                throw new BadRequestException("Tiêu chuẩn '" + newName + "' đã tồn tại trong trang trại");
            }
            criterion.setCriterionName(newName);
        }

        // Bước 3: Cập nhật mô tả hoặc phương pháp đánh giá (giữ nguyên phần còn lại nếu chỉ truyền 1 trong 2)
        if (request.description() != null || request.evaluationMethod() != null) {
            String updatedDesc = combineDescriptionAndMethod(
                    request.description() != null ? request.description() : extractBaseDescription(criterion.getDescription()),
                    request.evaluationMethod() != null ? request.evaluationMethod() : extractEvaluationMethod(criterion.getDescription())
            );
            criterion.setDescription(updatedDesc);
        }

        // Bước 4: Cập nhật điểm tối đa nếu được cung cấp
        if (request.maxScore() != null) {
            criterion.setMaxScore(request.maxScore());
        }

        // Bước 5: Cập nhật trạng thái kích hoạt nếu được cung cấp
        if (request.isActive() != null) {
            criterion.setIsActive(request.isActive());
        }

        // Bước 6: Lưu thay đổi và trả về DTO
        AssessmentCriterion saved = criterionRepository.save(criterion);
        return toResponse(saved);
    }

    /**
     * Xóa một tiêu chí đánh giá VietGAP khỏi trang trại (chỉ dành cho chủ trang trại).
     *
     * @param currentUserId ID người dùng hiện tại (phải là chủ trang trại)
     * @param criterionId   ID tiêu chí cần xóa
     * @throws ResourceNotFoundException nếu tiêu chí không tồn tại
     */
    @Override
    public void deleteCriterion(Integer currentUserId, Integer criterionId) {
        // Tìm tiêu chí theo ID
        AssessmentCriterion criterion = criterionRepository.findById(criterionId)
                .orElseThrow(() -> new ResourceNotFoundException("Tiêu chuẩn đánh giá không tồn tại"));

        // Chỉ chủ trang trại mới có quyền xóa tiêu chí
        accessGuard.requireFarmOwner(currentUserId, criterion.getFarm().getId());

        // Bảo toàn lịch sử đánh giá nội bộ: cấm xóa cứng nếu tiêu chí đã từng được chấm điểm
        if (internalAssessmentItemRepository != null
                && internalAssessmentItemRepository.existsByAssessmentCriterionId(criterionId)) {
            throw new BadRequestException("Tiêu chí này đã được sử dụng trong lịch sử đánh giá nội bộ nên không thể xóa. Vui lòng chuyển sang trạng thái Ngừng áp dụng để bảo toàn dữ liệu.");
        }

        criterionRepository.delete(criterion);
    }

    /**
     * Gộp nội dung mô tả cơ bản và phương pháp đánh giá thành một chuỗi duy nhất để lưu vào cột {@code description}.
     *
     * @param desc   mô tả chi tiết tiêu chí
     * @param method phương pháp đánh giá
     * @return chuỗi đã gộp theo định dạng {@code "<desc>\n[Phương pháp đánh giá]: <method>"}, hoặc {@code null} nếu cả hai đều rỗng
     */
    private String combineDescriptionAndMethod(String desc, String method) {
        StringBuilder sb = new StringBuilder();
        if (desc != null && !desc.trim().isEmpty()) {
            sb.append(desc.trim());
        }
        if (method != null && !method.trim().isEmpty()) {
            if (sb.length() > 0) sb.append("\n[Phương pháp đánh giá]: ");
            else sb.append("[Phương pháp đánh giá]: ");
            sb.append(method.trim());
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * Tách lấy phần mô tả cơ bản (phần đứng trước nhãn {@code [Phương pháp đánh giá]:}) từ chuỗi mô tả đầy đủ.
     *
     * @param full chuỗi mô tả đầy đủ được lưu trong cơ sở dữ liệu
     * @return phần mô tả cơ bản, hoặc {@code null} nếu đầu vào là {@code null}
     */
    private String extractBaseDescription(String full) {
        if (full == null) return null;
        int idx = full.indexOf("[Phương pháp đánh giá]:");
        return idx >= 0 ? full.substring(0, idx).trim() : full.trim();
    }

    /**
     * Tách lấy phần phương pháp đánh giá (phần đứng sau nhãn {@code [Phương pháp đánh giá]:}) từ chuỗi mô tả đầy đủ.
     *
     * @param full chuỗi mô tả đầy đủ được lưu trong cơ sở dữ liệu
     * @return nội dung phương pháp đánh giá, hoặc {@code null} nếu không tồn tại nhãn phân tách
     */
    private String extractEvaluationMethod(String full) {
        if (full == null) return null;
        int idx = full.indexOf("[Phương pháp đánh giá]:");
        return idx >= 0 ? full.substring(idx + "[Phương pháp đánh giá]:".length()).trim() : null;
    }

    /** Mapper chuyển đổi entity {@link AssessmentCriterion} sang DTO phản hồi {@link VietGapCriterionRespDTO}. */
    private final VietGapCriterionMapper vietGapCriterionMapper = new VietGapCriterionMapper();

    /**
     * Chuyển đổi một entity {@link AssessmentCriterion} sang {@link VietGapCriterionRespDTO},
     * đồng thời tách riêng phần mô tả cơ bản và phương pháp đánh giá.
     *
     * @param c entity tiêu chí đánh giá
     * @return DTO phản hồi tương ứng
     */
    private VietGapCriterionRespDTO toResponse(AssessmentCriterion c) {
        String baseDesc = extractBaseDescription(c.getDescription());
        String method = extractEvaluationMethod(c.getDescription());
        return vietGapCriterionMapper.toVietGapCriterionResponse(c, baseDesc, method);
    }

    /**
     * Bản ghi nội bộ lưu định nghĩa của một tiêu chí chuẩn TCVN 11892-1:2017 dùng khi nhập mẫu.
     *
     * @param title  tên tiêu chí chuẩn
     * @param desc   mô tả yêu cầu của tiêu chí
     * @param method phương pháp kiểm tra, đánh giá tiêu chí
     */
    private record StandardCriterionDef(String title, String desc, String method) {
    }
}

