package com.zkry.common.core.concurrency;

import com.zkry.common.core.observability.RunMetricsAccumulator;
import com.zkry.common.core.observability.RunTraceScope;
import com.zkry.common.core.observability.RunTraceThreadLocalAccessor;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.context.integration.Slf4jThreadLocalAccessor;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.slf4j.MDC;

/**
 * 统一的跨线程/Java 21 虚拟线程上下文透传助手。
 *
 * <p>同时传播：
 * <ul>
 *   <li>Micrometer {@link ContextSnapshot}（覆盖 Observation/OTel TraceContext 及全部已注册 {@code ThreadLocalAccessor}）；</li>
 *   <li>SLF4J {@link MDC}（{@code traceId}/{@code spanId} 等，兼顾 {@link Slf4jThreadLocalAccessor} 与显式双保险备份）；</li>
 *   <li>{@link RunTraceScope}（{@link RunMetricsAccumulator} 跨虚拟线程共享引用）。</li>
 * </ul>
 */
public final class TripstarContextPropagation {

    private static final ContextSnapshotFactory SNAPSHOT_FACTORY = initSnapshotFactory();

    private TripstarContextPropagation() {
    }

    private static ContextSnapshotFactory initSnapshotFactory() {
        ensureAccessorsRegistered();
        return ContextSnapshotFactory.builder().build();
    }

    /**
     * 确保 {@link RunTraceThreadLocalAccessor} 与 {@link Slf4jThreadLocalAccessor} 已注册至全局 {@link ContextRegistry}。
     */
    public static void ensureAccessorsRegistered() {
        ContextRegistry registry = ContextRegistry.getInstance();
        synchronized (ContextRegistry.class) {
            boolean hasRunTrace = registry.getThreadLocalAccessors().stream()
                .anyMatch(accessor -> RunTraceThreadLocalAccessor.KEY.equals(accessor.key()));
            if (!hasRunTrace) {
                registry.registerThreadLocalAccessor(new RunTraceThreadLocalAccessor());
            }
            boolean hasSlf4j = registry.getThreadLocalAccessors().stream()
                .anyMatch(accessor -> Slf4jThreadLocalAccessor.KEY.equals(accessor.key()));
            if (!hasSlf4j) {
                registry.registerThreadLocalAccessor(new Slf4jThreadLocalAccessor());
            }
        }
    }

    /**
     * 在当前提交线程捕获上下文，并包装为在目标线程自动恢复与清理的 {@link Runnable}。
     */
    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task must not be null");
        CapturedContext captured = capture();
        return () -> captured.run(task);
    }

    /**
     * 在当前提交线程捕获上下文，并包装为在目标线程自动恢复与清理的 {@link Supplier}。
     */
    public static <T> Supplier<T> wrap(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier must not be null");
        CapturedContext captured = capture();
        return () -> captured.supply(supplier);
    }

    /**
     * 在当前提交线程捕获上下文，并包装为在目标线程自动恢复与清理的 {@link Callable}。
     */
    public static <T> Callable<T> wrapCallable(Callable<T> callable) {
        Objects.requireNonNull(callable, "callable must not be null");
        CapturedContext captured = capture();
        return () -> captured.call(callable);
    }

    /**
     * 包装 {@link Executor}，使其每次 {@code execute} 均自动捕获提交线程上下文并在执行线程恢复与清理。
     */
    public static Executor wrapExecutor(Executor delegate) {
        Objects.requireNonNull(delegate, "delegate must not be null");
        return command -> delegate.execute(wrap(command));
    }

    private static CapturedContext capture() {
        ContextSnapshot snapshot = SNAPSHOT_FACTORY.captureAll();
        Map<String, String> mdcBackup = MDC.getCopyOfContextMap();
        RunMetricsAccumulator accumulatorBackup = RunTraceScope.current();
        return new CapturedContext(snapshot, mdcBackup, accumulatorBackup);
    }

    private static final class CapturedContext {
        private final ContextSnapshot snapshot;
        private final Map<String, String> mdcBackup;
        private final RunMetricsAccumulator accumulatorBackup;

        private CapturedContext(
            ContextSnapshot snapshot,
            Map<String, String> mdcBackup,
            RunMetricsAccumulator accumulatorBackup
        ) {
            this.snapshot = snapshot;
            this.mdcBackup = mdcBackup;
            this.accumulatorBackup = accumulatorBackup;
        }

        private void run(Runnable task) {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            RunMetricsAccumulator previousAccumulator = RunTraceScope.current();
            try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                applyFallbackContext();
                task.run();
            } finally {
                restorePrevious(previousMdc, previousAccumulator);
            }
        }

        private <T> T supply(Supplier<T> supplier) {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            RunMetricsAccumulator previousAccumulator = RunTraceScope.current();
            try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                applyFallbackContext();
                return supplier.get();
            } finally {
                restorePrevious(previousMdc, previousAccumulator);
            }
        }

        private <T> T call(Callable<T> callable) throws Exception {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            RunMetricsAccumulator previousAccumulator = RunTraceScope.current();
            try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                applyFallbackContext();
                return callable.call();
            } finally {
                restorePrevious(previousMdc, previousAccumulator);
            }
        }

        private void applyFallbackContext() {
            if (mdcBackup != null) {
                if (MDC.get("traceId") == null && mdcBackup.containsKey("traceId")) {
                    MDC.setContextMap(mdcBackup);
                } else {
                    for (Map.Entry<String, String> entry : mdcBackup.entrySet()) {
                        if (entry.getValue() != null && MDC.get(entry.getKey()) == null) {
                            MDC.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
            }
            if (accumulatorBackup != null && RunTraceScope.current() == null) {
                RunTraceScope.set(accumulatorBackup);
            }
        }

        private static void restorePrevious(
            Map<String, String> previousMdc,
            RunMetricsAccumulator previousAccumulator
        ) {
            if (previousAccumulator == null) {
                RunTraceScope.clear();
            } else {
                RunTraceScope.set(previousAccumulator);
            }
            if (previousMdc == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousMdc);
            }
        }
    }
}
