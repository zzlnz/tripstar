package com.zkry.planning.domain;

import java.util.Map;

/** 算法评分结果：硬约束是否满足 + 软评分总分与分项，用于 AI 路线与贪心路线择优。 */
public record RouteScore(int total, Map<String, Integer> breakdown, boolean hardValid) {

    public Map<String, Integer> safeBreakdown() {
        return breakdown == null ? Map.of() : breakdown;
    }

    public String summary() {
        return "total=" + total + " hardValid=" + hardValid + " " + safeBreakdown();
    }
}
