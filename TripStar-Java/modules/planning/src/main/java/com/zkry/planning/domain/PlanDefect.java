package com.zkry.planning.domain;

/**
 * 统一缺陷结构：确定性校验与 AI 审核都产出同样的字段，修复层不需要区分来源。
 *
 * <p>severity：high（必须修）/ medium（建议修）/ low（提示）。
 * <p>cause / impact / advice：判官三段式，AI 审核可空，确定性缺陷通常为空。
 */
public record PlanDefect(
    String code,
    String severity,
    int dayIndex,
    String target,
    String detail,
    String cause,
    String impact,
    String advice
) {

    /** 兼容旧构造：没有三段式时只保留 detail。 */
    public PlanDefect(String code, String severity, int dayIndex, String target, String detail) {
        this(code, severity, dayIndex, target, detail, "", "", "");
    }

    public boolean blocking() {
        return "high".equalsIgnoreCase(severity);
    }

    public String safeCause() {
        return cause == null ? "" : cause.trim();
    }

    public String safeImpact() {
        return impact == null ? "" : impact.trim();
    }

    public String safeAdvice() {
        return advice == null ? "" : advice.trim();
    }

    public boolean hasInsight() {
        return !safeCause().isBlank() || !safeImpact().isBlank() || !safeAdvice().isBlank();
    }
}
