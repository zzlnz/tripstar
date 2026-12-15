package com.zkry.trip.dto;

public record Meal(
    String type,
    String name,
    String address,
    Location location,
    String description,
    Integer estimated_cost,
    String image_url,
    String start_time
) {

    /** 兼容旧 7 参数构造：未指定用餐时间，前端按餐别回退默认时间。 */
    public Meal(
        String type,
        String name,
        String address,
        Location location,
        String description,
        Integer estimated_cost,
        String image_url
    ) {
        this(type, name, address, location, description, estimated_cost, image_url, "");
    }

    /** 用餐时间统一去掉空白，历史行程没有该字段时返回空串。 */
    public String safeStartTime() {
        return start_time == null ? "" : start_time.trim();
    }
}