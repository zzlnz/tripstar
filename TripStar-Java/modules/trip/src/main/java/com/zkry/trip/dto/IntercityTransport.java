package com.zkry.trip.dto;

/**
 * 跨城大交通参考信息（高铁 / 航班），用于多城市行程转场或出发地→目的地大交通预算与提醒。
 */
public record IntercityTransport(
    String from_city,
    String to_city,
    String mode,
    Integer duration_minutes,
    Integer estimated_cost,
    String summary,
    String source,
    String train_tip,
    String flight_tip
) {
}
