package com.zkry.planning.domain;

import java.util.List;

/** 规划策略输出的路线：只含候选 ID 与顺序，不含坐标/预算/天气。 */
public record PlannedRoute(List<PlannedDay> days, String strategyId, String title) {

    /** 兼容旧构造：没有 AI 标题。 */
    public PlannedRoute(List<PlannedDay> days, String strategyId) {
        this(days, strategyId, "");
    }

    public List<PlannedDay> safeDays() {
        return days == null ? List.of() : days;
    }

    public String safeTitle() {
        return title == null ? "" : title.trim();
    }

    public PlannedRoute withTitle(String value) {
        return new PlannedRoute(days, strategyId, value);
    }
}
