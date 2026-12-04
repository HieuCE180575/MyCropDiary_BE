package com.mycropdiary.api.service.admin.impl;

import com.mycropdiary.api.dto.admin.ChecklistRuleRespDTO;
import com.mycropdiary.api.dto.admin.CreateChecklistRuleReqDTO;
import com.mycropdiary.api.dto.admin.UpdateChecklistRuleReqDTO;
import com.mycropdiary.api.entity.cultivation.ChecklistRule;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.mapper.ChecklistRuleMapper;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.ChecklistRuleRepository;
import com.mycropdiary.api.service.admin.ChecklistRuleService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Triển khai dịch vụ quản lý bộ quy tắc tiêu chí chuẩn VietGAP (Checklist Rules) dành cho quản trị viên (Admin).
 * <p>
 * Các quy tắc do Admin quản lý là bộ tiêu chí Master toàn hệ thống ({@code farm = null}),
 * làm nguồn chuẩn để đồng bộ cho toàn bộ trang trại (Owner). Mỗi lần thêm mới hoặc có thay đổi
 * thực sự trên một quy tắc, {@code version_number} sẽ được tăng theo phiên bản Master toàn cục
 * để hệ thống theo dõi lịch sử cập nhật và thông báo đồng bộ.
 */
@Service
@Transactional
public class ChecklistRuleServiceImpl implements ChecklistRuleService {

    /** Repository thao tác với bảng {@code checklist_rules} trong cơ sở dữ liệu. */
    private final ChecklistRuleRepository checklistRuleRepository;

    /** Mapper chuyển đổi giữa entity {@link ChecklistRule} và DTO phản hồi {@link ChecklistRuleRespDTO}. */
    private final ChecklistRuleMapper checklistRuleMapper;

    /**
     * Constructor chính do Spring tiêm phụ thuộc.
     *
     * @param checklistRuleRepository repository quản lý quy tắc kiểm tra
     * @param farmRepository          repository trang trại (giữ lại cho tương thích cấu hình DI)
     * @param checklistRuleMapper     mapper chuyển đổi dữ liệu; nếu {@code null} sẽ tự khởi tạo mới
     */
    @Autowired
    public ChecklistRuleServiceImpl(
            ChecklistRuleRepository checklistRuleRepository,
            FarmRepository farmRepository,
            ChecklistRuleMapper checklistRuleMapper) {
        this.checklistRuleRepository = checklistRuleRepository;
        // Fallback khởi tạo mapper mặc định khi bean mapper không được truyền vào (ví dụ trong unit test)
        this.checklistRuleMapper = checklistRuleMapper != null ? checklistRuleMapper : new ChecklistRuleMapper();
    }

    /**
     * Constructor rút gọn chỉ cần {@link ChecklistRuleRepository}, thuận tiện cho kiểm thử đơn vị.
     *
     * @param checklistRuleRepository repository quản lý quy tắc kiểm tra
     */
    public ChecklistRuleServiceImpl(ChecklistRuleRepository checklistRuleRepository) {
        this(checklistRuleRepository, null, new ChecklistRuleMapper());
    }

    /**
     * Lấy danh sách toàn bộ quy tắc tiêu chí chuẩn VietGAP mức hệ thống (Master Rules).
     *
     * @return danh sách {@link ChecklistRuleRespDTO} các tiêu chí đang quản lý
     */
    @Override
    @Transactional(readOnly = true)
    public List<ChecklistRuleRespDTO> getChecklistRules() {
        // Đồng bộ 100% bộ tiêu chí Master VietGAP (farm_id IS NULL) giữa Admin và Owner
        List<ChecklistRule> masterRules = checklistRuleRepository.findAllSystemMasterRules();
        // Phòng trường hợp dữ liệu môi trường cũ chưa tách Master Rules (danh sách trống) thì fallback lấy toàn bộ
        if (masterRules == null || masterRules.isEmpty()) {
            masterRules = checklistRuleRepository.findAll();
        }
        return checklistRuleMapper.toResponseList(masterRules);
    }

    /**
     * Tạo mới một quy tắc tiêu chí chuẩn VietGAP mức hệ thống (Master Rule).
     * <p>
     * Tự động chuẩn hóa mã quy tắc, gán giá trị mặc định cho các trường tùy chọn bị bỏ trống,
     * chuẩn hóa mức độ áp dụng ({@code ruleLevel}) và cấp phát {@code version_number} mới nhất.
     *
     * @param req dữ liệu yêu cầu tạo mới quy tắc từ Admin
     * @return {@link ChecklistRuleRespDTO} của quy tắc vừa được lưu
     */
    @Override
    public ChecklistRuleRespDTO createChecklistRule(CreateChecklistRuleReqDTO req) {
        ChecklistRule rule = new ChecklistRule();
        // Quy tắc do Admin tạo là tiêu chí Master của hệ thống (farm = null) để mọi trang trại (Owner) đều đồng bộ
        rule.setFarm(null);

        // Nếu Admin nhập mã quy tắc thì chuẩn hóa in hoa; ngược lại tự sinh mã dạng VG-TC-01, VG-TC-02...
        String code = req.ruleCode() != null && !req.ruleCode().isBlank()
                ? req.ruleCode().trim().toUpperCase()
                : String.format("VG-TC-%02d", checklistRuleRepository.count() + 1);
        rule.setRuleCode(code);
        // Gán tên quy tắc, mô tả, nhóm danh mục với giá trị mặc định an toàn nếu người dùng bỏ trống
        rule.setRuleName(req.ruleName() != null && !req.ruleName().isBlank() ? req.ruleName().trim() : "Quy tắc VietGAP");
        rule.setDescription(req.description() != null ? req.description().trim() : "");
        rule.setCategory(req.category() != null && !req.category().isBlank() ? req.category().trim() : "RECORDS_AND_TRAINING");
        // Chuẩn hóa mức độ bắt buộc (MUST / RECOMMENDED / NOT_APPLICABLE)
        rule.setRuleLevel(normalizeRuleLevel(req.ruleLevel()));
        // Chuẩn hóa loại cây trồng áp dụng sang in hoa; mặc định "ALL" (áp dụng cho mọi loại cây trồng)
        rule.setTargetCropType(req.targetCropType() != null && !req.targetCropType().isBlank() ? req.targetCropType().trim().toUpperCase() : "ALL");
        // Mặc định kích hoạt quy tắc ngay sau khi tạo nếu không truyền isActive
        rule.setIsActive(req.isActive() != null ? req.isActive() : true);
        // Cấp phát số phiên bản Master tiếp theo (max hiện tại + 1) để đánh dấu bản phát hành mới
        rule.setVersionNumber(resolveNextMasterVersion());

        ChecklistRule saved = checklistRuleRepository.save(rule);
        return checklistRuleMapper.toResponse(saved);
    }

    /**
     * Cập nhật thông tin một quy tắc kiểm tra theo ID.
     * <p>
     * Phương thức chỉ áp dụng các trường được truyền lên (partial update) và so sánh với giá trị cũ.
     * Cơ chế tăng {@code version_number} chỉ kích hoạt khi có ít nhất một thuộc tính thực sự thay đổi
     * ({@code changed == true}), tránh việc tăng phiên bản dư thừa khi Admin bấm lưu mà không sửa gì.
     *
     * @param id  mã định danh của quy tắc cần cập nhật
     * @param req dữ liệu cần cập nhật
     * @return {@link ChecklistRuleRespDTO} sau khi cập nhật
     * @throws ResourceNotFoundException nếu không tìm thấy quy tắc theo {@code id}
     */
    @Override
    public ChecklistRuleRespDTO updateChecklistRule(Integer id, UpdateChecklistRuleReqDTO req) {
        // Tìm quy tắc theo ID; báo lỗi 404 nếu không tồn tại
        ChecklistRule rule = checklistRuleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy quy tắc ID: " + id));
        // Cờ đánh dấu có bất kỳ trường nào thực sự thay đổi so với dữ liệu hiện tại hay không
        boolean changed = false;

        // Cập nhật mã quy tắc (chuẩn hóa bỏ khoảng trắng và viết hoa)
        if (req.ruleCode() != null && !req.ruleCode().isBlank()) {
            String nextCode = req.ruleCode().trim().toUpperCase();
            if (!nextCode.equals(rule.getRuleCode())) {
                rule.setRuleCode(nextCode);
                changed = true;
            }
        }
        // Cập nhật tên quy tắc
        if (req.ruleName() != null && !req.ruleName().isBlank()) {
            String nextName = req.ruleName().trim();
            if (!nextName.equals(rule.getRuleName())) {
                rule.setRuleName(nextName);
                changed = true;
            }
        }
        // Cập nhật mô tả chi tiết (cho phép truyền chuỗi rỗng để xóa mô tả cũ)
        if (req.description() != null) {
            String nextDesc = req.description().trim();
            if (!nextDesc.equals(rule.getDescription())) {
                rule.setDescription(nextDesc);
                changed = true;
            }
        }
        // Cập nhật nhóm tiêu chí (category)
        if (req.category() != null && !req.category().isBlank()) {
            String nextCategory = req.category().trim();
            if (!nextCategory.equals(rule.getCategory())) {
                rule.setCategory(nextCategory);
                changed = true;
            }
        }
        // Cập nhật mức độ yêu cầu sau khi chuẩn hóa
        if (req.ruleLevel() != null && !req.ruleLevel().isBlank()) {
            String nextLevel = normalizeRuleLevel(req.ruleLevel());
            if (!nextLevel.equals(rule.getRuleLevel())) {
                rule.setRuleLevel(nextLevel);
                changed = true;
            }
        }
        // Cập nhật loại cây trồng áp dụng (viết hoa)
        if (req.targetCropType() != null && !req.targetCropType().isBlank()) {
            String nextTarget = req.targetCropType().trim().toUpperCase();
            if (!nextTarget.equals(rule.getTargetCropType())) {
                rule.setTargetCropType(nextTarget);
                changed = true;
            }
        }
        // Cập nhật trạng thái bật/tắt hiệu lực của quy tắc
        if (req.isActive() != null && !req.isActive().equals(rule.getIsActive())) {
            rule.setIsActive(req.isActive());
            changed = true;
        }
        // Chỉ tăng version_number lên phiên bản Master kế tiếp khi thực sự có sự thay đổi dữ liệu
        if (changed) {
            rule.setVersionNumber(resolveNextMasterVersion());
        }
        ChecklistRule saved = checklistRuleRepository.save(rule);
        return checklistRuleMapper.toResponse(saved);
    }

    /**
     * Tính toán số phiên bản ({@code version_number}) tiếp theo cho bộ tiêu chí Master.
     * <p>
     * Truy vấn phiên bản lớn nhất hiện có trong toàn bộ Master Rules ({@code farm_id IS NULL}).
     * Nếu hệ thống chưa có quy tắc nào hoặc giá trị không hợp lệ ({@code <= 0}), mốc nền mặc định là {@code 1},
     * sau đó cộng thêm {@code 1} để đảm bảo mọi thay đổi mới luôn có số phiên bản tăng dần đơn điệu.
     *
     * @return số phiên bản Master kế tiếp
     */
    private int resolveNextMasterVersion() {
        // Lấy version_number lớn nhất hiện tại trong bảng Master Rules
        Integer currentMax = checklistRuleRepository.findMaxSystemMasterVersion();
        // Nếu chưa có bản ghi nào (null hoặc <= 0) thì lấy mốc nền là 1
        int base = (currentMax != null && currentMax > 0) ? currentMax : 1;
        // Tăng thêm 1 để đánh dấu phiên bản cập nhật mới nhất của bộ tiêu chí
        return base + 1;
    }

    /**
     * Chuẩn hóa giá trị mức độ ưu tiên của quy tắc về các hằng số chuẩn của hệ thống.
     * <p>
     * Chấp nhận cả bí danh {@code REQUIRED} và quy về {@code MUST}; giữ nguyên {@code RECOMMENDED}
     * và {@code NOT_APPLICABLE}. Mọi giá trị rỗng hoặc không hợp lệ đều mặc định là {@code MUST}.
     *
     * @param level chuỗi mức độ quy tắc đầu vào
     * @return chuỗi mức độ đã chuẩn hóa ({@code MUST}, {@code RECOMMENDED} hoặc {@code NOT_APPLICABLE})
     */
    private String normalizeRuleLevel(String level) {
        // Giá trị null hoặc chỉ chứa khoảng trắng -> mặc định là bắt buộc (MUST)
        if (level == null || level.isBlank()) {
            return "MUST";
        }
        String normalized = level.trim().toUpperCase();
        // Chấp nhận cả REQUIRED (alias từ frontend/import) lẫn MUST
        if ("REQUIRED".equals(normalized) || "MUST".equals(normalized)) {
            return "MUST";
        }
        if ("RECOMMENDED".equals(normalized)) {
            return "RECOMMENDED";
        }
        if ("NOT_APPLICABLE".equals(normalized)) {
            return "NOT_APPLICABLE";
        }
        // Fallback an toàn cho các giá trị ngoài danh mục cho phép
        return "MUST";
    }
}
