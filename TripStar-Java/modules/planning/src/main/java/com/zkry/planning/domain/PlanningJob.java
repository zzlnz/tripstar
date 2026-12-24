package com.zkry.planning.domain;

import com.zkry.trip.dto.TripPlan;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 一次规划任务的可观测状态：阶段、进度、结果、审核与 trace。 */
public class PlanningJob {

    private final String id;
    private final String sessionId;
    private final Long ownerUserId;
    private final TripRequirements requirements;
    private final long createdAt;
    private volatile PlanningStage stage = PlanningStage.QUEUED;
    private volatile String status = "running";
    private volatile int progress;
    private volatile String message = "任务已创建";
    private volatile TripPlan plan;
    private volatile String planId;
    private volatile QualityReview review;
    private volatile String strategyUsed = "";
    private volatile List<String> riskNotes = List.of();
    private volatile String error = "";
    private volatile boolean cancelled;
    private final List<PlanningTraceEntry> trace = new CopyOnWriteArrayList<>();

    public PlanningJob(String id, String sessionId, TripRequirements requirements) {
        this(id, sessionId, null, requirements);
    }

    public PlanningJob(String id, String sessionId, Long ownerUserId, TripRequirements requirements) {
        this(id, sessionId, ownerUserId, requirements, System.currentTimeMillis());
    }

    private PlanningJob(String id, String sessionId, Long ownerUserId, TripRequirements requirements, long createdAt) {
        this.id = id;
        this.sessionId = sessionId;
        this.ownerUserId = ownerUserId;
        this.requirements = requirements;
        this.createdAt = createdAt;
    }

    /**
     * 从外置持久化存储（如 Redis Hash）完整恢复任务快照对象。
     */
    public static PlanningJob restore(
        String id,
        String sessionId,
        Long ownerUserId,
        TripRequirements requirements,
        long createdAt,
        PlanningStage stage,
        String status,
        int progress,
        String message,
        TripPlan plan,
        String planId,
        QualityReview review,
        String strategyUsed,
        List<String> riskNotes,
        String error,
        boolean cancelled,
        List<PlanningTraceEntry> traceEntries
    ) {
        PlanningJob job = new PlanningJob(id, sessionId == null ? "" : sessionId, ownerUserId, requirements, createdAt);
        job.stage = stage == null ? PlanningStage.QUEUED : stage;
        job.status = (status == null || status.isBlank()) ? "running" : status;
        job.progress = Math.max(0, Math.min(100, progress));
        job.message = message == null ? "" : message;
        job.plan = plan;
        job.planId = planId;
        job.review = review;
        job.strategyUsed = strategyUsed == null ? "" : strategyUsed;
        job.riskNotes = riskNotes == null ? List.of() : List.copyOf(riskNotes);
        job.error = error == null ? "" : error;
        job.cancelled = cancelled;
        if (traceEntries != null && !traceEntries.isEmpty()) {
            job.trace.addAll(traceEntries);
        }
        return job;
    }

    public boolean isTerminal() {
        return cancelled
            || "completed".equalsIgnoreCase(status)
            || "failed".equalsIgnoreCase(status)
            || stage == PlanningStage.COMPLETED
            || stage == PlanningStage.FAILED;
    }

    public String id() {
        return id;
    }

    public String sessionId() {
        return sessionId;
    }

    public Long ownerUserId() {
        return ownerUserId;
    }

    public boolean isOwnedBy(Long userId) {
        if (ownerUserId == null) {
            return userId == null;
        }
        return ownerUserId.equals(userId);
    }

    public TripRequirements requirements() {
        return requirements;
    }

    public long createdAt() {
        return createdAt;
    }

    public PlanningStage stage() {
        return stage;
    }

    public String status() {
        return status;
    }

    public int progress() {
        return progress;
    }

    public String message() {
        return message;
    }

    public TripPlan plan() {
        return plan;
    }

    public String planId() {
        return planId;
    }

    public QualityReview review() {
        return review;
    }

    public String strategyUsed() {
        return strategyUsed;
    }

    public void strategy(String value) {
        this.strategyUsed = value == null ? "" : value;
    }

    public List<String> riskNotes() {
        return riskNotes;
    }

    public String error() {
        return error;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public List<PlanningTraceEntry> trace() {
        return List.copyOf(trace);
    }

    public void advance(PlanningStage next, int progressValue, String text) {
        if (cancelled) {
            return;
        }
        this.stage = next;
        this.progress = Math.max(0, Math.min(100, progressValue));
        this.message = text;
    }

    public void record(PlanningStage value, String statusValue, String text, long elapsedMs) {
        trace.add(new PlanningTraceEntry(value, statusValue, text, elapsedMs));
    }

    public void complete(TripPlan value, String planIdValue, QualityReview reviewValue,
                         String strategy, List<String> risks) {
        if (cancelled) {
            return;
        }
        this.plan = value;
        this.planId = planIdValue;
        this.review = reviewValue;
        this.strategyUsed = strategy == null ? "" : strategy;
        this.riskNotes = risks == null ? List.of() : List.copyOf(risks);
        this.stage = PlanningStage.COMPLETED;
        this.status = "completed";
        this.progress = 100;
        this.message = "行程已生成";
    }

    public void fail(String reason) {
        if (cancelled) {
            return;
        }
        this.error = reason == null ? "规划失败" : reason;
        this.stage = PlanningStage.FAILED;
        this.status = "failed";
        this.message = this.error;
    }

    public void cancel(String reason) {
        this.cancelled = true;
        this.error = (reason == null || reason.isBlank()) ? "已取消生成" : reason;
        this.stage = PlanningStage.FAILED;
        this.status = "failed";
        this.message = this.error;
    }
}
