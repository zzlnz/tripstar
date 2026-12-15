package com.zkry.trip.dto;

public record Attraction(
    String name,
    String address,
    Location location,
    Integer visit_duration,
    String description,
    String category,
    Double rating,
    String image_url,
    Integer ticket_price,
    String start_time,
    String end_time,
    TransitLegInfo transit_from_prev,
    String open_time,
    String tips,
    String price_source,
    Boolean reservation_required,
    String reservation_tip,
    String closed_days,
    String price_type,
    String price_note,
    String official_channel,
    String verified_at,
    String activity_kind,
    String slot_label
) {

    /** 兼容旧 9 参数构造：没有每站起止时间与交通衔接段。 */
    public Attraction(
        String name,
        String address,
        Location location,
        Integer visit_duration,
        String description,
        String category,
        Double rating,
        String image_url,
        Integer ticket_price
    ) {
        this(name, address, location, visit_duration, description, category, rating, image_url,
            ticket_price, "", "", null, "", "", "", null, "", "", "", "", "", "", "", "");
    }

    /** 兼容旧 11 参数构造：没有交通衔接段与开放提示。 */
    public Attraction(
        String name,
        String address,
        Location location,
        Integer visit_duration,
        String description,
        String category,
        Double rating,
        String image_url,
        Integer ticket_price,
        String start_time,
        String end_time
    ) {
        this(name, address, location, visit_duration, description, category, rating, image_url,
            ticket_price, start_time, end_time, null, "", "", "", null, "", "", "", "", "", "", "", "");
    }

    /** 兼容旧 14 参数构造：没有价格来源与预约/闭馆标签。 */
    public Attraction(
        String name,
        String address,
        Location location,
        Integer visit_duration,
        String description,
        String category,
        Double rating,
        String image_url,
        Integer ticket_price,
        String start_time,
        String end_time,
        TransitLegInfo transit_from_prev,
        String open_time,
        String tips
    ) {
        this(name, address, location, visit_duration, description, category, rating, image_url,
            ticket_price, start_time, end_time, transit_from_prev, open_time, tips,
            "", null, "", "", "", "", "", "", "", "");
    }

    /** 兼容 18 参数构造：无结构化票务说明字段。 */
    public Attraction(
        String name,
        String address,
        Location location,
        Integer visit_duration,
        String description,
        String category,
        Double rating,
        String image_url,
        Integer ticket_price,
        String start_time,
        String end_time,
        TransitLegInfo transit_from_prev,
        String open_time,
        String tips,
        String price_source,
        Boolean reservation_required,
        String reservation_tip,
        String closed_days
    ) {
        this(name, address, location, visit_duration, description, category, rating, image_url,
            ticket_price, start_time, end_time, transit_from_prev, open_time, tips,
            price_source, reservation_required, reservation_tip, closed_days,
            "", "", "", "", "", "");
    }

    /** 兼容 22 参数构造：无业态分类与时段标签字段。 */
    public Attraction(
        String name,
        String address,
        Location location,
        Integer visit_duration,
        String description,
        String category,
        Double rating,
        String image_url,
        Integer ticket_price,
        String start_time,
        String end_time,
        TransitLegInfo transit_from_prev,
        String open_time,
        String tips,
        String price_source,
        Boolean reservation_required,
        String reservation_tip,
        String closed_days,
        String price_type,
        String price_note,
        String official_channel,
        String verified_at
    ) {
        this(name, address, location, visit_duration, description, category, rating, image_url,
            ticket_price, start_time, end_time, transit_from_prev, open_time, tips,
            price_source, reservation_required, reservation_tip, closed_days,
            price_type, price_note, official_channel, verified_at, "", "");
    }

    public String safeActivityKind() {
        return activity_kind == null || activity_kind.isBlank() ? "sightseeing" : activity_kind.trim().toLowerCase();
    }

    public String safeSlotLabel() {
        return slot_label == null ? "" : slot_label.trim();
    }

    /** 仅更新排程时长与起止时间，完整保留票务、预约与业态元数据。 */
    public Attraction withSchedule(Integer visitDuration, String startTime, String endTime) {
        return new Attraction(
            name, address, location, visitDuration, description, category, rating, image_url, ticket_price,
            startTime, endTime, transit_from_prev, open_time, tips,
            price_source, reservation_required, reservation_tip, closed_days,
            price_type, price_note, official_channel, verified_at, activity_kind, slot_label
        );
    }

    /** 清空起止时间与站间交通，等待重新计算路网与时间轴，同时保留票务与业态元数据。 */
    public Attraction withClearedTransit() {
        return new Attraction(
            name, address, location, visit_duration, description, category, rating, image_url, ticket_price,
            "", "", null, open_time, tips,
            price_source, reservation_required, reservation_tip, closed_days,
            price_type, price_note, official_channel, verified_at, activity_kind, slot_label
        );
    }

    /** 路线丰富阶段更新时长、图片、时间轴、站间交通、开放时间与提示，保留全部票务与业态元数据。 */
    public Attraction withEnrichedRoute(
        Integer visitDuration,
        String imageUrl,
        String startTime,
        String endTime,
        TransitLegInfo leg,
        String openTime,
        String nextTips
    ) {
        return new Attraction(
            name, address, location, visitDuration, description, category, rating, imageUrl, ticket_price,
            startTime, endTime, leg, openTime, nextTips,
            price_source, reservation_required, reservation_tip, closed_days,
            price_type, price_note, official_channel, verified_at, activity_kind, slot_label
        );
    }
}
