package com.zkry.common.core.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class QwenPricingCatalogTest {

    @Test
    void resolvesAllCatalogModelPrefixesAndFallbacks() {
        assertThat(QwenPricingCatalog.resolvePricing("qwen4-max"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0024, 0.0096));
        assertThat(QwenPricingCatalog.resolvePricing("QWEN4-MAX-latest"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0024, 0.0096));
        assertThat(QwenPricingCatalog.resolvePricing("qwen-max-2025"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0024, 0.0096));

        assertThat(QwenPricingCatalog.resolvePricing("qwen-plus"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0008, 0.0020));

        assertThat(QwenPricingCatalog.resolvePricing("qwen3.8-flash"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.00015, 0.0015));
        assertThat(QwenPricingCatalog.resolvePricing("qwen-flash"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.00015, 0.0015));
        assertThat(QwenPricingCatalog.resolvePricing("qwen-turbo-latest"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.00015, 0.0015));

        assertThat(QwenPricingCatalog.resolvePricing("qwen-vl-max"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0030, 0.0090));

        assertThat(QwenPricingCatalog.resolvePricing("text-embedding-v3"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0005, 0.0));
        assertThat(QwenPricingCatalog.resolvePricing("text-embedding-v4"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0005, 0.0));

        // 兜底模型
        assertThat(QwenPricingCatalog.resolvePricing("unknown-model"))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0010, 0.0040));
        assertThat(QwenPricingCatalog.resolvePricing("  "))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0010, 0.0040));
        assertThat(QwenPricingCatalog.resolvePricing(null))
            .isEqualTo(new QwenPricingCatalog.ModelPricing(0.0010, 0.0040));
    }

    @Test
    void estimatesCostInCnyAccuratelyAndClampsNegativeTokens() {
        double maxCost = QwenPricingCatalog.estimateCostCny("qwen4-max", 2000, 1000);
        // 2000 * 0.0024 / 1000 + 1000 * 0.0096 / 1000 = 0.0048 + 0.0096 = 0.0144
        assertThat(maxCost).isCloseTo(0.0144, within(1e-9));

        double embCost = QwenPricingCatalog.estimateCostCny("text-embedding-v3", 4000, 500);
        // 仅计输入 Token
        assertThat(embCost).isCloseTo(0.0020, within(1e-9));

        double zeroCost = QwenPricingCatalog.estimateCostCny("qwen-plus", -100, -50);
        assertThat(zeroCost).isEqualTo(0.0);
    }

    @Test
    void tripstarMetricsWorksInZeroDependencyPojoModeAndBindsMeterRegistry() {
        TripstarMetrics metrics = new TripstarMetrics();
        Cache<String, String> cache = Caffeine.newBuilder().recordStats().build();
        cache.put("k1", "v1");
        cache.getIfPresent("k1");
        cache.getIfPresent("missing");
        metrics.registerCaffeineCache("test_cache", cache);

        RunMetricsAccumulator acc = RunMetricsAccumulator.start("run-1", "trace-abc");
        try (RunTraceScope.Scope ignored = RunTraceScope.open(acc)) {
            metrics.recordPlanningStage("RESEARCHING", "hybrid", "ok", 120);
            metrics.recordAiCall("route-select", "qwen4-max", "primary", "success", 340);
            metrics.recordAiTokensAndCost("route-select", "qwen4-max", 1000, 500);
            metrics.recordAiFallback("route-select", "qwen3.8-flash", "qwen4-max", "timeout");
            metrics.recordToolCall("amap_poi", "ok", 55);
            metrics.recordL2CacheRequest("poi_logical", "hit");
            metrics.recordL2Rebuild("poi_logical", "success");
            metrics.recordReviewScore("hybrid", "pass", "ai", 91);
            metrics.recordReviewVerdict("pass", "ai");
            metrics.recordRepairTriggered("hybrid", 1, "improved");
            metrics.recordPlanningCompleted("hybrid", "ok", 950);
        }
        metrics.getRunMetricsRegistry().record(acc.toSnapshot());

        // 零 MeterRegistry 模式下不抛异常，且累积器与概览完整可用
        assertThat(acc.getAiCalls()).isEqualTo(1);
        assertThat(acc.getPromptTokens()).isEqualTo(1000L);
        assertThat(acc.getCompletionTokens()).isEqualTo(500L);
        assertThat(acc.getCostCny()).isCloseTo(0.0072, within(1e-9));

        ObservabilityOverviewVO overview = metrics.buildOverview();
        assertThat(overview.planning().totalRuns()).isEqualTo(1);
        assertThat(overview.ai().totalCalls()).isEqualTo(1);
        assertThat(overview.ai().fallbackCount()).isEqualTo(1);
        assertThat(overview.cache().caffeine()).hasSize(1);
        assertThat(overview.cache().caffeine().get(0).hitCount()).isEqualTo(1);
        assertThat(overview.cache().redisL2()).hasSize(1);
        assertThat(overview.tools()).hasSize(1);
        assertThat(overview.recentRuns()).hasSize(1);

        // 延迟绑定 MeterRegistry 后自动挂载已注册 Caffeine 缓存并可继续写入
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        metrics.bindMeterRegistry(registry);
        assertThat(registry.find("cache.gets").tag("cache", "test_cache").meters()).isNotEmpty();

        metrics.recordAiCall("review", "qwen-plus", "primary", "success", 210);
        assertThat(registry.find(TripstarMetrics.METRIC_AI_CALL_DURATION).timer()).isNotNull();
    }

    @Test
    void runMetricsRegistryRetainsLatestFiftyInReverseOrder() {
        RunMetricsRegistry registry = new RunMetricsRegistry();
        for (int i = 1; i <= 60; i++) {
            RunMetricsAccumulator acc = RunMetricsAccumulator.start("run-" + i, "trace-" + i);
            acc.markCompleted("ok", i * 10L);
            registry.record(acc.toSnapshot());
        }
        assertThat(registry.size()).isEqualTo(50);
        assertThat(registry.recentSnapshots().get(0).runId()).isEqualTo("run-60");
        assertThat(registry.recentSnapshots().get(49).runId()).isEqualTo("run-11");
    }
}
