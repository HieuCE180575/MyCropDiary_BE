package com.mycropdiary.api.service.impl;

import com.mycropdiary.api.dto.report.CropSeasonReportRespDTO;
import com.mycropdiary.api.dto.report.FarmReportRespDTO;
import com.mycropdiary.api.entity.Block;
import com.mycropdiary.api.entity.Farm;
import com.mycropdiary.api.entity.cultivation.CropSeason;
import com.mycropdiary.api.entity.cultivation.Expense;
import com.mycropdiary.api.entity.cultivation.HarvestRecord;
import com.mycropdiary.api.entity.cultivation.InputPurchase;
import com.mycropdiary.api.exception.ResourceNotFoundException;
import com.mycropdiary.api.repository.BlockRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.cultivation.*;
import com.mycropdiary.api.service.cultivation.ProductionReportService;
import com.mycropdiary.api.util.FarmAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Dịch vụ tổng hợp báo cáo sản xuất, sản lượng thu hoạch và chi phí canh tác.
 * <p>
 * Hỗ trợ hai cấp độ báo cáo: báo cáo tổng quan toàn trang trại ({@link FarmReportRespDTO})
 * và báo cáo chi tiết cho từng mùa vụ canh tác ({@link CropSeasonReportRespDTO}).
 * Mặc định chạy trong giao dịch chỉ đọc ({@code readOnly = true}).
 */
@Service
@Transactional(readOnly = true)
public class ProductionReportServiceImpl implements ProductionReportService {

    /** Repository truy vấn thông tin trang trại. */
    private final FarmRepository farmRepository;

    /** Repository truy vấn danh sách và chi tiết mùa vụ canh tác. */
    private final CropSeasonRepository cropSeasonRepository;

    /** Repository truy vấn các lô đất canh tác thuộc trang trại. */
    private final BlockRepository blockRepository;

    /** Repository truy vấn các bản ghi thu hoạch để tổng hợp sản lượng và chất lượng. */
    private final HarvestRecordRepository harvestRecordRepository;

    /** Repository truy vấn các khoản chi phí để thống kê tổng chi và cơ cấu theo danh mục. */
    private final ExpenseRepository expenseRepository;

    /** Repository truy vấn các phiếu mua vật tư nông nghiệp đầu vào. */
    private final InputPurchaseRepository inputPurchaseRepository;

    /** Repository truy vấn và đếm số lượng hoạt động nhật ký canh tác. */
    private final FarmingActivityRepository farmingActivityRepository;

    /** Bộ kiểm tra quyền truy cập trang trại của người dùng hiện tại. */
    private final FarmAccessGuard accessGuard;

    /**
     * Khởi tạo {@code ProductionReportServiceImpl} với đầy đủ các repository tổng hợp dữ liệu báo cáo.
     *
     * @param farmRepository            repository trang trại
     * @param cropSeasonRepository      repository mùa vụ canh tác
     * @param blockRepository           repository lô đất canh tác
     * @param harvestRecordRepository   repository bản ghi thu hoạch
     * @param expenseRepository         repository chi phí canh tác
     * @param inputPurchaseRepository   repository phiếu mua vật tư đầu vào
     * @param farmingActivityRepository repository hoạt động canh tác
     * @param accessGuard               bộ kiểm tra quyền truy cập trang trại
     */
    public ProductionReportServiceImpl(FarmRepository farmRepository,
                             CropSeasonRepository cropSeasonRepository,
                             BlockRepository blockRepository,
                             HarvestRecordRepository harvestRecordRepository,
                             ExpenseRepository expenseRepository,
                             InputPurchaseRepository inputPurchaseRepository,
                             FarmingActivityRepository farmingActivityRepository,
                             FarmAccessGuard accessGuard) {
        this.farmRepository = farmRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.blockRepository = blockRepository;
        this.harvestRecordRepository = harvestRecordRepository;
        this.expenseRepository = expenseRepository;
        this.inputPurchaseRepository = inputPurchaseRepository;
        this.farmingActivityRepository = farmingActivityRepository;
        this.accessGuard = accessGuard;
    }

    /**
     * Tạo báo cáo tổng hợp tình hình sản xuất, chi phí và ước tính tài chính cho toàn trang trại.
     *
     * @param userId ID người dùng đang yêu cầu xem báo cáo
     * @param farmId ID trang trại cần tổng hợp báo cáo
     * @return {@link FarmReportRespDTO} chứa số liệu sản lượng, chi phí, cơ cấu danh mục và tổng hợp theo mùa vụ
     * @throws ResourceNotFoundException nếu trang trại không tồn tại
     */
    @Override
    public FarmReportRespDTO generateFarmReport(Integer userId, Integer farmId) {
        // Xác thực quyền truy cập trang trại và tải thông tin trang trại
        accessGuard.requireFarmAccess(userId, farmId);
        Farm farm = farmRepository.findById(farmId)
                .orElseThrow(() -> new ResourceNotFoundException("Trang trại không tồn tại."));

        // 1. Tổng hợp dữ liệu thu hoạch: tổng sản lượng, đơn vị tính và tỷ lệ lô đạt chuẩn Loại 1
        List<HarvestRecord> harvests = harvestRecordRepository.findByFarmId(farmId);
        BigDecimal totalYield = BigDecimal.ZERO;
        String yieldUnit = "kg";
        int gradeOneCount = 0;
        for (HarvestRecord h : harvests) {
            if (h.getQuantity() != null) {
                totalYield = totalYield.add(h.getQuantity());
            }
            if (h.getUnit() != null) {
                yieldUnit = h.getUnit();
            }
            // Nhận diện bản ghi chất lượng cao (Loại 1, hạng A hoặc chuẩn Xuất khẩu)
            if (h.getQualityGrade() != null && (h.getQualityGrade().contains("Loại 1") || h.getQualityGrade().equalsIgnoreCase("A") || h.getQualityGrade().contains("Xuất khẩu"))) {
                gradeOneCount++;
            }
        }
        // Tính phần trăm thu hoạch đạt loại 1, làm tròn đến 1 chữ số thập phân
        double gradeOnePercentage = harvests.isEmpty() ? 0.0 : Math.round((gradeOneCount * 100.0 / harvests.size()) * 10.0) / 10.0;

        // 2. Tổng hợp chi phí và gom nhóm theo từng danh mục chi phí
        List<Expense> expenses = expenseRepository.findExpensesForSummary(farmId, null, null, null);
        BigDecimal totalExpense = BigDecimal.ZERO;
        Map<String, BigDecimal> expenseByCategoryMap = new HashMap<>();
        for (Expense e : expenses) {
            if (e.getAmount() != null) {
                totalExpense = totalExpense.add(e.getAmount());
                // Chi phí không gán danh mục được gom vào nhóm "Khác"
                String cat = e.getExpenseCategory() != null ? e.getExpenseCategory() : "Khác";
                expenseByCategoryMap.put(cat, expenseByCategoryMap.getOrDefault(cat, BigDecimal.ZERO).add(e.getAmount()));
            }
        }

        // Xây dựng danh sách cơ cấu chi phí kèm tỷ trọng (%) và mã màu hiển thị biểu đồ
        List<FarmReportRespDTO.CategoryExpenseSummary> breakdown = new ArrayList<>();
        String[] colors = {"#059669", "#10b981", "#0284c7", "#8b5cf6", "#f59e0b", "#ef4444", "#64748b"};
        int colorIdx = 0;
        for (Map.Entry<String, BigDecimal> entry : expenseByCategoryMap.entrySet()) {
            double pct = totalExpense.compareTo(BigDecimal.ZERO) > 0
                    ? entry.getValue().multiply(BigDecimal.valueOf(100)).divide(totalExpense, 1, RoundingMode.HALF_UP).doubleValue()
                    : 0.0;
            breakdown.add(new FarmReportRespDTO.CategoryExpenseSummary(entry.getKey(), entry.getValue(), pct, colors[colorIdx % colors.length]));
            colorIdx++;
        }
        // Sắp xếp danh mục chi phí giảm dần theo số tiền để làm nổi bật nhóm chi lớn nhất
        breakdown.sort((a, b) -> b.amount().compareTo(a.amount()));

        // 3. Tổng hợp tổng giá trị các phiếu mua vật tư nông nghiệp đầu vào
        List<InputPurchase> purchases = inputPurchaseRepository.findByFarmIdOrderByPurchaseDateDesc(farmId);
        BigDecimal totalPurchases = BigDecimal.ZERO;
        for (InputPurchase p : purchases) {
            if (p.getTotalAmount() != null) {
                totalPurchases = totalPurchases.add(p.getTotalAmount());
            }
        }

        // 4. Ước tính chỉ số tài chính (dựa trên đơn giá sỉ giả định: 45.000 VNĐ/kg)
        BigDecimal estimatedRevenue = totalYield.multiply(new BigDecimal("45000"));
        BigDecimal estimatedProfit = estimatedRevenue.subtract(totalExpense);
        double profitMargin = estimatedRevenue.compareTo(BigDecimal.ZERO) > 0
                ? estimatedProfit.multiply(BigDecimal.valueOf(100)).divide(estimatedRevenue, 1, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        // 5. Tổng hợp số lượng mùa vụ đang hoạt động, tổng số lô đất và báo cáo tóm tắt từng mùa vụ
        List<CropSeason> seasons = cropSeasonRepository.findByFarmIdOrderByStartDateDesc(farmId);
        List<Block> blocks = blockRepository.findByZoneFarmId(farmId);
        int activeSeasonCount = (int) seasons.stream().filter(s -> "active".equalsIgnoreCase(s.getSeasonStatus()) || "in_progress".equalsIgnoreCase(s.getSeasonStatus())).count();

        List<FarmReportRespDTO.SeasonReportSummary> seasonSummaries = new ArrayList<>();
        for (CropSeason s : seasons) {
            // Tính tổng sản lượng thu hoạch riêng của từng mùa vụ
            List<HarvestRecord> seasonHarvests = harvestRecordRepository.findByCropSeasonId(s.getId());
            BigDecimal sYield = seasonHarvests.stream().map(h -> h.getQuantity() != null ? h.getQuantity() : BigDecimal.ZERO).reduce(BigDecimal.ZERO, BigDecimal::add);

            // Tính tổng chi phí riêng của từng mùa vụ
            List<Expense> seasonExpenses = expenseRepository.findExpensesForSummary(farmId, s.getId(), null, null);
            BigDecimal sExp = seasonExpenses.stream().map(e -> e.getAmount() != null ? e.getAmount() : BigDecimal.ZERO).reduce(BigDecimal.ZERO, BigDecimal::add);

            String catName = s.getCropCategory() != null ? s.getCropCategory().getCategoryName() : null;
            seasonSummaries.add(new FarmReportRespDTO.SeasonReportSummary(s.getId(), s.getSeasonName(), catName, sYield, sExp, s.getSeasonStatus()));
        }

        // Đóng gói toàn bộ chỉ số tổng hợp vào DTO báo cáo trang trại
        return new FarmReportRespDTO(
                farm.getId(),
                farm.getFarmName(),
                totalYield,
                yieldUnit,
                harvests.size(),
                gradeOnePercentage,
                totalExpense,
                expenses.size(),
                totalPurchases,
                purchases.size(),
                estimatedRevenue,
                estimatedProfit,
                profitMargin,
                activeSeasonCount,
                blocks.size(),
                breakdown,
                seasonSummaries
        );
    }

    /**
     * Tạo báo cáo chi tiết về sản lượng, chi phí và số lượng hoạt động cho một mùa vụ canh tác cụ thể.
     *
     * @param userId       ID người dùng đang yêu cầu xem báo cáo
     * @param cropSeasonId ID mùa vụ canh tác cần tổng hợp báo cáo
     * @return {@link CropSeasonReportRespDTO} chứa thông tin mùa vụ, tổng sản lượng, tổng chi phí và cơ cấu chi phí
     * @throws ResourceNotFoundException nếu mùa vụ canh tác không tồn tại
     */
    @Override
    public CropSeasonReportRespDTO getCropSeasonReport(Integer userId, Integer cropSeasonId) {
        // 1. Tải thông tin mùa vụ và kiểm tra quyền truy cập trang trại chứa mùa vụ đó
        CropSeason season = cropSeasonRepository.findById(cropSeasonId)
                .orElseThrow(() -> new ResourceNotFoundException("Mùa vụ canh tác không tồn tại."));
        accessGuard.requireFarmAccess(userId, season.getFarm().getId());

        // 2. Tổng hợp tổng sản lượng và xác định đơn vị tính từ các bản ghi thu hoạch của mùa vụ
        List<HarvestRecord> harvests = harvestRecordRepository.findByCropSeasonId(cropSeasonId);
        BigDecimal totalYield = harvests.stream().map(h -> h.getQuantity() != null ? h.getQuantity() : BigDecimal.ZERO).reduce(BigDecimal.ZERO, BigDecimal::add);
        String unit = harvests.isEmpty() ? "kg" : harvests.get(0).getUnit();

        // 3. Tổng hợp tổng chi phí phát sinh trong mùa vụ
        List<Expense> expenses = expenseRepository.findExpensesForSummary(season.getFarm().getId(), cropSeasonId, null, null);
        BigDecimal totalExpenses = expenses.stream().map(e -> e.getAmount() != null ? e.getAmount() : BigDecimal.ZERO).reduce(BigDecimal.ZERO, BigDecimal::add);

        // 4. Gom nhóm chi phí theo danh mục để lập cơ cấu phần trăm và gán màu biểu đồ
        Map<String, BigDecimal> expenseByCategoryMap = new HashMap<>();
        for (Expense e : expenses) {
            if (e.getAmount() != null) {
                String cat = e.getExpenseCategory() != null ? e.getExpenseCategory() : "Khác";
                expenseByCategoryMap.put(cat, expenseByCategoryMap.getOrDefault(cat, BigDecimal.ZERO).add(e.getAmount()));
            }
        }
        List<FarmReportRespDTO.CategoryExpenseSummary> breakdown = new ArrayList<>();
        String[] colors = {"#059669", "#10b981", "#0284c7", "#8b5cf6", "#f59e0b", "#ef4444"};
        int idx = 0;
        for (Map.Entry<String, BigDecimal> entry : expenseByCategoryMap.entrySet()) {
            double pct = totalExpenses.compareTo(BigDecimal.ZERO) > 0
                    ? entry.getValue().multiply(BigDecimal.valueOf(100)).divide(totalExpenses, 1, RoundingMode.HALF_UP).doubleValue()
                    : 0.0;
            breakdown.add(new FarmReportRespDTO.CategoryExpenseSummary(entry.getKey(), entry.getValue(), pct, colors[idx % colors.length]));
            idx++;
        }

        // 5. Đếm số hoạt động canh tác đã ghi nhận và lấy tên danh mục cây trồng của mùa vụ
        long activityCount = farmingActivityRepository.countByCropSeasonId(cropSeasonId);
        String catName = season.getCropCategory() != null ? season.getCropCategory().getCategoryName() : null;

        // 6. Trả về DTO báo cáo chi tiết mùa vụ
        return new CropSeasonReportRespDTO(
                season.getId(),
                season.getSeasonName(),
                season.getFarm().getId(),
                season.getFarm().getFarmName(),
                catName,
                season.getStartDate(),
                season.getEndDate(),
                season.getSeasonStatus(),
                totalYield,
                unit,
                harvests.size(),
                totalExpenses,
                (int) activityCount,
                0,
                breakdown
        );
    }
}

