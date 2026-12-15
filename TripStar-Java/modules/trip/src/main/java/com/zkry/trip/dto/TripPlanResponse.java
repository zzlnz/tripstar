package com.zkry.trip.dto;

import java.util.List;

public record TripPlanResponse(
    Boolean success,
    String message,
    String plan_id,
    TripPlan data,
    List<TripTimelineWarning> timeline_warnings,
    TripQualityReview review
) {

    public TripPlanResponse(Boolean success, String message, String plan_id, TripPlan data) {
        this(success, message, plan_id, data, List.of(), null);
    }

    public TripPlanResponse(Boolean success, String message, String plan_id, TripPlan data, List<TripTimelineWarning> timeline_warnings) {
        this(success, message, plan_id, data, timeline_warnings, null);
    }

    public List<TripTimelineWarning> safeTimelineWarnings() {
        return timeline_warnings == null ? List.of() : timeline_warnings;
    }
}
