package com.zkry.planning.orchestration;

import com.zkry.common.core.observability.TraceContextSupport;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 阶段事件广播：业务层只产出事件，具体传输（SSE/日志）由监听器决定。
 *
 * <p>采用 L1 本地有界缓冲 + L2 外置事件流（{@link PlanningEventStore}，Redis Stream）双层结构：
 * <ul>
 *   <li>写入时同步落入本地 L1 与 Redis Stream，重启或跨实例不丢失历史事件；</li>
 *   <li>读取 {@link #eventsSince(String, long)} 时优先从 Redis Stream 续传，支持跨实例断点补发；Redis 不可用时平滑降级 L1；</li>
 *   <li>重启恢复续跑任务时自动续接历史最大 {@code seq}，防止前端按序号去重丢失事件。</li>
 * </ul>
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
    private final PlanningEventStore eventStore;

    public PlanningEventPublisher() {
        this((PlanningEventStore) null);
    }

    @Autowired
    public PlanningEventPublisher(ObjectProvider<PlanningEventStore> eventStoreProvider) {
        this(eventStoreProvider == null ? null : eventStoreProvider.getIfAvailable());
    }

    public PlanningEventPublisher(PlanningEventStore eventStore) {
        this.eventStore = eventStore;
    }

    public boolean hasExternalEventStore() {
        return eventStore != null && eventStore.isEnabled();
    }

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
        long seq = nextSeq(job.id());
        String traceId = TraceContextSupport.currentTraceIdOrEmpty();
        PlanningEvent event = new PlanningEvent(
            job.id(), seq, stage, status, message, progress,
            Math.max(0L, System.currentTimeMillis() - job.createdAt()),
            detail == null ? Map.of() : detail,
            traceId
        );
        List<PlanningEvent> history = eventHistories.computeIfAbsent(job.id(), key -> new CopyOnWriteArrayList<>());
        history.add(event);
        while (history.size() > MAX_EVENTS_PER_JOB) {
            history.remove(0);
        }
        if (hasExternalEventStore()) {
            eventStore.append(event);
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
        if (hasExternalEventStore()) {
            Optional<PlanningEvent> remote = eventStore.lastEvent(jobId);
            if (remote.isPresent()) {
                return remote;
            }
        }
        List<PlanningEvent> history = eventHistories.get(jobId);
        if (history == null || history.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(history.get(history.size() - 1));
    }

    /**
     * 获取指定任务在 {@code lastEventSeq} 之后的所有历史事件；
     * 若 {@code lastEventSeq <= 0} 则返回全部已缓冲事件，供晚订阅、重启后或跨实例断线重连补发。
     */
    public List<PlanningEvent> eventsSince(String jobId, long lastEventSeq) {
        if (hasExternalEventStore()) {
            Optional<List<PlanningEvent>> remote = eventStore.readSince(jobId, lastEventSeq);
            if (remote.isPresent()) {
                return remote.get();
            }
        }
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

    /**
     * 读取外置事件流中的终态标记（用于跨实例 SSE 连接感知其他实例已结束任务）。
     */
    public Optional<PlanningEventStore.TerminalMarker> externalTerminalMarker(String jobId) {
        if (!hasExternalEventStore()) {
            return Optional.empty();
        }
        return eventStore.readTerminalMarker(jobId);
    }

    /**
     * 单次增量拉取外置事件流（阶段事件 + 终态标记 + 新游标）。
     */
    public PlanningEventStore.StreamBatch pollExternalStream(String jobId, String lastRecordId, long lastEventSeq) {
        if (!hasExternalEventStore()) {
            return new PlanningEventStore.StreamBatch(List.of(), null, lastRecordId);
        }
        return eventStore.readIncremental(jobId, lastRecordId, lastEventSeq);
    }

    public void finish(String jobId) {
        PlanningEvent last = lastEvent(jobId).orElse(null);
        String finalStage = last != null && last.stage() != null ? last.stage().name() : PlanningStage.COMPLETED.name();
        String finalStatus = last != null && last.status() != null ? last.status() : "completed";
        if (hasExternalEventStore()) {
            eventStore.appendFinish(jobId, finalStage, finalStatus);
        }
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

    private long nextSeq(String jobId) {
        AtomicLong counter = sequences.computeIfAbsent(jobId, key -> {
            long initial = 0L;
            if (hasExternalEventStore()) {
                initial = eventStore.lastEvent(key).map(PlanningEvent::seq).orElse(0L);
            }
            return new AtomicLong(initial);
        });
        return counter.incrementAndGet();
    }
}
