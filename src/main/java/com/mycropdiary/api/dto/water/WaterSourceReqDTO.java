package com.mycropdiary.api.dto.water;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Yêu cầu tạo mới hoặc cập nhật nguồn nước trang trại (Water Source)")
public record WaterSourceReqDTO(
        @Schema(description = "Tên nguồn nước tưới", example = "Giếng khoan RO khu D")
        @NotBlank(message = "Tên nguồn nước không được để trống")
        @Size(max = 120, message = "Tên nguồn nước không vượt quá 120 ký tự")
        String sourceName,

        @Schema(description = "Loại nguồn nước", example = "Nước ngầm")
        @Size(max = 60, message = "Loại nguồn nước không vượt quá 60 ký tự")
        String sourceType,

        @Schema(description = "Mô tả vị trí / đặc điểm nguồn nước")
        String description,

        @Schema(description = "URL hình ảnh nguồn nước")
        String imageUrl
) {}
