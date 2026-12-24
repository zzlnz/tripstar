package com.zkry.common.core.observability;

/**
 * 基于 {@link ThreadLocal} 的单次规划 {@link RunMetricsAccumulator} 作用域管理。
 *
 * <p>配合 {@link RunTraceThreadLocalAccessor} 与 {@code TripstarContextPropagation}，
 * 可在 Java 21 虚拟线程边界自动捕获与恢复。
 */
public final class RunTraceScope {

    private static final ThreadLocal<RunMetricsAccumulator> CURRENT = new ThreadLocal<>();

    private RunTraceScope() {
    }

    public static RunMetricsAccumulator current() {
        return CURRENT.get();
    }

    public static void set(RunMetricsAccumulator accumulator) {
        if (accumulator == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(accumulator);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 打开作用域并自动保存/还原外层绑定的 {@link RunMetricsAccumulator}。
     */
    public static Scope open(RunMetricsAccumulator accumulator) {
        RunMetricsAccumulator previous = CURRENT.get();
        set(accumulator);
        return () -> set(previous);
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
