package com.mycropdiary.api.service.admin.impl;

import com.mycropdiary.api.dto.admin.AccountStatsRespDTO;
import com.mycropdiary.api.dto.admin.RegistrationStatsRespDTO;
import com.mycropdiary.api.dto.admin.FarmStatsRespDTO;
import com.mycropdiary.api.dto.admin.SeasonStatsRespDTO;
import com.mycropdiary.api.dto.admin.AIFeedbackStatsRespDTO;
import com.mycropdiary.api.dto.admin.*;
import com.mycropdiary.api.mapper.AdminStatisticsMapper;
import com.mycropdiary.api.repository.AIFeedbackRepository;
import com.mycropdiary.api.repository.FarmMemberRepository;
import com.mycropdiary.api.repository.FarmRepository;
import com.mycropdiary.api.repository.UserRepository;
import com.mycropdiary.api.repository.cultivation.CropSeasonRepository;
import com.mycropdiary.api.repository.farmregistration.FarmRegistrationRepository;
import com.mycropdiary.api.service.admin.AdminStatisticsService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Triển khai dịch vụ thống kê tổng quan toàn hệ thống dành cho quản trị viên (Admin).
 * <p>
 * Lớp này chạy trong ngữ cảnh giao dịch chỉ đọc ({@code readOnly = true}) nhằm tối ưu hiệu năng
 * truy vấn khi tổng hợp các nhóm chỉ số: tài khoản người dùng, đơn đăng ký trang trại,
 * trang trại, mùa vụ canh tác và phản hồi/đánh giá tính năng AI.
 */
@Service
@Transactional(readOnly = true)
public class AdminStatisticsServiceImpl implements AdminStatisticsService {

    /** Repository truy vấn số liệu người dùng theo trạng thái tài khoản và vai trò hệ thống. */
    private final UserRepository userRepository;

    /** Repository quản lý thành viên trang trại (được tiêm để sẵn sàng mở rộng thống kê thành viên). */
    private final FarmMemberRepository farmMemberRepository;

    /** Repository truy vấn thống kê đơn đăng ký tạo/cập nhật trang trại. */
    private final FarmRegistrationRepository farmRegistrationRepository;

    /** Repository truy vấn số liệu trang trại trong hệ thống. */
    private final FarmRepository farmRepository;

    /** Repository truy vấn số liệu mùa vụ canh tác theo trạng thái. */
    private final CropSeasonRepository cropSeasonRepository;

    /** Repository truy vấn số liệu phản hồi AI và điểm đánh giá trung bình. */
    private final AIFeedbackRepository aiFeedbackRepository;

    /** Mapper tổng hợp các DTO thống kê thành phần thành DTO phản hồi hoàn chỉnh. */
    private final AdminStatisticsMapper adminStatisticsMapper = new AdminStatisticsMapper();

    /**
     * Khởi tạo {@code AdminStatisticsServiceImpl} với đầy đủ các repository cần thiết cho việc thống kê.
     *
     * @param userRepository             repository quản lý người dùng
     * @param farmMemberRepository       repository quản lý thành viên trang trại
     * @param farmRegistrationRepository repository quản lý đơn đăng ký trang trại
     * @param farmRepository             repository quản lý trang trại
     * @param cropSeasonRepository       repository quản lý mùa vụ
     * @param aiFeedbackRepository       repository quản lý phản hồi AI
     */
    public AdminStatisticsServiceImpl(
            UserRepository userRepository,
            FarmMemberRepository farmMemberRepository,
            FarmRegistrationRepository farmRegistrationRepository,
            FarmRepository farmRepository,
            CropSeasonRepository cropSeasonRepository,
            AIFeedbackRepository aiFeedbackRepository) {
        this.userRepository = userRepository;
        this.farmMemberRepository = farmMemberRepository;
        this.farmRegistrationRepository = farmRegistrationRepository;
        this.farmRepository = farmRepository;
        this.cropSeasonRepository = cropSeasonRepository;
        this.aiFeedbackRepository = aiFeedbackRepository;
    }

    /**
     * Tổng hợp toàn bộ số liệu thống kê hệ thống cho màn hình Dashboard của Admin.
     * <p>
     * Bao gồm 5 nhóm chỉ số tương ứng các Use Case từ UC-45.1 đến UC-45.5:
     * tài khoản, đơn đăng ký trang trại, trang trại, mùa vụ và phản hồi AI.
     *
     * @return {@link AdminStatisticsRespDTO} chứa toàn bộ số liệu thống kê đã tổng hợp
     */
    @Override
    public AdminStatisticsRespDTO getSystemStatistics() {
        // 1. Thống kê tài khoản người dùng (UC-45.1)
        // Đếm tổng số tài khoản hiện có trong hệ thống
        long totalUsers = userRepository.count();
        // Đếm số tài khoản đang hoạt động (ACTIVE) và đang bị khóa (LOCKED), không phân biệt hoa thường
        long activeUsers = userRepository.countByAccountStatusIgnoreCase("ACTIVE");
        long lockedUsers = userRepository.countByAccountStatusIgnoreCase("LOCKED");
        // Đếm số tài khoản theo vai trò nghiệp vụ chính: chủ trang trại (OWNER) và nhân viên (STAFF)
        long ownerCount = userRepository.countBySystemRoleIgnoreCase("OWNER");
        long staffCount = userRepository.countBySystemRoleIgnoreCase("STAFF");

        // Đóng gói nhóm chỉ số tài khoản vào DTO con
        var accountStats = new AccountStatsRespDTO(
                totalUsers, activeUsers, lockedUsers, ownerCount, staffCount
        );

        // 2. Thống kê đơn đăng ký trang trại (UC-45.2)
        // Đếm tổng số đơn và phân tách theo từng trạng thái xét duyệt: chờ duyệt, đã duyệt, bị từ chối
        long totalReg = farmRegistrationRepository.count();
        long pendingReg = farmRegistrationRepository.countByRegistrationStatusIgnoreCase("PENDING");
        long approvedReg = farmRegistrationRepository.countByRegistrationStatusIgnoreCase("APPROVED");
        long rejectedReg = farmRegistrationRepository.countByRegistrationStatusIgnoreCase("REJECTED");

        // Đóng gói nhóm chỉ số đơn đăng ký trang trại
        var regStats = new RegistrationStatsRespDTO(
                totalReg, pendingReg, approvedReg, rejectedReg
        );

        // 3. Thống kê trang trại (UC-45.3)
        // Đếm tổng số trang trại đã được tạo trong hệ thống
        long totalFarms = farmRepository.count();
        // Lọc số trang trại đang hoạt động: coi trạng thái null hoặc "ACTIVE" (không phân biệt hoa thường) là đang hoạt động
        long activeFarms = farmRepository.findAll().stream()
                .filter(f -> f.getFarmStatus() == null || f.getFarmStatus().equalsIgnoreCase("ACTIVE"))
                .count();

        // Đóng gói nhóm chỉ số trang trại
        var farmStats = new FarmStatsRespDTO(
                totalFarms, activeFarms
        );

        // 4. Thống kê mùa vụ canh tác (UC-45.4)
        // Đếm tổng số mùa vụ trên toàn hệ thống
        long totalSeasons = cropSeasonRepository.count();
        // Mùa vụ đang diễn ra bao gồm cả hai trạng thái "ACTIVE" và "IN_PROGRESS" để bao phủ dữ liệu cũ/mới
        long activeSeasons = cropSeasonRepository.countBySeasonStatusIgnoreCase("ACTIVE")
                + cropSeasonRepository.countBySeasonStatusIgnoreCase("IN_PROGRESS");
        // Đếm số mùa vụ đã hoàn thành (COMPLETED)
        long completedSeasons = cropSeasonRepository.countBySeasonStatusIgnoreCase("COMPLETED");

        // Đóng gói nhóm chỉ số mùa vụ
        var seasonStats = new SeasonStatsRespDTO(
                totalSeasons, activeSeasons, completedSeasons
        );

        // 5. Thống kê phản hồi và đánh giá AI (UC-45.5)
        // Đếm tổng số phản hồi người dùng gửi về tính năng AI
        long totalFeedbacks = aiFeedbackRepository.count();
        // Phản hồi chưa được xử lý (open) là các phản hồi chưa có bất kỳ câu trả lời nào
        long openFeedbacks = aiFeedbackRepository.countByRepliesIsEmpty();
        // Phản hồi đã được xử lý (resolved) là các phản hồi đã có ít nhất một câu trả lời từ Admin
        long resolvedFeedbacks = aiFeedbackRepository.countByRepliesIsNotEmpty();
        // Lấy điểm đánh giá trung bình từ DB; làm tròn 1 chữ số thập phân, mặc định 5.0 nếu chưa có đánh giá nào
        Double avgRating = aiFeedbackRepository.getAverageRating();
        double ratingVal = avgRating != null ? Math.round(avgRating * 10.0) / 10.0 : 5.0;

        // Đóng gói nhóm chỉ số phản hồi AI
        var aiFeedbackStats = new AIFeedbackStatsRespDTO(
                totalFeedbacks, openFeedbacks, resolvedFeedbacks, ratingVal
        );

        // Chuyển đổi và gộp cả 5 nhóm chỉ số thành đối tượng phản hồi cuối cùng
        return adminStatisticsMapper.toResponse(accountStats, regStats, farmStats, seasonStats, aiFeedbackStats);
    }
}

