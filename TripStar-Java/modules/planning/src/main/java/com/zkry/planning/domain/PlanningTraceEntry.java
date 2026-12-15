package com.zkry.planning.domain;

/** 单阶段执行记录，随 job 一起返回，便于排查「为什么选了这个方案」。 */
public record PlanningTraceEntry(
    PlanningStage stage,
    String status,
    String message,
    long elapsed_ms
) {
}
