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
 * 行程规划总调度大脑（核心编排器）。
 *
 * <p>如果把一次行程生成看作一条流水线，这个类就是整条流水线的「总控中心」，负责把用户的一句旅游需求，
 * 依次推进为一份可落地、可预订、无明显硬伤的完整行程单：
 * <pre>
 *   ① 需求编译与资料并发采集（高德 POI / 天气 / 跨城交通 / 节假日）
 *        ↓
 *   ② 提纯候选池 & 选点排路线（混合策略：片区聚类骨架 + AI 选点，失败自动降级纯规则）
 *        ↓
 *   ③ 路线收口 & 并发核验（日内 2-opt 顺路排序、餐宿锚定 + 实时票价/酒店/路网预热）
 *        ↓
 *   ④ 确定性规则体检与自动修硬伤（先用算法修掉空天、超量、闭馆、绕路、超时等客观问题）
 *        ↓
 *   ⑤ AI 独立质量审核（由独立裁判从体验、节奏、合理性角度打分并挑刺）
 *        ↓
 *   ⑥ AI 定向修复与「择优防劣化」（未过审时最多修 1 轮，只有比旧版更好才替换）
 *        ↓
 *   ⑦ 交付前硬约束终检 & 最终组装（核查忌口/夜生活/作息等硬约束，回填预算并持久化）
 * </pre>
 *
 * <p>本类在工程上重点解决了 4 个实际问题：
 * <ol>
 *   <li><b>异步不阻塞 & 进度可视化</b>：提交后立刻返回 jobId，后台在 Java 21 虚拟线程中执行，每个阶段通过 SSE 实时推送进度给前端。</li>
 *   <li><b>多机共享 & 重启不丢任务</b>：借助 {@link PlanningJobStore}（Redis）外置任务状态与节点心跳，服务重启后可自动接管中断任务。</li>
 *   <li><b>并发限流 & 故障隔离</b>：用信号量限制同时执行的规划任务数（防打爆外部 API），外部资料查询均带独立超时与降级兜底。</li>
 *   <li><b>全链路可观测</b>：统一串联 TraceID、Prometheus 阶段耗时/评分指标与 OpenTelemetry 链路追踪，便于线上排查慢请求。</li>
 * </ol>
 */
@Service
public class PlanningOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PlanningOrchestrator.class);

    // ==================== 运行参数与阈值常量 ====================

    /** 本地内存缓存中任务快照的最长保留时间（2 小时），到期自动清理防内存泄漏。 */
    private static final long JOB_TTL_MS = 2 * 60 * 60 * 1000L;
    /** 服务重启后允许自动续跑中断任务的时间窗口（10 分钟内创建的任务可恢复，超时则直接置失败）。 */
    private static final long RECOVERY_WINDOW_MS = 10 * 60 * 1000L;
    /** 当前服务实例向 Redis 上报「存活心跳」的时间间隔（10 秒）。 */
    private static final long NODE_HEARTBEAT_INTERVAL_SEC = 10L;
    /** 周期性巡检「原宿主节点已失联的孤儿任务」的间隔（15 秒）。 */
    private static final long ORPHAN_RECOVERY_INTERVAL_SEC = 15L;
    /** AI 质检不通过时，最多允许 AI 返工修复的轮数（控制响应时长与 Token 成本）。 */
    private static final int MAX_REPAIR_ROUNDS = 1;
    /** 确定性规则修复器（纯算法修硬伤）单阶段最多执行的轮数。 */
    private static final int MAX_DETERMINISTIC_FIX_ROUNDS = 2;

    /** 结构性硬伤编码：空天、景点过多、重复景点、漏掉必去、包含避开、缺正餐、单段跨度过长（优先由确定性算法直接修掉）。 */
    private static final java.util.Set<String> STRUCTURAL_DEFECTS = java.util.Set.of(
        "EMPTY_DAY", "TOO_MANY_STOPS", "DUPLICATE_STOP", "MUST_SEE_MISSING",
        "AVOID_INCLUDED", "MEAL_MISSING", "LEG_TOO_LONG");
    /** 时间轴冲突编码：闭馆/营业时间冲突、全天超时、错过饭点、餐厅打烊、步行负荷过高（命中时触发跨天重排）。 */
    private static final java.util.Set<String> TIMELINE_DEFECTS = java.util.Set.of(
        "OPEN_TIME_CONFLICT", "DAY_OVERRUN", "MEAL_WINDOW_MISS", "MEAL_CLOSED", "WALKING_LOAD_HIGH");

    // ==================== 核心流水线协作组件（按执行顺序排列） ====================

    /** 步骤 1：资料采集服务（调用高德地图/天气等外部接口获取城市景点、酒店、餐饮与天气）。 */
    private final TripResearchService researchService;
    /** 步骤 2：候选池构建器（对原始采集结果去重、过滤黑名单/避开项，提纯成干净的候选目录）。 */
    private final CandidatePoolBuilder poolBuilder;
    /** 步骤 3：规划策略选择器（在混合策略 hybrid / AI 自由编排 / 纯规则兜底之间选择合适策略）。 */
    private final PlanningStrategySelector strategySelector;
    /** 步骤 4：路线后处理器（负责日内顺路排序 2-opt、午餐/晚餐贴景锚定、酒店重心纠偏、周一闭馆互换）。 */
    private final RoutePostProcessor postProcessor;
    /** 步骤 5：确定性一致性校验器（纯代码规则体检，检查结构硬伤与时间轴冲突）。 */
    private final PlanConsistencyChecker consistencyChecker;
    /** 步骤 6：确定性自动修复器（用算法直接修补空天、缺餐、必去缺失等明确硬伤，不浪费 AI 额度）。 */
    private final DeterministicRouteRepairer deterministicRepairer;
    /** 步骤 7：AI 独立质量审核服务（从游客真实体验视角打分并输出问题清单）。 */
    private final PlanQualityReviewService reviewService;
    /** 步骤 8：AI 定向修复服务（针对未过审的阻塞问题，请大模型做局部精准微调）。 */
    private final PlanRepairService repairService;
    /** 审核放行门禁（判断当前质检结果是否达标，以及筛选必须修复的高危阻塞项）。 */
    private final ReviewGate reviewGate;
    /** 步骤 9：最终行程组装器（把内部路线模型回填真实坐标、交通耗时、预算明细，拼成前端可用的 TripPlan）。 */
    private final PlanAssembler assembler;
    /** SSE 事件发布器（负责将各阶段进度实时推送给前端页面，并同步写入 Redis Stream 支持断线续传）。 */
    private final PlanningEventPublisher eventPublisher;
    /** 监控指标收集器（上报 Prometheus 耗时、成功率、Token、修复轮次等指标；单测可为空）。 */
    private final TripstarMetrics tripstarMetrics;
    /** OpenTelemetry / Micrometer 观测注册表（用于生成分布式链路 Span；单测可为空）。 */
    private final ObservationRegistry observationRegistry;

    // ==================== 并发执行与本地状态管理 ====================

    /** Java 21 虚拟线程执行器：每个规划任务独占一个轻量虚拟线程，高并发 IO 等待不占系统线程池。 */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /** 并发准入信号量：同一时刻最多允许 8 个规划任务并行执行，防止瞬时流量打垮外部高德/大模型接口。 */
    private final Semaphore activeJobSlots = new Semaphore(8);
    /** 本机 L1 任务缓存（jobId -> 任务快照），用于快速查询；多机真相以 Redis（jobStore）为准。 */
    private final Map<String, PlanningJob> jobs = new ConcurrentHashMap<>();
    /** 本机正在运行的后台任务句柄（jobId -> Future），用于支持用户中途一键取消并中断线程。 */
    private final Map<String, Future<?>> runningFutures = new ConcurrentHashMap<>();
    /** 单线程后台定时调度器：负责定期续租节点心跳 & 扫描认领失联节点的孤儿任务。 */
    private ScheduledExecutorService nodeHeartbeatScheduler;

    // ==================== 可选扩展组件（未配置或单元测试环境下允许自动降级） ====================

    /** 外置任务持久化存储（基于 Redis Hash + Stream），实现多实例共享与重启恢复。 */
    @Autowired(required = false)
    private PlanningJobStore jobStore;

    /** 跨城交通查询服务（多城市行程时并发查询高铁/航班耗时与参考票价）。 */
    @Autowired(required = false)
    private IntercityTransportService intercityTransportService;

    /** 中国法定节假日日历服务（识别行程日期是否落入节假日或调休工作日）。 */
    @Autowired(required = false)
    private HolidayCalendarService holidayCalendarService;

    /** 实时旅游事实核验服务（联网核查入选景点/酒店的真实门票价、开放时间与闭馆规律）。 */
    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    /** 路网耗时计算与预热服务（批量预计算日内/跨天点对点通勤耗时并缓存）。 */
    @Autowired(required = false)
    private RouteTimeService routeTimeService;

    /** 用户自然语言约束编译器（把备注里的“晚起、不吃辣、晚上想去清吧”编译成结构化硬约束）。 */
    @Autowired(required = false)
    private com.zkry.planning.extraction.IntentCompiler intentCompiler;

    /** 交付前硬约束终检器（出团前最后一遍核查并轻量补救忌口、作息、自定义业态等硬约束）。 */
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
     * Spring 启动后自动初始化外置任务状态机制：
     * 1) 立即向 Redis 注册本节点存活心跳，并每 10 秒自动续期；
     * 2) 启动每 15 秒一次的后台巡检，自动发现并接管因其他节点宕机或快速重启遗留的「孤儿任务」；
     * 3) 启动当下立刻执行一次孤儿任务恢复。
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
     * 孤儿任务自动恢复（防服务重启丢任务）：
     * 扫描 Redis 中原执行节点已失联但尚未结束的任务，通过分布式抢锁只允许一台实例接管：
     * - 若仍在 10 分钟恢复窗口内且需求完整：重新提交到虚拟线程自动续跑，并通知前端；
     * - 若已超时或需求无效：安全标记为失败并关闭事件流，避免前端无限转圈等待。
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

    /** 创建无归属用户的规划任务（多用于内部测试或匿名场景）。 */
    public PlanningJob createJob(TripRequirements requirements, String sessionId) {
        return createJob(requirements, sessionId, null);
    }

    /**
     * 提交一个新的异步行程规划任务（对外主入口）。
     *
     * <p>该方法会立即完成三件事后马上返回，不会让 HTTP 请求干等几十秒：
     * 1) 校验核心必填项（至少包含目标城市和游玩天数）；
     * 2) 生成 12 位唯一 jobId，写入本机缓存与 Redis 外置存储；
     * 3) 把真正的规划流程 {@link #run(PlanningJob)} 提交到虚拟线程后台异步执行（自动透传 TraceID 上下文）。
     */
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

    /** 取消指定规划任务（不校验归属用户，仅供内部调用）。 */
    public Optional<PlanningJob> cancelJob(String jobId) {
        return cancelJob(jobId, null);
    }

    /**
     * 用户主动取消正在进行的规划任务：
     * 先校验任务归属权限（防止越权取消他人任务），再将状态置为已取消、落盘 Redis、
     * 中断本机正在运行的后台线程，并推送取消事件关闭前端 SSE 连接。
     */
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

    /**
     * 查询规划任务最新快照（兼顾单机性能与多机一致性）：
     * - 若任务已结束或未启用 Redis，直接返回本机 L1 缓存；
     * - 若任务正在本机运行中，顺带向 Redis 确认一下是否被其他节点取消；
     * - 若任务不在本机运行（例如请求打到了集群里的另一台机器），则直接从 Redis 拉取最新状态。
     */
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

    /** 查询任务，若不存在或已过期则直接抛出 404 业务异常。 */
    public PlanningJob require(String jobId) {
        return find(jobId).orElseThrow(() -> new BizException(CommonErrorCode.NOT_FOUND, "任务不存在或已过期。"));
    }

    /** 查询任务并严格校验归属权，防止用户越权查看或订阅他人的规划结果。 */
    public PlanningJob requireOwned(String jobId, Long userId) {
        PlanningJob job = require(jobId);
        if (userId == null || !job.isOwnedBy(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权访问该规划任务");
        }
        return job;
    }

    /**
     * 行程规划后台主执行流水线（运行在独立虚拟线程中）。
     *
     * <p>整体按 7 个清晰阶段顺序推进，每阶段开始/结束都会推送 SSE 进度事件、记录阶段耗时与监控指标，
     * 且在关键节点频繁检查取消状态（{@link #isCancelledOrInterrupted}），确保用户取消后能立刻停机省下外部 API 费用。
     */
    private void run(PlanningJob job) {
        // ==================== 阶段 0：初始化全链路追踪、监控累加器与并发限流准入 ====================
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
            // 把用户备注里的自然语言要求（如“早起困难”“不吃海鲜”“晚上想去清吧”）编译为结构化硬约束
            TripRequirements requirements = compileConstraintsIfNeeded(job.requirements());
            long stageStart = System.currentTimeMillis();
            PlanningStage activeStage = null;
            long activeStageStart = stageStart;
            boolean acquired = false;
            try {
                // 申请并发执行名额（最多 8 个任务同时跑，超出时自动排队等待，保护外部 API 不被限流）
                activeJobSlots.acquire();
                acquired = true;
                if (isCancelledOrInterrupted(job)) {
                    return;
                }

                // ==================== 阶段 1：并发采集外部资料 & 提纯候选池（进度 8% -> 24%） ====================
                long jobStart = System.currentTimeMillis();
                stageStart = jobStart;
                activeStage = PlanningStage.RESEARCHING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.RESEARCHING, 8, "正在解析需求与城市定位");
                publish(job, PlanningStage.RESEARCHING, "running", job.message(), 8, Map.of());
                LocalDate tripStart = LocalDate.parse(requirements.safeStartDate());
                var tripRequest = RequirementRequestMapper.toRequest(requirements, tripStart);
                // 合并用户明确指定的“必去景点”与备注中提取的关键词，作为定向补搜目标
                List<String> researchTargets = mergeResearchTargets(requirements);

                if (isCancelledOrInterrupted(job)) {
                    recordStageMetric(accumulator, activeStage, currentStrategyTag(job), "cancelled",
                        System.currentTimeMillis() - activeStageStart);
                    activeStage = null;
                    return;
                }
                job.advance(PlanningStage.RESEARCHING, 14, "正在并发采集高德景点、酒店、餐饮与天气");
                publish(job, PlanningStage.RESEARCHING, "running", job.message(), 14, Map.of());

                // 并发采集 3 路外部资料：高德城市资料（主路径）+ 跨城高铁/航班（降级为空）+ 法定节假日（降级为空），互不拖慢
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
                // 从海量原始 POI 中去重、过滤黑名单与避开项，构建高质量候选目录，并预取本地已知票价/开放时间
                CandidateCatalog catalog = poolBuilder.build(mapContext, requirements);
                Map<String, Map<String, LiveTravelFactService.SpotFact>> knownFacts = prefetchKnownFactsSafe(catalog, requirements);
                PlanningContext context = PlanningContext.of(
                    requirements, mapContext, catalog, intercityMap, knownFacts, dayHolidays);

                // 前置合法性门禁：尽早拦住无效城市名（如填了省份名）或可用景点数不足天数的情况，直接给用户清晰提示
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

                // ==================== 阶段 2：策略选点排线 + 路线收口 + 并发联网核验（进度 30% -> 52%） ====================
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.PLANNING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.PLANNING, 30, "正在选择景点并排布每天路线");
                publish(job, PlanningStage.PLANNING, "running", job.message(), 30, Map.of());
                // 先按策略（默认 hybrid：地理片区聚类骨架 + AI 选点）生成初版路线，再做日内顺路排序与餐宿锚定
                PlannedRoute route = planRoute(context, job);
                route = postProcessor.process(context, route);
                long planCoreMs = System.currentTimeMillis() - stageStart;

                // 并发同步核验：只针对「已入选」的景点/酒店联网核查真实票价与闭馆日，同时预热日内真实路网通勤时间
                long enrichStart = System.currentTimeMillis();
                Map<String, Map<String, LiveTravelFactService.SpotFact>> liveRouteFacts =
                    runParallelRouteEnrichment(context, route);
                long enrichMs = System.currentTimeMillis() - enrichStart;
                if (!liveRouteFacts.isEmpty()) {
                    context = context.withMergedSpotFacts(liveRouteFacts);
                    // 若联网查出某景点当天闭馆或 17:30 前早闭园，则按新事实重跑一次路线收口自动换天/调序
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

                // ==================== 阶段 3：确定性规则体检 + 自动修硬伤 + 跨天重排（进度 52% -> 58%） ====================
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.VALIDATING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.VALIDATING, 52, "正在做确定性校验");
                publish(job, PlanningStage.VALIDATING, "running", job.message(), 52, Map.of());
                // 用纯代码规则给初版路线做客观“体检”（查空天、重复景点、必去缺失、闭馆、超时等）
                List<PlanDefect> defects = consistencyChecker.check(context, route);
                record(job, PlanningStage.VALIDATING, stageStart, "缺陷=" + defects.size());
                recordTimeline(job, defects);
                // 明确的结构硬伤直接由确定性算法先修掉（快且准、不花 Token），把更主观的体验问题留给后面的 AI 审核
                FixResult fixed = deterministicFix(context, route, job, defects, false);
                route = fixed.route();
                defects = fixed.defects();
                // 若多天行程仍存在“某天塞太满/闭馆冲突”等时间轴问题，则尝试跨天挪动景点重新平衡负荷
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
                // 统一推演并回写每一站的精确仿真起止时间（例如 09:00-11:30），保证 AI 审核与前端展示口径完全一致
                route = TimelineJudge.schedule(context, route, routeTimeService);
                long validateMs = System.currentTimeMillis() - stageStart;
                recordStageMetric(accumulator, PlanningStage.VALIDATING, currentStrategyTag(job), "ok", validateMs);
                activeStage = null;
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                publish(job, PlanningStage.VALIDATING, "done", "确定性校验完成", 58,
                    Map.of("defects", defects.size()));

                // ==================== 阶段 4：AI 独立质量审核（进度 62% -> 70%） ====================
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.REVIEWING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.REVIEWING, 62, "AI 正在独立审核路线");
                publish(job, PlanningStage.REVIEWING, "running", job.message(), 62, Map.of());
                // 请独立裁判模型通读完整行程与体检报告，输出综合评分、体验风险提示及待修复问题清单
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

                // ==================== 阶段 5：AI 定向修复与「择优防劣化」闭环（进度 70% -> 80%） ====================
                int round = 0;
                long repairMs = 0;
                // 始终保留“目前最优版本”作为兜底基线，防止 AI 改完反而把原本正常的行程改坏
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
                // 退出修复循环后，回滚采用全程综合质量最优的那个版本
                route = bestRoute;
                review = bestReview;
                defects = bestDefects;

                // ==================== 阶段 6：交付前硬约束终检 & 缺陷报告合并 ====================
                // 对忌口限制、自定义业态（如清吧/夜游）、作息时间做交付前最后一遍硬核验与轻量自动补救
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

                // 把确定性规则发现的问题去重合并进 AI 审核报告，确保前端体检卡片展示完整、不遗漏
                QualityReview visibleReview = mergeDeterministicIssues(review, defects);
                int mergedIssues = visibleReview.safeIssues().size() - review.safeIssues().size();
                if (mergedIssues > 0) {
                    job.record(PlanningStage.ASSEMBLING, "REVIEW_MERGE",
                        "并入确定性缺陷 " + mergedIssues + " 项", 0);
                }

                // ==================== 阶段 7：组装最终行程单、持久化并推送完成（进度 92% -> 100%） ====================
                if (isCancelledOrInterrupted(job)) {
                    return;
                }
                stageStart = System.currentTimeMillis();
                activeStage = PlanningStage.ASSEMBLING;
                activeStageStart = stageStart;
                job.advance(PlanningStage.ASSEMBLING, 92, "正在回填真实数据与预算");
                publish(job, PlanningStage.ASSEMBLING, "running", job.message(), 92, Map.of());
                // 回填每个景点的真实地址/坐标/门票/餐饮与交通耗时，汇总总预算生成最终 TripPlan
                TripPlan plan = assembler.assemble(context, route, visibleReview, defects);
                long assembleMs = System.currentTimeMillis() - stageStart;
                record(job, PlanningStage.ASSEMBLING, stageStart, "组装完成");
                recordStageMetric(accumulator, PlanningStage.ASSEMBLING, currentStrategyTag(job), "ok", assembleMs);
                activeStage = null;

                // 若质检仍未完全达标，提取最多 3 条高危提示作为风险说明展示给用户（不隐瞒瑕疵）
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
                // ==================== 统一异常处理：区分「主动取消」与「真实失败」 ====================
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
                // ==================== 收尾清理：释放并发信号量、上报总指标、关闭 SSE 流 ====================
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

    /**
     * 检查当前任务是否已被取消或线程被中断（同时检查本机状态与 Redis 跨实例取消标记）。
     */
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

    /** 判断捕获到的异常是否源于主动取消/线程中断，避免把用户取消误记为系统异常。 */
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

    /** 将用户填写的“必去景点”与备注里提取的关键词去重合并（上限 6 个），作为高德定向补搜清单。 */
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

    /** 带 6 秒超时保护地预取本地已知景点票价与开放时间，超时或异常直接降级为空 Map，不拖慢主流程。 */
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

    /**
     * 记录单个规划阶段的监控耗时并打点一个子级 OpenTelemetry Span，方便在 Grafana 中按阶段定位性能瓶颈。
     */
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

    /** 记录一次 AI 修复轮次的触发情况与结果（improved 改善 / unchanged 未改善 / skipped 无可修项）。 */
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

    /** 任务收尾时上报最终质检得分与通过状态，用于观测长期规划质量趋势。 */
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

    /** 获取当前任务实际使用的规划策略标签（用于监控分组统计）。 */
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

    /** 将具体策略名（如 hybrid-algo）归一化为固定低基数标签，避免 Prometheus 指标标签爆炸。 */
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
     * 候选版本择优（防 AI 越修越差的核心比较器）：
     * 按严格优先级逐项比较：
     * 1) 确定性规则发现的高危问题越少越好；
     * 2) 确定性 + AI 审核总高危问题越少越好；
     * 3) 综合质检评分越高越好；
     * 4) 总问题数越少越好。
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

    /** 并发预取多城市行程中相邻城市间的跨城交通（高铁/航班参考耗时与票价），单城市行程直接跳过。 */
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

    /** 按天查询本次行程覆盖日期的法定节假日与调休信息，供后续闭馆规则与人流提示使用。 */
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

    /** 从本地知识/缓存库批量查询候选景点的已知票价与营业时间（纯本地查询，不发外部联网请求）。 */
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

    /**
     * 选点完成后的「三路并发核验」加速阶段：
     * 同一时间用虚拟线程并行做 3 件事（且各自独立超时、互不影响）：
     * 1) 联网核查入选景点的实时票价与开放/闭馆时间（18s 超时）；
     * 2) 联网核查入选酒店的实时参考价（10s 超时）；
     * 3) 批量预计算每天景点之间的真实通勤时间并写入缓存（8s 超时），供后续时间轴仿真直接命中。
     */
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

    /** 按城市并发联网核查入选酒店的真实参考价格（写入缓存供后续预算汇总使用）。 */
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

    /** 构造每天「酒店 -> 景点 1 -> 景点 2 -> ... -> 酒店」的完整轨迹链，批量预热日内真实路网耗时。 */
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

    /** 当检测到多天时间轴冲突需要跨天挪动景点时，按需预计算跨天景点间的通勤时间。 */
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

    /** 按城市并发联网核查已入选景点的真实门票、开放时间与闭馆规律（仅核查入选点，节省外部额度）。 */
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

    /** 若需求尚未编译结构化约束，则调用 IntentCompiler 从自然语言备注中提取作息、忌口、自定义业态等硬约束。 */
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

    /** 解析行程出发日期，格式异常时安全兜底为当天日期。 */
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

    /** 统一事件出口：先将最新任务快照落盘 Redis，再通过 SSE + Redis Stream 推送给前端。 */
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

    /** 将任务快照写入 Redis；落盘前额外检查是否已被其他节点取消，防止旧快照覆盖取消状态。 */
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

    /** 向任务追踪记录（trace）追加一条阶段完成耗时记录。 */
    private void record(PlanningJob job, PlanningStage stage, long stageStart, String message) {
        job.record(stage, "done", message, System.currentTimeMillis() - stageStart);
    }

    /** 清理本机内存中超过 2 小时（JOB_TTL_MS）的过期任务缓存，防止长期运行导致内存增长。 */
    private void cleanup() {
        long now = System.currentTimeMillis();
        jobs.entrySet().removeIf(entry -> now - entry.getValue().createdAt() > JOB_TTL_MS);
    }

    /** 服务优雅停机清理：停止心跳线程、主动向 Redis 注销节点（让其他实例快速接管未完成任务）并关闭虚拟线程执行器。 */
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
