package com.zkry.planning.orchestration;

import com.zkry.planning.domain.PlanningEvent;
import java.util.List;
import java.util.Optional;

/**
 * 规划阶段事件外置流存储抽象（L2 持久层，如 Redis Stream）。
 *
 * <p>用于在服务重启后与多实例部署下支持：
 * <ol>
 *   <li>跨实例晚订阅与 {@code Last-Event-ID} 断点续传；</li>
 *   <li>跨实例实时尾随推送（实例 A 写入事件，实例 B 的 SSE 连接增量读取推送）；</li>
 *   <li>服务重启恢复任务时延续 {@code seq} 编号，防止前端去重丢事件。</li>
 * </ol>
 */
public interface PlanningEventStore {

    /**
     * 外置流存储是否可用（无 Redis 环境或单测下可返回 false）。
     */
    boolean isEnabled();

    /**
     * 追加一条阶段事件到外置流。
     */
    void append(PlanningEvent event);

    /**
     * 追加任务终态标记（{@code done}）到外置流，供跨实例 SSE 连接优雅闭合。
     */
    void appendFinish(String jobId, String finalStage, String finalStatus);

    /**
     * 读取 {@code seq > lastEventSeq} 的阶段事件；若外置存储不可用则返回 {@link Optional#empty()} 以触发本地 L1 降级。
     */
    Optional<List<PlanningEvent>> readSince(String jobId, long lastEventSeq);

    /**
     * 读取指定任务的最后一条阶段事件。
     */
    Optional<PlanningEvent> lastEvent(String jobId);

    /**
     * 读取指定任务是否已写入终态 {@code done} 标记。
     */
    Optional<TerminalMarker> readTerminalMarker(String jobId);

    /**
     * 单次增量读取阶段事件与终态标记：从 {@code lastRecordId}（开区间，为空则从头）向后读取，
     * 避免 SSE 轮询每次重复执行多次全量 {@code XRANGE - +}。
     */
    default StreamBatch readIncremental(String jobId, String lastRecordId, long lastEventSeq) {
        List<PlanningEvent> events = readSince(jobId, lastEventSeq).orElse(List.of());
        TerminalMarker terminal = readTerminalMarker(jobId).orElse(null);
        return new StreamBatch(events, terminal, lastRecordId);
    }

    record TerminalMarker(String stage, String status) {
    }

    record StreamBatch(List<PlanningEvent> events, TerminalMarker terminalMarker, String lastRecordId) {
    }
}
