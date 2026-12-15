package com.zkry.planning.domain;

/** v2 规划流水线阶段。事件与 trace 都以此为准，保证流程可追溯。 */
public enum PlanningStage {
    QUEUED,
    RESEARCHING,
    PLANNING,
    VALIDATING,
    REVIEWING,
    REPAIRING,
    ASSEMBLING,
    COMPLETED,
    FAILED
}
