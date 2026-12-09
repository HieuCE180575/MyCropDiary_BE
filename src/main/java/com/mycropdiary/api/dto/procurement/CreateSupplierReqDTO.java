package com.mycropdiary.api.dto.procurement;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Yêu cầu tạo mới nhà cung cấp (Create Supplier)")
public record CreateSupplierReqDTO(
        @Schema(description = "Tên nhà cung cấp", example = "Công ty Nông Dược Xanh Đà Lạt")
        @NotBlank(message = "Tên nhà cung cấp không được để trống")
        @Size(max = 160, message = "Tên nhà cung cấp tối đa 160 ký tự")
        String supplierName,

        @Schema(description = "Người liên hệ / Đại diện", example = "Nguyễn Phi Hùng")
        @NotBlank(message = "Tên người liên hệ không được để trống")
        @Size(max = 120, message = "Tên người liên hệ tối đa 120 ký tự")
        String contactName,

        @Schema(description = "Số điện thoại", example = "0988123456")
        @NotBlank(message = "Số điện thoại nhà cung cấp không được để trống")
        @Size(max = 30, message = "Số điện thoại tối đa 30 ký tự")
        String phone,

        @Schema(description = "Địa chỉ email", example = "contact@nongduocxanh.vn")
        String email,

        @Schema(description = "Địa chỉ trụ sở / kho hàng", example = "KCN Lộc Phát, TP. Bảo Lộc, Lâm Đồng")
        @NotBlank(message = "Địa chỉ nhà cung cấp không được để trống")
        String address,

        @Schema(description = "Ghi chú & đánh giá uy tín VietGAP", example = "Nhà cung ứng phân bón hòa tan và vật tư nhà màng đạt chuẩn")
        String notes
) {
}

