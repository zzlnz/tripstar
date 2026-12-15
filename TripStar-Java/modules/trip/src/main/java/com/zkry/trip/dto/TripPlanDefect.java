package com.zkry.trip.dto;

/**
 * 独立 TripPlan 五维质量评估缺陷结构（与 planning 模块 PlanDefect 对齐，供 ReAct、攻略提取与手动排程共用）。
 */
public record TripPlanDefect(
    String code,
    String severity,
    int dayIndex,
    String target,
    String detail,
    String cause,
    String impact,
    String advice
) {

    public TripPlanDefect(String code, String severity, int dayIndex, String target, String detail) {
        this(code, severity, dayIndex, target, detail, "", "", "");
    }

    public boolean blocking() {
        return "high".equalsIgnoreCase(severity);
    }
}
