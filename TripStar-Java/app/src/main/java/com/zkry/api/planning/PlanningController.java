package com.zkry.api.planning;

import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.satoken.core.LoginHelper;
import com.zkry.planning.api.dto.CreateJobRequest;
import com.zkry.planning.api.dto.JobSnapshot;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsFactory;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.orchestration.PlanningOrchestrator;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 规划任务 HTTP 入口：表单提交建任务、查询快照、一次性短期 Ticket 签发与 SSE 实时跟踪阶段进度。
 *
 * <p>所有规划接口均要求已登录且校验任务归属；SSE 订阅接口通过 {@link SseTicketService}
 * 校验并原子消费一次性短期 ticket，杜绝未鉴权订阅或跨用户越权访问。
 */
@RestController
@RequestMapping("/api/v2/planning")
public class PlanningController {

    private static final Logger log = LoggerFactory.getLogger(PlanningController.class);

    private final RequirementsFactory requirementsFactory;
    private final RequirementsMerger merger;
    private final PlanningOrchestrator orchestrator;
    private final SsePlanningEventSink eventSink;
    private final SseTicketService sseTicketService;
    private final Supplier<Long> currentUserIdSupplier;

    @Autowired
    public PlanningController(
        RequirementsFactory requirementsFactory,
        RequirementsMerger merger,
        PlanningOrchestrator orchestrator,
        SsePlanningEventSink eventSink,
        SseTicketService sseTicketService
    ) {
        this(requirementsFactory, merger, orchestrator, eventSink, sseTicketService, LoginHelper::getUserId);
    }

    PlanningController(
        RequirementsFactory requirementsFactory,
        RequirementsMerger merger,
        PlanningOrchestrator orchestrator,
        SsePlanningEventSink eventSink,
        SseTicketService sseTicketService,
        Supplier<Long> currentUserIdSupplier
    ) {
        this.requirementsFactory = requirementsFactory;
        this.merger = merger;
        this.orchestrator = orchestrator;
        this.eventSink = eventSink;
        this.sseTicketService = sseTicketService;
        this.currentUserIdSupplier = currentUserIdSupplier;
    }

    @PostMapping("/jobs")
    public JobSnapshot createJob(@RequestBody CreateJobRequest request) {
        Long userId = currentUserIdSupplier.get();
        TripRequirements requirements = request != null && request.requirements() != null
            && !request.requirements().safeCities().isEmpty()
            ? request.requirements()
            : requirementsFactory.fromForm(request == null ? null : request.form());
        validateRequirementsSecurity(requirements);
        List<String> missing = merger.missingFields(requirements);
        if (!missing.isEmpty()) {
            throw new BizException("还缺少：" + String.join("、", missing));
        }
        PlanningJob job = orchestrator.createJob(requirements, "", userId);
        JobSnapshot snapshot = JobSnapshot.of(job);
        log.info("[PlanV2][API] 建任务 jobId={} userId={} stage={}", snapshot.job_id(), userId, snapshot.stage());
        return snapshot;
    }

    private void validateRequirementsSecurity(TripRequirements requirements) {
        if (requirements == null) {
            return;
        }
        if (!requirements.safeNotes().isBlank()) {
            PromptSecurityGuard.assertSafeUserInput(
                "planning_notes",
                requirements.safeNotes(),
                PromptSecurityGuard.DEFAULT_MAX_USER_INPUT_LENGTH
            );
        }
        for (String item : requirements.safeMustSee()) {
            PromptSecurityGuard.assertSafeUserInput("planning_must_see", item, 120);
        }
        for (String item : requirements.safeAvoid()) {
            PromptSecurityGuard.assertSafeUserInput("planning_avoid", item, 120);
        }
    }

    @GetMapping("/jobs/{jobId}")
    public JobSnapshot getJob(@PathVariable String jobId) {
        Long userId = currentUserIdSupplier.get();
        PlanningJob job = orchestrator.requireOwned(jobId, userId);
        return JobSnapshot.of(job);
    }

    /**
     * 为当前登录用户签发用于订阅指定规划任务 SSE 流的一次性短期 ticket（有效期 30 秒，消费即删）。
     */
    @PostMapping("/jobs/{jobId}/events-ticket")
    public SseTicketService.IssuedTicket issueEventsTicket(@PathVariable String jobId) {
        Long userId = currentUserIdSupplier.get();
        orchestrator.requireOwned(jobId, userId);
        return sseTicketService.issue(userId, jobId);
    }

    @GetMapping(value = "/jobs/{jobId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(
        @PathVariable String jobId,
        @RequestParam(value = "ticket", required = false) String ticket,
        @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
        @RequestParam(value = "lastEventId", required = false) Long lastEventIdParam,
        HttpServletResponse response
    ) {
        Long userId = sseTicketService.consume(ticket, jobId);
        PlanningJob job = orchestrator.requireOwned(jobId, userId);
        // 禁止反向代理（Nginx/Vite）与浏览器缓存缓冲 SSE 流，确保阶段事件实时推送。
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        Long lastEventId = parseLastEventId(lastEventIdHeader, lastEventIdParam);
        return eventSink.subscribe(jobId, lastEventId, job);
    }

    private static Long parseLastEventId(String header, Long param) {
        if (header != null && !header.isBlank()) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
                // 非法 Last-Event-ID 头回退为全量回放
            }
        }
        return param;
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public JobSnapshot cancelJob(@PathVariable String jobId) {
        Long userId = currentUserIdSupplier.get();
        return orchestrator.cancelJob(jobId, userId)
            .map(JobSnapshot::of)
            .orElseGet(() -> new JobSnapshot(
                jobId, "", PlanningStage.FAILED.name(), "failed", 0, "已取消生成",
                null, null, null, "", List.of(), List.of(), "已取消生成"
            ));
    }
}
