package com.zkry.common.core.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.zkry.common.core.observability.RunMetricsAccumulator;
import com.zkry.common.core.observability.RunTraceScope;
import com.zkry.common.core.observability.TraceContextSupport;
import com.zkry.common.core.observability.TripstarMetrics;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class ParallelTaskRunnerTraceTest {

    @AfterEach
    void cleanupThreadContext() {
        RunTraceScope.clear();
        MDC.clear();
    }

    @Test
    void nestedVirtualThreadsInheritSameTraceIdAndSharedAccumulator() {
        String rootTraceId = "trace-nested-virtual-001";
        String rootSpanId = "span-root-01";
        TripstarMetrics metrics = new TripstarMetrics();
        RunMetricsAccumulator rootAccumulator = RunMetricsAccumulator.start("job-nested-1", rootTraceId);
        List<String> observedTraceIds = new CopyOnWriteArrayList<>();
        List<String> observedSpanIds = new CopyOnWriteArrayList<>();
        List<RunMetricsAccumulator> observedAccumulators = new CopyOnWriteArrayList<>();

        MDC.put(TraceContextSupport.TRACE_ID_MDC_KEY, rootTraceId);
        MDC.put(TraceContextSupport.SPAN_ID_MDC_KEY, rootSpanId);
        try (RunTraceScope.Scope ignored = RunTraceScope.open(rootAccumulator);
             ParallelTaskRunner outer = ParallelTaskRunner.open("outer-enrichment")) {

            var branchA = outer.submit("branch-a", Duration.ofSeconds(3), () -> {
                observedTraceIds.add(TraceContextSupport.currentTraceId());
                observedSpanIds.add(TraceContextSupport.currentSpanId());
                observedAccumulators.add(RunTraceScope.current());
                metrics.recordToolCall("amap_poi", "ok", 25);

                try (ParallelTaskRunner inner = ParallelTaskRunner.open("inner-hotel")) {
                    var leaf1 = inner.submit("leaf-1", Duration.ofSeconds(2), () -> {
                        observedTraceIds.add(TraceContextSupport.currentTraceId());
                        observedSpanIds.add(TraceContextSupport.currentSpanId());
                        observedAccumulators.add(RunTraceScope.current());
                        metrics.recordAiCall("hotel-helper", "qwen3.8-flash", "fast", "success", 80);
                        metrics.recordAiTokensAndCost("hotel-helper", "qwen3.8-flash", 1000, 1000);
                        return "ok-1";
                    }, "fallback");

                    var leaf2 = inner.submit("leaf-2", Duration.ofSeconds(2), () -> {
                        observedTraceIds.add(TraceContextSupport.currentTraceId());
                        observedSpanIds.add(TraceContextSupport.currentSpanId());
                        observedAccumulators.add(RunTraceScope.current());
                        metrics.recordToolCall("live_hotel", "fallback", 15);
                        return "ok-2";
                    }, "fallback");

                    return leaf1.await() + "+" + leaf2.await();
                }
            }, "fallback-a");

            var branchB = outer.submit("branch-b", Duration.ofSeconds(3), () -> {
                observedTraceIds.add(TraceContextSupport.currentTraceId());
                observedSpanIds.add(TraceContextSupport.currentSpanId());
                observedAccumulators.add(RunTraceScope.current());
                metrics.recordAiCall("weather-helper", "qwen4-max", "primary", "success", 120);
                metrics.recordAiTokensAndCost("weather-helper", "qwen4-max", 1000, 500);
                return "ok-b";
            }, "fallback-b");

            assertThat(branchA.await()).isEqualTo("ok-1+ok-2");
            assertThat(branchB.await()).isEqualTo("ok-b");
        }

        // 所有层级虚拟线程均继承相同 traceId / spanId 与同一个 RunMetricsAccumulator 引用
        assertThat(observedTraceIds).hasSize(4).containsOnly(rootTraceId);
        assertThat(observedSpanIds).hasSize(4).containsOnly(rootSpanId);
        assertThat(observedAccumulators).hasSize(4);
        assertThat(observedAccumulators).allSatisfy(acc -> assertThat(acc).isSameAs(rootAccumulator));

        // 原子累积校验：2 次 AI 调用、2 次 Tool 调用（1 次 fallback）
        assertThat(rootAccumulator.getAiCalls()).isEqualTo(2);
        assertThat(rootAccumulator.getPromptTokens()).isEqualTo(2000L);
        assertThat(rootAccumulator.getCompletionTokens()).isEqualTo(1500L);
        // qwen3.8-flash(1000,1000)=0.00165 + qwen4-max(1000,500)=0.0072 => 0.00885
        assertThat(rootAccumulator.getCostCny()).isCloseTo(0.00885, within(1e-9));
        assertThat(rootAccumulator.getToolCalls()).isEqualTo(2);
        assertThat(rootAccumulator.getToolFailures()).isEqualTo(1);
    }

    @Test
    void restoresPreExistingMdcAndScopeWithoutLeakingOnReusedThreads() throws Exception {
        RunMetricsAccumulator callerAcc = RunMetricsAccumulator.start("caller", "caller-trace");
        RunMetricsAccumulator workerPreExistingAcc = RunMetricsAccumulator.start("worker-old", "worker-old-trace");

        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        try {
            // 先在工作线程预设其原有上下文
            singleWorker.submit(() -> {
                MDC.put(TraceContextSupport.TRACE_ID_MDC_KEY, "worker-old-trace");
                RunTraceScope.set(workerPreExistingAcc);
            }).get();

            // 在调用线程设置新上下文并 wrap 任务提交至同一复用工作线程
            MDC.put(TraceContextSupport.TRACE_ID_MDC_KEY, "caller-trace");
            try (RunTraceScope.Scope ignored = RunTraceScope.open(callerAcc)) {
                Executor wrappedExecutor = TripstarContextPropagation.wrapExecutor(singleWorker);
                Future<String> future = singleWorker.submit(TripstarContextPropagation.wrapCallable(() -> {
                    assertThat(RunTraceScope.current()).isSameAs(callerAcc);
                    return TraceContextSupport.currentTraceId();
                }));
                assertThat(future.get()).isEqualTo("caller-trace");

                wrappedExecutor.execute(() -> assertThat(TraceContextSupport.currentTraceId()).isEqualTo("caller-trace"));
            }

            // 确认工作线程在 wrap 任务结束后严格还原为之前的上下文，未泄漏 caller-trace
            String afterTrace = singleWorker.submit(() -> {
                assertThat(RunTraceScope.current()).isSameAs(workerPreExistingAcc);
                return MDC.get(TraceContextSupport.TRACE_ID_MDC_KEY);
            }).get();
            assertThat(afterTrace).isEqualTo("worker-old-trace");
        } finally {
            singleWorker.shutdownNow();
        }
    }
}
