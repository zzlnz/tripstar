package com.zkry.trip.service;

import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanResponse;
import com.zkry.trip.dto.TripQualityReview;
import com.zkry.trip.dto.TripTimelineWarning;
import java.util.List;

/**
 * 将 {@link TripPlan} 包装成前端调整接口所需的统一响应结构。
 */
final class TripPlanResponseFactory {

    private TripPlanResponseFactory() {
    }

    static TripPlanResponse fromPlan(String planId, TripPlan plan) {
        return fromPlan(planId, plan, "旅行计划生成成功");
    }

    static TripPlanResponse fromPlan(String planId, TripPlan plan, String message) {
        return fromPlan(planId, plan, message, List.of(), null);
    }

    static TripPlanResponse fromPlan(
        String planId,
        TripPlan plan,
        String message,
        List<TripTimelineWarning> timelineWarnings
    ) {
        return fromPlan(planId, plan, message, timelineWarnings, null);
    }

    static TripPlanResponse fromPlan(
        String planId,
        TripPlan plan,
        String message,
        List<TripTimelineWarning> timelineWarnings,
        TripQualityReview review
    ) {
        return new TripPlanResponse(
            true,
            message == null || message.isBlank() ? "旅行计划生成成功" : message,
            planId,
            plan,
            timelineWarnings == null ? List.of() : List.copyOf(timelineWarnings),
            review
        );
    }
}
