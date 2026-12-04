package com.mycropdiary.api.service.cultivation;

import com.lowagie.text.*;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import com.mycropdiary.api.dto.vietgap.ChecklistResultItemRespDTO;
import com.mycropdiary.api.dto.vietgap.ChecklistResultRespDTO;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Service xuất báo cáo kiểm tra đánh giá nội bộ VietGAP ra định dạng PDF sử dụng thư viện OpenPDF.
 *
 * <p>Báo cáo tuân theo bố cục biểu mẫu hành chính chuẩn Bộ NN&PTNT (căn cứ TCVN 11892-1:2017 &
 * lộ trình TCVN 11892-1:2026), bao gồm:
 * <ul>
 *     <li>Nạp font tiếng Việt Unicode theo chuỗi fallback Windows (Arial → Times New Roman) → Linux (DejaVuSans) → Helvetica.</li>
 *     <li>Thông tin hành chính, mã đợt đánh giá và phiên bản bộ tiêu chí checklist ({@code checklistVersion}).</li>
 *     <li>Bảng OpenPDF 6 cột với phần đầu bảng 2 tầng tự lặp lại khi sang trang, phân nhóm tiêu chí theo mục La Mã.</li>
 *     <li>Khung tổng hợp tỷ lệ tuân thủ, kết luận đạt chuẩn VietGAP và khu vực chữ ký xác nhận.</li>
 * </ul>
 */
@Service
public class VietGapPdfExportService {

    /** Bộ định dạng ngày theo chuẩn Việt Nam {@code dd/MM/yyyy}, cố định múi giờ {@code Asia/Ho_Chi_Minh}. */
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    // Bảng màu thương hiệu (Xanh lá nông nghiệp VietGAP & tông màu hành chính hiện đại)

    /** Màu xanh lá chủ đạo chuẩn VietGAP (#108043), dùng cho dải nhấn đầu trang, tiêu đề lớn và tiêu đề nhóm mục. */
    private static final Color COLOR_PRIMARY_GREEN = new Color(16, 128, 67);     // #108043 (Xanh lá chuẩn VietGAP)

    /** Màu nền xám nhạt cho hàng tiêu đề bảng (#f1f5f9). */
    private static final Color COLOR_HEADER_BG = new Color(241, 245, 249);        // #f1f5f9 (Nền thead chuẩn)

    /** Màu nền xanh ngọc nhạt cho hàng phân nhóm danh mục tiêu chí (#ecfdf5). */
    private static final Color COLOR_CAT_BG = new Color(236, 253, 245);           // #ecfdf5 (Nền phân nhóm)

    /** Màu đường viền bảng và khung tổng hợp (#94a3b8). */
    private static final Color COLOR_BORDER = new Color(148, 163, 184);           // #94a3b8 (Viền bảng rõ ràng, sắc nét)

    /** Màu chữ chính đậm (#0f172a) đảm bảo độ tương phản cao khi in ấn. */
    private static final Color COLOR_TEXT_DARK = new Color(15, 23, 42);           // #0f172a

    /** Màu chữ phụ dịu (#475569) dùng cho căn cứ pháp lý và dòng trang trí. */
    private static final Color COLOR_TEXT_MUTED = new Color(71, 85, 105);         // #475569

    /**
     * Kết xuất toàn bộ kết quả của một đợt đánh giá nội bộ VietGAP thành mảng byte PDF hoàn chỉnh.
     *
     * @param run DTO chứa thông tin đợt đánh giá, phiên bản bộ tiêu chí, danh sách kết quả từng tiêu chí và số liệu tổng hợp
     * @return mảng byte của tệp PDF sẵn sàng trả về cho client tải xuống
     */
    public byte[] generateAuditReportPdf(ChecklistResultRespDTO run) {
        // Khởi tạo tài liệu PDF khổ A4 với lề chuẩn hành chính: Trái 36pt, Phải 36pt, Trên 36pt, Dưới 36pt
        Document document = new Document(PageSize.A4, 36, 36, 36, 36);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        try {
            // Gắn PdfWriter vào luồng ghi bộ nhớ và mở tài liệu để bắt đầu dựng nội dung
            PdfWriter.getInstance(document, out);
            document.open();

            // Cấu hình và nạp Font tiếng Việt có dấu chuẩn Unicode (IDENTITY_H, nhúng trực tiếp vào PDF)
            BaseFont baseFont;
            BaseFont baseFontBold;
            BaseFont baseFontItalic;
            try {
                // Ưu tiên 1 (Windows): Sử dụng bộ font Arial hệ thống
                String arialPath = "C:/Windows/Fonts/arial.ttf";
                String arialBdPath = "C:/Windows/Fonts/arialbd.ttf";
                String arialItPath = "C:/Windows/Fonts/ariali.ttf";
                if (!new File(arialPath).exists()) {
                    // Ưu tiên 2 (Windows fallback): Chuyển sang bộ font Times New Roman nếu máy không có Arial
                    arialPath = "C:/Windows/Fonts/times.ttf";
                    arialBdPath = "C:/Windows/Fonts/timesbd.ttf";
                    arialItPath = "C:/Windows/Fonts/timesi.ttf";
                }
                if (!new File(arialPath).exists()) {
                    // Ưu tiên 3 (Linux / Docker fallback): Sử dụng bộ font DejaVuSans hỗ trợ đầy đủ tiếng Việt
                    arialPath = "/usr/share/fonts/dejavu/DejaVuSans.ttf";
                    arialBdPath = "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf";
                    arialItPath = "/usr/share/fonts/dejavu/DejaVuSans-Oblique.ttf";
                }
                // Nạp 3 biến thể Regular, Bold, Italic với bảng mã IDENTITY_H để không bị lỗi dấu tiếng Việt
                baseFont = BaseFont.createFont(arialPath, BaseFont.IDENTITY_H, BaseFont.EMBEDDED);
                baseFontBold = BaseFont.createFont(arialBdPath, BaseFont.IDENTITY_H, BaseFont.EMBEDDED);
                baseFontItalic = BaseFont.createFont(arialItPath, BaseFont.IDENTITY_H, BaseFont.EMBEDDED);
            } catch (Exception ex) {
                // Fallback cuối cùng: Dùng font chuẩn Helvetica của OpenPDF nếu không tìm thấy bất kỳ font hệ thống nào
                baseFont = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);
                baseFontBold = BaseFont.createFont(BaseFont.HELVETICA_BOLD, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);
                baseFontItalic = BaseFont.createFont(BaseFont.HELVETICA_OBLIQUE, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);
            }

            // Khởi tạo bộ đối tượng Font với kích thước, kiểu chữ và màu sắc riêng cho từng vùng nội dung
            Font fontTitle = new Font(baseFontBold, 13, Font.BOLD, COLOR_PRIMARY_GREEN);
            Font fontSubTitle = new Font(baseFontBold, 10, Font.BOLD, COLOR_TEXT_DARK);
            Font fontLegal = new Font(baseFontItalic, 8.5f, Font.ITALIC, COLOR_TEXT_MUTED);
            Font fontInfo = new Font(baseFont, 9f, Font.NORMAL, COLOR_TEXT_DARK);
            Font fontInfoBold = new Font(baseFontBold, 9f, Font.BOLD, COLOR_TEXT_DARK);
            Font fontTh = new Font(baseFontBold, 8.5f, Font.BOLD, COLOR_TEXT_DARK);
            Font fontTd = new Font(baseFont, 8f, Font.NORMAL, COLOR_TEXT_DARK);
            Font fontTdBold = new Font(baseFontBold, 8f, Font.BOLD, COLOR_TEXT_DARK);
            Font fontCatHeader = new Font(baseFontBold, 8.5f, Font.BOLD, COLOR_PRIMARY_GREEN);

            // ─── 1. DECORATIVE TOP ACCENT BAR (Dải màu xanh nhấn phía trên cùng trang) ───
            PdfPTable topBar = new PdfPTable(1);
            topBar.setWidthPercentage(100);
            PdfPCell barCell = new PdfPCell(new Phrase(" "));
            barCell.setBackgroundColor(COLOR_PRIMARY_GREEN);
            barCell.setBorder(Rectangle.NO_BORDER);
            barCell.setFixedHeight(4f);
            topBar.addCell(barCell);
            document.add(topBar);

            // Thêm khoảng trống nhỏ bên dưới dải màu
            document.add(new Paragraph(" ", new Font(baseFont, 4)));

            // ─── 1.1 QUỐC HIỆU & TIÊU NGỮ ───
            Paragraph quocHieu = new Paragraph("CỘNG HÒA XÃ HỘI CHỦ NGHĨA VIỆT NAM", fontSubTitle);
            quocHieu.setAlignment(Element.ALIGN_CENTER);
            document.add(quocHieu);

            Paragraph tieuNgu = new Paragraph("Độc lập - Tự do - Hạnh phúc", fontSubTitle);
            tieuNgu.setAlignment(Element.ALIGN_CENTER);
            tieuNgu.setSpacingAfter(2f);
            document.add(tieuNgu);

            Paragraph decorLine = new Paragraph("-----------------***-----------------", fontLegal);
            decorLine.setAlignment(Element.ALIGN_CENTER);
            decorLine.setSpacingAfter(10f);
            document.add(decorLine);

            // ─── 2. REPORT HEADER (Tiêu đề chính, phụ đề và căn cứ tiêu chuẩn TCVN) ───
            Paragraph titlePara = new Paragraph("BẢNG KIỂM TRA ĐÁNH GIÁ NỘI BỘ VIETGAP", fontTitle);
            titlePara.setAlignment(Element.ALIGN_CENTER);
            titlePara.setSpacingAfter(2f);
            document.add(titlePara);

            Paragraph subTitlePara = new Paragraph("(Dùng để kiểm tra, đánh giá nội bộ theo mùa vụ canh tác rau màu / năm)", fontSubTitle);
            subTitlePara.setAlignment(Element.ALIGN_CENTER);
            subTitlePara.setSpacingAfter(4f);
            document.add(subTitlePara);

            Paragraph legalPara = new Paragraph(
                    "(Căn cứ Tiêu chuẩn Quốc gia TCVN 11892-1:2017 & Lộ trình cập nhật TCVN 11892-1:2026 - VietGAP Trồng trọt)",
                    fontLegal
            );
            legalPara.setAlignment(Element.ALIGN_CENTER);
            legalPara.setSpacingAfter(10f);
            document.add(legalPara);

            // ─── 3. METADATA SECTION (Bảng 2 cột hiển thị thông tin cơ sở, đợt đánh giá & phiên bản checklist) ───
            PdfPTable metaTable = new PdfPTable(2);
            metaTable.setWidthPercentage(100);
            metaTable.setWidths(new float[]{3.2f, 2.8f});
            metaTable.setSpacingAfter(10f);

            // Chuẩn bị giá trị hiển thị kèm giá trị mặc định thân thiện nếu DTO thiếu trường
            String farmInfo = run.seasonName() != null ? run.seasonName() : "Trang trại áp dụng quy chuẩn VietGAP";
            String blockInfo = run.blockName() != null && !run.blockName().isBlank() ? run.blockName() : "Toàn bộ khu vực sản xuất";
            String inspectorInfo = run.assignedToName() != null && !run.assignedToName().isBlank()
                    ? run.assignedToName()
                    : "Ban kiểm soát nội bộ";
            // Ưu tiên ngày hoàn thành đánh giá; nếu chưa có thì lấy ngày lên lịch hoặc ngày tạo đợt đánh giá
            String auditDate = run.completedAt() != null ? DATE_FMT.format(run.completedAt())
                    : (run.scheduledAt() != null ? DATE_FMT.format(run.scheduledAt())
                    : (run.createdAt() != null ? DATE_FMT.format(run.createdAt()) : "........................."));

            // Hiển thị phiên bản bộ tiêu chí checklist (mặc định "V1" nếu bản ghi cũ chưa lưu phiên bản)
            String checklistVersion = run.checklistVersion() != null && !run.checklistVersion().isBlank()
                    ? run.checklistVersion()
                    : "V1";

            // Đổ lần lượt 6 dòng thông tin metadata vào bảng 2 cột không viền
            addMetaLine(metaTable, "Thông tin về cơ sở / người sản xuất:", farmInfo, fontInfoBold, fontInfo);
            addMetaLine(metaTable, "Địa điểm / Lô sản xuất:", blockInfo, fontInfoBold, fontInfo);
            addMetaLine(metaTable, "Thông tin về Tổ kiểm tra:", inspectorInfo, fontInfoBold, fontInfo);
            addMetaLine(metaTable, "Ngày đánh giá:", auditDate, fontInfoBold, fontInfo);
            addMetaLine(metaTable, "Phiên bản bộ tiêu chí:", checklistVersion, fontInfoBold, fontInfo);
            addMetaLine(metaTable, "Mã đợt đánh giá:", run.runId() != null ? ("#" + run.runId()) : "-", fontInfoBold, fontInfo);

            document.add(metaTable);

            // ─── 4. CHECKLIST CRITERIA TABLE (Bảng OpenPDF 6 cột chuẩn biểu mẫu Bộ NN&PTNT) ───
            PdfPTable table = new PdfPTable(6);
            table.setWidthPercentage(100);
            // Tỷ lệ chiều rộng 6 cột: TT | Chỉ tiêu | Yêu cầu | Đạt | Không đạt | Diễn giải / Minh chứng
            table.setWidths(new float[]{0.5f, 4.9f, 0.9f, 0.8f, 0.9f, 2.8f});
            table.setHeaderRows(2); // Cố định 2 hàng tiêu đề để tự động lặp lại ở đầu mỗi trang mới

            // Thead Tầng 1: Gộp dòng (rowspan=2) cho các cột đơn và gộp 2 cột (colspan=2) cho nhóm "Kết quả đánh giá"
            table.addCell(createHeaderCell("TT", fontTh, 1, 2));
            table.addCell(createHeaderCell("Chỉ tiêu", fontTh, 1, 2));
            table.addCell(createHeaderCell("Yêu cầu", fontTh, 1, 2));
            table.addCell(createHeaderCell("Kết quả đánh giá", fontTh, 2, 1));
            table.addCell(createHeaderCell("Diễn giải / Minh chứng", fontTh, 1, 2));

            // Thead Tầng 2: Hai cột con nằm dưới "Kết quả đánh giá"
            table.addCell(createHeaderCell("Đạt", fontTh, 1, 1));
            table.addCell(createHeaderCell("Không đạt", fontTh, 1, 1));

            // Duyệt từng tiêu chí đánh giá và dựng các dòng dữ liệu vào bảng OpenPDF
            if (run.results() != null && !run.results().isEmpty()) {
                int index = 1;
                String currentCat = "";

                for (ChecklistResultItemRespDTO item : run.results()) {
                    // Khi chuyển sang nhóm danh mục mới, chèn một hàng tiêu đề phân nhóm trải dài cả 6 cột
                    String cat = item.category() != null ? item.category() : "TIÊU CHUẨN CHUNG";
                    if (!cat.equals(currentCat)) {
                        currentCat = cat;
                        PdfPCell catCell = new PdfPCell(new Phrase(formatCategoryTitle(currentCat), fontCatHeader));
                        catCell.setColspan(6);
                        catCell.setBackgroundColor(COLOR_CAT_BG);
                        catCell.setBorderColor(COLOR_BORDER);
                        catCell.setBorderWidth(1f);
                        catCell.setPadding(6f);
                        catCell.setHorizontalAlignment(Element.ALIGN_LEFT);
                        table.addCell(catCell);
                    }

                    // Cột 1: Số thứ tự (TT) tăng dần liên tục
                    PdfPCell cellIndex = new PdfPCell(new Phrase(String.valueOf(index++), fontTd));
                    cellIndex.setHorizontalAlignment(Element.ALIGN_CENTER);
                    cellIndex.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    cellIndex.setBorderColor(COLOR_BORDER);
                    cellIndex.setPadding(5f);
                    table.addCell(cellIndex);

                    // Cột 2: Chỉ tiêu kiểm tra (in thuần túy tên tiêu chí theo đúng biểu mẫu cơ quan quản lý)
                    String criteriaText = item.ruleName() != null ? item.ruleName() : "Tiêu chí kiểm định VietGAP";
                    PdfPCell cellCriteria = new PdfPCell(new Phrase(criteriaText, fontTd));
                    cellCriteria.setBorderColor(COLOR_BORDER);
                    cellCriteria.setPadding(5f);
                    cellCriteria.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    table.addCell(cellCriteria);

                    // Cột 3: Mức độ yêu cầu (Mức A: Bắt buộc tuân thủ 100%; Mức B: Khuyến khích, áp dụng cho VG-CS-03 & VG-AT-04)
                    String level = "A";
                    if (item.ruleCode() != null && (item.ruleCode().startsWith("VG-CS-03") || item.ruleCode().startsWith("VG-AT-04"))) {
                        level = "B";
                    }
                    PdfPCell cellLevel = new PdfPCell(new Phrase(level, fontTd));
                    cellLevel.setHorizontalAlignment(Element.ALIGN_CENTER);
                    cellLevel.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    cellLevel.setBorderColor(COLOR_BORDER);
                    cellLevel.setPadding(5f);
                    table.addCell(cellLevel);

                    // Cột 4 & 5: Đánh dấu "X" vào cột Đạt hoặc Không đạt kèm tô nền nhẹ để dễ nhận diện
                    boolean isPass = "pass".equalsIgnoreCase(item.resultStatus());
                    boolean isFail = "fail".equalsIgnoreCase(item.resultStatus());

                    PdfPCell cellPass = new PdfPCell(new Phrase(isPass ? "X" : "", fontTdBold));
                    cellPass.setHorizontalAlignment(Element.ALIGN_CENTER);
                    cellPass.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    cellPass.setBorderColor(COLOR_BORDER);
                    cellPass.setPadding(5f);
                    if (isPass) {
                        // Tô nền xanh lá rất nhạt khi tiêu chí đạt
                        cellPass.setBackgroundColor(new Color(240, 253, 244));
                    }
                    table.addCell(cellPass);

                    PdfPCell cellFail = new PdfPCell(new Phrase(isFail ? "X" : "", fontTdBold));
                    cellFail.setHorizontalAlignment(Element.ALIGN_CENTER);
                    cellFail.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    cellFail.setBorderColor(COLOR_BORDER);
                    cellFail.setPadding(5f);
                    if (isFail) {
                        // Tô nền đỏ rất nhạt khi tiêu chí không đạt
                        cellFail.setBackgroundColor(new Color(254, 242, 242));
                    }
                    table.addCell(cellFail);

                    // Cột 6: Diễn giải / Minh chứng (ghép ghi chú đánh giá, trạng thái có ảnh minh chứng và trường hợp Không áp dụng)
                    String notes = item.notes() != null && !item.notes().isBlank() ? item.notes() : "";
                    if (item.evidenceImageUrl() != null && !item.evidenceImageUrl().isBlank()) {
                        notes = notes.isBlank() ? "Có ảnh minh chứng đính kèm" : notes + " (Có ảnh minh chứng)";
                    }
                    if ("not_applicable".equalsIgnoreCase(item.resultStatus())) {
                        notes = notes.isBlank() ? "Không áp dụng" : "K.Áp dụng: " + notes;
                    }
                    PdfPCell cellNotes = new PdfPCell(new Phrase(notes, fontTd));
                    cellNotes.setBorderColor(COLOR_BORDER);
                    cellNotes.setPadding(5f);
                    cellNotes.setVerticalAlignment(Element.ALIGN_MIDDLE);
                    table.addCell(cellNotes);
                }
            }

            // Gắn bảng tiêu chí vào tài liệu và chèn khoảng trắng ngăn cách trước khung tổng hợp
            document.add(table);
            document.add(new Paragraph(" ", new Font(baseFont, 8)));

            // ─── 5. SUMMARY & CONCLUSION BOX (Khung tổng hợp số liệu và kết luận đạt chuẩn VietGAP) ───
            int total = run.totalItems() != null ? run.totalItems() : (run.results() != null ? run.results().size() : 0);
            int passed = run.passedItems() != null ? run.passedItems() : 0;
            int failed = run.failedItems() != null ? run.failedItems() : 0;
            Double pct = run.compliancePercent() != null ? run.compliancePercent() : 0.0;

            PdfPTable summaryBox = new PdfPTable(1);
            summaryBox.setWidthPercentage(100);
            PdfPCell sumCell = new PdfPCell();
            sumCell.setBackgroundColor(new Color(248, 250, 252));
            sumCell.setBorderColor(COLOR_BORDER);
            sumCell.setPadding(8f);

            // Ghép dòng thống kê số lượng tiêu chí Đạt / Không đạt / Tỷ lệ tuân thủ
            Paragraph sumPara = new Paragraph();
            sumPara.add(new Chunk("TỔNG HỢP KẾT QUẢ ĐÁNH GIÁ:\n", fontInfoBold));
            sumPara.add(new Chunk("• Tổng số tiêu chí đánh giá: " + total + " tiêu chí | ", fontInfo));
            sumPara.add(new Chunk("Đạt: " + passed + " tiêu chí | ", fontInfoBold));
            sumPara.add(new Chunk("Không đạt: " + failed + " tiêu chí | ", fontInfo));
            sumPara.add(new Chunk("Tỷ lệ tuân thủ đạt: " + Math.round(pct) + "%\n", fontInfoBold));

            // Đưa ra kết luận sơ bộ dựa trên ngưỡng tuân thủ (>= 97% và tối đa 1 tiêu chí chưa đạt)
            String conclusionText = pct >= 97.0 && failed <= 1
                    ? "• KẾT LUẬN: Cơ sở sản xuất ĐỦ ĐIỀU KIỆN ĐẠT CHUẨN VIETGAP theo quy định tại TCVN 11892-1:2017 & lộ trình TCVN 11892-1:2026 (Đạt tối thiểu 100% chỉ tiêu Mức A và >= 80% chỉ tiêu Mức B)."
                    : "• KẾT LUẬN: Cơ sở sản xuất cần tiếp tục khắc phục các tiêu chí Chưa đạt (" + failed + " tiêu chí) trước khi nộp hồ sơ đánh giá chứng nhận chính thức.";
            sumPara.add(new Chunk(conclusionText, fontInfoBold));

            sumCell.addElement(sumPara);
            summaryBox.addCell(sumCell);
            document.add(summaryBox);

            document.add(new Paragraph(" ", new Font(baseFont, 12)));

            // ─── 6. SIGNATURE SECTION (Khu vực ký xác nhận 2 cột: Đại diện cơ sở & Đại diện tổ kiểm tra) ───
            PdfPTable signTable = new PdfPTable(2);
            signTable.setWidthPercentage(100);
            signTable.setWidths(new float[]{1f, 1f});

            // Cột trái: Chữ ký đại diện cơ sở / người sản xuất
            PdfPCell signLeft = new PdfPCell();
            signLeft.setBorder(Rectangle.NO_BORDER);
            signLeft.setHorizontalAlignment(Element.ALIGN_CENTER);
            Paragraph pLeft = new Paragraph("ĐẠI DIỆN CƠ SỞ / NGƯỜI SẢN XUẤT\n(Ký và ghi rõ họ tên)\n\n\n\n\n\n...........................................................", fontInfoBold);
            pLeft.setAlignment(Element.ALIGN_CENTER);
            signLeft.addElement(pLeft);
            signTable.addCell(signLeft);

            // Cột phải: Chữ ký đại diện tổ kiểm tra đánh giá (tự động điền tên người được phân công nếu có)
            PdfPCell signRight = new PdfPCell();
            signRight.setBorder(Rectangle.NO_BORDER);
            signRight.setHorizontalAlignment(Element.ALIGN_CENTER);
            String auditorName = run.assignedToName() != null ? run.assignedToName() : "...........................................................";
            Paragraph pRight = new Paragraph("ĐẠI DIỆN TỔ KIỂM TRA ĐÁNH GIÁ\n(Ký và ghi rõ họ tên)\n\n\n\n\n\n" + auditorName, fontInfoBold);
            pRight.setAlignment(Element.ALIGN_CENTER);
            signRight.addElement(pRight);
            signTable.addCell(signRight);

            document.add(signTable);

            // Đóng tài liệu để hoàn tất ghi stream PDF và trả về mảng byte
            document.close();
            return out.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Lỗi khi tạo báo cáo PDF VietGAP: " + e.getMessage(), e);
        }
    }

    /**
     * Tạo một ô tiêu đề bảng (header cell) cho bảng OpenPDF với nền xám nhạt, căn giữa và hỗ trợ gộp ô.
     *
     * @param text    nội dung hiển thị trong ô tiêu đề
     * @param font    font chữ áp dụng
     * @param colspan số cột cần gộp ngang
     * @param rowspan số dòng cần gộp dọc
     * @return đối tượng {@link PdfPCell} đã cấu hình kiểu dáng tiêu đề
     */
    private PdfPCell createHeaderCell(String text, Font font, int colspan, int rowspan) {
        PdfPCell cell = new PdfPCell(new Phrase(text, font));
        cell.setBackgroundColor(COLOR_HEADER_BG);
        cell.setBorderColor(COLOR_BORDER);
        cell.setColspan(colspan);
        cell.setRowspan(rowspan);
        cell.setHorizontalAlignment(Element.ALIGN_CENTER);
        cell.setVerticalAlignment(Element.ALIGN_MIDDLE);
        cell.setPadding(6f);
        return cell;
    }

    /**
     * Thêm một ô thông tin dạng {@code Nhãn: Giá trị} không viền vào bảng metadata của báo cáo.
     *
     * @param table     bảng metadata đích
     * @param label     nhãn trường thông tin (in đậm)
     * @param value     giá trị tương ứng (in thường)
     * @param labelFont font chữ cho nhãn
     * @param valFont   font chữ cho giá trị
     */
    private void addMetaLine(PdfPTable table, String label, String value, Font labelFont, Font valFont) {
        PdfPCell cell = new PdfPCell();
        cell.setBorder(Rectangle.NO_BORDER);
        cell.setPadding(2f);
        Paragraph p = new Paragraph();
        p.add(new Chunk(label + " ", labelFont));
        p.add(new Chunk(value, valFont));
        cell.addElement(p);
        table.addCell(cell);
    }

    /**
     * Chuẩn hóa mã/tên nhóm danh mục tiêu chí thành tiêu đề mục đánh số La Mã (MỤC I → MỤC VII)
     * theo cấu trúc biểu mẫu đánh giá nội bộ VietGAP.
     *
     * @param cat mã hoặc tên nhóm danh mục từ kết quả checklist
     * @return tiêu đề nhóm danh mục đã định dạng chuẩn hiển thị trên PDF
     */
    private String formatCategoryTitle(String cat) {
        if (cat == null) return "MỤC: TIÊU CHUẨN CHUNG";
        // Ánh xạ các biến thể mã danh mục (tiếng Anh cũ/mới và tiếng Việt) sang tên mục chuẩn VietGAP
        return switch (cat.toUpperCase()) {
            case "RECORDS_AND_TRAINING", "HỒ SƠ & ĐÀO TẠO" -> "MỤC I: HỒ SƠ & ĐÀO TẠO TẬP HUẤN";
            case "INFRASTRUCTURE_EQUIPMENT", "FACILITIES_AND_EQUIPMENT", "CƠ SỞ VẬT CHẤT & THIẾT BỊ" -> "MỤC II: CƠ SỞ VẬT CHẤT & TRANG THIẾT BỊ";
            case "INPUTS_AND_TESTING", "INPUT_MATERIALS", "VẬT TƯ ĐẦU VÀO (ĐẤT, NƯỚC)" -> "MỤC III: ĐẤT TRỒNG, GIÁ THỂ & NGUỒN NƯỚC TƯỚI";
            case "FERTILIZER_PESTICIDE_MANAGEMENT", "FERTILIZERS_AND_PESTICIDES", "PHÂN BÓN & THUỐC BVTV" -> "MỤC IV: QUẢN LÝ PHÂN BÓN & THUỐC BVTV";
            case "HARVEST_STORAGE_TRANSPORT", "HARVESTING_AND_STORAGE", "THU HOẠCH & BẢO QUẢN" -> "MỤC V: THU HOẠCH & BẢO QUẢN NÔNG SẢN";
            case "TRACEABILITY_PRODUCT", "TRACEABILITY_AND_RECALL", "TRUY XUẤT NGUỒN GỐC" -> "MỤC VI: TRUY XUẤT NGUỒN GỐC & THU HỒI SẢN PHẨM";
            case "LABOR_SAFETY_ENVIRONMENT", "WORKER_HEALTH_AND_ENVIRONMENT", "AN TOÀN LAO ĐỘNG & MÔI TRƯỜNG" -> "MỤC VII: AN TOÀN LAO ĐỘNG & BẢO VỆ MÔI TRƯỜNG";
            default -> "MỤC: " + cat;
        };
    }
}
