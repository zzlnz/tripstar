package com.zkry.trip.dto;

import java.util.List;
import java.util.Map;

/**
 * 独立 TripPlan 五维质量评估结果（字段与前端 QualityReview 及 planning 模块保持完全一致）。
 */
public record TripQualityReview(
    int score,
    Map<String, Integer> dimensions,
    List<TripPlanDefect> issues,
    String verdict,
    String summary,
    List<String> riskNotes,
    String status
) {
}
