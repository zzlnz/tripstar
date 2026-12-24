package com.zkry.common.core.observability;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 固定容量的最近规划运行快照环形缓冲（默认容量 50）。
 */
@Component
public class RunMetricsRegistry {

    public static final int DEFAULT_CAPACITY = 50;

    private final int maxCapacity;
    private final Deque<RunMetricsSnapshot> buffer;

    public RunMetricsRegistry() {
        this(DEFAULT_CAPACITY);
    }

    public RunMetricsRegistry(int maxCapacity) {
        this.maxCapacity = Math.max(1, maxCapacity);
        this.buffer = new ArrayDeque<>(this.maxCapacity);
    }

    public synchronized void record(RunMetricsSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        while (buffer.size() >= maxCapacity) {
            buffer.pollFirst();
        }
        buffer.addLast(snapshot);
    }

    /**
     * 按时间倒序（最新在前）返回全部保留的规划快照。
     */
    public synchronized List<RunMetricsSnapshot> recentSnapshots() {
        return recentSnapshots(maxCapacity);
    }

    /**
     * 按时间倒序（最新在前）返回最多 {@code limit} 条规划快照。
     */
    public synchronized List<RunMetricsSnapshot> recentSnapshots(int limit) {
        if (limit <= 0 || buffer.isEmpty()) {
            return List.of();
        }
        int target = Math.min(limit, buffer.size());
        List<RunMetricsSnapshot> result = new ArrayList<>(target);
        Iterator<RunMetricsSnapshot> it = buffer.descendingIterator();
        while (it.hasNext() && result.size() < target) {
            result.add(it.next());
        }
        return Collections.unmodifiableList(result);
    }

    public synchronized int size() {
        return buffer.size();
    }

    public int capacity() {
        return maxCapacity;
    }

    public synchronized void clear() {
        buffer.clear();
    }
}
