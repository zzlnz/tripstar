package com.zkry.common.core.observability;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * 线程安全的单次规划指标累积器。
 *
 * <p>配合 {@link RunTraceScope} 与 {@link RunTraceThreadLocalAccessor}，
 * 同一规划任务在父线程及其派生的所有虚拟线程子任务间共享同一累积器实例，
 * 全部字段使用无锁原子类型或并发容器，保证高并发下的数据一致性。
 */
public final class RunMetricsAccumulator {

    private final String runId;
    private final AtomicReference<String> traceId;
    private final AtomicReference<String> strategy;
    private final long startedAtMs;
    private final AtomicLong finishedAtMs = new AtomicLong(0L);
    private final AtomicLong totalElapsedMs = new AtomicLong(-1L);
    private final AtomicReference<String> outcome = new AtomicReference<>("running");

    private final ConcurrentHashMap<String, Long> stageDurationsMs = new ConcurrentHashMap<>();
    private final AtomicInteger aiCalls = new AtomicInteger(0);
    private final AtomicLong promptTokens = new AtomicLong(0L);
    private final AtomicLong completionTokens = new AtomicLong(0L);
    private final DoubleAdder costCny = new DoubleAdder();
    private final AtomicInteger fallbackCount = new AtomicInteger(0);
    private final AtomicInteger toolCalls = new AtomicInteger(0);
    private final AtomicInteger toolFailures = new AtomicInteger(0);

    private final AtomicReference<Integer> reviewScore = new AtomicReference<>(null);
    private final AtomicReference<String> reviewVerdict = new AtomicReference<>("");
    private final AtomicReference<String> reviewStatus = new AtomicReference<>("");
    private final AtomicBoolean repairTriggered = new AtomicBoolean(false);
    private final AtomicReference<String> repairOutcome = new AtomicReference<>("");

    public RunMetricsAccumulator(String runId, String traceId, String strategy) {
        this.runId = (runId == null || runId.isBlank())
            ? UUID.randomUUID().toString().replace("-", "")
            : runId.trim();
        this.traceId = new AtomicReference<>(normalizeOrDefault(traceId, TraceContextSupport.currentTraceIdOrEmpty()));
        this.strategy = new AtomicReference<>(normalizeOrDefault(strategy, ""));
        this.startedAtMs = System.currentTimeMillis();
    }

    public static RunMetricsAccumulator start(String runId, String traceId) {
        return new RunMetricsAccumulator(runId, traceId, "");
    }

    public static RunMetricsAccumulator start(String runId) {
        return new RunMetricsAccumulator(runId, TraceContextSupport.currentTraceIdOrEmpty(), "");
    }

    public String runId() {
        return runId;
    }

    public String traceId() {
        return traceId.get();
    }

    public void markTraceId(String traceId) {
        if (traceId != null && !traceId.isBlank()) {
            this.traceId.set(traceId.trim());
        }
    }

    public String strategy() {
        return strategy.get();
    }

    public void markStrategy(String strategy) {
        if (strategy != null && !strategy.isBlank()) {
            this.strategy.set(strategy.trim());
        }
    }

    public void recordStage(String stage, long durationMs) {
        if (stage == null || stage.isBlank()) {
            return;
        }
        long safeDuration = Math.max(0L, durationMs);
        stageDurationsMs.merge(stage.trim(), safeDuration, Long::sum);
    }

    public void incrementAiCalls() {
        aiCalls.incrementAndGet();
    }

    public void recordAiTokensAndCost(long prompt, long completion, double cost) {
        promptTokens.addAndGet(Math.max(0L, prompt));
        completionTokens.addAndGet(Math.max(0L, completion));
        if (cost > 0.0 && Double.isFinite(cost)) {
            costCny.add(cost);
        }
    }

    public void recordAiFallback() {
        fallbackCount.incrementAndGet();
    }

    public void recordToolCall(boolean failedOrFallback) {
        toolCalls.incrementAndGet();
        if (failedOrFallback) {
            toolFailures.incrementAndGet();
        }
    }

    public void recordReviewScore(int score, String verdict, String status) {
        reviewScore.set(score);
        if (verdict != null && !verdict.isBlank()) {
            reviewVerdict.set(verdict.trim());
        }
        if (status != null && !status.isBlank()) {
            reviewStatus.set(status.trim());
        }
    }

    public void recordReviewVerdict(String verdict, String status) {
        if (verdict != null && !verdict.isBlank()) {
            reviewVerdict.set(verdict.trim());
        }
        if (status != null && !status.isBlank()) {
            reviewStatus.set(status.trim());
        }
    }

    public void recordRepair(int round, String outcome) {
        repairTriggered.set(true);
        if (outcome != null && !outcome.isBlank()) {
            repairOutcome.set(outcome.trim());
        }
    }

    public void markCompleted(String outcome, long totalMs) {
        if (outcome != null && !outcome.isBlank()) {
            this.outcome.set(outcome.trim());
        }
        long now = System.currentTimeMillis();
        this.finishedAtMs.compareAndSet(0L, now);
        this.totalElapsedMs.set(totalMs >= 0L ? totalMs : Math.max(0L, now - startedAtMs));
    }

    public int getAiCalls() {
        return aiCalls.get();
    }

    public long getPromptTokens() {
        return promptTokens.get();
    }

    public long getCompletionTokens() {
        return completionTokens.get();
    }

    public double getCostCny() {
        return costCny.sum();
    }

    public int getFallbackCount() {
        return fallbackCount.get();
    }

    public int getToolCalls() {
        return toolCalls.get();
    }

    public int getToolFailures() {
        return toolFailures.get();
    }

    public RunMetricsSnapshot toSnapshot() {
        long finished = finishedAtMs.get();
        if (finished <= 0L) {
            finished = System.currentTimeMillis();
        }
        long elapsed = totalElapsedMs.get();
        if (elapsed < 0L) {
            elapsed = Math.max(0L, finished - startedAtMs);
        }
        String resolvedTraceId = traceId.get();
        if (resolvedTraceId == null || resolvedTraceId.isBlank()) {
            resolvedTraceId = TraceContextSupport.currentTraceIdOrEmpty();
        }
        Map<String, Long> stagesCopy = Collections.unmodifiableMap(new LinkedHashMap<>(stageDurationsMs));
        return new RunMetricsSnapshot(
            runId,
            resolvedTraceId,
            strategy.get(),
            outcome.get(),
            Instant.ofEpochMilli(startedAtMs).toString(),
            Instant.ofEpochMilli(finished).toString(),
            elapsed,
            stagesCopy,
            aiCalls.get(),
            promptTokens.get(),
            completionTokens.get(),
            roundCny(costCny.sum()),
            fallbackCount.get(),
            toolCalls.get(),
            toolFailures.get(),
            reviewScore.get(),
            reviewVerdict.get(),
            reviewStatus.get(),
            repairTriggered.get(),
            repairOutcome.get()
        );
    }

    private static double roundCny(double value) {
        if (!Double.isFinite(value) || value <= 0.0) {
            return 0.0;
        }
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private static String normalizeOrDefault(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback == null ? "" : fallback;
        }
        return value.trim();
    }
}
