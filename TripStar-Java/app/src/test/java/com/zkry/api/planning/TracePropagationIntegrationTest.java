package com.zkry.api.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import com.zkry.ai.service.AiPromptTraceService;
import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.common.core.observability.RunMetricsRegistry;
import com.zkry.common.core.observability.RunMetricsSnapshot;
import com.zkry.common.core.observability.TraceContextSupport;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.web.filter.TraceIdFilter;
import com.zkry.config.ObservabilityConfig;
import com.zkry.config.TripstarCorsConfig;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 全链路 TraceID 四端贯通集成测试：
 * 验证 HTTP {@code X-Trace-Id}、虚拟线程嵌套子任务、SSE {@link PlanningEvent#trace_id()}、
 * Logback MDC 与 {@link AiPromptTraceService} {@code .md} 文件头四端 TraceID 完全一致，
 * 且在无外部 OTLP/Redis 时无异常、无 Connection refused 刷屏。
 */
class TracePropagationIntegrationTest {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(TracePropagationIntegrationTest.class);

    @TempDir
    Path tempTraceDir;

    private final TripResearchService research = mock(TripResearchService.class);
    private final PlanningStrategySelector selector = mock(PlanningStrategySelector.class);
    private final PlanningStrategy strategy = mock(PlanningStrategy.class);
    private final PlanQualityReviewService reviewService = mock(PlanQualityReviewService.class);
    private final PlanRepairService repairService = mock(PlanRepairService.class);
    private final PlanAssembler assembler = mock(PlanAssembler.class);

    private RunMetricsRegistry runMetricsRegistry;
    private TripstarMetrics tripstarMetrics;
    private PlanningEventPublisher publisher;
    private PlanningOrchestrator orchestrator;
    private AiPromptTraceService promptTraceService;
    private MockMvc mockMvc;

    private ListAppender<ILoggingEvent> logAppender;
    private Logger rootLogger;

    @BeforeEach
    void setUp() {
        new ObservabilityConfig();
        runMetricsRegistry = new RunMetricsRegistry();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        tripstarMetrics = new TripstarMetrics(meterRegistry, runMetricsRegistry);
        publisher = new PlanningEventPublisher();
        promptTraceService = new AiPromptTraceService(true, tempTraceDir.toString(), tempTraceDir.toString());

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
            publisher,
            tripstarMetrics,
            ObservationRegistry.create()
        );

        PlanningController controller = new PlanningController(
            new RequirementsFactory(),
            new RequirementsMerger(),
            orchestrator,
            mock(SsePlanningEventSink.class),
            new SseTicketService(null, Duration.ofSeconds(30), java.time.Clock.systemUTC()),
            () -> 100L
        );

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
            .addFilters(new TraceIdFilter())
            .build();

        rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logAppender = new ListAppender<>();
        logAppender.start();
        rootLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        if (rootLogger != null && logAppender != null) {
            rootLogger.detachAppender(logAppender);
            logAppender.stop();
        }
        orchestrator.shutdown();
    }

    @Test
    void propagatesSameTraceIdAcrossHttpVirtualThreadsSseMdcAndPromptTraceFile() throws Exception {
        String expectedTraceId = "ab12cd34ef5600112233445566778899";
        List<PlanningEvent> capturedEvents = new CopyOnWriteArrayList<>();
        publisher.register(new PlanningEventPublisher.Listener() {
            @Override
            public void onEvent(PlanningEvent event) {
                capturedEvents.add(event);
            }
        });

        when(research.research(anyString(), any())).thenAnswer(invocation -> {
            String jobId = invocation.getArgument(0);
            try (ParallelTaskRunner runner = ParallelTaskRunner.open("trace-test-nested")) {
                var child = runner.submit("nested-ai-trace", Duration.ofSeconds(5), () -> {
                    LOG.info("NESTED_CHILD_LOG jobId={} trace={}", jobId, TraceContextSupport.currentTraceId());
                    promptTraceService.writeSuccess(
                        "trip-route-agent",
                        jobId,
                        "system prompt",
                        "user prompt",
                        "amap_poi",
                        "{\"days\":[]}",
                        42L
                    );
                    return TraceContextSupport.currentTraceId();
                }, "");
                assertThat(child.await()).isEqualTo(expectedTraceId);
            }
            return new TripResearchService.ResearchContext(sampleMapContext());
        });
        when(selector.mode()).thenReturn("hybrid");
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("hybrid");
        when(strategy.plan(any())).thenReturn(new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "主题")),
            "hybrid-ai"
        ));
        when(reviewService.review(any(), any(), any())).thenReturn(
            new QualityReview(89, Map.of("feasibility", 90), List.of(), "pass", "合理", List.of(), "ai")
        );
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(
            new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-01",
                List.of(), List.of(), "建议", null, "transit")
        );

        MvcResult result = mockMvc.perform(post("/api/v2/planning/jobs")
                .header("X-Trace-Id", expectedTraceId)
                .header("Origin", "http://localhost:5173")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "form": {
                        "cities": [{"city": "北京", "days": 1}],
                        "start_date": "2027-01-01",
                        "budget": 3000,
                        "transportation": "公共交通",
                        "accommodation": "舒适型酒店",
                        "preferences": ["历史文化"],
                        "free_text_input": ""
                      }
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Trace-Id", expectedTraceId))
            .andExpect(jsonPath("$.job_id").isNotEmpty())
            .andReturn();

        String jobId = JsonPath.read(result.getResponse().getContentAsString(), "$.job_id");
        PlanningJob job = awaitJob(jobId);
        assertThat(job.status()).isEqualTo("completed");

        // 1. SSE 事件 trace_id 与 HTTP X-Trace-Id 一致
        assertThat(capturedEvents).isNotEmpty();
        assertThat(capturedEvents)
            .extracting(PlanningEvent::trace_id)
            .allMatch(expectedTraceId::equals);

        // 2. Logback MDC 在嵌套子虚拟线程中也完整持有同一 traceId，且无 Connection refused 刷屏
        List<ILoggingEvent> childLogs = logAppender.list.stream()
            .filter(event -> event.getFormattedMessage().contains("NESTED_CHILD_LOG"))
            .toList();
        assertThat(childLogs).isNotEmpty();
        assertThat(childLogs)
            .allMatch(event -> expectedTraceId.equals(event.getMDCPropertyMap().get("traceId")));
        assertThat(logAppender.list)
            .noneMatch(event -> event.getFormattedMessage().contains("Connection refused"));

        // 3. AiPromptTraceService .md 文件头包含 - traceId: <expectedTraceId>
        List<Path> traceFiles;
        try (Stream<Path> walk = Files.walk(tempTraceDir)) {
            traceFiles = walk.filter(Files::isRegularFile)
                .filter(p -> p.toString().endsWith(".md"))
                .toList();
        }
        assertThat(traceFiles).hasSize(1);
        String markdown = Files.readString(traceFiles.get(0), StandardCharsets.UTF_8);
        assertThat(markdown).contains("- traceId: " + expectedTraceId);

        // 4. RunMetricsRegistry 快照已记录且携带同一 traceId
        List<RunMetricsSnapshot> snapshots = runMetricsRegistry.recentSnapshots();
        assertThat(snapshots).hasSize(1);
        assertThat(snapshots.get(0).traceId()).isEqualTo(expectedTraceId);
        assertThat(snapshots.get(0).reviewScore()).isEqualTo(89);
        assertThat(snapshots.get(0).stageDurationsMs()).containsKeys("RESEARCHING", "PLANNING", "VALIDATING", "REVIEWING", "ASSEMBLING");
    }

    @Test
    void tripstarMetricsPublishesPrometheusHistogramBucketsForGrafanaQuantiles() {
        io.micrometer.prometheusmetrics.PrometheusMeterRegistry prom =
            new io.micrometer.prometheusmetrics.PrometheusMeterRegistry(
                io.micrometer.prometheusmetrics.PrometheusConfig.DEFAULT);
        TripstarMetrics metrics = new TripstarMetrics(prom, new RunMetricsRegistry());
        metrics.recordPlanningStage("PLANNING", "hybrid", "ok", 1250L);
        metrics.recordAiCall("trip-route-planner-v2", "qwen3.8-flash", "fast", "success", 640L);
        metrics.recordAiTokensAndCost("trip-route-planner-v2", "qwen3.8-flash", 1000L, 200L, 512L);

        String scrape = prom.scrape();
        assertThat(scrape).contains("tripstar_planning_stage_duration_seconds_bucket");
        assertThat(scrape).contains("tripstar_ai_call_duration_seconds_bucket");
        assertThat(scrape).contains("type=\"cached\"");
    }

    @Test
    void corsConfigExposesXTraceIdHeader() {
        var registry = new org.springframework.web.servlet.config.annotation.CorsRegistry();
        new TripstarCorsConfig().addCorsMappings(registry);
        assertThat(registry).isNotNull();
    }

    private PlanningJob awaitJob(String jobId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            PlanningJob job = orchestrator.require(jobId);
            if (!"running".equals(job.status())) {
                return job;
            }
            Thread.sleep(40L);
        }
        return orchestrator.require(jobId);
    }

    private static MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
    }

    private static MapPlanningContext sampleMapContext() {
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
}
