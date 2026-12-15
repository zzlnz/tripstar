package com.zkry.planning.api.dto;

import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningTraceEntry;
import com.zkry.planning.domain.QualityReview;
import com.zkry.trip.dto.TripPlan;
import java.util.List;

/** 任务快照：SSE 之外的主查询入口，也用于刷新恢复。 */
public record JobSnapshot(
    String job_id,
    String session_id,
    String stage,
    String status,
    int progress,
    String message,
    TripPlan plan,
    String plan_id,
    QualityReview review,
    String strategy_used,
    List<String> risk_notes,
    List<PlanningTraceEntry> trace,
    String error
) {

    public static JobSnapshot of(PlanningJob job) {
        return new JobSnapshot(
            job.id(),
            job.sessionId(),
            job.stage().name(),
            job.status(),
            job.progress(),
            job.message(),
            job.plan(),
            job.planId(),
            job.review(),
            job.strategyUsed(),
            job.riskNotes(),
            job.trace(),
            job.error()
        );
    }
}
