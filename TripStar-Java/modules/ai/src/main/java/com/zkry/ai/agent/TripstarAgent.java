package com.zkry.ai.agent;

/**
 * TripStar 内部 Agent 名称注册表。
 */
public enum TripstarAgent {

    GUIDE_EXTRACTION("guide-extraction-agent"),
    TRIP_ROUTE_PLANNER_V2("trip-route-planner-v2-agent"),
    TRIP_QUALITY_REVIEW_V2("trip-quality-review-v2-agent"),
    TRIP_ROUTE_REPAIR("trip-route-repair-agent");

    private final String id;

    TripstarAgent(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }
}
