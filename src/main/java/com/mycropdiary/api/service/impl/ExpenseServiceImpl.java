package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.expense.CreateExpenseReqDTO;
import com.mycropdiary.api.dto.expense.ExpenseRespDTO;
import com.mycropdiary.api.dto.expense.ExpenseSummaryRespDTO;
import com.mycropdiary.api.dto.expense.UpdateExpenseReqDTO;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.FarmMember;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.cultivation.Expense;
import com.mycropdiary.api.entity.cultivation.FarmTask;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.cultivation.ExpenseRepository;
import com.mycropdiary.api.repository.cultivation.FarmTaskRepository;
import com.mycropdiary.api.service.cultivation.ExpenseService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * Service triển khai nghiệp vụ quản lý chi phí trang trại ({@link ExpenseService}).
 * <p>
 * Cung cấp các chức năng tra cứu/lọc chi phí đa tiêu chí, xem chi tiết, ghi nhận chi phí mới
 * (có thể gắn với mùa vụ và công việc cụ thể), cập nhật, xóa có phân quyền (chủ trang trại, quản lý
 * hoặc chính người ghi nhận), và tổng hợp báo cáo chi phí theo danh mục cũng như theo từng mùa vụ.
 */
@Service
@Transactional
public class ExpenseServiceImpl implements ExpenseService {

    /** Repository thao tác dữ liệu chi phí. */
    private final ExpenseRepository expenseRepository;
    /** Repository thao tác dữ liệu nông trại. */
    private final FarmRepository farmRepository;
    /** Repository thao tác dữ liệu mùa vụ canh tác. */
    private final CropSeasonRepository cropSeasonRepository;
    /** Repository thao tác dữ liệu công việc nông trại. */
    private final FarmTaskRepository farmTaskRepository;
    /** Repository thành viên nông trại để xác định người ghi nhận và kiểm tra vai trò khi xóa. */
    private final FarmMemberRepository farmMemberRepository;
    /** Thành phần kiểm tra quyền truy cập nông trại và quyền quản trị hệ thống. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo {@code ExpenseServiceImpl} với các dependency cần thiết.
     *
     * @param expenseRepository    repository chi phí
     * @param farmRepository       repository nông trại
     * @param cropSeasonRepository repository mùa vụ
     * @param farmTaskRepository   repository công việc nông trại
     * @param farmMemberRepository repository thành viên nông trại
     * @param accessGuard          bộ kiểm soát quyền truy cập nông trại
     */
    public ExpenseServiceImpl(ExpenseRepository expenseRepository,
                              FarmRepository farmRepository,
                              CropSeasonRepository cropSeasonRepository,
                              FarmTaskRepository farmTaskRepository,
                              FarmMemberRepository farmMemberRepository,
                              FarmAccessGuard accessGuard) {
        this.expenseRepository = expenseRepository;
        this.farmRepository = farmRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.farmTaskRepository = farmTaskRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Lấy danh sách chi phí của một nông trại theo các bộ lọc tùy chọn (mùa vụ, danh mục, khoảng ngày, từ khóa).
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần tra cứu chi phí
     * @param cropSeasonId  ID mùa vụ cần lọc (tùy chọn)
     * @param category      danh mục chi phí cần lọc (tùy chọn)
     * @param startDate     ngày bắt đầu khoảng lọc (tùy chọn)
     * @param endDate       ngày kết thúc khoảng lọc (tùy chọn)
     * @param keyword       từ khóa tìm kiếm trong mô tả/danh mục (tùy chọn)
     * @return danh sách {@link ExpenseRespDTO} phù hợp điều kiện lọc
     */
    @Override
    @Transactional(readOnly = true)
    public List<ExpenseRespDTO> getExpenseList(
            Integer currentUserId,
            Integer farmId,
            Integer cropSeasonId,
            String category,
            LocalDate startDate,
            LocalDate endDate,
            String keyword
    ) {
        // Kiểm tra quyền truy cập nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Chuẩn hóa tham số chuỗi: coi chuỗi rỗng/khoảng trắng như null để bỏ qua điều kiện lọc
        String trimmedCategory = (category != null && !category.isBlank()) ? category.trim() : null;
        String trimmedKeyword = (keyword != null && !keyword.isBlank()) ? keyword.trim() : null;

        // Truy vấn danh sách chi phí theo bộ lọc và chuyển đổi sang DTO
        List<Expense> list = expenseRepository.searchExpenses(farmId, cropSeasonId, trimmedCategory, startDate, endDate, trimmedKeyword);
        return list.stream().map(ExpenseRespDTO::fromEntity).toList();
    }

    /**
     * Lấy thông tin chi tiết một khoản chi phí theo ID.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param expenseId     ID khoản chi phí cần xem chi tiết
     * @return {@link ExpenseRespDTO} đầy đủ thông tin khoản chi phí
     */
    @Override
    @Transactional(readOnly = true)
    public ExpenseRespDTO getExpenseDetails(Integer currentUserId, Integer expenseId) {
        // Tìm chi phí kèm các quan hệ chi tiết; báo lỗi 404 nếu không tồn tại
        Expense expense = expenseRepository.findByIdWithDetails(expenseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy chi phí ID: " + expenseId));

        // Xác thực người dùng có quyền truy cập nông trại chứa khoản chi phí này
        accessGuard.requireFarmAccess(currentUserId, expense.getFarm().getId());
        return ExpenseRespDTO.fromEntity(expense);
    }

    /**
     * Ghi nhận một khoản chi phí mới cho nông trại.
     * Kiểm tra số tiền không âm, đồng thời xác thực mùa vụ và công việc (nếu có gắn kèm) phải thuộc đúng nông trại.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại ghi nhận chi phí
     * @param request       dữ liệu tạo mới khoản chi phí
     * @return {@link ExpenseRespDTO} của khoản chi phí vừa được lưu
     */
    @Override
    public ExpenseRespDTO recordExpense(Integer currentUserId, Integer farmId, CreateExpenseReqDTO request) {
        // Kiểm tra quyền truy cập và sự tồn tại của nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy trang trại ID: " + farmId));

        // Không cho phép ghi nhận số tiền âm
        if (request.amount().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Số tiền chi phí không được âm");
        }

        // Nếu có gắn mùa vụ, kiểm tra mùa vụ tồn tại, thuộc cùng nông trại và đang mở (BR-08, BR-23, BR-77)
        CropSeason season = null;
        if (request.cropSeasonId() != null) {
            season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mùa vụ ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này");
            }
            String st = season.getSeasonStatus();
            if ("completed".equalsIgnoreCase(st) || "cancelled".equalsIgnoreCase(st) || "archived".equalsIgnoreCase(st)) {
                throw new BadRequestException("Không thể ghi nhận chi phí cho mùa vụ đã hoàn thành, đã hủy hoặc đã lưu trữ.");
            }
        }

        // Nếu có gắn công việc nông trại, kiểm tra công việc tồn tại và thuộc cùng nông trại
        FarmTask task = null;
        if (request.farmTaskId() != null) {
            task = farmTaskRepository.findById(request.farmTaskId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy công việc ID: " + request.farmTaskId()));
            if (!task.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Công việc không thuộc trang trại này");
            }
        }

        // Xác định thành viên đang hoạt động (active) làm người ghi nhận chi phí
        FarmMember recordedBy = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active")
                .orElse(null);

        // Khởi tạo entity chi phí (mặc định ngày chi là hôm nay nếu người dùng không truyền)
        Expense expense = new Expense(
                farm,
                season,
                task,
                request.expenseCategory().trim(),
                request.description() != null ? request.description().trim() : null,
                request.amount(),
                request.expenseDate() != null ? request.expenseDate() : LocalDate.now(),
                recordedBy,
                request.receiptImageUrl() != null ? request.receiptImageUrl().trim() : null
        );

        // Lưu khoản chi phí và trả về DTO
        Expense saved = expenseRepository.save(expense);
        return ExpenseRespDTO.fromEntity(saved);
    }

    /**
     * Cập nhật thông tin một khoản chi phí hiện có (chỉ ghi đè các trường được truyền lên).
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param expenseId     ID khoản chi phí cần cập nhật
     * @param request       dữ liệu cập nhật chi phí
     * @return {@link ExpenseRespDTO} sau khi cập nhật
     */
    @Override
    public ExpenseRespDTO updateExpense(Integer currentUserId, Integer expenseId, UpdateExpenseReqDTO request) {
        // Tìm khoản chi phí cần sửa và kiểm tra quyền truy cập nông trại
        Expense expense = expenseRepository.findByIdWithDetails(expenseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy chi phí ID: " + expenseId));

        Integer farmId = expense.getFarm().getId();
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Kiểm tra và cập nhật số tiền (không được âm)
        if (request.amount() != null) {
            if (request.amount().compareTo(BigDecimal.ZERO) < 0) {
                throw new BadRequestException("Số tiền chi phí không được âm");
            }
            expense.setAmount(request.amount());
        }

        // Cập nhật danh mục chi phí nếu có giá trị hợp lệ
        if (request.expenseCategory() != null && !request.expenseCategory().isBlank()) {
            expense.setExpenseCategory(request.expenseCategory().trim());
        }

        // Cập nhật ngày phát sinh chi phí
        if (request.expenseDate() != null) {
            expense.setExpenseDate(request.expenseDate());
        }

        // Nếu thay đổi mùa vụ liên kết, kiểm tra mùa vụ tồn tại, thuộc cùng nông trại và đang mở (BR-08, BR-23, BR-77)
        if (request.cropSeasonId() != null) {
            CropSeason season = cropSeasonRepository.findById(request.cropSeasonId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mùa vụ ID: " + request.cropSeasonId()));
            if (!season.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Mùa vụ không thuộc trang trại này");
            }
            String st = season.getSeasonStatus();
            if ("completed".equalsIgnoreCase(st) || "cancelled".equalsIgnoreCase(st) || "archived".equalsIgnoreCase(st)) {
                throw new BadRequestException("Không thể gắn chi phí vào mùa vụ đã hoàn thành, đã hủy hoặc đã lưu trữ.");
            }
            expense.setCropSeason(season);
        }

        // Nếu thay đổi công việc liên kết, kiểm tra công việc tồn tại và thuộc cùng nông trại
        if (request.farmTaskId() != null) {
            FarmTask task = farmTaskRepository.findById(request.farmTaskId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy công việc ID: " + request.farmTaskId()));
            if (!task.getFarm().getId().equals(farmId)) {
                throw new BadRequestException("Công việc không thuộc trang trại này");
            }
            expense.setFarmTask(task);
        }

        // Cập nhật mô tả và ảnh hóa đơn/chứng từ nếu có truyền lên
        if (request.description() != null) {
            expense.setDescription(request.description().trim());
        }

        if (request.receiptImageUrl() != null) {
            expense.setReceiptImageUrl(request.receiptImageUrl().trim());
        }

        // Lưu thay đổi và trả về DTO
        Expense updated = expenseRepository.save(expense);
        return ExpenseRespDTO.fromEntity(updated);
    }

    /**
     * Xóa một khoản chi phí khỏi hệ thống.
     * Chỉ System Admin, Farm Owner, Farm Manager hoặc chính người đã ghi nhận khoản chi phí mới có quyền xóa.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param expenseId     ID khoản chi phí cần xóa
     */
    @Override
    public void deleteExpense(Integer currentUserId, Integer expenseId) {
        // Tìm khoản chi phí cần xóa
        Expense expense = expenseRepository.findByIdWithDetails(expenseId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy chi phí ID: " + expenseId));

        Integer farmId = expense.getFarm().getId();

        // Business Rule: Delete Eligible Expense - Chỉ Farm Owner, Farm Manager hoặc người tạo chi phí mới có quyền xóa
        FarmMember currentMember = farmMemberRepository.findByFarmIdAndUserIdAndStatus(farmId, currentUserId, "active").orElse(null);
        boolean isOwnerOrAdmin = accessGuard.isSystemAdmin(currentUserId)
                || (currentMember != null && ("owner".equalsIgnoreCase(currentMember.getMemberRole()) || "manager".equalsIgnoreCase(currentMember.getMemberRole())));
        boolean isCreator = expense.getRecordedBy() != null && currentMember != null && expense.getRecordedBy().getId().equals(currentMember.getId());

        if (!isOwnerOrAdmin && !isCreator) {
            throw new BadRequestException("Bạn không có quyền xóa khoản chi phí này (yêu cầu Farm Owner, Manager hoặc người ghi nhận).");
        }

        // Thực hiện xóa khoản chi phí khi đủ thẩm quyền
        expenseRepository.delete(expense);
    }

    /**
     * Tổng hợp báo cáo thống kê chi phí của nông trại theo mùa vụ và khoảng thời gian.
     * Tính tổng chi phí, số lượng khoản chi, cơ cấu tỷ trọng (%) theo từng danh mục và tổng hợp theo từng mùa vụ.
     *
     * @param currentUserId ID người dùng đang thực hiện yêu cầu
     * @param farmId        ID nông trại cần thống kê
     * @param cropSeasonId  ID mùa vụ cần lọc (tùy chọn)
     * @param startDate     ngày bắt đầu khoảng thống kê (tùy chọn)
     * @param endDate       ngày kết thúc khoảng thống kê (tùy chọn)
     * @return {@link ExpenseSummaryRespDTO} chứa tổng quan chi phí, phân bổ theo danh mục và theo mùa vụ
     */
    @Override
    @Transactional(readOnly = true)
    public ExpenseSummaryRespDTO getExpenseSummary(
            Integer currentUserId,
            Integer farmId,
            Integer cropSeasonId,
            LocalDate startDate,
            LocalDate endDate
    ) {
        // Kiểm tra quyền truy cập nông trại
        accessGuard.requireFarmAccess(currentUserId, farmId);

        // Truy vấn toàn bộ các khoản chi phí nằm trong phạm vi thống kê
        List<Expense> expenses = expenseRepository.findExpensesForSummary(farmId, cropSeasonId, startDate, endDate);

        // Khởi tạo các biến tích lũy tổng tiền và bảng gom nhóm theo danh mục / mùa vụ (giữ thứ tự chèn)
        BigDecimal grandTotal = BigDecimal.ZERO;
        Map<String, BigDecimal> categoryAmounts = new LinkedHashMap<>();
        Map<String, Integer> categoryCounts = new LinkedHashMap<>();

        Map<Integer, BigDecimal> seasonAmounts = new LinkedHashMap<>();
        Map<Integer, String> seasonNames = new LinkedHashMap<>();
        Map<Integer, Integer> seasonCounts = new LinkedHashMap<>();

        // Duyệt qua từng khoản chi để cộng dồn tổng chi, nhóm theo danh mục và nhóm theo mùa vụ (nếu có)
        for (Expense e : expenses) {
            BigDecimal amt = e.getAmount() != null ? e.getAmount() : BigDecimal.ZERO;
            grandTotal = grandTotal.add(amt);

            String cat = e.getExpenseCategory();
            categoryAmounts.put(cat, categoryAmounts.getOrDefault(cat, BigDecimal.ZERO).add(amt));
            categoryCounts.put(cat, categoryCounts.getOrDefault(cat, 0) + 1);

            if (e.getCropSeason() != null) {
                Integer sId = e.getCropSeason().getId();
                String sName = e.getCropSeason().getSeasonName();
                seasonAmounts.put(sId, seasonAmounts.getOrDefault(sId, BigDecimal.ZERO).add(amt));
                seasonNames.put(sId, sName);
                seasonCounts.put(sId, seasonCounts.getOrDefault(sId, 0) + 1);
            }
        }

        // Xây dựng danh sách tổng hợp theo danh mục kèm tỷ lệ phần trăm (%) làm tròn 2 chữ số thập phân
        final BigDecimal finalGrandTotal = grandTotal;
        List<ExpenseSummaryRespDTO.ExpenseCategorySummary> byCategory = categoryAmounts.entrySet().stream().map(entry -> {
            String cat = entry.getKey();
            BigDecimal amount = entry.getValue();
            int count = categoryCounts.getOrDefault(cat, 0);
            BigDecimal percentage = BigDecimal.ZERO;
            if (finalGrandTotal.compareTo(BigDecimal.ZERO) > 0) {
                percentage = amount.multiply(BigDecimal.valueOf(100)).divide(finalGrandTotal, 2, RoundingMode.HALF_UP);
            }
            return new ExpenseSummaryRespDTO.ExpenseCategorySummary(cat, amount, count, percentage);
        }).toList();

        // Xây dựng danh sách tổng hợp chi phí theo từng mùa vụ
        List<ExpenseSummaryRespDTO.ExpenseSeasonSummary> bySeason = seasonAmounts.entrySet().stream().map(entry -> {
            Integer sId = entry.getKey();
            String sName = seasonNames.get(sId);
            BigDecimal amount = entry.getValue();
            int count = seasonCounts.getOrDefault(sId, 0);
            return new ExpenseSummaryRespDTO.ExpenseSeasonSummary(sId, sName, amount, count);
        }).toList();

        // Tra cứu tên mùa vụ nếu báo cáo đang lọc theo một mùa vụ cụ thể
        String seasonName = null;
        if (cropSeasonId != null) {
            seasonName = cropSeasonRepository.findById(cropSeasonId).map(CropSeason::getSeasonName).orElse(null);
        }

        // Đóng gói và trả về DTO báo cáo tổng hợp chi phí
        return new ExpenseSummaryRespDTO(
                farmId,
                cropSeasonId,
                seasonName,
                grandTotal,
                expenses.size(),
                byCategory,
                bySeason
        );
    }
}
