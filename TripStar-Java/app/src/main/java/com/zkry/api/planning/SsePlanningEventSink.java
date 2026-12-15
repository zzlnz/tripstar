package com.zkry.api.planning;

import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.orchestration.PlanningEventPublisher;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
 * 1. 支持 {@code Last-Event-ID} 断点续传与晚连接历史阶段回放（携带 {@code id(seq)} + {@code retry(2000ms)}）；
 * 2. 15 秒定时 {@code ping} 心跳保活，防止反向代理或浏览器空闲断链；
 * 3. 有界连接超时（5 分钟）与发送异常即时剔除，杜绝僵尸连接泄漏；
 * 4. 任务终态发送 {@code done} 事件并优雅关闭连接。
 */
@Component
public class SsePlanningEventSink implements PlanningEventPublisher.Listener {

    private static final Logger log = LoggerFactory.getLogger(SsePlanningEventSink.class);
    static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    static final long HEARTBEAT_INTERVAL_SEC = 15L;
    static final long RECONNECT_TIME_MS = 2000L;

    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final PlanningEventPublisher publisher;
    private final ScheduledExecutorService heartbeatScheduler;

    @Autowired
    public SsePlanningEventSink(PlanningEventPublisher publisher) {
        this(publisher, true);
    }

    SsePlanningEventSink(PlanningEventPublisher publisher, boolean enableHeartbeat) {
        this.publisher = publisher;
        publisher.register(this);
        if (enableHeartbeat) {
            this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "tripstar-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });
            this.heartbeatScheduler.scheduleWithFixedDelay(
                this::broadcastHeartbeat,
                HEARTBEAT_INTERVAL_SEC,
                HEARTBEAT_INTERVAL_SEC,
                TimeUnit.SECONDS
            );
        } else {
            this.heartbeatScheduler = null;
        }
    }

    public SseEmitter subscribe(String jobId) {
        return subscribe(jobId, null, null);
    }

    public SseEmitter subscribe(String jobId, Long lastEventId, PlanningJob currentJob) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        long sinceSeq = lastEventId == null || lastEventId < 0 ? 0L : lastEventId;

        boolean alreadyTerminal = isTerminal(currentJob);
        if (!alreadyTerminal) {
            emitters.computeIfAbsent(jobId, key -> new CopyOnWriteArrayList<>()).add(emitter);
            Runnable cleanup = () -> removeEmitter(jobId, emitter);
            emitter.onCompletion(cleanup);
            emitter.onTimeout(cleanup);
            emitter.onError(error -> cleanup.run());
        }

        List<PlanningEvent> replay = publisher.eventsSince(jobId, sinceSeq);
        for (PlanningEvent event : replay) {
            if (!sendStage(jobId, emitter, event)) {
                return emitter;
            }
        }
        if (alreadyTerminal) {
            sendDone(jobId, emitter, currentJob.stage().name(), currentJob.status());
            safeComplete(emitter);
        }
        return emitter;
    }

    @Override
    public void onEvent(PlanningEvent event) {
        for (SseEmitter emitter : emitters.getOrDefault(event.jobId(), List.of())) {
            sendStage(event.jobId(), emitter, event);
        }
    }

    @Override
    public void onFinish(String jobId) {
        PlanningEvent last = publisher.lastEvent(jobId).orElse(null);
        String finalStage = last != null && last.stage() != null ? last.stage().name() : PlanningStage.COMPLETED.name();
        String finalStatus = last != null && last.status() != null ? last.status() : "completed";
        List<SseEmitter> list = emitters.remove(jobId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendDone(jobId, emitter, finalStage, finalStatus);
            safeComplete(emitter);
        }
    }

    void broadcastHeartbeat() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, List<SseEmitter>> entry : emitters.entrySet()) {
            String jobId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event()
                        .name("ping")
                        .data(Map.of("jobId", jobId, "ts", now), MediaType.APPLICATION_JSON));
                } catch (IOException | IllegalStateException ex) {
                    log.debug("[PlanV2][SSE] 心跳失败，清理连接 jobId={} reason={}", jobId, ex.getMessage());
                    removeEmitter(jobId, emitter);
                    safeComplete(emitter);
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
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdownNow();
        }
        for (List<SseEmitter> list : emitters.values()) {
            for (SseEmitter emitter : list) {
                safeComplete(emitter);
            }
        }
        emitters.clear();
    }

    private boolean sendStage(String jobId, SseEmitter emitter, PlanningEvent event) {
        try {
            emitter.send(SseEmitter.event()
                .id(String.valueOf(event.seq()))
                .name("stage")
                .reconnectTime(RECONNECT_TIME_MS)
                .data(event, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException ex) {
            log.debug("[PlanV2][SSE] 发送阶段事件失败，剔除连接 jobId={} seq={} reason={}",
                jobId, event.seq(), ex.getMessage());
            removeEmitter(jobId, emitter);
            safeComplete(emitter);
            return false;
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

    private void removeEmitter(String jobId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(jobId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(jobId, list);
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
        if (job == null) {
            return false;
        }
        return job.stage() == PlanningStage.COMPLETED
            || job.stage() == PlanningStage.FAILED
            || "completed".equalsIgnoreCase(job.status())
            || "failed".equalsIgnoreCase(job.status());
    }
}
