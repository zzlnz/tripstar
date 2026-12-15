package com.zkry.poi.dto;

import com.zkry.poi.domain.PoiSkuEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;

public final class PoiDtos {

    private PoiDtos() {
    }

    @Data
    public static class PoiSearchQuery {
        private String city;
        private String category;
        private String keyword;
        private Boolean indoorOnly;
        private BigDecimal maxPrice;
        private Boolean includeDisabled = false;
        private int pageNum = 1;
        private int pageSize = 12;
    }

    @Data
    public static class PoiSummaryVO {
        private Long id;
        private String amapPoiId;
        private String city;
        private String name;
        private String category;
        private String address;
        private BigDecimal longitude;
        private BigDecimal latitude;
        private BigDecimal rating;
        private String openTime;
        private Integer isIndoor;
        private Integer suggestedDuration;
        private BigDecimal refPrice;
        private String tags;
        private String imageUrl;
        private String description;
        private String subCategory;
        private String vibeTags;
        private String audienceTags;
        private String bestTimeSlots;
        private String highlights;
        private String avoidTips;
        private BigDecimal popularityScore;
        private Integer feedbackAccept;
        private Integer feedbackReject;
        private String sourceType;
        private LocalDateTime verifiedAt;
        private LocalDateTime expireAt;
        private Integer status;
        private BigDecimal minPrice;
        private Integer totalAvailableStock;
        private Integer skuCount;
        private LocalDateTime updateTime;
    }

    @Data
    public static class PoiDetailVO {
        private Long id;
        private String amapPoiId;
        private String city;
        private String name;
        private String category;
        private String address;
        private BigDecimal longitude;
        private BigDecimal latitude;
        private BigDecimal rating;
        private String openTime;
        private Integer isIndoor;
        private Integer suggestedDuration;
        private BigDecimal refPrice;
        private String tags;
        private String imageUrl;
        private String description;
        private Integer status;
        private List<PoiSkuEntity> skus;
    }

    @Data
    public static class PoiSaveRequest {
        private String amapPoiId;
        private String city;
        private String name;
        private String category;
        private String address;
        private BigDecimal longitude;
        private BigDecimal latitude;
        private BigDecimal rating;
        private String openTime;
        private Integer isIndoor;
        private Integer suggestedDuration;
        private BigDecimal refPrice;
        private String tags;
        private String imageUrl;
        private String description;
        private Integer status;
        /**
         * 新增 POI 时可选同时创建一个默认门票/房型 SKU。
         */
        private String defaultSkuName;
        private BigDecimal defaultSkuPrice;
        private Integer defaultSkuStock;
    }

    @Data
    public static class PoiSkuSaveRequest {
        private String skuName;
        private String skuType;
        private BigDecimal price;
        private Integer totalStock;
        private Integer availableStock;
        private Integer status;
    }

    public record AmapSyncRequest(String city, Integer limitPerCategory) {
    }

    public record AmapSyncResult(
        String city,
        int fetchedCount,
        int insertedCount,
        int skippedCount,
        int createdSkuCount
    ) {
    }

    /** 活水知识库幂等写入 DTO（供联网发现、城市孵化器与用户攻略导入共用）。 */
    public record KnowledgePoiUpsert(
        String amapPoiId,
        String city,
        String name,
        String category,
        String subCategory,
        String address,
        BigDecimal longitude,
        BigDecimal latitude,
        BigDecimal rating,
        String openTime,
        Integer isIndoor,
        Integer suggestedDuration,
        BigDecimal refPrice,
        String tags,
        String imageUrl,
        String description,
        String vibeTags,
        String audienceTags,
        String bestTimeSlots,
        String highlights,
        String avoidTips,
        BigDecimal popularityScore,
        String sourceType
    ) {
    }

    @Data
    public static class CityStatVO {
        private String city;
        private Integer poiCount;
        private Integer attractionCount;
        private Integer hotelCount;
        private Integer restaurantCount;
    }
}
