package com.zkry.api.planning;

import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.orchestration.PlanningEventPublisher;
import com.zkry.planning.orchestration.PlanningEventStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 生产级 SSE 传输层：订阅 v2 规划任务阶段事件流。
 *
 * <p>工程化保障：
 * <ol>
 *   <li>支持 {@code Last-Event-ID} 断点续传与跨实例历史阶段回放（L2 Redis Stream + L1 降级）；</li>
 *   <li>单连接按 {@code seq} 严格单调去重，杜绝本地广播与跨实例 Stream 尾随并发推送重复事件；</li>
 *   <li>多实例部署时通过后台轻量增量拉取 Redis Stream，实现实例 A 产出事件、实例 B 实时推送并优雅闭合；</li>
 *   <li>15 秒定时 {@code ping} 心跳保活、5 分钟有界超时与发送异常即时剔除，杜绝僵尸连接泄漏。</li>
 * </ol>
 */
@Component
public class SsePlanningEventSink implements PlanningEventPublisher.Listener {

    private static final Logger log = LoggerFactory.getLogger(SsePlanningEventSink.class);
    static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    static final long HEARTBEAT_INTERVAL_SEC = 15L;
    static final long STREAM_POLL_INTERVAL_MS = 300L;
    static final long RECONNECT_TIME_MS = 2000L;

    private final Map<String, List<EmitterSlot>> emitters = new ConcurrentHashMap<>();
    private final Map<String, String> streamCursors = new ConcurrentHashMap<>();
    private final PlanningEventPublisher publisher;
    private final ScheduledExecutorService scheduler;

    @Autowired
    public SsePlanningEventSink(PlanningEventPublisher publisher) {
        this(publisher, true);
    }

    SsePlanningEventSink(PlanningEventPublisher publisher, boolean enableBackgroundTasks) {
        this.publisher = publisher;
        publisher.register(this);
        if (enableBackgroundTasks) {
            this.scheduler = Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "tripstar-sse-worker");
                t.setDaemon(true);
                return t;
            });
            this.scheduler.scheduleWithFixedDelay(
                this::broadcastHeartbeat,
                HEARTBEAT_INTERVAL_SEC,
                HEARTBEAT_INTERVAL_SEC,
                TimeUnit.SECONDS
            );
            this.scheduler.scheduleWithFixedDelay(
                this::pollExternalStreams,
                STREAM_POLL_INTERVAL_MS,
                STREAM_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            );
        } else {
            this.scheduler = null;
        }
    }

    public SseEmitter subscribe(String jobId) {
        return subscribe(jobId, null, null);
    }

    public SseEmitter subscribe(String jobId, Long lastEventId, PlanningJob currentJob) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        long sinceSeq = lastEventId == null || lastEventId < 0 ? 0L : lastEventId;
        EmitterSlot slot = new EmitterSlot(emitter, sinceSeq);

        Optional<PlanningEventStore.TerminalMarker> externalDone = publisher.externalTerminalMarker(jobId);
        boolean alreadyTerminal = isTerminal(currentJob) || externalDone.isPresent();
        if (!alreadyTerminal) {
            emitters.computeIfAbsent(jobId, key -> new CopyOnWriteArrayList<>()).add(slot);
            Runnable cleanup = () -> removeSlot(jobId, slot);
            emitter.onCompletion(cleanup);
            emitter.onTimeout(cleanup);
            emitter.onError(error -> cleanup.run());
        }

        List<PlanningEvent> replay = publisher.eventsSince(jobId, sinceSeq);
        for (PlanningEvent event : replay) {
            if (!sendStage(jobId, slot, event)) {
                return emitter;
            }
        }
        if (alreadyTerminal) {
            String finalStage = currentJob != null && currentJob.stage() != null
                ? currentJob.stage().name()
                : externalDone.map(PlanningEventStore.TerminalMarker::stage).orElse(PlanningStage.COMPLETED.name());
            String finalStatus = currentJob != null && currentJob.status() != null && !currentJob.status().isBlank()
                ? currentJob.status()
                : externalDone.map(PlanningEventStore.TerminalMarker::status).orElse("completed");
            finishSlot(jobId, slot, finalStage, finalStatus);
        }
        return emitter;
    }

    @Override
    public void onEvent(PlanningEvent event) {
        for (EmitterSlot slot : emitters.getOrDefault(event.jobId(), List.of())) {
            sendStage(event.jobId(), slot, event);
        }
    }

    @Override
    public void onFinish(String jobId) {
        PlanningEvent last = publisher.lastEvent(jobId).orElse(null);
        String finalStage = last != null && last.stage() != null ? last.stage().name() : PlanningStage.COMPLETED.name();
        String finalStatus = last != null && last.status() != null ? last.status() : "completed";
        closeJobSlots(jobId, finalStage, finalStatus);
    }

    /**
     * 跨实例 Redis Stream 增量尾随：当存在活跃 SSE 连接且启用了外置事件流时，
     * 增量拉取其他实例写入的阶段事件与终态标记并推送给本实例持有的连接。
     */
    void pollExternalStreams() {
        if (!publisher.hasExternalEventStore() || emitters.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<EmitterSlot>> entry : emitters.entrySet()) {
            String jobId = entry.getKey();
            List<EmitterSlot> slots = entry.getValue();
            if (slots == null || slots.isEmpty()) {
                continue;
            }
            long minSentSeq = Long.MAX_VALUE;
            for (EmitterSlot slot : slots) {
                minSentSeq = Math.min(minSentSeq, slot.lastSentSeq.get());
            }
            if (minSentSeq == Long.MAX_VALUE) {
                continue;
            }
            try {
                String cursor = streamCursors.get(jobId);
                PlanningEventStore.StreamBatch batch = publisher.pollExternalStream(jobId, cursor, minSentSeq);
                if (batch.lastRecordId() != null && !batch.lastRecordId().isBlank()) {
                    streamCursors.put(jobId, batch.lastRecordId());
                }
                for (PlanningEvent event : batch.events()) {
                    for (EmitterSlot slot : slots) {
                        sendStage(jobId, slot, event);
                    }
                }
                if (batch.terminalMarker() != null) {
                    closeJobSlots(jobId, batch.terminalMarker().stage(), batch.terminalMarker().status());
                }
            } catch (Exception ex) {
                log.debug("[PlanV2][SSE] 跨实例 Stream 尾随异常 jobId={} reason={}", jobId, ex.getMessage());
            }
        }
    }

    void broadcastHeartbeat() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, List<EmitterSlot>> entry : emitters.entrySet()) {
            String jobId = entry.getKey();
            for (EmitterSlot slot : entry.getValue()) {
                if (slot.closed.get()) {
                    continue;
                }
                synchronized (slot) {
                    if (slot.closed.get()) {
                        continue;
                    }
                    try {
                        slot.emitter.send(SseEmitter.event()
                            .name("ping")
                            .data(Map.of("jobId", jobId, "ts", now), MediaType.APPLICATION_JSON));
                    } catch (IOException | IllegalStateException ex) {
                        log.debug("[PlanV2][SSE] 心跳失败，清理连接 jobId={} reason={}", jobId, ex.getMessage());
                        slot.closed.set(true);
                        removeSlot(jobId, slot);
                        safeComplete(slot.emitter);
                    }
                }
            }
        }
    }

    public int activeConnectionCount() {
        return emitters.values().stream().mapToInt(List::size).sum();
    }

    public int activeConnectionCount(String jobId) {
        return emitters.getOrDefault(jobId, List.of()).size();
    }

    @PreDestroy
    public void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        for (List<EmitterSlot> list : emitters.values()) {
            for (EmitterSlot slot : list) {
                slot.closed.set(true);
                safeComplete(slot.emitter);
            }
        }
        emitters.clear();
    }

    private void closeJobSlots(String jobId, String finalStage, String finalStatus) {
        streamCursors.remove(jobId);
        List<EmitterSlot> list = emitters.remove(jobId);
        if (list == null) {
            return;
        }
        for (EmitterSlot slot : list) {
            finishSlot(jobId, slot, finalStage, finalStatus);
        }
    }

    private void finishSlot(String jobId, EmitterSlot slot, String finalStage, String finalStatus) {
        synchronized (slot) {
            if (!slot.closed.compareAndSet(false, true)) {
                return;
            }
            sendDone(jobId, slot.emitter, finalStage, finalStatus);
            safeComplete(slot.emitter);
        }
    }

    private boolean sendStage(String jobId, EmitterSlot slot, PlanningEvent event) {
        if (slot.closed.get() || event.seq() <= slot.lastSentSeq.get()) {
            return true;
        }
        synchronized (slot) {
            if (slot.closed.get() || event.seq() <= slot.lastSentSeq.get()) {
                return true;
            }
            try {
                slot.emitter.send(SseEmitter.event()
                    .id(String.valueOf(event.seq()))
                    .name("stage")
                    .reconnectTime(RECONNECT_TIME_MS)
                    .data(event, MediaType.APPLICATION_JSON));
                slot.lastSentSeq.set(event.seq());
                return true;
            } catch (IOException | IllegalStateException ex) {
                log.debug("[PlanV2][SSE] 发送阶段事件失败，剔除连接 jobId={} seq={} reason={}",
                    jobId, event.seq(), ex.getMessage());
                slot.closed.set(true);
                removeSlot(jobId, slot);
                safeComplete(slot.emitter);
                return false;
            }
        }
    }

    private void sendDone(String jobId, SseEmitter emitter, String stage, String status) {
        try {
            emitter.send(SseEmitter.event()
                .name("done")
                .data(Map.of("jobId", jobId, "stage", stage, "status", status), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            log.debug("[PlanV2][SSE] 发送终态事件失败 jobId={} reason={}", jobId, ex.getMessage());
        }
    }

    private void removeSlot(String jobId, EmitterSlot slot) {
        List<EmitterSlot> list = emitters.get(jobId);
        if (list != null) {
            list.remove(slot);
            if (list.isEmpty()) {
                emitters.remove(jobId, list);
                streamCursors.remove(jobId);
            }
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ex) {
            log.debug("[PlanV2][SSE] 关闭连接失败 reason={}", ex.getMessage());
        }
    }

    private static boolean isTerminal(PlanningJob job) {
        return job != null && job.isTerminal();
    }

    private static final class EmitterSlot {
        private final SseEmitter emitter;
        private final AtomicLong lastSentSeq;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private EmitterSlot(SseEmitter emitter, long initialSeq) {
            this.emitter = emitter;
            this.lastSentSeq = new AtomicLong(Math.max(0L, initialSeq));
        }
    }
}
