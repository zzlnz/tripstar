package com.zkry.trip.dto;

public record Budget(
    Integer total_attractions,
    Integer total_hotels,
    Integer total_meals,
    Integer total_transportation,
    Integer total_inter_city_transport,
    Integer total,
    Integer unverified_ticket_count
) {
    /** 兼容旧 6 参数构造：默认无待核验门票。 */
    public Budget(
        Integer total_attractions,
        Integer total_hotels,
        Integer total_meals,
        Integer total_transportation,
        Integer total_inter_city_transport,
        Integer total
    ) {
        this(total_attractions, total_hotels, total_meals, total_transportation, total_inter_city_transport, total, 0);
    }
}
