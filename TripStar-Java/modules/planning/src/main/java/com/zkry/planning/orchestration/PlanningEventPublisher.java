package com.zkry.planning.orchestration;

import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;

/**
 * 阶段事件广播：业务层只产出事件，具体传输（SSE/日志）由监听器决定。
 *
 * <p>按任务保留有界事件历史（支持晚连接全量补发与 {@code Last-Event-ID} 断点续传）。
 */
@Service
public class PlanningEventPublisher {

    private static final int MAX_EVENTS_PER_JOB = 64;
    private static final int MAX_RETAINED_FINISHED_JOBS = 128;

    /** 传输层监听器：app 模块用 SSE 实现，测试可注入收集器。 */
    public interface Listener {
        void onEvent(PlanningEvent event);

        default void onFinish(String jobId) {
        }
    }

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final Map<String, List<PlanningEvent>> eventHistories = new ConcurrentHashMap<>();
    private final Deque<String> finishedJobOrder = new ArrayDeque<>();

    public void register(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void publish(
        PlanningJob job,
        PlanningStage stage,
        String status,
        String message,
        int progress,
        Map<String, Object> detail
    ) {
        long seq = sequences.computeIfAbsent(job.id(), key -> new AtomicLong()).incrementAndGet();
        PlanningEvent event = new PlanningEvent(
            job.id(), seq, stage, status, message, progress,
            System.currentTimeMillis() - job.createdAt(),
            detail == null ? Map.of() : detail
        );
        List<PlanningEvent> history = eventHistories.computeIfAbsent(job.id(), key -> new CopyOnWriteArrayList<>());
        history.add(event);
        while (history.size() > MAX_EVENTS_PER_JOB) {
            history.remove(0);
        }
        for (Listener listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (Exception ignored) {
                // 单个监听器失败不影响主流程。
            }
        }
    }

    public Optional<PlanningEvent> lastEvent(String jobId) {
        List<PlanningEvent> history = eventHistories.get(jobId);
        if (history == null || history.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(history.get(history.size() - 1));
    }

    /**
     * 获取指定任务在 {@code lastEventSeq} 之后的所有历史事件；
     * 若 {@code lastEventSeq <= 0} 则返回全部已缓冲事件，供晚订阅或断线重连补发。
     */
    public List<PlanningEvent> eventsSince(String jobId, long lastEventSeq) {
        List<PlanningEvent> history = eventHistories.get(jobId);
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        List<PlanningEvent> result = new ArrayList<>();
        for (PlanningEvent event : history) {
            if (event.seq() > lastEventSeq) {
                result.add(event);
            }
        }
        return List.copyOf(result);
    }

    public void finish(String jobId) {
        for (Listener listener : listeners) {
            try {
                listener.onFinish(jobId);
            } catch (Exception ignored) {
                // ignore
            }
        }
        sequences.remove(jobId);
        synchronized (finishedJobOrder) {
            finishedJobOrder.addLast(jobId);
            while (finishedJobOrder.size() > MAX_RETAINED_FINISHED_JOBS) {
                String evicted = finishedJobOrder.pollFirst();
                if (evicted != null) {
                    eventHistories.remove(evicted);
                }
            }
        }
    }
}
