package com.zkry.planning.domain;

import java.util.List;

/** AI 自由编排草案：每天的景点、酒店、午晚餐、主题与安排说明，附带行程标题。 */
public record FreeRouteAnswer(List<FreeRouteDay> days, String strategy_note, String title) {

    /** 兼容旧构造：没有标题。 */
    public FreeRouteAnswer(List<FreeRouteDay> days, String strategy_note) {
        this(days, strategy_note, "");
    }

    public List<FreeRouteDay> safeDays() {
        return days == null ? List.of() : days;
    }

    public String safeTitle() {
        return title == null ? "" : title.trim();
    }
}
