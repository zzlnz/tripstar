package com.zkry.common.core.observability;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 织途统一可观测性指标门面（基于 Micrometer + Caffeine + {@link RunMetricsAccumulator}）。
 *
 * <p>核心契约：
 * <ul>
 *   <li>支持零依赖 POJO 模式：当 {@code meterRegistry == null} 时，全部 Micrometer 埋点平滑退化为 No-op（绝不抛 NPE），
 *       同时仍向活跃的 {@link RunTraceScope} 累积器与内部低基数聚合视图写入数据；</li>
 *   <li>低基数约束：所有 Micrometer Tag 严禁传入 {@code jobId}/{@code userId}/完整 POI 名称；</li>
 *   <li>支持延迟绑定 {@link MeterRegistry} 与 {@link Cache} 自注册。</li>
 * </ul>
 */
@Component
public class TripstarMetrics {

    public static final String METRIC_PLANNING_STAGE_DURATION = "tripstar.planning.stage.duration";
    public static final String METRIC_PLANNING_TOTAL_DURATION = "tripstar.planning.total.duration";
    public static final String METRIC_AI_CALL_DURATION = "tripstar.ai.call.duration";
    public static final String METRIC_AI_TOKENS_TOTAL = "tripstar.ai.tokens.total";
    public static final String METRIC_AI_COST_CNY_TOTAL = "tripstar.ai.cost.cny.total";
    public static final String METRIC_AI_FALLBACK_TOTAL = "tripstar.ai.fallback.total";
    public static final String METRIC_TOOL_CALL_DURATION = "tripstar.tool.call.duration";
    public static final String METRIC_CACHE_L2_REQUESTS = "tripstar.cache.l2.requests";
    public static final String METRIC_CACHE_L2_REBUILD_TOTAL = "tripstar.cache.l2.rebuild.total";
    public static final String METRIC_PLANNING_REVIEW_SCORE = "tripstar.planning.review.score";
    public static final String METRIC_PLANNING_REVIEW_VERDICT = "tripstar.planning.review.verdict";
    public static final String METRIC_PLANNING_REPAIR_TRIGGERED = "tripstar.planning.repair.triggered";

    private static final int DURATION_SAMPLE_WINDOW = 512;

    private final RunMetricsRegistry runMetricsRegistry;
    private volatile MeterRegistry meterRegistry;
    private final Object cacheBindLock = new Object();
    private final Map<String, Cache<?, ?>> registeredCaches = new ConcurrentHashMap<>();
    private final Set<String> boundCacheRegistryKeys = ConcurrentHashMap.newKeySet();

    // 低基数聚合统计（用于 /api/admin/observability/overview 及无 MeterRegistry 降级模式）
    private final LongAdder planningTotalRuns = new LongAdder();
    private final LongAdder planningSuccessRuns = new LongAdder();
    private final LongAdder planningFailedRuns = new LongAdder();
    private final LongAdder planningTotalMs = new LongAdder();
    private final Deque<Long> recentTotalDurationsMs = new ArrayDeque<>(DURATION_SAMPLE_WINDOW);
    private final Map<String, StageAggregate> stageAggregates = new ConcurrentHashMap<>();
    private final LongAdder reviewScoreCount = new LongAdder();
    private final LongAdder reviewScoreSum = new LongAdder();
    private final LongAdder repairTriggeredCount = new LongAdder();
    private final Map<String, LongAdder> verdictCounts = new ConcurrentHashMap<>();

    private final LongAdder aiFallbackTotal = new LongAdder();
    private final Map<String, ModelAggregate> modelAggregates = new ConcurrentHashMap<>();
    private final Map<String, L2CacheAggregate> l2CacheAggregates = new ConcurrentHashMap<>();
    private final Map<String, ToolAggregate> toolAggregates = new ConcurrentHashMap<>();

    public TripstarMetrics() {
        this((MeterRegistry) null, new RunMetricsRegistry());
    }

    public TripstarMetrics(MeterRegistry meterRegistry, RunMetricsRegistry runMetricsRegistry) {
        this.runMetricsRegistry = runMetricsRegistry != null ? runMetricsRegistry : new RunMetricsRegistry();
        if (meterRegistry != null) {
            bindMeterRegistry(meterRegistry);
        }
    }

    @Autowired
    public TripstarMetrics(
        ObjectProvider<MeterRegistry> meterRegistryProvider,
        ObjectProvider<RunMetricsRegistry> runMetricsRegistryProvider
    ) {
        this(
            meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null,
            runMetricsRegistryProvider != null
                ? runMetricsRegistryProvider.getIfAvailable(RunMetricsRegistry::new)
                : new RunMetricsRegistry()
        );
    }

    /**
     * 绑定或刷新 Micrometer {@link MeterRegistry}，并将此前暂存的所有 Caffeine 缓存统一挂载监控。
     */
    public void bindMeterRegistry(MeterRegistry registry) {
        if (registry == null) {
            return;
        }
        synchronized (cacheBindLock) {
            this.meterRegistry = registry;
            for (Map.Entry<String, Cache<?, ?>> entry : registeredCaches.entrySet()) {
                bindCacheInternal(registry, entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * 注册 Caffeine 本地缓存实例；若 {@link MeterRegistry} 尚未就绪则暂存，待绑定后自动监控。
     */
    public void registerCaffeineCache(String name, Cache<?, ?> cache) {
        if (name == null || name.isBlank() || cache == null) {
            return;
        }
        String safeName = name.trim();
        synchronized (cacheBindLock) {
            registeredCaches.put(safeName, cache);
            MeterRegistry current = this.meterRegistry;
            if (current != null) {
                bindCacheInternal(current, safeName, cache);
            }
        }
    }

    private void bindCacheInternal(MeterRegistry registry, String name, Cache<?, ?> cache) {
        String key = System.identityHashCode(registry) + ":" + name;
        if (boundCacheRegistryKeys.add(key)) {
            CaffeineCacheMetrics.monitor(registry, cache, name);
        }
    }

    public MeterRegistry getMeterRegistry() {
        return meterRegistry;
    }

    public RunMetricsRegistry getRunMetricsRegistry() {
        return runMetricsRegistry;
    }

    /**
     * 记录规划阶段耗时（毫秒）。
     */
    public void recordPlanningStage(String stage, String strategy, String outcome, long durationMs) {
        String safeStage = safeTag(stage);
        String safeStrategy = safeTag(strategy);
        String safeOutcome = safeTag(outcome);
        long safeMs = Math.max(0L, durationMs);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Timer.builder(METRIC_PLANNING_STAGE_DURATION)
                .tag("stage", safeStage)
                .tag("strategy", safeStrategy)
                .tag("outcome", safeOutcome)
                .publishPercentileHistogram(true)
                .register(registry)
                .record(safeMs, TimeUnit.MILLISECONDS);
        }

        stageAggregates.computeIfAbsent(safeStage, k -> new StageAggregate()).record(safeMs);

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordStage(safeStage, safeMs);
        }
    }

    /**
     * 记录单次规划总完成状态与耗时（毫秒）。
     */
    public void recordPlanningCompleted(String strategy, String outcome, long totalMs) {
        String safeStrategy = safeTag(strategy);
        String safeOutcome = safeTag(outcome);
        long safeMs = Math.max(0L, totalMs);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Timer.builder(METRIC_PLANNING_TOTAL_DURATION)
                .tag("strategy", safeStrategy)
                .tag("outcome", safeOutcome)
                .publishPercentileHistogram(true)
                .register(registry)
                .record(safeMs, TimeUnit.MILLISECONDS);
        }

        planningTotalRuns.increment();
        if ("ok".equalsIgnoreCase(safeOutcome) || "success".equalsIgnoreCase(safeOutcome)) {
            planningSuccessRuns.increment();
        } else {
            planningFailedRuns.increment();
        }
        planningTotalMs.add(safeMs);
        synchronized (recentTotalDurationsMs) {
            while (recentTotalDurationsMs.size() >= DURATION_SAMPLE_WINDOW) {
                recentTotalDurationsMs.pollFirst();
            }
            recentTotalDurationsMs.addLast(safeMs);
        }

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.markStrategy(safeStrategy);
            acc.markCompleted(safeOutcome, safeMs);
        }
    }

    /**
     * 记录 AI 模型调用耗时与状态。
     */
    public void recordAiCall(String agent, String model, String routeTier, String outcome, long durationMs) {
        String safeAgent = safeTag(agent);
        String safeModel = safeTag(model);
        String safeTier = safeTag(routeTier);
        String safeOutcome = safeTag(outcome);
        long safeMs = Math.max(0L, durationMs);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Timer.builder(METRIC_AI_CALL_DURATION)
                .tag("agent", safeAgent)
                .tag("model", safeModel)
                .tag("route_tier", safeTier)
                .tag("outcome", safeOutcome)
                .publishPercentileHistogram(true)
                .register(registry)
                .record(safeMs, TimeUnit.MILLISECONDS);
        }

        modelAggregates.computeIfAbsent(safeModel, k -> new ModelAggregate()).recordCall(safeMs);

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.incrementAiCalls();
        }
    }

    /**
     * 记录 AI 模型真实 Token 消耗并依据 {@link QwenPricingCatalog} 折算 CNY 费用。
     */
    public void recordAiTokensAndCost(String agent, String model, long promptTokens, long completionTokens) {
        recordAiTokensAndCost(agent, model, promptTokens, completionTokens, 0L);
    }

    /**
     * 记录 AI 模型真实 Token 消耗（含前缀缓存命中 {@code cachedTokens}）并依据 {@link QwenPricingCatalog} 折算 CNY 费用。
     */
    public void recordAiTokensAndCost(
        String agent,
        String model,
        long promptTokens,
        long completionTokens,
        long cachedTokens
    ) {
        String safeAgent = safeTag(agent);
        String safeModel = safeTag(model);
        long safePrompt = Math.max(0L, promptTokens);
        long safeCompletion = Math.max(0L, completionTokens);
        long safeCached = Math.max(0L, cachedTokens);
        long safeTotal = safePrompt + safeCompletion;
        double costCny = QwenPricingCatalog.estimateCostCny(safeModel, safePrompt, safeCompletion);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            if (safePrompt > 0) {
                Counter.builder(METRIC_AI_TOKENS_TOTAL)
                    .tag("agent", safeAgent)
                    .tag("model", safeModel)
                    .tag("type", "prompt")
                    .register(registry)
                    .increment(safePrompt);
            }
            if (safeCompletion > 0) {
                Counter.builder(METRIC_AI_TOKENS_TOTAL)
                    .tag("agent", safeAgent)
                    .tag("model", safeModel)
                    .tag("type", "completion")
                    .register(registry)
                    .increment(safeCompletion);
            }
            if (safeCached > 0) {
                Counter.builder(METRIC_AI_TOKENS_TOTAL)
                    .tag("agent", safeAgent)
                    .tag("model", safeModel)
                    .tag("type", "cached")
                    .register(registry)
                    .increment(safeCached);
            }
            if (safeTotal > 0) {
                Counter.builder(METRIC_AI_TOKENS_TOTAL)
                    .tag("agent", safeAgent)
                    .tag("model", safeModel)
                    .tag("type", "total")
                    .register(registry)
                    .increment(safeTotal);
            }
            if (costCny > 0.0) {
                Counter.builder(METRIC_AI_COST_CNY_TOTAL)
                    .tag("agent", safeAgent)
                    .tag("model", safeModel)
                    .register(registry)
                    .increment(costCny);
            }
        }

        modelAggregates.computeIfAbsent(safeModel, k -> new ModelAggregate())
            .recordUsage(safePrompt, safeCompletion, costCny);

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordAiTokensAndCost(safePrompt, safeCompletion, costCny);
        }
    }

    /**
     * 记录模型路由回退或策略降级计数。
     */
    public void recordAiFallback(String agent, String fromModel, String toModel, String reason) {
        String safeAgent = safeTag(agent);
        String safeFrom = safeTag(fromModel);
        String safeTo = safeTag(toModel);
        String safeReason = safeTag(reason);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Counter.builder(METRIC_AI_FALLBACK_TOTAL)
                .tag("agent", safeAgent)
                .tag("from_model", safeFrom)
                .tag("to_model", safeTo)
                .tag("reason", safeReason)
                .register(registry)
                .increment();
        }

        aiFallbackTotal.increment();

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordAiFallback();
        }
    }

    /**
     * 记录外部工具调用耗时与结果。
     */
    public void recordToolCall(String tool, String outcome, long durationMs) {
        String safeTool = safeTag(tool);
        String safeOutcome = safeTag(outcome);
        long safeMs = Math.max(0L, durationMs);
        boolean failedOrFallback = !"ok".equalsIgnoreCase(safeOutcome);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Timer.builder(METRIC_TOOL_CALL_DURATION)
                .tag("tool", safeTool)
                .tag("outcome", safeOutcome)
                .publishPercentileHistogram(true)
                .register(registry)
                .record(safeMs, TimeUnit.MILLISECONDS);
        }

        toolAggregates.computeIfAbsent(safeTool, k -> new ToolAggregate()).record(safeMs, failedOrFallback);

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordToolCall(failedOrFallback);
        }
    }

    /**
     * 记录 Redis L2 缓存请求命中状态（{@code hit}/{@code miss}/{@code stale_hit}/{@code bypass}）。
     */
    public void recordL2CacheRequest(String cache, String result) {
        String safeCache = safeTag(cache);
        String safeResult = safeTag(result);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Counter.builder(METRIC_CACHE_L2_REQUESTS)
                .tag("cache", safeCache)
                .tag("result", safeResult)
                .register(registry)
                .increment();
        }

        l2CacheAggregates.computeIfAbsent(safeCache, k -> new L2CacheAggregate()).recordRequest(safeResult);
    }

    /**
     * 记录 Redis L2 逻辑过期异步重建计数（{@code submitted}/{@code lock_skipped}/{@code success}/{@code failed}）。
     */
    public void recordL2Rebuild(String cache, String outcome) {
        String safeCache = safeTag(cache);
        String safeOutcome = safeTag(outcome);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Counter.builder(METRIC_CACHE_L2_REBUILD_TOTAL)
                .tag("cache", safeCache)
                .tag("outcome", safeOutcome)
                .register(registry)
                .increment();
        }

        l2CacheAggregates.computeIfAbsent(safeCache, k -> new L2CacheAggregate()).recordRebuild(safeOutcome);
    }

    /**
     * 记录行程质量审核得分分布。
     */
    public void recordReviewScore(String strategy, String verdict, String status, int score) {
        String safeStrategy = safeTag(strategy);
        String safeVerdict = safeTag(verdict);
        String safeStatus = safeTag(status);
        int boundedScore = Math.max(0, Math.min(100, score));

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            DistributionSummary.builder(METRIC_PLANNING_REVIEW_SCORE)
                .tag("strategy", safeStrategy)
                .tag("verdict", safeVerdict)
                .tag("status", safeStatus)
                .register(registry)
                .record(boundedScore);
        }

        reviewScoreCount.increment();
        reviewScoreSum.add(boundedScore);

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordReviewScore(boundedScore, safeVerdict, safeStatus);
        }
    }

    /**
     * 记录行程质量审核结论计数。
     */
    public void recordReviewVerdict(String verdict, String status) {
        String safeVerdict = safeTag(verdict);
        String safeStatus = safeTag(status);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Counter.builder(METRIC_PLANNING_REVIEW_VERDICT)
                .tag("verdict", safeVerdict)
                .tag("status", safeStatus)
                .register(registry)
                .increment();
        }

        verdictCounts.computeIfAbsent(safeVerdict, k -> new LongAdder()).increment();

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordReviewVerdict(safeVerdict, safeStatus);
        }
    }

    /**
     * 记录路线修复触发次数与采纳结果。
     */
    public void recordRepairTriggered(String strategy, int round, String outcome) {
        String safeStrategy = safeTag(strategy);
        String safeRound = String.valueOf(Math.max(1, round));
        String safeOutcome = safeTag(outcome);

        MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            Counter.builder(METRIC_PLANNING_REPAIR_TRIGGERED)
                .tag("strategy", safeStrategy)
                .tag("round", safeRound)
                .tag("outcome", safeOutcome)
                .register(registry)
                .increment();
        }

        repairTriggeredCount.increment();

        RunMetricsAccumulator acc = RunTraceScope.current();
        if (acc != null) {
            acc.recordRepair(round, safeOutcome);
        }
    }

    /**
     * 聚合生成当前可观测性概览视图（无外部监控后端时仍可独立提供完整快照）。
     */
    public ObservabilityOverviewVO buildOverview() {
        return buildOverview(new ObservabilityOverviewVO.RuntimeStatus(0L, false, false, false, false));
    }

    /**
     * 结合运行态开关状态，聚合生成当前可观测性概览视图。
     */
    public ObservabilityOverviewVO buildOverview(ObservabilityOverviewVO.RuntimeStatus runtimeStatus) {
        ObservabilityOverviewVO.RuntimeStatus safeRuntime = runtimeStatus != null
            ? runtimeStatus
            : new ObservabilityOverviewVO.RuntimeStatus(0L, false, false, false, false);

        return new ObservabilityOverviewVO(
            Instant.now().toString(),
            safeRuntime,
            buildPlanningSummary(),
            buildAiSummary(),
            buildCacheSummary(),
            buildToolStats(),
            runMetricsRegistry.recentSnapshots()
        );
    }

    private ObservabilityOverviewVO.PlanningSummary buildPlanningSummary() {
        long totalRuns = planningTotalRuns.sum();
        long successRuns = planningSuccessRuns.sum();
        long failedRuns = planningFailedRuns.sum();
        double avgTotalMs = totalRuns > 0 ? round2((double) planningTotalMs.sum() / totalRuns) : 0.0;
        double p95TotalMs = calculateP95Ms();

        Map<String, Double> stageAvg = new LinkedHashMap<>();
        stageAggregates.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> stageAvg.put(entry.getKey(), entry.getValue().avgMs()));

        long scoreCnt = reviewScoreCount.sum();
        double avgReviewScore = scoreCnt > 0 ? round2((double) reviewScoreSum.sum() / scoreCnt) : 0.0;
        double repairRate = totalRuns > 0 ? round4((double) repairTriggeredCount.sum() / totalRuns) : 0.0;

        Map<String, Long> verdicts = new LinkedHashMap<>();
        verdictCounts.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> verdicts.put(entry.getKey(), entry.getValue().sum()));

        return new ObservabilityOverviewVO.PlanningSummary(
            totalRuns,
            successRuns,
            failedRuns,
            avgTotalMs,
            p95TotalMs,
            Collections.unmodifiableMap(stageAvg),
            avgReviewScore,
            repairRate,
            Collections.unmodifiableMap(verdicts)
        );
    }

    private ObservabilityOverviewVO.AiSummary buildAiSummary() {
        long totalCalls = 0L;
        long totalPrompt = 0L;
        long totalCompletion = 0L;
        double totalCost = 0.0;
        List<ObservabilityOverviewVO.ModelStat> byModel = new ArrayList<>();

        List<Map.Entry<String, ModelAggregate>> entries = new ArrayList<>(modelAggregates.entrySet());
        entries.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, ModelAggregate> entry : entries) {
            ModelAggregate agg = entry.getValue();
            long calls = agg.calls.sum();
            long prompt = agg.promptTokens.sum();
            long completion = agg.completionTokens.sum();
            double cost = round6(agg.costCny.sum());
            double avgDurationMs = calls > 0 ? round2((double) agg.durationMs.sum() / calls) : 0.0;
            totalCalls += calls;
            totalPrompt += prompt;
            totalCompletion += completion;
            totalCost += cost;
            byModel.add(new ObservabilityOverviewVO.ModelStat(
                entry.getKey(), calls, prompt, completion, cost, avgDurationMs
            ));
        }

        return new ObservabilityOverviewVO.AiSummary(
            totalCalls,
            totalPrompt,
            totalCompletion,
            round6(totalCost),
            aiFallbackTotal.sum(),
            Collections.unmodifiableList(byModel)
        );
    }

    private ObservabilityOverviewVO.CacheSummary buildCacheSummary() {
        List<ObservabilityOverviewVO.CaffeineCacheStat> caffeineStats = new ArrayList<>();
        List<Map.Entry<String, Cache<?, ?>>> cacheEntries = new ArrayList<>(registeredCaches.entrySet());
        cacheEntries.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, Cache<?, ?>> entry : cacheEntries) {
            Cache<?, ?> cache = entry.getValue();
            CacheStats stats = cache.stats();
            long hitCount = stats.hitCount();
            long missCount = stats.missCount();
            long totalReqs = hitCount + missCount;
            double hitRate = totalReqs > 0 ? round4((double) hitCount / totalReqs) : 0.0;
            caffeineStats.add(new ObservabilityOverviewVO.CaffeineCacheStat(
                entry.getKey(),
                cache.estimatedSize(),
                hitCount,
                missCount,
                hitRate,
                stats.evictionCount()
            ));
        }

        List<ObservabilityOverviewVO.L2CacheStat> l2Stats = new ArrayList<>();
        List<Map.Entry<String, L2CacheAggregate>> l2Entries = new ArrayList<>(l2CacheAggregates.entrySet());
        l2Entries.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, L2CacheAggregate> entry : l2Entries) {
            L2CacheAggregate agg = entry.getValue();
            l2Stats.add(new ObservabilityOverviewVO.L2CacheStat(
                entry.getKey(),
                agg.hits.sum(),
                agg.misses.sum(),
                agg.staleHits.sum(),
                agg.bypasses.sum(),
                agg.rebuildSuccess.sum(),
                agg.rebuildFailed.sum()
            ));
        }

        return new ObservabilityOverviewVO.CacheSummary(
            Collections.unmodifiableList(caffeineStats),
            Collections.unmodifiableList(l2Stats)
        );
    }

    private List<ObservabilityOverviewVO.ToolStat> buildToolStats() {
        List<ObservabilityOverviewVO.ToolStat> stats = new ArrayList<>();
        toolAggregates.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> {
                ToolAggregate agg = entry.getValue();
                long calls = agg.calls.sum();
                double avgMs = calls > 0 ? round2((double) agg.durationMs.sum() / calls) : 0.0;
                stats.add(new ObservabilityOverviewVO.ToolStat(
                    entry.getKey(),
                    calls,
                    agg.failures.sum(),
                    avgMs,
                    agg.maxDurationMs.get()
                ));
            });
        stats.sort(Comparator.comparing(ObservabilityOverviewVO.ToolStat::tool));
        return Collections.unmodifiableList(stats);
    }

    private double calculateP95Ms() {
        long[] values;
        synchronized (recentTotalDurationsMs) {
            if (recentTotalDurationsMs.isEmpty()) {
                return 0.0;
            }
            values = new long[recentTotalDurationsMs.size()];
            int idx = 0;
            for (Long v : recentTotalDurationsMs) {
                values[idx++] = v;
            }
        }
        Arrays.sort(values);
        int index = Math.max(0, (int) Math.ceil(values.length * 0.95) - 1);
        return values[Math.min(index, values.length - 1)];
    }

    private static String safeTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.trim();
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private static final class StageAggregate {
        private final LongAdder count = new LongAdder();
        private final LongAdder totalMs = new LongAdder();

        void record(long ms) {
            count.increment();
            totalMs.add(ms);
        }

        double avgMs() {
            long c = count.sum();
            return c > 0 ? round2((double) totalMs.sum() / c) : 0.0;
        }
    }

    private static final class ModelAggregate {
        private final LongAdder calls = new LongAdder();
        private final LongAdder durationMs = new LongAdder();
        private final LongAdder promptTokens = new LongAdder();
        private final LongAdder completionTokens = new LongAdder();
        private final DoubleAdder costCny = new DoubleAdder();

        void recordCall(long ms) {
            calls.increment();
            durationMs.add(ms);
        }

        void recordUsage(long prompt, long completion, double cost) {
            promptTokens.add(prompt);
            completionTokens.add(completion);
            if (cost > 0.0 && Double.isFinite(cost)) {
                costCny.add(cost);
            }
        }
    }

    private static final class L2CacheAggregate {
        private final LongAdder hits = new LongAdder();
        private final LongAdder misses = new LongAdder();
        private final LongAdder staleHits = new LongAdder();
        private final LongAdder bypasses = new LongAdder();
        private final LongAdder rebuildSuccess = new LongAdder();
        private final LongAdder rebuildFailed = new LongAdder();

        void recordRequest(String result) {
            switch (result) {
                case "hit" -> hits.increment();
                case "miss" -> misses.increment();
                case "stale_hit" -> staleHits.increment();
                case "bypass" -> bypasses.increment();
                default -> {
                    // 忽略未知结果类型，避免脏统计
                }
            }
        }

        void recordRebuild(String outcome) {
            if ("success".equals(outcome)) {
                rebuildSuccess.increment();
            } else if ("failed".equals(outcome)) {
                rebuildFailed.increment();
            }
        }
    }

    private static final class ToolAggregate {
        private final LongAdder calls = new LongAdder();
        private final LongAdder failures = new LongAdder();
        private final LongAdder durationMs = new LongAdder();
        private final AtomicLong maxDurationMs = new AtomicLong(0L);

        void record(long ms, boolean failed) {
            calls.increment();
            durationMs.add(ms);
            if (failed) {
                failures.increment();
            }
            maxDurationMs.accumulateAndGet(ms, Math::max);
        }
    }
}
