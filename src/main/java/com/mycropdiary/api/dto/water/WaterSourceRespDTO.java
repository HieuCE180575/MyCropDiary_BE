package com.mycropdiary.api.dto.water;

import com.mycropdiary.api.entity.WaterSource;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

@Schema(description = "Thông tin nguồn nước trang trại (Water Source)")
public record WaterSourceRespDTO(
        Integer waterSourceId,
        Integer farmId,
        String sourceName,
        String sourceType,
        String description,
        String imageUrl,
        long assessmentCount,
        Instant createdAt
) {
    public static WaterSourceRespDTO fromEntity(WaterSource entity, long assessmentCount) {
        return new WaterSourceRespDTO(
                entity.getId(),
                entity.getFarm() != null ? entity.getFarm().getId() : null,
                entity.getSourceName(),
                entity.getSourceType(),
                entity.getDescription(),
                entity.getImageUrl(),
                assessmentCount,
                entity.getCreatedAt()
        );
    }
}
