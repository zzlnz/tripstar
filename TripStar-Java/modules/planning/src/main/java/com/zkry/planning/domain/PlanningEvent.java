package com.zkry.planning.domain;

import com.zkry.common.core.observability.TraceContextSupport;
import java.util.Map;

/** 推送给前端的阶段事件；jobId + seq 用于多任务分流与断线去重。 */
public record PlanningEvent(
    String jobId,
    long seq,
    PlanningStage stage,
    String status,
    String message,
    int progress,
    long elapsed_ms,
    Map<String, Object> detail,
    String trace_id
) {
    public PlanningEvent {
        trace_id = trace_id == null ? "" : trace_id;
    }

    /** 兼容原有 8 参数构造器，自动填充当前链路 TraceID。 */
    public PlanningEvent(
        String jobId,
        long seq,
        PlanningStage stage,
        String status,
        String message,
        int progress,
        long elapsed_ms,
        Map<String, Object> detail
    ) {
        this(
            jobId,
            seq,
            stage,
            status,
            message,
            progress,
            elapsed_ms,
            detail,
            TraceContextSupport.currentTraceIdOrEmpty()
        );
    }
}
