package com.zkry.planning.domain;

import java.util.List;

/** AI 选点草案：一天内的候选 ID、餐食与酒店 ID，以及一句安排理由。 */
public record RouteDraftAnswer(List<RouteDayDraft> days, String strategy_note) {
    public List<RouteDayDraft> safeDays() {
        return days == null ? List.of() : days;
    }
}
