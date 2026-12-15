package com.zkry.map.dto;

import java.time.LocalDateTime;

/**
 * 高德 POI 的统一展示结构。
 *
 * <p>除基础坐标、评分与实景图外，同时保留高德 v5 返回的真实 ID、人均/参考价（cost）、
 * 营业时间、联系电话、特色标签及可选活水知识库元数据（{@link KnowledgeMeta}），
 * 供本地 Read-Through 自动沉淀、场景化精排与真实预算计算复用。
 */
public record MapPoi(
    String name,
    String address,
    MapPoint location,
    String type,
    String rating,
    String distance,
    String photoUrl,
    String openTimeToday,
    String openTimeWeek,
    Boolean openTimeKnown,
    String amapId,
    Double cost,
    String tel,
    String tag,
    KnowledgeMeta knowledge
) {
    /** 活水知识库语义与热度元数据（轻量可选，缺省返回空实例）。 */
    public record KnowledgeMeta(
        String subCategory,
        String vibeTags,
        String audienceTags,
        String bestTimeSlots,
        String highlights,
        String avoidTips,
        Double popularityScore,
        Integer feedbackAccept,
        Integer feedbackReject,
        String sourceType,
        LocalDateTime verifiedAt
    ) {
        public static KnowledgeMeta empty() {
            return new KnowledgeMeta("", "", "", "", "", "", null, 0, 0, "", null);
        }

        public String safeSubCategory() { return subCategory == null ? "" : subCategory.trim(); }
        public String safeVibeTags() { return vibeTags == null ? "" : vibeTags.trim(); }
        public String safeAudienceTags() { return audienceTags == null ? "" : audienceTags.trim(); }
        public String safeBestTimeSlots() { return bestTimeSlots == null ? "" : bestTimeSlots.trim(); }
        public String safeHighlights() { return highlights == null ? "" : highlights.trim(); }
        public String safeAvoidTips() { return avoidTips == null ? "" : avoidTips.trim(); }
        public String safeSourceType() { return sourceType == null ? "" : sourceType.trim(); }
        public double safePopularity() { return popularityScore == null ? 50.0 : popularityScore; }
        public int safeAccept() { return feedbackAccept == null ? 0 : feedbackAccept; }
        public int safeReject() { return feedbackReject == null ? 0 : feedbackReject; }
    }

    public MapPoi(
        String name,
        String address,
        MapPoint location,
        String type,
        String rating,
        String distance,
        String photoUrl
    ) {
        this(name, address, location, type, rating, distance, photoUrl, "", "", false, "", null, "", "", null);
    }

    public MapPoi(
        String name,
        String address,
        MapPoint location,
        String type,
        String rating,
        String distance,
        String photoUrl,
        String openTimeToday,
        String openTimeWeek,
        Boolean openTimeKnown
    ) {
        this(name, address, location, type, rating, distance, photoUrl,
            openTimeToday, openTimeWeek, openTimeKnown, "", null, "", "", null);
    }

    public MapPoi(
        String name,
        String address,
        MapPoint location,
        String type,
        String rating,
        String distance,
        String photoUrl,
        String openTimeToday,
        String openTimeWeek,
        Boolean openTimeKnown,
        String amapId,
        Double cost,
        String tel,
        String tag
    ) {
        this(name, address, location, type, rating, distance, photoUrl,
            openTimeToday, openTimeWeek, openTimeKnown, amapId, cost, tel, tag, null);
    }

    public KnowledgeMeta safeKnowledge() {
        return knowledge == null ? KnowledgeMeta.empty() : knowledge;
    }

    public MapPoi withKnowledge(KnowledgeMeta nextKnowledge) {
        return new MapPoi(
            name, address, location, type, rating, distance, photoUrl,
            openTimeToday, openTimeWeek, openTimeKnown, amapId, cost, tel, tag, nextKnowledge
        );
    }

    public boolean openTimeAvailable() {
        return Boolean.TRUE.equals(openTimeKnown)
            && ((openTimeWeek != null && !openTimeWeek.isBlank())
                || (openTimeToday != null && !openTimeToday.isBlank()));
    }

    public boolean hasRealCost() {
        return cost != null && cost >= 0;
    }

    public int safeCostInt(int fallback) {
        return hasRealCost() ? (int) Math.round(cost) : fallback;
    }
}
