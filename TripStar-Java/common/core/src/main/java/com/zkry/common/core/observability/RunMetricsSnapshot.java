package com.zkry.common.core.observability;

import java.util.Map;

/**
 * 单次规划任务的不可变可观测性快照（用于 {@link RunMetricsRegistry} 环形缓冲与管理端看板）。
 */
public record RunMetricsSnapshot(
    String runId,
    String traceId,
    String strategy,
    String outcome,
    String startedAt,
    String finishedAt,
    long totalMs,
    Map<String, Long> stageDurationsMs,
    int aiCalls,
    long promptTokens,
    long completionTokens,
    double costCny,
    int fallbackCount,
    int toolCalls,
    int toolFailures,
    Integer reviewScore,
    String reviewVerdict,
    String reviewStatus,
    boolean repairTriggered,
    String repairOutcome
) {
}
