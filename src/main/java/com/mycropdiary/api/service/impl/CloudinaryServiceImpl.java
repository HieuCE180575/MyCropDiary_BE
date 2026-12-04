package com.mycropdiary.api.service.impl;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import com.mycropdiary.api.dto.file.FileUploadRespDTO;
import com.mycropdiary.api.exception.BadRequestException;
import com.mycropdiary.api.service.CloudinaryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Lớp cài đặt nghiệp vụ tải lên và xóa tập tin (hình ảnh, tài liệu minh chứng) sử dụng dịch vụ Cloudinary.
 * <p>
 * Luồng hoạt động tổng thể:
 * <ol>
 *   <li>Kiểm tra hợp lệ tập tin đầu vào: dung lượng tối đa 15 MB, phần mở rộng cho phép và chữ ký nhị phân (magic bytes)
 *       nhằm ngăn chặn tải lên mã thực thi, HTML/script ngụy trang hoặc tập tin sai định dạng.</li>
 *   <li>Tải tập tin lên Cloudinary với chế độ {@code resource_type = auto} và quyền truy cập công khai.</li>
 *   <li>Cơ chế dự phòng (fallback): nếu kết nối/tải lên Cloudinary gặp lỗi, tự động lưu tập tin vào thư mục cục bộ
 *       ({@code uploadDir}) với tiền tố {@code local_} để không làm gián đoạn nghiệp vụ.</li>
 *   <li>Hỗ trợ xóa tập tin trên cả Cloudinary lẫn thư mục cục bộ dựa theo định dạng của {@code publicId}.</li>
 * </ol>
 */
@Service
public class CloudinaryServiceImpl implements CloudinaryService {

    /** Logger ghi nhận kết quả tải lên, fallback lưu cục bộ và lỗi khi xóa tập tin. */
    private static final Logger log = LoggerFactory.getLogger(CloudinaryServiceImpl.class);

    /** Dung lượng tối đa cho phép đối với mỗi tập tin tải lên (15 MB tính theo byte). */
    private static final long MAX_FILE_SIZE = 15 * 1024 * 1024; // 15 MB

    /** Danh sách trắng (whitelist) các phần mở rộng hình ảnh và tài liệu được phép tải lên. */
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg",
            "pdf", "doc", "docx", "xls", "xlsx"
    );

    /** Client SDK chính thức của Cloudinary để thực hiện upload và destroy tài nguyên. */
    private final Cloudinary cloudinary;

    /** Đường dẫn thư mục lưu trữ cục bộ dùng khi Cloudinary gặp sự cố (mặc định {@code uploads/}). */
    @Value("${file.upload-dir:uploads/}")
    private String uploadDir;

    /**
     * Khởi tạo {@code CloudinaryServiceImpl} với bean {@link Cloudinary} đã cấu hình sẵn.
     *
     * @param cloudinary đối tượng client kết nối dịch vụ Cloudinary
     */
    public CloudinaryServiceImpl(Cloudinary cloudinary) {
        this.cloudinary = cloudinary;
    }

    /**
     * Tải lên một tập tin đơn lẻ lên Cloudinary (hoặc lưu cục bộ nếu Cloudinary lỗi).
     *
     * @param file   tập tin multipart nhận từ client
     * @param folder thư mục đích trên Cloudinary; nếu rỗng sẽ mặc định là {@code mycropdiary/evidence}
     * @return {@link FileUploadRespDTO} chứa URL truy cập, {@code publicId}, tên gốc, loại tài nguyên, định dạng và kích thước
     * @throws BadRequestException nếu tập tin không hợp lệ (rỗng, quá dung lượng, sai định dạng, nghi ngờ mã độc)
     *                             hoặc lưu cục bộ dự phòng cũng thất bại
     */
    @Override
    public FileUploadRespDTO uploadFile(MultipartFile file, String folder) {
        // Kiểm tra dung lượng, phần mở rộng và chữ ký nhị phân (magic bytes) trước khi gửi ra ngoài
        validateFile(file);

        // Xác định thư mục lưu trữ trên Cloudinary và chuẩn hóa tên file gốc
        String targetFolder = (folder != null && !folder.isBlank()) ? folder.trim() : "mycropdiary/evidence";
        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "file";

        try {
            // Cấu hình tham số upload: tự động nhận diện loại file (ảnh/raw/video), giữ tên gốc kèm hậu tố duy nhất
            Map<String, Object> params = new HashMap<>();
            params.put("folder", targetFolder);
            params.put("resource_type", "auto");
            params.put("use_filename", true);
            params.put("unique_filename", true);
            params.put("access_mode", "public");
            params.put("type", "upload");

            // Gọi API Cloudinary tải nội dung byte của tập tin lên đám mây
            Map<?, ?> uploadResult = cloudinary.uploader().upload(file.getBytes(), params);

            // Trích xuất siêu dữ liệu trả về từ Cloudinary
            String secureUrl = (String) uploadResult.get("secure_url");
            String publicId = (String) uploadResult.get("public_id");
            String resourceType = (String) uploadResult.get("resource_type");
            String format = (String) uploadResult.get("format");
            Number bytesNum = (Number) uploadResult.get("bytes");
            Long bytes = bytesNum != null ? bytesNum.longValue() : file.getSize();

            log.info("File uploaded successfully to Cloudinary: publicId={}, url={}", publicId, secureUrl);
            return new FileUploadRespDTO(secureUrl, publicId, originalFilename, resourceType, format, bytes);

        } catch (Exception ex) {
            // Nếu Cloudinary gặp sự cố (mạng, quota, cấu hình...), chuyển sang lưu cục bộ để đảm bảo tính sẵn sàng
            log.warn("Cloudinary upload failed ({}), falling back to local file storage...", ex.getMessage());
            return saveLocally(file, originalFilename);
        }
    }

    /**
     * Tải lên đồng thời nhiều tập tin vào cùng một thư mục đích.
     * <p>
     * Các phần tử {@code null} hoặc rỗng trong danh sách sẽ được bỏ qua;
     * các tập tin hợp lệ được xử lý tuần tự qua {@link #uploadFile(MultipartFile, String)}.
     *
     * @param files  danh sách tập tin cần tải lên
     * @param folder thư mục đích trên Cloudinary
     * @return danh sách {@link FileUploadRespDTO} tương ứng với các tập tin đã tải lên thành công
     * @throws BadRequestException nếu danh sách tập tin đầu vào bị {@code null}, rỗng hoặc có tập tin vi phạm quy tắc kiểm tra
     */
    @Override
    public List<FileUploadRespDTO> uploadFiles(List<MultipartFile> files, String folder) {
        // Kiểm tra danh sách đầu vào không được rỗng
        if (files == null || files.isEmpty()) {
            throw new BadRequestException("Danh sách tập tin tải lên không được để trống.");
        }
        List<FileUploadRespDTO> results = new ArrayList<>();
        // Lần lượt tải lên từng tập tin không rỗng và gom kết quả trả về
        for (MultipartFile file : files) {
            if (file != null && !file.isEmpty()) {
                results.add(uploadFile(file, folder));
            }
        }
        return results;
    }

    /**
     * Xóa một tập tin đã tải lên dựa trên {@code publicId}.
     * <p>
     * Nếu {@code publicId} bắt đầu bằng {@code local_}, hệ thống sẽ xóa tập tin trên ổ đĩa cục bộ;
     * ngược lại sẽ gọi API {@code destroy} của Cloudinary.
     *
     * @param publicId mã định danh tập tin được trả về lúc upload
     * @return {@code true} nếu xóa thành công, {@code false} nếu {@code publicId} rỗng hoặc xóa thất bại
     */
    @Override
    public boolean deleteFile(String publicId) {
        // Bỏ qua ngay nếu mã định danh không hợp lệ
        if (publicId == null || publicId.isBlank()) {
            return false;
        }
        try {
            // Phân nhánh xóa cục bộ đối với tập tin từng được lưu fallback
            if (publicId.startsWith("local_")) {
                String filename = publicId.substring("local_".length());
                Path path = Paths.get(uploadDir).resolve(filename);
                return Files.deleteIfExists(path);
            }
            // Gọi Cloudinary API xóa tài nguyên trên đám mây và kiểm tra phản hồi "ok"
            Map<?, ?> result = cloudinary.uploader().destroy(publicId, ObjectUtils.emptyMap());
            return "ok".equalsIgnoreCase((String) result.get("result"));
        } catch (Exception ex) {
            log.error("Failed to delete file with publicId {}: {}", publicId, ex.getMessage());
            return false;
        }
    }

    /**
     * Kiểm tra toàn diện tính hợp lệ và an toàn của tập tin trước khi tải lên.
     * <p>
     * Gồm 4 lớp kiểm tra: không rỗng, kích thước ≤ 15 MB, phần mở rộng nằm trong whitelist,
     * và đối chiếu chữ ký nhị phân (magic bytes) của nội dung tập tin.
     *
     * @param file tập tin multipart cần kiểm tra
     * @throws BadRequestException nếu tập tin không đạt bất kỳ tiêu chuẩn kiểm tra nào
     */
    private void validateFile(MultipartFile file) {
        // 1. Kiểm tra tập tin có tồn tại và có dữ liệu hay không
        if (file == null || file.isEmpty()) {
            throw new BadRequestException("Vui lòng chọn một tập tin hợp lệ để tải lên.");
        }

        // 2. Giới hạn dung lượng tối đa 15 MB để tránh tràn bộ nhớ và tốn băng thông
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new BadRequestException("Dung lượng tập tin vượt quá giới hạn 15MB.");
        }

        // 3. Kiểm tra tên tập tin gốc không được rỗng
        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new BadRequestException("Tên tập tin không hợp lệ.");
        }

        // 4. Kiểm tra phần mở rộng phải nằm trong danh sách trắng ALLOWED_EXTENSIONS
        String extension = getFileExtension(originalFilename).toLowerCase();
        if (extension.isEmpty() || !ALLOWED_EXTENSIONS.contains(extension)) {
            throw new BadRequestException("Định dạng tập tin (." + extension + ") không được hỗ trợ. Vui lòng chỉ tải lên hình ảnh (JPG, PNG, WEBP) hoặc tài liệu (PDF, DOCX).");
        }

        // 5. Đọc mảng byte để kiểm tra chữ ký nhị phân (magic bytes), chống giả mạo đuôi file
        try {
            validateFileMagicBytes(extension, file.getBytes());
        } catch (IOException e) {
            throw new BadRequestException("Không thể đọc nội dung nhị phân của tập tin.");
        }
    }

    /**
     * Kiểm tra các byte đầu tiên (magic bytes) của tập tin để phòng chống tấn công tải lên tập tin độc hại.
     * <p>
     * Cụ thể:
     * <ul>
     *   <li>Chặn tập tin thực thi nhị phân: Windows PE/EXE ({@code MZ}), Linux ELF ({@code 0x7F E L F}),
     *       script Shebang ({@code #!}), macOS Mach-O.</li>
     *   <li>Chặn nội dung HTML/Script ngụy trang thành ảnh hoặc tài liệu để chống XSS.</li>
     *   <li>Chặn tập tin ZIP hoặc PDF bị đổi đuôi giả mạo thành định dạng khác.</li>
     * </ul>
     *
     * @param extension phần mở rộng đã chuẩn hóa chữ thường của tập tin
     * @param bytes     mảng byte nội dung của tập tin
     * @throws BadRequestException nếu phát hiện chữ ký độc hại hoặc không khớp với phần mở rộng
     */
    private void validateFileMagicBytes(String extension, byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            return;
        }
        // Chặn mã thực thi Windows PE/EXE (MZ), Linux ELF, macOS Mach-O và script Shebang (#!) bất kể phần mở rộng
        boolean isPeExe = bytes[0] == 'M' && bytes[1] == 'Z';
        boolean isElf = bytes.length >= 4 && bytes[0] == 0x7F && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F';
        boolean isShebang = bytes[0] == '#' && bytes[1] == '!';
        boolean isMachO = bytes.length >= 4 && (
                (bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xED && bytes[2] == (byte) 0xFA && (bytes[3] == (byte) 0xCE || bytes[3] == (byte) 0xCF)) ||
                (bytes[0] == (byte) 0xCF && bytes[1] == (byte) 0xFA && bytes[2] == (byte) 0xED && bytes[3] == (byte) 0xFE) ||
                (bytes[0] == (byte) 0xCA && bytes[1] == (byte) 0xFE && bytes[2] == (byte) 0xBA && bytes[3] == (byte) 0xBE)
        );
        if (isPeExe || isElf || isShebang || isMachO) {
            throw new BadRequestException("Nội dung tập tin (." + extension + ") chứa mã thực thi nhị phân không hợp lệ.");
        }

        // Chặn nội dung HTML hoặc thẻ <script> ngụy trang thành ảnh/tài liệu (phòng ngừa Stored XSS)
        String head = new String(bytes, 0, Math.min(bytes.length, 64), java.nio.charset.StandardCharsets.UTF_8).trim().toLowerCase();
        if (head.startsWith("<script") || head.startsWith("<!doctype html") || head.startsWith("<html")) {
            throw new BadRequestException("Nội dung tập tin (." + extension + ") không hợp lệ (ngụy trang HTML/Script).");
        }

        // Chặn các định dạng container bị đổi đuôi giả mạo (ví dụ: file ZIP/DOCX đổi thành ảnh, hoặc PDF đổi thành ảnh)
        boolean isZip = bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 0x03 && bytes[3] == 0x04;
        boolean isPdf = bytes.length >= 4 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F';
        // Chỉ cho phép chữ ký ZIP (PK\x03\x04) với các định dạng Office dạng nén hợp lệ là docx và xlsx
        if (isZip && !Set.of("docx", "xlsx").contains(extension)) {
            throw new BadRequestException("Nội dung nhị phân ZIP không khớp với phần mở rộng ." + extension);
        }
        // Chỉ cho phép chữ ký %PDF với phần mở rộng .pdf
        if (isPdf && !"pdf".equals(extension)) {
            throw new BadRequestException("Nội dung nhị phân PDF không khớp với phần mở rộng ." + extension);
        }
    }

    /**
     * Trích xuất phần mở rộng (extension) từ tên tập tin.
     *
     * @param filename tên tập tin gốc (ví dụ: {@code "anh_vuon.png"})
     * @return phần mở rộng không bao gồm dấu chấm (ví dụ: {@code "png"}), hoặc chuỗi rỗng nếu không có
     */
    private String getFileExtension(String filename) {
        int lastDotIndex = filename.lastIndexOf('.');
        // Đảm bảo dấu chấm không nằm ở đầu (file ẩn) và không nằm ở ký tự cuối cùng
        if (lastDotIndex > 0 && lastDotIndex < filename.length() - 1) {
            return filename.substring(lastDotIndex + 1);
        }
        return "";
    }

    /**
     * Lưu tập tin vào hệ thống tệp cục bộ như phương án dự phòng khi Cloudinary không khả dụng.
     * <p>
     * Tên tập tin được làm sạch ký tự đặc biệt và gắn thêm UUID ở đầu để tránh trùng lặp hoặc Path Traversal.
     *
     * @param file             tập tin multipart cần lưu
     * @param originalFilename tên tập tin gốc từ client
     * @return {@link FileUploadRespDTO} với đường dẫn nội bộ {@code /files/...} và {@code publicId} bắt đầu bằng {@code local_}
     * @throws BadRequestException nếu quá trình ghi tập tin ra đĩa gặp lỗi I/O
     */
    private FileUploadRespDTO saveLocally(MultipartFile file, String originalFilename) {
        try {
            // Tạo thư mục lưu trữ cục bộ nếu chưa tồn tại
            Path uploadPath = Paths.get(uploadDir);
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }

            // Làm sạch tên file (thay mọi ký tự lạ bằng '_') và thêm UUID để đảm bảo duy nhất, chống ghi đè
            String sanitized = originalFilename.replaceAll("[^a-zA-Z0-9._-]", "_");
            String uniqueFilename = UUID.randomUUID().toString() + "_" + sanitized;
            Path filePath = uploadPath.resolve(uniqueFilename);

            // Ghi luồng dữ liệu tập tin xuống ổ đĩa cục bộ
            Files.copy(file.getInputStream(), filePath, StandardCopyOption.REPLACE_EXISTING);

            String localUrl = "/files/" + uniqueFilename;
            String format = getFileExtension(originalFilename);

            log.info("Saved file locally at: {}", filePath.toAbsolutePath());
            // Gắn tiền tố "local_" cho publicId để deleteFile() nhận biết tập tin này nằm ở ổ đĩa cục bộ
            return new FileUploadRespDTO(
                    localUrl,
                    "local_" + uniqueFilename,
                    originalFilename,
                    format.equalsIgnoreCase("pdf") ? "raw" : "image",
                    format,
                    file.getSize()
            );
        } catch (IOException ioException) {
            log.error("Error saving file locally: {}", ioException.getMessage(), ioException);
            throw new BadRequestException("Không thể lưu tập tin: " + ioException.getMessage());
        }
    }
}
