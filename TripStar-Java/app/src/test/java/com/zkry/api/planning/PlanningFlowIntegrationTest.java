package com.zkry.api.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.api.dto.JobSnapshot;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.extraction.RequirementsFactory;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.orchestration.PlanningEventPublisher;
import com.zkry.planning.orchestration.PlanningOrchestrator;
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
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.TripResearchService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 表单建任务全链路集成：HTTP → 需求归一化 → 编排器 → 候选池/后处理/校验/审核门控 → 任务快照。
 */
class PlanningFlowIntegrationTest {

    private final TripResearchService research = mock(TripResearchService.class);
    private final PlanningStrategySelector selector = mock(PlanningStrategySelector.class);
    private final PlanningStrategy strategy = mock(PlanningStrategy.class);
    private final PlanQualityReviewService reviewService = mock(PlanQualityReviewService.class);
    private final PlanRepairService repairService = mock(PlanRepairService.class);
    private final PlanAssembler assembler = mock(PlanAssembler.class);
    private final PlanningEventPublisher publisher = new PlanningEventPublisher();

    private PlanningOrchestrator orchestrator;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        orchestrator = new PlanningOrchestrator(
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
        mockMvc = MockMvcBuilders.standaloneSetup(
            new PlanningController(
                new RequirementsFactory(),
                new RequirementsMerger(),
                orchestrator,
                mock(SsePlanningEventSink.class),
                new SseTicketService(null, java.time.Duration.ofSeconds(30), java.time.Clock.systemUTC()),
                () -> 100L
            )
        ).build();
    }

    @AfterEach
    void tearDown() {
        orchestrator.shutdown();
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
    }

    private MapPlanningContext mapContext() {
        MapPoint center = new MapPoint(116.4, 39.9);
        return new MapPlanningContext(
            List.of(new MapCityContext(
                "北京", center,
                List.of(poi("故宫"), poi("景山公园"), poi("北海公园"), poi("天坛")),
                List.of(poi("北京饭店")),
                List.of(poi("午餐铺"), poi("晚餐铺")),
                List.of()
            )),
            true, "amap", "test"
        );
    }

    private void stubPipeline() {
        when(research.research(anyString(), any())).thenReturn(
            new TripResearchService.ResearchContext(mapContext()));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("hybrid");
        when(strategy.plan(any())).thenReturn(new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "主题")),
            "hybrid-ai"
        ));
        when(reviewService.review(any(), any(), any())).thenReturn(
            new QualityReview(88, Map.of("feasibility", 90), List.of(), "pass", "路线合理", List.of(), "ai"));
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(
            new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
                List.of(), List.of(), "建议", null, "transit"));
    }

    private PlanningJob awaitJob(String jobId) throws InterruptedException {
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

    @Test
    void formCreatesJobAndExposesCompletedSnapshot() throws Exception {
        stubPipeline();

        MvcResult created = mockMvc.perform(post("/api/v2/planning/jobs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "form": {
                        "cities": [{"city": "北京", "days": 2}],
                        "start_date": "2027-01-01",
                        "budget": 4000,
                        "transportation": "打车",
                        "accommodation": "舒适型酒店",
                        "preferences": ["历史文化"],
                        "free_text_input": ""
                      }
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.job_id").isNotEmpty())
            .andReturn();
        String jobId = JsonPath.read(created.getResponse().getContentAsString(), "$.job_id");

        PlanningJob job = awaitJob(jobId);
        assertThat(job.status()).isEqualTo("completed");
        assertThat(job.stage()).isEqualTo(PlanningStage.COMPLETED);

        mockMvc.perform(get("/api/v2/planning/jobs/{jobId}", jobId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("completed"))
            .andExpect(jsonPath("$.plan.city").value("北京"))
            .andExpect(jsonPath("$.review.score").value(88))
            .andExpect(jsonPath("$.review.dimensions.feasibility").value(90));

        JobSnapshot snapshot = JobSnapshot.of(job);
        assertThat(snapshot.strategy_used()).startsWith("hybrid-");
        assertThat(snapshot.trace()).isNotEmpty();
    }
}
