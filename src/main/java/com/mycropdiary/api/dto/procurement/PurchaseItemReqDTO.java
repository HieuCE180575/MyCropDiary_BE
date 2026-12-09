package com.mycropdiary.api.dto.procurement;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

@Schema(description = "Mặt hàng vật tư trong phiếu mua (Purchase Item)")
public record PurchaseItemReqDTO(
        @Schema(description = "ID của vật tư (bắt buộc nếu không nhập materialName)", example = "1")
        Integer materialId,

        @Schema(description = "Tên vật tư mới (dùng khi nhập trực tiếp vật tư chưa có trong danh mục)", example = "Phân bón NPK 16-16-8")
        @Size(max = 160, message = "Tên vật tư tối đa 160 ký tự")
        String materialName,

        @Schema(description = "Số lượng mua", example = "300.0")
        @NotNull(message = "Số lượng không được để trống")
        @DecimalMin(value = "0.001", message = "Số lượng phải lớn hơn 0")
        BigDecimal quantity,

        @Schema(description = "Đơn giá (VNĐ)", example = "35000.00")
        @NotNull(message = "Đơn giá không được để trống")
        @DecimalMin(value = "0.00", message = "Đơn giá không được âm")
        BigDecimal unitCost,

        @Schema(description = "ID kho lưu trữ", example = "1")
        @NotNull(message = "Vui lòng chọn kho nhập hàng cho vật tư")
        Integer warehouseId
) {
    public PurchaseItemReqDTO(Integer materialId, BigDecimal quantity, BigDecimal unitCost, Integer warehouseId) {
        this(materialId, null, quantity, unitCost, warehouseId);
    }
}

