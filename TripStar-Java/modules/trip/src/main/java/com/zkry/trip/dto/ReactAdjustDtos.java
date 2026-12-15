package com.zkry.trip.dto;

import java.util.List;

public final class ReactAdjustDtos {

    private ReactAdjustDtos() {
    }

    public record ReactAdjustRequest(
        String planId,
        String instruction,
        Integer targetBudget,
        TripPlan plan
    ) {
    }

    public record ReactToolStep(
        int step,
        String toolName,
        String toolLabel,
        String inputSummary,
        String outputSummary,
        long elapsedMs,
        boolean success
    ) {
    }

    public record ReactAgentOutput(
        String summary,
        String reasoning,
        Integer estimatedBudgetAfter,
        List<AiAdjustOp> ops
    ) {
    }

    public record ReactAdjustResponse(
        boolean usedReact,
        String summary,
        String reasoning,
        List<ReactToolStep> steps,
        List<AiAdjustOp> ops,
        int estimatedBudgetBefore,
        int estimatedBudgetAfter,
        long elapsedMs,
        TripQualityReview beforeReview,
        TripQualityReview afterReview,
        int scoreDelta
    ) {
        /** 兼容旧 8 参数构造。 */
        public ReactAdjustResponse(
            boolean usedReact,
            String summary,
            String reasoning,
            List<ReactToolStep> steps,
            List<AiAdjustOp> ops,
            int estimatedBudgetBefore,
            int estimatedBudgetAfter,
            long elapsedMs
        ) {
            this(usedReact, summary, reasoning, steps, ops, estimatedBudgetBefore, estimatedBudgetAfter, elapsedMs, null, null, 0);
        }
    }
}
