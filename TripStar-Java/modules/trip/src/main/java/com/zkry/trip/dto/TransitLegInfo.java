package com.zkry.trip.dto;

/**
 * 站间真实交通衔接段信息（由高德路径规划 API 实时计算，供时间轴展示“上一站 → 本站”的交通方式、线路、耗时与票价）。
 */
public record TransitLegInfo(
    String from_name,
    String mode,
    int duration_minutes,
    int distance_meters,
    int cost_yuan,
    String summary,
    String source
) {
}
