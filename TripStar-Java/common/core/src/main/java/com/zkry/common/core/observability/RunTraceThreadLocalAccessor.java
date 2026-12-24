package com.zkry.common.core.observability;

import io.micrometer.context.ThreadLocalAccessor;

/**
 * Micrometer {@link ThreadLocalAccessor} 实现，用于跨线程/虚拟线程透传当前 {@link RunMetricsAccumulator}。
 */
public final class RunTraceThreadLocalAccessor implements ThreadLocalAccessor<RunMetricsAccumulator> {

    public static final String KEY = "tripstar.run.trace";

    @Override
    public Object key() {
        return KEY;
    }

    @Override
    public RunMetricsAccumulator getValue() {
        return RunTraceScope.current();
    }

    @Override
    public void setValue(RunMetricsAccumulator value) {
        RunTraceScope.set(value);
    }

    @Override
    public void setValue() {
        RunTraceScope.clear();
    }
}
