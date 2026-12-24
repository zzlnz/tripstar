package com.zkry.common.core.observability;

import java.util.List;
import java.util.Map;

/**
 * 轻量内建可观测性汇总视图（对应 {@code GET /api/admin/observability/overview} 响应结构）。
 */
public record ObservabilityOverviewVO(
    String generatedAt,
    RuntimeStatus runtime,
    PlanningSummary planning,
    AiSummary ai,
    CacheSummary cache,
    List<ToolStat> tools,
    List<RunMetricsSnapshot> recentRuns
) {

    public record RuntimeStatus(
        long uptimeSeconds,
        boolean otelExportEnabled,
        boolean redisAvailable,
        boolean aiAvailable,
        boolean ragEnabled
    ) {
    }

    public record PlanningSummary(
        long totalRuns,
        long successRuns,
        long failedRuns,
        double avgTotalMs,
        double p95TotalMs,
        Map<String, Double> stageAvgMs,
        double avgReviewScore,
        double repairTriggerRate,
        Map<String, Long> verdictCounts
    ) {
    }

    public record AiSummary(
        long totalCalls,
        long totalPromptTokens,
        long totalCompletionTokens,
        double estimatedCostCny,
        long fallbackCount,
        List<ModelStat> byModel
    ) {
    }

    public record ModelStat(
        String model,
        long calls,
        long promptTokens,
        long completionTokens,
        double estimatedCostCny,
        double avgDurationMs
    ) {
    }

    public record CacheSummary(
        List<CaffeineCacheStat> caffeine,
        List<L2CacheStat> redisL2
    ) {
    }

    public record CaffeineCacheStat(
        String name,
        long estimatedSize,
        long hitCount,
        long missCount,
        double hitRate,
        long evictionCount
    ) {
    }

    public record L2CacheStat(
        String name,
        long hits,
        long misses,
        long staleHits,
        long bypasses,
        long rebuildSuccess,
        long rebuildFailed
    ) {
    }

    public record ToolStat(
        String tool,
        long calls,
        long failures,
        double avgDurationMs,
        long maxDurationMs
    ) {
    }
}
