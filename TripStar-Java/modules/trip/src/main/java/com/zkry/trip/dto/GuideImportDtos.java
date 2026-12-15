package com.zkry.trip.dto;

import java.util.List;

/**
 * 攻略文本一键提取与高德坐标校准 DTO（类圆周旅迹「粘贴攻略提取地点」能力）。
 */
public final class GuideImportDtos {

    private GuideImportDtos() {
    }

    public record GuideImportRequest(
        String cityHint,
        String rawText
    ) {
    }

    public record ExtractedPlaceVO(
        String city,
        String rawName,
        String name,
        String category,
        String address,
        Double longitude,
        Double latitude,
        Double rating,
        Integer refPrice,
        String openTime,
        String imageUrl,
        Long localPoiId,
        String amapId,
        String tags,
        boolean verified,
        String priceType,
        String priceNote,
        String officialChannel,
        String verifiedAt
    ) {
        /** 兼容旧 15 参数构造。 */
        public ExtractedPlaceVO(
            String city,
            String rawName,
            String name,
            String category,
            String address,
            Double longitude,
            Double latitude,
            Double rating,
            Integer refPrice,
            String openTime,
            String imageUrl,
            Long localPoiId,
            String amapId,
            String tags,
            boolean verified
        ) {
            this(city, rawName, name, category, address, longitude, latitude, rating, refPrice,
                openTime, imageUrl, localPoiId, amapId, tags, verified, "", "", "", "");
        }
    }

    public record GuideImportResponse(
        String detectedCity,
        int suggestedDays,
        String summary,
        int verifiedCount,
        int persistedCount,
        List<ExtractedPlaceVO> places,
        TripQualityReview review
    ) {
        /** 兼容旧 6 参数构造。 */
        public GuideImportResponse(
            String detectedCity,
            int suggestedDays,
            String summary,
            int verifiedCount,
            int persistedCount,
            List<ExtractedPlaceVO> places
        ) {
            this(detectedCity, suggestedDays, summary, verifiedCount, persistedCount, places, null);
        }
    }
}
