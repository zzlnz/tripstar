package com.zkry.planning.domain;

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
    Map<String, Object> detail
) {
}
