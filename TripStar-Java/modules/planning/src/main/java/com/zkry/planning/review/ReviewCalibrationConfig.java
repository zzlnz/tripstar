package com.zkry.planning.review;

import java.util.Map;

/**
 * 行程质量审核融合与标尺校准参数配置。
 *
 * <p>{@link #defaults()} 与生产默认五维权重（0.25/0.25/0.20/0.15/0.15）、及格阈值（80）
 * 及微调边界保持 100% 一致，确保与 {@link ObjectiveReviewBaseline#weightedScore(Map)} 及前端展示同源对齐；
 * 校准评估器可通过 {@link #calibrated()} 或自定义实例进行参数寻优与 A/B 对比。
 */
public record ReviewCalibrationConfig(
    double weightFeasibility,
    double weightReasonableness,
    double weightTimeFit,
    double weightBudgetFit,
    double weightAdaptation,
    int aiMaxDeduct,
    int aiMaxBoost,
    int budgetAiMaxDeduct,
    int budgetAiMaxBoost,
    int passThreshold,
    int blockingScoreCap,
    int extraBlockingPenalty,
    int maxExtraPenalty
) {

    public ReviewCalibrationConfig {
        double sum = weightFeasibility + weightReasonableness + weightTimeFit + weightBudgetFit + weightAdaptation;
        if (sum <= 0.0) {
            throw new IllegalArgumentException("五维权重之和必须大于 0");
        }
        aiMaxDeduct = Math.max(0, aiMaxDeduct);
        aiMaxBoost = Math.max(0, aiMaxBoost);
        budgetAiMaxDeduct = Math.max(0, budgetAiMaxDeduct);
        budgetAiMaxBoost = Math.max(0, budgetAiMaxBoost);
        passThreshold = Math.max(1, Math.min(100, passThreshold));
        blockingScoreCap = Math.max(0, Math.min(100, blockingScoreCap));
        extraBlockingPenalty = Math.max(0, extraBlockingPenalty);
        maxExtraPenalty = Math.max(0, maxExtraPenalty);
    }

    /** 与现网生产口径完全一致的默认配置。 */
    public static ReviewCalibrationConfig defaults() {
        return new ReviewCalibrationConfig(
            0.25, 0.25, 0.20, 0.15, 0.15,
            12, 8,
            5, 4,
            80, 78,
            8, 24
        );
    }

    /** 校准后边界配置：保持五维权重与及格阈值 80 不变，强化对 AI 检出隐蔽高危坑的惩罚幅度与封顶边际。 */
    public static ReviewCalibrationConfig calibrated() {
        return new ReviewCalibrationConfig(
            0.25, 0.25, 0.20, 0.15, 0.15,
            15, 8,
            5, 4,
            80, 76,
            10, 30
        );
    }

    /** 按本配置的五维权重计算加权综合分（与 ObjectiveReviewBaseline 默认权重同源）。 */
    public int weightedScore(Map<String, Integer> dimensions) {
        if (dimensions == null || dimensions.isEmpty()) {
            return 0;
        }
        int f = dimensions.getOrDefault("feasibility", 80);
        int r = dimensions.getOrDefault("reasonableness", 80);
        int t = dimensions.getOrDefault("time_fit", 80);
        int b = dimensions.getOrDefault("budget_fit", 80);
        int a = dimensions.getOrDefault("adaptation", 80);
        double totalWeight = weightFeasibility + weightReasonableness + weightTimeFit + weightBudgetFit + weightAdaptation;
        double weighted = (f * weightFeasibility
            + r * weightReasonableness
            + t * weightTimeFit
            + b * weightBudgetFit
            + a * weightAdaptation) / totalWeight;
        return Math.max(0, Math.min(100, (int) Math.round(weighted)));
    }
}
