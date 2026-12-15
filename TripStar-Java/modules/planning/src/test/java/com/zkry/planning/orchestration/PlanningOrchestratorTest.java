package com.zkry.planning.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.common.core.exception.BizException;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.DeterministicRouteRepairer;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningStrategy;
import com.zkry.planning.planning.PlanningStrategySelector;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.planning.RouteQualityScorer;
import com.zkry.planning.planning.RouteSkeletonBuilder;
import com.zkry.planning.review.PlanQualityReviewService;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.review.ReviewGate;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.TripResearchService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 编排状态机：阶段顺序、审核通过、修复回路与失败落盘（不触发真实 AI/高德）。 */
class PlanningOrchestratorTest {

    private final TripResearchService research = mock(TripResearchService.class);
    private final PlanningStrategySelector selector = mock(PlanningStrategySelector.class);
    private final PlanningStrategy strategy = mock(PlanningStrategy.class);
    private final PlanningStrategy ruleStrategy = mock(PlanningStrategy.class);
    private final PlanQualityReviewService reviewService = mock(PlanQualityReviewService.class);
    private final PlanRepairService repairService = mock(PlanRepairService.class);
    private final PlanAssembler assembler = mock(PlanAssembler.class);
    private final PlanningEventPublisher publisher = new PlanningEventPublisher();
    private final RequirementsMerger merger = new RequirementsMerger();

    private final PlanningOrchestrator orchestrator = new PlanningOrchestrator(
        research,
        new CandidatePoolBuilder(),
        selector,
        new RoutePostProcessor(),
        new PlanConsistencyChecker(),
        new DeterministicRouteRepairer(new RouteSkeletonBuilder(new RouteQualityScorer())),
        reviewService,
        repairService,
        new ReviewGate(),
        assembler,
        publisher
    );

    @AfterEach
    void tearDown() {
        orchestrator.shutdown();
    }

    @Test
    void mergesDeterministicIssuesWithoutDuplicates() {
        QualityReview review = new QualityReview(
            88,
            Map.of("feasibility", 90),
            List.of(new PlanDefect("MUST_VISIT_MISSING", "high", 1, "天坛公园", "缺少天坛")),
            "pass",
            "基本可行",
            List.of(),
            "ai"
        );
        PlanDefect timeline = new PlanDefect(
            "OPEN_TIME_CONFLICT", "high", 0, "故宫", "18:30 到达，16:30 闭馆",
            "晚到", "无法入园", "提前到上午");
        List<PlanDefect> defects = List.of(timeline, timeline);

        QualityReview merged = orchestrator.mergeDeterministicIssues(review, defects);

        assertThat(merged.safeIssues()).hasSize(2);
        assertThat(merged.safeIssues()).extracting(PlanDefect::code)
            .containsExactly("MUST_VISIT_MISSING", "OPEN_TIME_CONFLICT");
        assertThat(merged.score()).isEqualTo(88);
        assertThat(review.safeIssues()).hasSize(1);
    }

    @Test
    void candidateSelectionPrefersFewerBlockingDefectsOverHigherScore() {
        QualityReview highScoreWithBlocker = new QualityReview(
            85, Map.of(), List.of(), "needs_repair", "", List.of(), "ai");
        QualityReview lowerScoreClean = new QualityReview(
            78, Map.of(), List.of(), "needs_repair", "", List.of(), "ai");
        PlanDefect blocker = new PlanDefect("OPEN_TIME_CONFLICT", "high", 0, "故宫", "闭馆冲突");

        // 确定性高危更少的版本优先，不被分数高但带高危的版本反超。
        assertThat(orchestrator.isBetterCandidate(
            highScoreWithBlocker, List.of(blocker),
            lowerScoreClean, List.of()
        )).isFalse();
        assertThat(orchestrator.isBetterCandidate(
            lowerScoreClean, List.of(),
            highScoreWithBlocker, List.of(blocker)
        )).isTrue();
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
    }

    private TripRequirements requirements() {
        return requirements(1);
    }

    private TripRequirements requirements(int days) {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", days)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
    }

    private MapPlanningContext mapContext() {
        MapPoint center = new MapPoint(116.4, 39.9);
        return new MapPlanningContext(
            List.of(new MapCityContext(
                "北京",
                center,
                List.of(poi("故宫"), poi("景山公园"), poi("北海公园"), poi("天坛")),
                List.of(poi("北京饭店")),
                List.of(poi("午餐铺"), poi("晚餐铺")),
                List.of()
            )),
            true, "amap", "test"
        );
    }

    private PlannedRoute route(String strategyId, String attractionId) {
        return new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop(attractionId)), List.of("R1", "R2"), "H1", "主题")),
            strategyId
        );
    }

    private QualityReview review(int score, String verdict, List<PlanDefect> issues) {
        return new QualityReview(score, Map.of("feasibility", score), issues, verdict, "summary", List.of(), "ai");
    }

    private PlanningJob await(String jobId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            PlanningJob job = orchestrator.require(jobId);
            if (!"running".equals(job.status())) {
                return job;
            }
            Thread.sleep(50);
        }
        return orchestrator.require(jobId);
    }

    private List<PlanningStage> captureStages() {
        List<PlanningStage> stages = new CopyOnWriteArrayList<>();
        publisher.register(new PlanningEventPublisher.Listener() {
            @Override
            public void onEvent(PlanningEvent event) {
                stages.add(event.stage());
            }
        });
        return stages;
    }

    @Test
    void runsStagesInOrderAndCompletesWhenReviewPasses() throws Exception {
        List<PlanningStage> stages = captureStages();
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("ai-led");
        when(strategy.plan(any())).thenReturn(route("ai-led", "A1"));
        when(reviewService.review(any(), any(), any())).thenReturn(review(88, "pass", List.of()));
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
            List.of(), List.of(), "", null, "transit");
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(plan);

        PlanningJob created = orchestrator.createJob(requirements(), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.stage()).isEqualTo(PlanningStage.COMPLETED);
        assertThat(job.plan()).isSameAs(plan);
        assertThat(job.review().score()).isEqualTo(88);
        assertThat(job.strategyUsed()).isEqualTo("ai-led");
        assertThat(job.trace()).extracting(entry -> entry.stage().name())
            .contains("RESEARCHING", "PLANNING", "VALIDATING", "REVIEWING", "ASSEMBLING");
        assertThat(stages).containsSubsequence(
            PlanningStage.RESEARCHING,
            PlanningStage.PLANNING,
            PlanningStage.VALIDATING,
            PlanningStage.REVIEWING,
            PlanningStage.ASSEMBLING,
            PlanningStage.COMPLETED
        );
    }

    @Test
    void repairsFailingReviewAndKeepsBestRoute() throws Exception {
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("ai-led");
        when(strategy.plan(any())).thenReturn(route("ai-led", "A1"));
        PlanDefect blocking = new PlanDefect("TIME_OVERLOAD", "high", 0, "Day 1", "当天太赶");
        when(reviewService.review(any(), any(), any())).thenReturn(
            review(60, "needs_repair", List.of(blocking)),
            review(90, "pass", List.of())
        );
        PlannedRoute repaired = route("ai-led+repair", "A2");
        when(repairService.repair(any(), any(), any())).thenReturn(repaired);
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
            List.of(), List.of(), "", null, "transit");
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(plan);

        PlanningJob created = orchestrator.createJob(requirements(), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.review().score()).isEqualTo(90);
        assertThat(job.strategyUsed()).isEqualTo("ai-led+repair");
        assertThat(job.trace()).anyMatch(entry -> entry.stage() == PlanningStage.REPAIRING);
        verify(repairService).repair(any(), any(), any());
    }

    @Test
    void marksJobFailedWhenResearchFails() throws Exception {
        when(research.research(anyString(), any())).thenThrow(new BizException("高德服务不可用"));

        PlanningJob created = orchestrator.createJob(requirements(), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("failed");
        assertThat(job.stage()).isEqualTo(PlanningStage.FAILED);
        assertThat(job.error()).contains("高德服务不可用");
        verify(assembler, never()).assemble(any(), any(), any(), any());
    }

    @Test
    void fallsBackToRuleStrategyWhenAiPlanningThrows() throws Exception {
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("ai-led");
        when(strategy.plan(any())).thenThrow(new RuntimeException("AI 超时"));
        when(selector.rule()).thenReturn(ruleStrategy);
        when(ruleStrategy.plan(any())).thenReturn(route("rule-based", "A1"));
        when(reviewService.review(any(), any(), any())).thenReturn(review(88, "pass", List.of()));
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
            List.of(), List.of(), "", null, "transit");
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(plan);

        PlanningJob created = orchestrator.createJob(requirements(), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.strategyUsed()).isEqualTo("rule-based");
        assertThat(job.trace()).anyMatch(entry -> "fallback".equals(entry.status()));
    }

    @Test
    void autoFixesEmptyDayBeforeReviewAndRecordsTrace() throws Exception {
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("hybrid");
        PlannedRoute broken = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(), List.of(), "H1", "主题")
            ),
            "hybrid-algo"
        );
        when(strategy.plan(any())).thenReturn(broken);
        when(reviewService.review(any(), any(), any())).thenReturn(review(88, "pass", List.of()));
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-02",
            List.of(), List.of(), "", null, "transit");
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(plan);

        PlanningJob created = orchestrator.createJob(requirements(2), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.strategyUsed()).isEqualTo("hybrid-algo");
        assertThat(job.trace()).anyMatch(entry ->
            "AUTO_FIX".equals(entry.status()) && entry.message().startsWith("AUTO_FIX fixed="));
    }

    @Test
    void failsWithFriendlyMessageWhenOneCityHasNoAttractions() throws Exception {
        MapPoint center = new MapPoint(116.4, 39.9);
        MapPlanningContext twoCities = new MapPlanningContext(
            List.of(
                new MapCityContext("北京", center,
                    List.of(poi("故宫"), poi("景山公园"), poi("北海公园"), poi("天坛")),
                    List.of(poi("北京饭店")),
                    List.of(poi("午餐铺"), poi("晚餐铺")),
                    List.of()),
                new MapCityContext("云南", new MapPoint(102.71, 25.05),
                    List.of(), List.of(), List.of(), List.of())
            ),
            true, "amap", "test"
        );
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(twoCities));
        TripRequirements twoCityRequirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1), new CityStay("云南", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );

        PlanningJob created = orchestrator.createJob(twoCityRequirements, "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("failed");
        assertThat(job.error()).contains("没有采集到").contains("云南");
        verify(assembler, never()).assemble(any(), any(), any(), any());
    }

    @Test
    void failsWhenCityHasFewerAttractionsThanDays() throws Exception {
        MapPoint center = new MapPoint(116.4, 39.9);
        MapPlanningContext thinCity = new MapPlanningContext(
            List.of(
                new MapCityContext("北京", center,
                    List.of(poi("故宫"), poi("景山公园"), poi("北海公园"), poi("天坛")),
                    List.of(poi("北京饭店")),
                    List.of(poi("午餐铺"), poi("晚餐铺")),
                    List.of()),
                new MapCityContext("上海", new MapPoint(121.47, 31.23),
                    List.of(new MapPoi("外滩", "地址", new MapPoint(121.47, 31.23), "风景名胜", "4.5", "", "")),
                    List.of(), List.of(), List.of())
            ),
            true, "amap", "test"
        );
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(thinCity));
        TripRequirements thinRequirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1), new CityStay("上海", 2)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );

        PlanningJob job = await(orchestrator.createJob(thinRequirements, "session-1").id());

        assertThat(job.status()).isEqualTo("failed");
        assertThat(job.error()).contains("上海").contains("不足以支撑");
        verify(assembler, never()).assemble(any(), any(), any(), any());
    }

    @Test
    void keepsBestReviewAfterMaxOneRepairRound() throws Exception {
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("ai-led");
        when(strategy.plan(any())).thenReturn(route("ai-led", "A1"));
        PlanDefect blocking = new PlanDefect("TIME_OVERLOAD", "high", 0, "Day 1", "当天太赶");
        when(reviewService.review(any(), any(), any())).thenReturn(
            review(60, "needs_repair", List.of(blocking)),
            review(70, "needs_repair", List.of(blocking))
        );
        when(repairService.repair(any(), any(), any())).thenReturn(
            route("ai-led+repair", "A2")
        );
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
            List.of(), List.of(), "", null, "transit");
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(plan);

        PlanningJob created = orchestrator.createJob(requirements(), "session-1");
        PlanningJob job = await(created.id());

        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.review().score()).isEqualTo(70);
        assertThat(job.riskNotes()).isNotEmpty();
        assertThat(job.trace().stream().filter(entry -> entry.stage() == PlanningStage.REPAIRING).count())
            .isEqualTo(1);
    }

    @Test
    void cancelsRunningJobAndPreventsLateCompletionOverwrite() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(research.research(anyString(), any())).thenAnswer(inv -> {
            entered.countDown();
            release.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return new TripResearchService.ResearchContext(mapContext());
        });

        PlanningJob created = orchestrator.createJob(requirements(), "session-cancel");
        assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        var cancelled = orchestrator.cancelJob(created.id());
        release.countDown();
        assertThat(cancelled).isPresent();
        assertThat(cancelled.get().isCancelled()).isTrue();
        assertThat(cancelled.get().status()).isEqualTo("failed");
        assertThat(cancelled.get().error()).contains("已取消");

        Thread.sleep(150);
        assertThat(orchestrator.require(created.id()).isCancelled()).isTrue();
        assertThat(orchestrator.require(created.id()).status()).isEqualTo("failed");
    }

    @Test
    void extractsExtraKeywordsFromDetailedNotes() {
        List<String> extracted = PlanningOrchestrator.extractExtraKeywords("去南京的锁金村吃鸭血粉丝汤，晚上去清吧喝酒");
        assertThat(extracted).isNotEmpty();
        assertThat(String.join(" ", extracted)).contains("锁金村");
    }
}
