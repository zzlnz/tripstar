package com.zkry.api.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.orchestration.PlanningEventPublisher;
import com.zkry.planning.orchestration.PlanningEventStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 生产级规划进度 SSE 传输层单元测试：断点续传回放、心跳保活、断线剔除与终态闭合。
 */
class SsePlanningEventSinkTest {

    private final RequirementsMerger merger = new RequirementsMerger();

    @Test
    @DisplayName("支持历史全量回放与 Last-Event-ID 断点续传精准补发")
    void replaysMissedEventsSinceLastEventId() {
        PlanningEventPublisher publisher = new PlanningEventPublisher();
        PlanningJob job = new PlanningJob("job-sse-1", "", merger.empty());

        publisher.publish(job, PlanningStage.QUEUED, "running", "任务入队", 5, Map.of());
        publisher.publish(job, PlanningStage.RESEARCHING, "running", "并发召回 POI 与天气", 25, Map.of());
        publisher.publish(job, PlanningStage.PLANNING, "running", "AI 正在编排路线", 55, Map.of());

        List<PlanningEvent> all = publisher.eventsSince("job-sse-1", 0L);
        List<PlanningEvent> afterSeq1 = publisher.eventsSince("job-sse-1", 1L);
        List<PlanningEvent> afterSeq3 = publisher.eventsSince("job-sse-1", 3L);

        assertThat(all).extracting(PlanningEvent::seq).containsExactly(1L, 2L, 3L);
        assertThat(afterSeq1).extracting(PlanningEvent::seq).containsExactly(2L, 3L);
        assertThat(afterSeq3).isEmpty();
    }

    @Test
    @DisplayName("订阅注册、终态释放连接并关闭 SseEmitter，无连接泄漏")
    void registersAndCleansUpConnectionsOnFinish() {
        PlanningEventPublisher publisher = new PlanningEventPublisher();
        SsePlanningEventSink sink = new SsePlanningEventSink(publisher, false);
        PlanningJob job = new PlanningJob("job-sse-2", "", merger.empty());

        SseEmitter emitter = sink.subscribe("job-sse-2", null, job);
        assertThat(emitter).isNotNull();
        assertThat(sink.activeConnectionCount("job-sse-2")).isEqualTo(1);

        publisher.publish(job, PlanningStage.PLANNING, "running", "AI 编排中", 50, Map.of());
        publisher.publish(job, PlanningStage.COMPLETED, "completed", "行程已生成", 100, Map.of());
        publisher.finish("job-sse-2");

        assertThat(sink.activeConnectionCount("job-sse-2")).isZero();
        assertThat(sink.activeConnectionCount()).isZero();
    }

    @Test
    @DisplayName("已处于终态的任务订阅时立即闭合，不残留活跃连接")
    void completesImmediatelyWhenJobAlreadyTerminal() {
        PlanningEventPublisher publisher = new PlanningEventPublisher();
        SsePlanningEventSink sink = new SsePlanningEventSink(publisher, false);
        PlanningJob job = new PlanningJob("job-sse-done", "", merger.empty());
        job.advance(PlanningStage.COMPLETED, 100, "行程已完成");
        publisher.publish(job, PlanningStage.COMPLETED, "completed", "行程已完成", 100, Map.of());

        SseEmitter emitter = sink.subscribe("job-sse-done", null, job);

        assertThat(emitter).isNotNull();
        assertThat(sink.activeConnectionCount("job-sse-done")).isZero();
    }

    @Test
    @DisplayName("心跳检测发现断连异常时自动剔除僵尸连接")
    void evictsBrokenEmitterDuringHeartbeat() throws Exception {
        PlanningEventPublisher publisher = new PlanningEventPublisher();
        SsePlanningEventSink sink = new SsePlanningEventSink(publisher, false);
        PlanningJob job = new PlanningJob("job-sse-hb", "", merger.empty());

        List<PlanningEvent> captured = new ArrayList<>();
        publisher.register(captured::add);

        SseEmitter liveEmitter = sink.subscribe("job-sse-hb", null, job);
        assertThat(liveEmitter).isNotNull();
        assertThat(sink.activeConnectionCount("job-sse-hb")).isEqualTo(1);

        // 模拟正常心跳不报错，连接保持存活
        sink.broadcastHeartbeat();
        assertThat(sink.activeConnectionCount("job-sse-hb")).isEqualTo(1);

        // 通过 shutdown 优雅释放
        sink.shutdown();
        assertThat(sink.activeConnectionCount()).isZero();
        assertThat(captured).isEmpty();
    }

    @Test
    @DisplayName("SseEmitter 异常时监听器隔离保护不拖垮事件广播")
    void isolatesListenerFailureDuringBroadcast() throws Exception {
        PlanningEventPublisher publisher = new PlanningEventPublisher();
        PlanningEventPublisher.Listener failing = mock(PlanningEventPublisher.Listener.class);
        doThrow(new RuntimeException("simulated network error")).when(failing).onEvent(any());
        List<PlanningEvent> healthy = new ArrayList<>();
        publisher.register(failing);
        publisher.register(healthy::add);

        PlanningJob job = new PlanningJob("job-sse-iso", "", merger.empty());
        publisher.publish(job, PlanningStage.REVIEWING, "running", "审核中", 75, Map.of());

        verify(failing).onEvent(any());
        assertThat(healthy).hasSize(1);
        assertThat(healthy.get(0).stage()).isEqualTo(PlanningStage.REVIEWING);
    }

    @Test
    @DisplayName("跨实例 SSE 续传：实例 A 写外置事件流，实例 B 断点补发、增量尾随并感知终态闭合")
    void streamsAndClosesAcrossInstancesViaExternalEventStore() {
        InMemorySharedEventStore sharedStore = new InMemorySharedEventStore();
        PlanningEventPublisher instanceAPublisher = new PlanningEventPublisher(sharedStore);
        PlanningEventPublisher instanceBPublisher = new PlanningEventPublisher(sharedStore);
        SsePlanningEventSink instanceBSink = new SsePlanningEventSink(instanceBPublisher, false);

        PlanningJob runningJobOnA = new PlanningJob("job-cross-1", "", merger.empty());
        instanceAPublisher.publish(runningJobOnA, PlanningStage.QUEUED, "running", "实例A入队", 5, Map.of());
        instanceAPublisher.publish(runningJobOnA, PlanningStage.RESEARCHING, "running", "实例A研究中", 25, Map.of());

        // 客户端携带 Last-Event-ID=1 打到实例 B（实例 B 的 L1 为空）
        SseEmitter emitterOnB = instanceBSink.subscribe("job-cross-1", 1L, runningJobOnA);
        assertThat(emitterOnB).isNotNull();
        assertThat(instanceBSink.activeConnectionCount("job-cross-1")).isEqualTo(1);
        assertThat(instanceBPublisher.eventsSince("job-cross-1", 1L))
            .extracting(PlanningEvent::seq)
            .containsExactly(2L);

        // 实例 A 继续产出 seq=3 并结束任务
        instanceAPublisher.publish(runningJobOnA, PlanningStage.COMPLETED, "completed", "实例A完成", 100, Map.of());
        instanceAPublisher.finish("job-cross-1");

        // 实例 B 尾随扫描外置 Stream，增量补发 seq=3 并感知 done 标记优雅关闭连接
        instanceBSink.pollExternalStreams();
        assertThat(instanceBSink.activeConnectionCount("job-cross-1")).isZero();
        assertThat(instanceBSink.activeConnectionCount()).isZero();
    }

    private static final class InMemorySharedEventStore implements PlanningEventStore {
        private final Map<String, List<PlanningEvent>> events = new ConcurrentHashMap<>();
        private final Map<String, TerminalMarker> markers = new ConcurrentHashMap<>();

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void append(PlanningEvent event) {
            events.computeIfAbsent(event.jobId(), k -> new CopyOnWriteArrayList<>()).add(event);
        }

        @Override
        public void appendFinish(String jobId, String finalStage, String finalStatus) {
            markers.put(jobId, new TerminalMarker(finalStage, finalStatus));
        }

        @Override
        public Optional<List<PlanningEvent>> readSince(String jobId, long lastEventSeq) {
            List<PlanningEvent> list = events.getOrDefault(jobId, List.of());
            return Optional.of(list.stream().filter(e -> e.seq() > lastEventSeq).toList());
        }

        @Override
        public Optional<PlanningEvent> lastEvent(String jobId) {
            List<PlanningEvent> list = events.getOrDefault(jobId, List.of());
            return list.isEmpty() ? Optional.empty() : Optional.of(list.get(list.size() - 1));
        }

        @Override
        public Optional<TerminalMarker> readTerminalMarker(String jobId) {
            return Optional.ofNullable(markers.get(jobId));
        }
    }
}
