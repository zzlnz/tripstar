package com.zkry.planning.orchestration;

import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.core.observability.RunMetricsAccumulator;
import com.zkry.common.core.observability.RunTraceScope;
import com.zkry.common.core.observability.TraceContextSupport;
import com.zkry.common.core.observability.TripstarMetrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.CrossDayRebalancer;
import com.zkry.planning.planning.DeterministicRouteRepairer;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.planning.PlanningStrategy;
import com.zkry.planning.planning.PlanningStrategySelector;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.review.PlanQualityReviewService;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.review.ReviewGate;
import com.zkry.planning.support.RequirementRequestMapper;
import com.zkry.planning.support.RouteTimeService;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.IntercityTransportService;
import com.zkry.trip.service.LiveTravelFactService;
import com.zkry.trip.service.TripResearchService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 规划编排：把「研究 → 选点 → 收口 → 校验 → 审核 → 修复 → 组装」串成可观测的状态机。
 *
 * <p>每个阶段都写 trace + SSE 事件；失败不静默，统一落到 job.fail。
 */
@Service
public class PlanningOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PlanningOrchestrator.class);
    private static final long JOB_TTL_MS = 2 * 60 * 60 * 1000L;
    private static final long RECOVERY_WINDOW_MS = 10 * 60 * 1000L;
    private static final long NODE_HEARTBEAT_INTERVAL_SEC = 10L;
    private static final long ORPHAN_RECOVERY_INTERVAL_SEC = 15L;
    private static final int MAX_REPAIR_ROUNDS = 1;
    private static final int MAX_DETERMINISTIC_FIX_ROUNDS = 2;
    private static final java.util.Set<String> STRUCTURAL_DEFECTS = java.util.Set.of(
        "EMPTY_DAY", "TOO_MANY_STOPS", "DUPLICATE_STOP", "MUST_SEE_MISSING",
        "AVOID_INCLUDED", "MEAL_MISSING", "LEG_TOO_LONG");
    private static final java.util.Set<String> TIMELINE_DEFECTS = java.util.Set.of(
        "OPEN_TIME_CONFLICT", "DAY_OVERRUN", "MEAL_WINDOW_MISS", "MEAL_CLOSED", "WALKING_LOAD_HIGH");

    private final TripResearchService researchService;
    private final CandidatePoolBuilder poolBuilder;
    private final PlanningStrategySelector strategySelector;
    private final RoutePostProcessor postProcessor;
    private final PlanConsistencyChecker consistencyChecker;
    private final DeterministicRouteRepairer deterministicRepairer;
    private final PlanQualityReviewService reviewService;
    private final PlanRepairService repairService;
    private final ReviewGate reviewGate;
    private final PlanAssembler assembler;
    private final PlanningEventPublisher eventPublisher;
    private final TripstarMetrics tripstarMetrics;
    private final ObservationRegistry observationRegistry;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore activeJobSlots = new Semaphore(8);
    private final Map<String, PlanningJob> jobs = new ConcurrentHashMap<>();
    private final Map<String, Future<?>> runningFutures = new ConcurrentHashMap<>();
    private ScheduledExecutorService nodeHeartbeatScheduler;

    @Autowired(required = false)
    private PlanningJobStore jobStore;

    @Autowired(required = false)
    private IntercityTransportService intercityTransportService;

    @Autowired(required = false)
    private HolidayCalendarService holidayCalendarService;

    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @Autowired(required = false)
    private RouteTimeService routeTimeService;

    @Autowired(required = false)
    private com.zkry.planning.extraction.IntentCompiler intentCompiler;

    @Autowired(required = false)
    private com.zkry.planning.validation.ConstraintVerifier constraintVerifier;

    /** 兼容原有 11 参数公共构造器（保证现有单测直接 new 调用完全兼容）。 */
    public PlanningOrchestrator(
        TripResearchService researchService,
        CandidatePoolBuilder poolBuilder,
        PlanningStrategySelector strategySelector,
        RoutePostProcessor postProcessor,
        PlanConsistencyChecker consistencyChecker,
        DeterministicRouteRepairer deterministicRepairer,
        PlanQualityReviewService reviewService,
        PlanRepairService repairService,
        ReviewGate reviewGate,
        PlanAssembler assembler,
        PlanningEventPublisher eventPublisher
    ) {
        this(
            researchService, poolBuilder, strategySelector, postProcessor,
            consistencyChecker, deterministicRepairer, reviewService, repairService,
            reviewGate, assembler, eventPublisher, (TripstarMetrics) null, (ObservationRegistry) null
        );
    }

    @Autowired
    public PlanningOrchestrator(
        TripResearchService researchService,
        CandidatePoolBuilder poolBuilder,
        PlanningStrategySelector strategySelector,
        RoutePostProcessor postProcessor,
        PlanConsistencyChecker consistencyChecker,
        DeterministicRouteRepairer deterministicRepairer,
        PlanQualityReviewService reviewService,
        PlanRepairService repairService,
        ReviewGate reviewGate,
        PlanAssembler assembler,
        PlanningEventPublisher eventPublisher,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        ObjectProvider<ObservationRegistry> observationRegistryProvider
    ) {
        this(
            researchService, poolBuilder, strategySelector, postProcessor,
            consistencyChecker, deterministicRepairer, reviewService, repairService,
            reviewGate, assembler, eventPublisher,
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable(),
            observationRegistryProvider == null ? null : observationRegistryProvider.getIfAvailable()
        );
    }

    public PlanningOrchestrator(
        TripResearchService researchService,
        CandidatePoolBuilder poolBuilder,
        PlanningStrategySelector strategySelector,
        RoutePostProcessor postProcessor,
        PlanConsistencyChecker consistencyChecker,
        DeterministicRouteRepairer deterministicRepairer,
        PlanQualityReviewService reviewService,
        PlanRepairService repairService,
        ReviewGate reviewGate,
        PlanAssembler assembler,
        PlanningEventPublisher eventPublisher,
        TripstarMetrics tripstarMetrics,
        ObservationRegistry observationRegistry
    ) {
        this.researchService = researchService;
        this.poolBuilder = poolBuilder;
        this.strategySelector = strategySelector;
        this.postProcessor = postProcessor;
        this.consistencyChecker = consistencyChecker;
        this.deterministicRepairer = deterministicRepairer;
        this.reviewService = reviewService;
        this.repairService = repairService;
        this.reviewGate = reviewGate;
        this.assembler = assembler;
        this.eventPublisher = eventPublisher;
        this.tripstarMetrics = tripstarMetrics;
        this.observationRegistry = observationRegistry;
    }

    /** 供单元测试注入自定义外置存储实现。 */
    public void setJobStore(PlanningJobStore jobStore) {
        this.jobStore = jobStore;
    }

    /**
     * 启动初始化：注册当前节点心跳，并扫描恢复因上次重启/宕机中断的未完成规划任务。
     */
    @PostConstruct
    public void initializeExternalState() {
        if (jobStore == null) {
            return;
        }
        jobStore.heartbeatNode();
        this.nodeHeartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tripstar-planning-node-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.nodeHeartbeatScheduler.scheduleWithFixedDelay(
            jobStore::heartbeatNode,
            NODE_HEARTBEAT_INTERVAL_SEC,
            NODE_HEARTBEAT_INTERVAL_SEC,
            TimeUnit.SECONDS
        );
        this.nodeHeartbeatScheduler.scheduleWithFixedDelay(
            () -> {
                try {
                    recoverOrphanedJobs();
                } catch (Throwable ex) {
                    log.warn("[PlanV2][Recovery] 周期性孤儿任务扫描异常 reason={}", ex.getMessage());
                }
            },
            ORPHAN_RECOVERY_INTERVAL_SEC,
            ORPHAN_RECOVERY_INTERVAL_SEC,
            TimeUnit.SECONDS
        );
        recoverOrphanedJobs();
    }

    /**
     * 启动恢复：对原宿主失联的活跃任务抢占恢复权，在恢复窗口内自动重新拉起执行，超时任务则安全收敛至终态。
     *
     * @return 本次实际处理的任务数（含自动续跑与超时收敛）
     */
    public int recoverOrphanedJobs() {
        if (jobStore == null) {
            return 0;
        }
        List<PlanningJob> orphaned = jobStore.findOrphanedActiveJobs();
        if (orphaned.isEmpty()) {
            return 0;
        }
        int handled = 0;
        long now = System.currentTimeMillis();
        for (PlanningJob job : orphaned) {
            if (!jobStore.tryClaimRecovery(job.id())) {
                continue;
            }
            handled++;
            boolean withinWindow = (now - job.createdAt()) <= RECOVERY_WINDOW_MS;
            boolean hasValidRequirements = job.requirements() != null
                && !job.requirements().safeCities().isEmpty()
                && job.requirements().totalDays() > 0;
            jobs.put(job.id(), job);
            if (withinWindow && hasValidRequirements) {
                job.advance(PlanningStage.QUEUED, Math.max(job.progress(), 5), "服务已重启，正在自动恢复规划任务");
                persistJob(job);
                publish(job, PlanningStage.QUEUED, "running", job.message(), job.progress(), Map.of("recovered", true));
                Future<?> future = executor.submit(TripstarContextPropagation.wrap(() -> run(job)));
                runningFutures.put(job.id(), future);
                log.info("[PlanV2][Recovery] 已重新拉起中断任务 jobId={} ownerUserId={}",
                    job.id(), job.ownerUserId());
            } else {
                job.fail("服务重启中断，任务已超过恢复窗口，请重新发起规划");
                persistJob(job);
                publish(job, PlanningStage.FAILED, "failed", job.error(), job.progress(), Map.of("recovered", false));
                eventPublisher.finish(job.id());
                log.warn("[PlanV2][Recovery] 过期或无效中断任务已收敛为失败 jobId={}", job.id());
            }
        }
        return handled;
    }

    public PlanningJob createJob(TripRequirements requirements, String sessionId) {
        return createJob(requirements, sessionId, null);
    }

    public PlanningJob createJob(TripRequirements requirements, String sessionId, Long ownerUserId) {
        cleanup();
        if (requirements == null || requirements.safeCities().isEmpty() || requirements.totalDays() <= 0) {
            throw new BizException("需求不完整：请先告诉我要去的城市和天数。");
        }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        PlanningJob job = new PlanningJob(id, sessionId == null ? "" : sessionId, ownerUserId, requirements);
        jobs.put(id, job);
        persistJob(job);
        log.info("[PlanV2][Job] 创建任务 jobId={} ownerUserId={} cities={} days={}",
            id, ownerUserId, requirements.safeCities(), requirements.totalDays());
        Future<?> future = executor.submit(TripstarContextPropagation.wrap(() -> run(job)));
        runningFutures.put(id, future);
        return job;
    }

    public Optional<PlanningJob> cancelJob(String jobId) {
        return cancelJob(jobId, null);
    }

    public Optional<PlanningJob> cancelJob(String jobId, Long userId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        Optional<PlanningJob> opt = find(jobId);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlanningJob job = opt.get();
        if (userId != null && !job.isOwnedBy(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权取消他人的规划任务");
        }
        job.cancel("已取消本次规划");
        persistJob(job);
        Future<?> future = runningFutures.remove(jobId);
        if (future != null) {
            future.cancel(true);
        }
        publish(job, PlanningStage.FAILED, "cancelled", "已取消本次规划", job.progress(), Map.of("cancelled", true));
        eventPublisher.finish(jobId);
        log.info("[PlanV2][Job] 已取消任务 jobId={} userId={}", jobId, userId);
        return Optional.of(job);
    }

    public Optional<PlanningJob> find(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        PlanningJob local = jobs.get(jobId);
        if (local != null) {
            if (local.isTerminal() || jobStore == null) {
                return Optional.of(local);
            }
            if (runningFutures.containsKey(jobId)) {
                // 本实例正在执行中的任务，额外感知是否被其他实例取消
                if (!local.isCancelled() && jobStore.isCancelled(jobId)) {
                    local.cancel("已取消本次规划");
                }
                return Optional.of(local);
            }
            Optional<PlanningJob> refreshed = jobStore.load(jobId);
            if (refreshed.isPresent()) {
                jobs.put(jobId, refreshed.get());
                return refreshed;
            }
            return Optional.of(local);
        }
        if (jobStore == null) {
            return Optional.empty();
        }
        Optional<PlanningJob> loaded = jobStore.load(jobId);
        loaded.ifPresent(job -> jobs.put(jobId, job));
        return loaded;
    }

    public PlanningJob require(String jobId) {
        return find(jobId).orElseThrow(() -> new BizException(CommonErrorCode.NOT_FOUND, "任务不存在或已过期。"));
    }

    public PlanningJob requireOwned(String jobId, Long userId) {
        PlanningJob job = require(jobId);
        if (userId == null || !job.isOwnedBy(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权访问该规划任务");
        }
        return job;
    }

    private void run(PlanningJob job) {
        long runStartedAtMs = System.currentTimeMillis();
        String existingTraceId = TraceContextSupport.currentTraceId();
        Observation jobObservation = observationRegistry != null && observationRegistry != ObservationRegistry.NOOP
            ? Observation.createNotStarted("tripstar.planning.job", observationRegistry)
                .lowCardinalityKeyValue("strategy", currentStrategyTag(job))
                .start()
            : null;
        Observation.Scope obsScope = jobObservation != null ? jobObservation.openScope() : null;

        String effectiveTraceId = existingTraceId != null
            ? existingTraceId
            : Optional.ofNullable(TraceContextSupport.currentTraceId()).orElseGet(TraceContextSupport::generateTraceId);
        RunMetricsAccumulator accumulator = RunMetricsAccumulator.start(job.id(), effectiveTraceId);

        try (
            TraceContextSupport.Scope traceScope = TraceContextSupport.withTraceId(effectiveTraceId);
            RunTraceScope.Scope runScope = RunTraceScope.open(accumulator)
        ) {
            TripRequirements requirements = compileConstraintsIfNeeded(job.requirements());
            long stageStart = System.currentTimeMillis();
            PlanningStage activeStage = null;
            long activeStageStart = stageStart;
            boolean acquired = false;
            try {
                activeJobSlots.acquire();
                acquired = true;
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                long jobStart = System.currentTimeMillis();
                stageStart = jobStart;
                activeStage = PlanningStage.RESEARCHING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.RESEARCHING, 8, "正在解析需求与城市定位");
                publish(job, PlanningStage.RESEARCHING, "running", job.message(), 8, Map.of());
                LocalDate tripStart = LocalDate.parse(requirements.safeStartDate());
                var tripRequest = RequirementRequestMapper.toRequest(requirements, tripStart);
                List<String> researchTargets = mergeResearchTargets(requirements);

                if (isCancelledOrInterrupted(job)) {
                    recordStageMetric(accumulator, activeStage, currentStrategyTag(job), "cancelled",
                        System.currentTimeMillis() - activeStageStart);
                    activeStage = null;
                    return;
                }
                job.advance(PlanningStage.RESEARCHING, 14, "正在并发采集高德景点、酒店、餐饮与天气");
                publish(job, PlanningStage.RESEARCHING, "running", job.message(), 14, Map.of());

                // 并发采集：高德城市资料 + 多城跨城高铁/航班 + 法定节假日日历（均带独立超时降级，防止单路阻塞）
                Map<String, IntercityTransport> intercityMap;
                Map<Integer, HolidayCalendarService.HolidayInfo> dayHolidays;
                TripResearchService.ResearchContext research;
                String prefetchTiming;
                try (ParallelTaskRunner runner = ParallelTaskRunner.open("research-" + job.id())) {
                    var researchHandle = runner.submitRequired("amap-research", Duration.ofSeconds(25), () ->
                        researchTargets.isEmpty()
                            ? researchService.research(job.id(), tripRequest)
                            : researchService.research(job.id(), tripRequest, researchTargets));
                    var intercityHandle = runner.submit("intercity", Duration.ofSeconds(8),
                        () -> prefetchIntercity(requirements), Map.<String, IntercityTransport>of());
                    var holidayHandle = runner.submit("holidays", Duration.ofSeconds(2),
                        () -> prefetchHolidays(tripStart, requirements.totalDays()),
                        Map.<Integer, HolidayCalendarService.HolidayInfo>of());

                    research = researchHandle.await();
                    intercityMap = intercityHandle.await();
                    dayHolidays = holidayHandle.await();
                    prefetchTiming = runner.summary();
                }
                log.info("[PlanV2][Prefetch] 研究阶段并发完成 jobId={} timing=[{}]", job.id(), prefetchTiming);

                if (isCancelledOrInterrupted(job)) {
                    recordStageMetric(accumulator, activeStage, currentStrategyTag(job), "cancelled",
                        System.currentTimeMillis() - activeStageStart);
                    activeStage = null;
                    return;
                }
                MapPlanningContext mapContext = research.mapContext();
                long researchMs = System.currentTimeMillis() - stageStart;
                record(job, PlanningStage.RESEARCHING, stageStart,
                    "研究完成" + (intercityMap.isEmpty() ? "" : "（跨城交通 " + intercityMap.size() + " 段）"));

                job.advance(PlanningStage.RESEARCHING, 24, "资料采集完成，正在提纯候选池");
                publish(job, PlanningStage.RESEARCHING, "running", job.message(), 24, Map.of());
                CandidateCatalog catalog = poolBuilder.build(mapContext, requirements);
                Map<String, Map<String, LiveTravelFactService.SpotFact>> knownFacts = prefetchKnownFactsSafe(catalog, requirements);
                PlanningContext context = PlanningContext.of(
                    requirements, mapContext, catalog, intercityMap, knownFacts, dayHolidays);
                if (catalog.attractionCount() == 0) {
                    boolean centerMissing = mapContext.safeCities().stream()
                        .noneMatch(city -> city.center() != null && city.center().available());
                    throw new BizException(centerMissing
                        ? "城市定位失败：请确认城市名称（例如「北京」）后重试。"
                        : "没有采集到可用景点，请换个城市或稍后再试。");
                }
                // 多城市行程里如果某个城市一个可用景点都没有（例如把省份当城市），给出可执行的提示而不是内部错误。
                List<String> uncoveredCities = context.dayCities().stream()
                    .distinct()
                    .filter(city -> catalog.attractionIds(city).isEmpty())
                    .toList();
                if (!uncoveredCities.isEmpty()) {
                    throw new BizException("没有采集到「" + String.join("、", uncoveredCities)
                        + "」的可用景点：请确认城市名称（例如「昆明」而不是「云南」）后重试。");
                }
                // 可用景点少于天数时必然出现空天，提前给出可执行的提示，而不是产出残缺行程。
                for (CityStay stay : requirements.safeCities()) {
                    if (stay == null || stay.city() == null || stay.city().isBlank()) {
                        continue;
                    }
                    int available = catalog.attractionIds(stay.city()).size();
                    if (available > 0 && available < stay.safeDays()) {
                        throw new BizException("「" + stay.city() + "」只采集到 " + available
                            + " 个可用景点，不足以支撑 " + stay.safeDays()
                            + " 天行程：请减少天数或更换城市后重试。");
                    }
                }
                recordStageMetric(accumulator, PlanningStage.RESEARCHING, currentStrategyTag(job), "ok",
                    System.currentTimeMillis() - activeStageStart);
                activeStage = null;

                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.PLANNING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.PLANNING, 30, "正在选择景点并排布每天路线");
                publish(job, PlanningStage.PLANNING, "running", job.message(), 30, Map.of());
                PlannedRoute route = planRoute(context, job);
                route = postProcessor.process(context, route);
                long planCoreMs = System.currentTimeMillis() - stageStart;

                // 并发同步核验：入选景点联网核价 + 入选酒店联网核价 + 当天真实路网耗时预热（写入缓存供后续环节直接命中）
                long enrichStart = System.currentTimeMillis();
                Map<String, Map<String, LiveTravelFactService.SpotFact>> liveRouteFacts =
                    runParallelRouteEnrichment(context, route);
                long enrichMs = System.currentTimeMillis() - enrichStart;
                if (!liveRouteFacts.isEmpty()) {
                    context = context.withMergedSpotFacts(liveRouteFacts);
                    if (needsReprocessAfterFacts(context, route, liveRouteFacts)) {
                        route = postProcessor.process(context, route);
                    }
                }
                job.strategy(route.strategyId());
                record(job, PlanningStage.PLANNING, stageStart, "策略=" + route.strategyId());
                recordStageMetric(accumulator, PlanningStage.PLANNING, currentStrategyTag(job), "ok",
                    System.currentTimeMillis() - activeStageStart);
                activeStage = null;
                if (route.strategyId().startsWith("ai-free")) {
                    job.record(PlanningStage.PLANNING, "AI_FREE_ACCEPT", "AI 自由编排被采纳", 0);
                } else if ("skeleton-fallback".equals(route.strategyId())) {
                    job.record(PlanningStage.PLANNING, "SKELETON_FALLBACK",
                        "AI 路线不可用，使用算法骨架兜底", 0);
                }

                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.VALIDATING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.VALIDATING, 52, "正在做确定性校验");
                publish(job, PlanningStage.VALIDATING, "running", job.message(), 52, Map.of());
                List<PlanDefect> defects = consistencyChecker.check(context, route);
                record(job, PlanningStage.VALIDATING, stageStart, "缺陷=" + defects.size());
                recordTimeline(job, defects);
                // 结构问题先由确定性修复器收口，AI 审核/修复只处理剩余定性问题。
                FixResult fixed = deterministicFix(context, route, job, defects, false);
                route = fixed.route();
                defects = fixed.defects();
                // 跨天联动重排：仅当存在多天且有时间轴缺陷时按需预热跨天路径并重排。
                if (route.safeDays().size() > 1 && defects.stream().anyMatch(d -> TIMELINE_DEFECTS.contains(d.code()))) {
                    precomputeCrossDayIfNeeded(context, route);
                    CrossDayRebalancer.Result rebalanced = CrossDayRebalancer.rebalance(context, route);
                    if (rebalanced.moves() > 0) {
                        route = postProcessor.process(context, rebalanced.route());
                        defects = consistencyChecker.check(context, route);
                        job.record(PlanningStage.VALIDATING, "CROSS_DAY_REBALANCE",
                            "跨天重排 " + rebalanced.moves() + " 次：" + String.join("、", rebalanced.trace()), 0);
                        recordTimeline(job, defects);
                    }
                }
                // 统一时间轴回写：为后续 AI 审核与前端展示提供完全一致的仿真起止时间。
                route = TimelineJudge.schedule(context, route, routeTimeService);
                long validateMs = System.currentTimeMillis() - stageStart;
                recordStageMetric(accumulator, PlanningStage.VALIDATING, currentStrategyTag(job), "ok", validateMs);
                activeStage = null;
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                publish(job, PlanningStage.VALIDATING, "done", "确定性校验完成", 58,
                    Map.of("defects", defects.size()));

                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.REVIEWING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.REVIEWING, 62, "AI 正在独立审核路线");
                publish(job, PlanningStage.REVIEWING, "running", job.message(), 62, Map.of());
                QualityReview review = reviewService.review(context, route, defects);
                long reviewMs = System.currentTimeMillis() - stageStart;
                record(job, PlanningStage.REVIEWING, stageStart, "审核=" + review.score() + " 分/" + review.status());
                recordStageMetric(accumulator, PlanningStage.REVIEWING, currentStrategyTag(job), "ok", reviewMs);
                activeStage = null;
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                publish(job, PlanningStage.REVIEWING, "done", "审核完成：" + review.score() + " 分", 70,
                    Map.of("score", review.score(), "status", review.status(),
                        "issues", review.safeIssues().size()));

                int round = 0;
                long repairMs = 0;
                PlannedRoute bestRoute = route;
                QualityReview bestReview = review;
                List<PlanDefect> bestDefects = defects;
                while (!reviewGate.passed(review) && round < MAX_REPAIR_ROUNDS) {
                    if (isCancelledOrInterrupted(job)) {
                        return;
                    }
                    round++;
                    stageStart = System.currentTimeMillis();
                    activeStage = PlanningStage.REPAIRING;
                    activeStageStart = stageStart;
                    int progress = 70 + round * 6;
                    job.advance(PlanningStage.REPAIRING, progress, "第 " + round + " 轮修复");
                    publish(job, PlanningStage.REPAIRING, "running", job.message(), progress,
                        Map.of("round", round));
                    List<PlanDefect> blocking = reviewGate.blocking(review, defects);
                    PlannedRoute repaired = repairService.repair(context, route, blocking);
                    if (repaired == route) {
                        long roundMs = System.currentTimeMillis() - stageStart;
                        repairMs += roundMs;
                        recordRepairMetric(accumulator, currentStrategyTag(job), round, "skipped");
                        recordStageMetric(accumulator, PlanningStage.REPAIRING, currentStrategyTag(job), "ok", roundMs);
                        activeStage = null;
                        record(job, PlanningStage.REPAIRING, stageStart, "第 " + round + " 轮无可修复项，停止");
                        break;
                    }
                    route = postProcessor.process(context, repaired);
                    // AI 修复后继续走确定性修复 + 校验，保证修复不引入结构缺陷。
                    FixResult afterRepair = deterministicFix(
                        context, route, job, consistencyChecker.check(context, route), true);
                    route = afterRepair.route();
                    defects = afterRepair.defects();
                    if (route.safeDays().size() > 1 && defects.stream().anyMatch(d -> TIMELINE_DEFECTS.contains(d.code()))) {
                        CrossDayRebalancer.Result afterRepairRebalance = CrossDayRebalancer.rebalance(context, route);
                        if (afterRepairRebalance.moves() > 0) {
                            route = postProcessor.process(context, afterRepairRebalance.route());
                            defects = consistencyChecker.check(context, route);
                            job.record(PlanningStage.REPAIRING, "CROSS_DAY_REBALANCE",
                                "修复轮跨天重排 " + afterRepairRebalance.moves() + " 次："
                                    + String.join("、", afterRepairRebalance.trace()), 0);
                        }
                    }
                    route = TimelineJudge.schedule(context, route, routeTimeService);
                    review = reviewService.review(context, route, defects);
                    // 修复可能越修越差：先比高危阻塞数（越少越优），再比综合分（越高越优），避免劣化版本反超。
                    boolean improved = isBetterCandidate(review, defects, bestReview, bestDefects);
                    if (improved) {
                        bestRoute = route;
                        bestReview = review;
                        bestDefects = defects;
                    }
                    long roundMs = System.currentTimeMillis() - stageStart;
                    repairMs += roundMs;
                    recordRepairMetric(accumulator, currentStrategyTag(job), round, improved ? "improved" : "unchanged");
                    recordStageMetric(accumulator, PlanningStage.REPAIRING, currentStrategyTag(job), "ok", roundMs);
                    activeStage = null;
                    record(job, PlanningStage.REPAIRING, stageStart, "第 " + round + " 轮完成，审核 " + review.score());
                    if (isCancelledOrInterrupted(job)) {
                        return;
                    }
                    publish(job, PlanningStage.REPAIRING, "done", "修复完成：" + review.score() + " 分", progress + 4,
                        Map.of("round", round, "score", review.score()));
                }
                route = bestRoute;
                review = bestReview;
                defects = bestDefects;

                // M4 交付前硬约束验收与轻量确定性补救（确保自定义业态如酒吧清吧、作息、忌口 0 违规）
                var verifier = constraintVerifier != null
                    ? constraintVerifier
                    : new com.zkry.planning.validation.ConstraintVerifier();
                var verified = verifier.verifyAndRemediate(context, route, routeTimeService);
                route = verified.route();
                if (!verified.remediations().isEmpty()) {
                    job.record(PlanningStage.ASSEMBLING, "CONSTRAINT_REMEDIATE",
                        String.join("；", verified.remediations()), 0);
                }
                if (!verified.defects().isEmpty()) {
                    List<PlanDefect> combined = new ArrayList<>(defects);
                    combined.addAll(verified.defects());
                    defects = List.copyOf(combined);
                }

                // 修复后的最终缺陷同样写入 trace，避免只看到首轮检查结果。
                recordTimeline(job, defects);

                // 确定性缺陷（含时间轴）可能未被 AI 审核重复，合并进最终 review 供前端展示。
                QualityReview visibleReview = mergeDeterministicIssues(review, defects);
                int mergedIssues = visibleReview.safeIssues().size() - review.safeIssues().size();
                if (mergedIssues > 0) {
                    job.record(PlanningStage.ASSEMBLING, "REVIEW_MERGE",
                        "并入确定性缺陷 " + mergedIssues + " 项", 0);
                }

                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.ASSEMBLING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.ASSEMBLING, 92, "正在回填真实数据与预算");
                publish(job, PlanningStage.ASSEMBLING, "running", job.message(), 92, Map.of());
                TripPlan plan = assembler.assemble(context, route, visibleReview, defects);
                long assembleMs = System.currentTimeMillis() - stageStart;
                record(job, PlanningStage.ASSEMBLING, stageStart, "组装完成");
                recordStageMetric(accumulator, PlanningStage.ASSEMBLING, currentStrategyTag(job), "ok", assembleMs);
                activeStage = null;

                List<String> risks = new java.util.ArrayList<>(visibleReview.safeRiskNotes());
                if (!reviewGate.passed(visibleReview)) {
                    java.util.stream.Stream.concat(
                            defects.stream().filter(PlanDefect::blocking),
                            visibleReview.safeIssues().stream().filter(PlanDefect::blocking)
                        )
                        .map(PlanDefect::detail)
                        .distinct()
                        .limit(3)
                        .forEach(risks::add);
                }
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                recordFinalReviewMetrics(accumulator, normalizeStrategyTag(route.strategyId()), visibleReview);
                job.complete(plan, job.id(), visibleReview, route.strategyId(), risks);
                persistJob(job);
                publish(job, PlanningStage.COMPLETED, "completed", "行程已生成", 100,
                    Map.of("score", visibleReview.score(), "strategy", route.strategyId(),
                        "repair_rounds", round, "risk_notes", risks.size()));
                log.info("[PlanV2][Job] 完成 jobId={} strategy={} score={} rounds={} issues={}",
                    job.id(), route.strategyId(), visibleReview.score(), round,
                    visibleReview.safeIssues().size());
                log.info("[PlanV2][Timing] jobId={} totalMs={} researchMs={} planCoreMs={} enrichParallelMs={} validateMs={} reviewMs={} repairMs={} assembleMs={}",
                    job.id(), System.currentTimeMillis() - jobStart, researchMs, planCoreMs,
                    enrichMs, validateMs, reviewMs, repairMs, assembleMs);
            } catch (Exception ex) {
                boolean cancelled = isCancellationException(job, ex);
                if (activeStage != null) {
                    recordStageMetric(accumulator, activeStage, currentStrategyTag(job),
                        cancelled ? "cancelled" : "error",
                        Math.max(0L, System.currentTimeMillis() - activeStageStart));
                    activeStage = null;
                }
                if (cancelled) {
                    log.info("[PlanV2][Job] 任务因取消中止 jobId={}", job.id());
                    return;
                }
                if (jobObservation != null) {
                    jobObservation.error(ex);
                }
                job.fail(ex.getMessage() == null ? "规划失败" : ex.getMessage());
                persistJob(job);
                publish(job, PlanningStage.FAILED, "failed", job.error(), job.progress(), Map.of());
                log.warn("[PlanV2][Job] 失败 jobId={} reason={}", job.id(), ex.getMessage());
            } finally {
                runningFutures.remove(job.id());
                if (acquired) {
                    activeJobSlots.release();
                }
                String finalStrategy = currentStrategyTag(job);
                String finalOutcome = job.isCancelled()
                    ? "cancelled"
                    : ("completed".equalsIgnoreCase(job.status()) ? "ok" : "error");
                long totalElapsedMs = Math.max(0L, System.currentTimeMillis() - runStartedAtMs);
                if (tripstarMetrics != null) {
                    tripstarMetrics.recordPlanningCompleted(finalStrategy, finalOutcome, totalElapsedMs);
                    tripstarMetrics.getRunMetricsRegistry().record(accumulator.toSnapshot());
                } else {
                    accumulator.markStrategy(finalStrategy);
                    accumulator.markCompleted(finalOutcome, totalElapsedMs);
                }
                if (jobObservation != null) {
                    jobObservation.lowCardinalityKeyValue("strategy", finalStrategy);
                    jobObservation.lowCardinalityKeyValue("outcome", finalOutcome);
                }
                eventPublisher.finish(job.id());
            }
        } finally {
            if (obsScope != null) {
                obsScope.close();
            }
            if (jobObservation != null) {
                jobObservation.stop();
            }
        }
    }

    private boolean isCancelledOrInterrupted(PlanningJob job) {
        if (job.isCancelled() || Thread.currentThread().isInterrupted()) {
            return true;
        }
        if (jobStore != null && jobStore.isCancelled(job.id())) {
            job.cancel("已取消本次规划");
            return true;
        }
        return false;
    }

    private boolean isCancellationException(PlanningJob job, Throwable ex) {
        if (job.isCancelled()) {
            return true;
        }
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof InterruptedException || cursor instanceof CancellationException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /** 轻量正则提取补充要求中的关键词（耗时 <1ms，零 LLM 阻塞），并入定向补搜。 */
    static List<String> extractExtraKeywords(String notes) {
        if (notes == null || notes.isBlank()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> keywords = new java.util.LinkedHashSet<>();
        String[] segments = notes.split("[,，。；;、\\n\\r!！?？]+");
        Pattern actionPattern = Pattern.compile("(?:想去|打卡|逛|看|吃|喝|住|去)([^，。；;、\\s]{2,12})");
        for (String seg : segments) {
            String trimmed = seg.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Matcher m = actionPattern.matcher(trimmed);
            while (m.find() && keywords.size() < 4) {
                String candidate = m.group(1)
                    .replaceAll("^(的|一个|一下|一些|南京的|北京的|上海的)", "")
                    .trim();
                if (candidate.length() >= 2) {
                    keywords.add(candidate);
                }
            }
            if (keywords.size() >= 4) {
                break;
            }
        }
        return List.copyOf(keywords);
    }

    private List<String> mergeResearchTargets(TripRequirements requirements) {
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(requirements.safeMustSee());
        for (String kw : extractExtraKeywords(requirements.safeNotes())) {
            if (merged.size() >= 6) {
                break;
            }
            merged.add(kw);
        }
        return List.copyOf(merged);
    }

    private Map<String, Map<String, LiveTravelFactService.SpotFact>> prefetchKnownFactsSafe(
        CandidateCatalog catalog,
        TripRequirements requirements
    ) {
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            return CompletableFuture.supplyAsync(
                    TripstarContextPropagation.wrap(() -> prefetchKnownFacts(catalog, requirements)), vt)
                .orTimeout(6, TimeUnit.SECONDS)
                .exceptionally(ex -> {
                    log.warn("[PlanV2][Prefetch] 已知票价预取跳过 reason={}", ex.getMessage());
                    return Map.of();
                })
                .join();
        } catch (Exception ex) {
            return Map.of();
        }
    }

    /** 记录时间轴规则命中情况：CODE×N，便于排查是否误报。 */
    private void recordTimeline(PlanningJob job, List<PlanDefect> defects) {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (PlanDefect defect : defects) {
            if (TIMELINE_DEFECTS.contains(defect.code())) {
                counts.merge(defect.code(), 1, Integer::sum);
            }
        }
        if (!counts.isEmpty()) {
            String summary = counts.entrySet().stream()
                .map(entry -> entry.getKey() + "×" + entry.getValue())
                .collect(java.util.stream.Collectors.joining("、"));
            job.record(PlanningStage.VALIDATING, "TIMELINE", "时间轴：" + summary, 0);
        }
    }

    /** 把确定性缺陷并入最终审核问题，保证时间轴等规则问题前端可见且不重复。 */
    QualityReview mergeDeterministicIssues(QualityReview review, List<PlanDefect> defects) {
        if (review == null || defects == null || defects.isEmpty()) {
            return review;
        }
        List<PlanDefect> merged = new java.util.ArrayList<>(review.safeIssues());
        java.util.Set<String> keys = new java.util.HashSet<>();
        merged.forEach(issue -> keys.add(defectKey(issue)));
        for (PlanDefect defect : defects) {
            if (defect == null || merged.size() >= 12) {
                continue;
            }
            if (keys.add(defectKey(defect))) {
                merged.add(defect);
            }
        }
        if (merged.size() == review.safeIssues().size()) {
            return review;
        }
        return new QualityReview(
            review.score(),
            review.dimensions(),
            List.copyOf(merged),
            review.verdict(),
            review.summary(),
            review.riskNotes(),
            review.status()
        );
    }

    private String defectKey(PlanDefect defect) {
        // 时间轴按「规则 + 天」去重：AI 审核常复述同一问题，但 target 措辞不同。
        if (TIMELINE_DEFECTS.contains(defect.code())) {
            return defect.code() + "|" + defect.dayIndex();
        }
        return defect.code() + "|" + defect.dayIndex() + "|"
            + (defect.target() == null ? "" : defect.target().trim());
    }

    /** AI 策略失败时自动降级规则策略，并把原因写进 trace。 */
    private PlannedRoute planRoute(PlanningContext context, PlanningJob job) {
        PlanningStrategy strategy = strategySelector.select(context);
        try {
            return strategy.plan(context);
        } catch (Exception ex) {
            if (tripstarMetrics != null) {
                tripstarMetrics.recordAiFallback(
                    "planning-route",
                    normalizeStrategyTag(strategy != null ? strategy.id() : currentStrategyTag(job)),
                    "rule",
                    "route_fallback"
                );
            } else {
                RunMetricsAccumulator acc = RunTraceScope.current();
                if (acc != null) {
                    acc.recordAiFallback();
                }
            }
            job.record(PlanningStage.PLANNING, "fallback",
                "AI 选点失败，降级规则策略：" + ex.getMessage(), 0);
            return strategySelector.rule().plan(context);
        }
    }

    private void recordStageMetric(
        RunMetricsAccumulator accumulator,
        PlanningStage stage,
        String strategyTag,
        String outcome,
        long durationMs
    ) {
        if (stage == null) {
            return;
        }
        long safeMs = Math.max(0L, durationMs);
        if (observationRegistry != null && observationRegistry != ObservationRegistry.NOOP) {
            Observation stageSpan = Observation.createNotStarted("tripstar.planning.stage", observationRegistry)
                .lowCardinalityKeyValue("stage", stage.name())
                .lowCardinalityKeyValue("strategy", strategyTag == null ? "unknown" : strategyTag)
                .lowCardinalityKeyValue("outcome", outcome == null ? "ok" : outcome)
                .start();
            stageSpan.stop();
        }
        if (tripstarMetrics != null) {
            tripstarMetrics.recordPlanningStage(stage.name(), strategyTag, outcome, safeMs);
        } else if (accumulator != null) {
            accumulator.recordStage(stage.name(), safeMs);
        }
    }

    private void recordRepairMetric(
        RunMetricsAccumulator accumulator,
        String strategyTag,
        int round,
        String outcome
    ) {
        if (tripstarMetrics != null) {
            tripstarMetrics.recordRepairTriggered(strategyTag, round, outcome);
        } else if (accumulator != null) {
            accumulator.recordRepair(round, outcome);
        }
    }

    private void recordFinalReviewMetrics(
        RunMetricsAccumulator accumulator,
        String strategyTag,
        QualityReview visibleReview
    ) {
        if (visibleReview == null) {
            return;
        }
        if (tripstarMetrics != null) {
            tripstarMetrics.recordReviewScore(
                strategyTag, visibleReview.verdict(), visibleReview.status(), visibleReview.score());
            tripstarMetrics.recordReviewVerdict(visibleReview.verdict(), visibleReview.status());
        } else if (accumulator != null) {
            accumulator.recordReviewScore(visibleReview.score(), visibleReview.verdict(), visibleReview.status());
            accumulator.recordReviewVerdict(visibleReview.verdict(), visibleReview.status());
        }
    }

    private String currentStrategyTag(PlanningJob job) {
        if (job != null && job.strategyUsed() != null && !job.strategyUsed().isBlank()) {
            return normalizeStrategyTag(job.strategyUsed());
        }
        String mode = strategySelector != null ? strategySelector.mode() : null;
        if (mode != null && !mode.isBlank()) {
            return normalizeStrategyTag(mode);
        }
        return "unknown";
    }

    private static String normalizeStrategyTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String lower = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("skeleton-fallback")) {
            return "skeleton-fallback";
        }
        if (lower.startsWith("ai-free")) {
            return "ai-free";
        }
        if (lower.startsWith("ai-led")) {
            return "ai-led";
        }
        if (lower.startsWith("hybrid")) {
            return "hybrid";
        }
        if (lower.startsWith("rule")) {
            return "rule";
        }
        return lower;
    }

    /**
     * 确定性修复：最多 2 轮，只修结构性问题；每轮写 AUTO_FIX trace。
     *
     * @param forceFirstRound AI 修复后强制执行一次，保证「每天最少景点数」等结构约束不被 AI 改坏。
     */
    private FixResult deterministicFix(
        PlanningContext context,
        PlannedRoute route,
        PlanningJob job,
        List<PlanDefect> defects,
        boolean forceFirstRound
    ) {
        List<PlanDefect> current = defects == null ? List.of() : defects;
        boolean firstRound = true;
        for (int round = 0; round < MAX_DETERMINISTIC_FIX_ROUNDS; round++) {
            boolean shouldRun = (firstRound && forceFirstRound) || hasStructural(current);
            firstRound = false;
            if (!shouldRun) {
                break;
            }
            DeterministicRouteRepairer.RepairOutcome outcome =
                deterministicRepairer.repair(context, route, current);
            if (outcome.route() == route) {
                break;
            }
            route = postProcessor.process(context, outcome.route());
            List<PlanDefect> after = consistencyChecker.check(context, route);
            job.record(PlanningStage.VALIDATING, "AUTO_FIX",
                "AUTO_FIX fixed=" + outcome.fixed() + " remaining=" + after.size(), 0);
            current = after;
            if (outcome.fixed() == 0) {
                break;
            }
        }
        return new FixResult(route, current);
    }

    /**
     * 候选版本择优：优先确定性高危更少，其次总高危更少，再看综合评分，最后比总问题数。
     */
    boolean isBetterCandidate(
        QualityReview candidate,
        List<PlanDefect> candidateDefects,
        QualityReview incumbent,
        List<PlanDefect> incumbentDefects
    ) {
        if (candidate == null) {
            return false;
        }
        if (incumbent == null) {
            return true;
        }
        long candDetHigh = countBlocking(candidateDefects);
        long incDetHigh = countBlocking(incumbentDefects);
        if (candDetHigh != incDetHigh) {
            return candDetHigh < incDetHigh;
        }
        long candTotalHigh = candDetHigh + countBlocking(candidate.safeIssues());
        long incTotalHigh = incDetHigh + countBlocking(incumbent.safeIssues());
        if (candTotalHigh != incTotalHigh) {
            return candTotalHigh < incTotalHigh;
        }
        if (candidate.score() != incumbent.score()) {
            return candidate.score() > incumbent.score();
        }
        return candidate.safeIssues().size() < incumbent.safeIssues().size();
    }

    private long countBlocking(List<PlanDefect> list) {
        return list == null ? 0 : list.stream().filter(PlanDefect::blocking).count();
    }

    private boolean hasStructural(List<PlanDefect> defects) {
        return defects.stream().anyMatch(defect -> STRUCTURAL_DEFECTS.contains(defect.code()));
    }

    private record FixResult(PlannedRoute route, List<PlanDefect> defects) {
    }

    private Map<String, IntercityTransport> prefetchIntercity(TripRequirements requirements) {
        if (intercityTransportService == null || requirements == null) {
            return Map.of();
        }
        List<IntercityTransportService.CityPair> pairs = new ArrayList<>();
        String prev = "";
        for (CityStay stay : requirements.safeCities()) {
            if (stay == null || stay.city() == null || stay.city().isBlank()) {
                continue;
            }
            String curr = stay.city().trim();
            if (!prev.isBlank() && !prev.equals(curr)) {
                pairs.add(new IntercityTransportService.CityPair(prev, curr));
            }
            prev = curr;
        }
        if (pairs.isEmpty()) {
            return Map.of();
        }
        try {
            List<IntercityTransport> legs = intercityTransportService.lookupAll(pairs);
            Map<String, IntercityTransport> map = new LinkedHashMap<>();
            for (IntercityTransport leg : legs) {
                if (leg != null && leg.from_city() != null && leg.to_city() != null) {
                    map.put(leg.from_city().trim() + "->" + leg.to_city().trim(), leg);
                }
            }
            return map;
        } catch (Exception ex) {
            log.warn("[PlanV2][Prefetch] 跨城交通前置查询失败 reason={}", ex.getMessage());
            return Map.of();
        }
    }

    private Map<Integer, HolidayCalendarService.HolidayInfo> prefetchHolidays(LocalDate start, int totalDays) {
        if (holidayCalendarService == null || start == null || totalDays <= 0) {
            return Map.of();
        }
        Map<Integer, HolidayCalendarService.HolidayInfo> map = new LinkedHashMap<>();
        for (int i = 0; i < totalDays; i++) {
            try {
                map.put(i, holidayCalendarService.lookup(start.plusDays(i)));
            } catch (Exception ignored) {
                // skip single day failure
            }
        }
        return map;
    }

    private Map<String, Map<String, LiveTravelFactService.SpotFact>> prefetchKnownFacts(
        CandidateCatalog catalog,
        TripRequirements requirements
    ) {
        if (liveTravelFactService == null || catalog == null || requirements == null) {
            return Map.of();
        }
        Map<String, Map<String, LiveTravelFactService.SpotFact>> result = new LinkedHashMap<>();
        LocalDate tripStart = parseRequirementsStartDate(requirements);
        for (CityStay stay : requirements.safeCities()) {
            if (stay == null || stay.city() == null || stay.city().isBlank()) {
                continue;
            }
            String city = stay.city().trim();
            List<MapPoi> pois = catalog.attractionIds(city).stream()
                .map(id -> catalog.attraction(id).orElse(null))
                .filter(java.util.Objects::nonNull)
                .toList();
            if (!pois.isEmpty()) {
                Map<String, LiveTravelFactService.SpotFact> known =
                    liveTravelFactService.lookupKnownAttractions(city, pois, tripStart);
                if (!known.isEmpty()) {
                    result.put(city, known);
                }
            }
        }
        return result;
    }

    private Map<String, Map<String, LiveTravelFactService.SpotFact>> runParallelRouteEnrichment(
        PlanningContext context,
        PlannedRoute route
    ) {
        if (liveTravelFactService == null && routeTimeService == null) {
            return Map.of();
        }
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("route-enrich")) {
            var spotHandle = runner.submit("spot-facts", Duration.ofSeconds(18),
                () -> enrichRouteSpotFacts(context, route),
                Map.<String, Map<String, LiveTravelFactService.SpotFact>>of());
            var hotelHandle = runner.submitRunnable("hotel-facts", Duration.ofSeconds(10),
                () -> prefetchRouteHotelFacts(context, route));
            var routeTimeHandle = runner.submitRunnable("route-precompute", Duration.ofSeconds(8),
                () -> precomputeDailyRouteTimes(context, route));

            hotelHandle.await();
            routeTimeHandle.await();
            Map<String, Map<String, LiveTravelFactService.SpotFact>> spots = spotHandle.await();
            log.info("[PlanV2][Prefetch] 路线并发核验完成 timing=[{}]", runner.summary());
            return spots;
        } catch (Exception ex) {
            log.warn("[PlanV2][Prefetch] 并发核验阶段跳过异常 reason={}", ex.getMessage());
            return Map.of();
        }
    }

    private void prefetchRouteHotelFacts(PlanningContext context, PlannedRoute route) {
        if (liveTravelFactService == null || context == null || route == null) {
            return;
        }
        Map<String, List<MapPoi>> hotelsByCity = new LinkedHashMap<>();
        for (PlannedDay day : route.safeDays()) {
            if (day.hotelPoiId() == null) {
                continue;
            }
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            if (city.isBlank()) {
                continue;
            }
            context.catalog().hotel(day.hotelPoiId()).ifPresent(hotel ->
                hotelsByCity.computeIfAbsent(city, k -> new ArrayList<>()).add(hotel));
        }
        if (hotelsByCity.isEmpty()) {
            return;
        }
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("hotel-facts-cities")) {
            List<ParallelTaskRunner.TaskHandle<Void>> handles = new ArrayList<>();
            hotelsByCity.forEach((city, hotels) -> handles.add(runner.submitRunnable(
                "hotel:" + city,
                Duration.ofSeconds(8),
                () -> liveTravelFactService.enrichHotels(city, hotels)
            )));
            handles.forEach(ParallelTaskRunner.TaskHandle::await);
        }
    }

    private void precomputeDailyRouteTimes(PlanningContext context, PlannedRoute route) {
        if (routeTimeService == null || context == null || route == null) {
            return;
        }
        List<List<com.zkry.map.dto.MapPoint>> chains = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            if (day.safeStops().isEmpty()) {
                continue;
            }
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
            com.zkry.map.dto.MapPoint anchor = hotel != null && hotel.location() != null && hotel.location().available()
                ? hotel.location()
                : context.catalog().center(city);
            List<com.zkry.map.dto.MapPoint> chain = new ArrayList<>();
            if (anchor != null && anchor.available()) {
                chain.add(anchor);
            }
            for (PlannedStop stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId())
                    .map(MapPoi::location)
                    .filter(com.zkry.map.dto.MapPoint::available)
                    .ifPresent(chain::add);
            }
            if (anchor != null && anchor.available()) {
                chain.add(anchor);
            }
            if (chain.size() >= 2) {
                chains.add(chain);
            }
        }
        if (!chains.isEmpty()) {
            routeTimeService.precomputeDaily(chains, context.drive() ? "drive" : "transit",
                context.requirements().primaryCity());
        }
    }

    private void precomputeCrossDayIfNeeded(PlanningContext context, PlannedRoute route) {
        if (routeTimeService == null || context == null || route == null) {
            return;
        }
        List<List<com.zkry.map.dto.MapPoint>> dayPoints = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            List<com.zkry.map.dto.MapPoint> pts = day.safeStops().stream()
                .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
                .filter(java.util.Objects::nonNull)
                .map(MapPoi::location)
                .filter(com.zkry.map.dto.MapPoint::available)
                .toList();
            if (!pts.isEmpty()) {
                dayPoints.add(pts);
            }
        }
        if (!dayPoints.isEmpty()) {
            routeTimeService.precomputeCrossDay(dayPoints, context.drive() ? "drive" : "transit",
                context.requirements().primaryCity());
        }
    }

    /** 仅当实时核验揭示闭馆日冲突或早闭园（<=17:30）变化时，才重跑收口交换天次/顺序，避免无意义的重复高德周边搜。 */
    private boolean needsReprocessAfterFacts(
        PlanningContext context,
        PlannedRoute route,
        Map<String, Map<String, LiveTravelFactService.SpotFact>> liveFacts
    ) {
        if (liveFacts == null || liveFacts.isEmpty()) {
            return false;
        }
        for (PlannedDay day : route.safeDays()) {
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                if (context.isClosedOnDay(day.dayIndex(), city, poi)) {
                    return true;
                }
                var fact = context.spotFact(city, poi.name());
                if (fact != null && fact.openHours() != null && !fact.openHours().isBlank()) {
                    Integer closeMin = TimelineJudge.lastCloseMinute(fact.openHours());
                    if (closeMin != null && closeMin <= 17 * 60 + 30) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private Map<String, Map<String, LiveTravelFactService.SpotFact>> enrichRouteSpotFacts(
        PlanningContext context,
        PlannedRoute route
    ) {
        if (liveTravelFactService == null || context == null || route == null) {
            return Map.of();
        }
        Map<String, List<MapPoi>> spotsByCity = new LinkedHashMap<>();
        for (PlannedDay day : route.safeDays()) {
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            if (city.isBlank()) {
                continue;
            }
            for (PlannedStop stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId()).ifPresent(poi ->
                    spotsByCity.computeIfAbsent(city, k -> new ArrayList<>()).add(poi));
            }
        }
        if (spotsByCity.isEmpty()) {
            return Map.of();
        }
        LocalDate tripStart = parseRequirementsStartDate(context == null ? null : context.requirements());
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("spot-facts-cities")) {
            Map<String, ParallelTaskRunner.TaskHandle<Map<String, LiveTravelFactService.SpotFact>>> handles = new LinkedHashMap<>();
            spotsByCity.forEach((city, pois) -> handles.put(
                city,
                runner.submit("spots:" + city, Duration.ofSeconds(16),
                    () -> liveTravelFactService.enrichAttractions(city, pois, tripStart),
                    Map.of())
            ));
            Map<String, Map<String, LiveTravelFactService.SpotFact>> out = new LinkedHashMap<>();
            handles.forEach((city, handle) -> {
                Map<String, LiveTravelFactService.SpotFact> facts = handle.await();
                if (facts != null && !facts.isEmpty()) {
                    out.put(city, facts);
                }
            });
            return out;
        } catch (Exception ex) {
            log.warn("[PlanV2][Prefetch] 入选景点实时核验跳过 reason={}", ex.getMessage());
            return Map.of();
        }
    }

    private TripRequirements compileConstraintsIfNeeded(TripRequirements raw) {
        if (raw == null) {
            return null;
        }
        if (!raw.safeConstraints().isEmpty()) {
            return raw;
        }
        com.zkry.planning.extraction.IntentCompiler compiler =
            intentCompiler != null ? intentCompiler : new com.zkry.planning.extraction.IntentCompiler();
        TripRequirements compiled = compiler.compileAndAttach(raw);
        if (!compiled.safeConstraints().isEmpty()) {
            log.info("[PlanV2][IntentCompiler] 编译完成 dayStart={} dayEnd={} lateNight={} customActivities={} dietary={} pace={}",
                compiled.safeConstraints().safePreferredDayStart(),
                compiled.safeConstraints().safePreferredDayEnd(),
                compiled.safeConstraints().allow_late_night(),
                compiled.safeConstraints().safeCustomActivities().size(),
                compiled.safeConstraints().safeDietaryRestrictions(),
                compiled.safePace());
        }
        return compiled;
    }

    private LocalDate parseRequirementsStartDate(TripRequirements requirements) {
        if (requirements == null) {
            return LocalDate.now();
        }
        try {
            return LocalDate.parse(requirements.safeStartDate());
        } catch (Exception ex) {
            return LocalDate.now();
        }
    }

    private void publish(
        PlanningJob job,
        PlanningStage stage,
        String status,
        String message,
        int progress,
        Map<String, Object> detail
    ) {
        persistJob(job);
        eventPublisher.publish(job, stage, status, message, progress, detail);
    }

    private void persistJob(PlanningJob job) {
        if (jobStore == null || job == null) {
            return;
        }
        // 防止节点 A 在阶段收尾时用旧的 cancelled=false 快照覆盖节点 B 写入的取消状态。
        if (!job.isCancelled() && jobStore.isCancelled(job.id())) {
            job.cancel("已取消本次规划");
            return;
        }
        jobStore.save(job);
    }

    private void record(PlanningJob job, PlanningStage stage, long stageStart, String message) {
        job.record(stage, "done", message, System.currentTimeMillis() - stageStart);
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        jobs.entrySet().removeIf(entry -> now - entry.getValue().createdAt() > JOB_TTL_MS);
    }

    @PreDestroy
    public void shutdown() {
        if (nodeHeartbeatScheduler != null) {
            nodeHeartbeatScheduler.shutdownNow();
        }
        if (jobStore != null) {
            jobStore.unregisterNode();
        }
        executor.shutdownNow();
    }
}
