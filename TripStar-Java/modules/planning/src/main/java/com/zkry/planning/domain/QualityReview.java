package com.zkry.planning.domain;

import java.util.List;
import java.util.Map;

/**
 * 独立审核结果：五维评分 + 问题清单 + 结论。
 *
 * <p>status 用于区分「AI 审核」与「AI 不可用时的确定性降级」。
 */
public record QualityReview(
    int score,
    Map<String, Integer> dimensions,
    List<PlanDefect> issues,
    String verdict,
    String summary,
    List<String> riskNotes,
    String status
) {

    public List<PlanDefect> safeIssues() {
        return issues == null ? List.of() : issues;
    }

    public Map<String, Integer> safeDimensions() {
        return dimensions == null ? Map.of() : dimensions;
    }

    public List<String> safeRiskNotes() {
        return riskNotes == null ? List.of() : riskNotes;
    }

    public boolean passed() {
        boolean hasBlocking = safeIssues().stream().anyMatch(PlanDefect::blocking);
        return !hasBlocking && score >= 80 && !"fail".equalsIgnoreCase(verdict);
    }
}
