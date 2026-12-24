package com.zkry.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.ai.service.AiAgentService;
import com.zkry.ai.service.AiPromptTraceService;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.AiTextService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.core.observability.RunMetricsSnapshot;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.IntentCompiler;
import com.zkry.planning.orchestration.PlanningEventPublisher;
import com.zkry.planning.orchestration.PlanningOrchestrator;
import com.zkry.planning.planning.AiFreeRoutePlanningStrategy;
import com.zkry.planning.planning.AiRoutePlanningStrategy;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.DeterministicRouteRepairer;
import com.zkry.planning.planning.HybridRoutePlanningStrategy;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningStrategySelector;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.planning.RouteQualityScorer;
import com.zkry.planning.planning.RouteSkeletonBuilder;
import com.zkry.planning.planning.RuleRoutePlanningStrategy;
import com.zkry.planning.planning.TicketPriceCatalog;
import com.zkry.planning.review.PlanQualityReviewService;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.review.ReviewGate;
import com.zkry.planning.validation.ConstraintVerifier;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.TripRequest;
import com.zkry.trip.dto.UserConstraints;
import com.zkry.trip.knowledge.HybridTravelKnowledgeRetriever;
import com.zkry.trip.knowledge.KnowledgeEmbeddingClient;
import com.zkry.trip.knowledge.TravelKnowledgeSeeder;
import com.zkry.trip.service.TripPlanValidator;
import com.zkry.trip.service.TripResearchService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * L2 端到端真模型评测 Runner（按需执行：{@code mvn test -Pl2-eval}）。
 *
 * <p>默认被 {@code pom.xml} 的 Surefire {@code excludedGroups} 排除，绝不污染日常单元测试与 CI。
 * 读取 {@code TripStar-Java/runtime_settings.json} 中的真实千问 API Key（以及可选高德 Key），
 * 覆盖杭州、成都、北京、西安、苏州、深圳 6 城真实场景，完整跑通「研究 → 选点 → 后处理 → 校验 → 审核 → 修复 → 组装」
 * 并输出 {@code TripStar-Java/target/eval/l2-eval-report-&lt;timestamp&gt;.json} 与 {@code l2-eval-latest.json}。
 */
@Tag("l2-live")
public class L2EndToEndEvalRunner {

    private static final DateTimeFormatter FILE_TS =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    record EvalScenario(
        String id,
        String city,
        String title,
        TripRequirements requirements
    ) {}

    @Test
    void runSixCityLiveEndToEndEval() throws Exception {
        ensureSettingsFileProperty();
        TripstarRuntimeSettingsService settingsService = new TripstarRuntimeSettingsService("", "", "qwen4-max");
        Assumptions.assumeTrue(
            settingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY),
            "未配置 DashScope API Key (openai_api_key)，跳过 L2 真模型评测"
        );

        String primaryModel = settingsService.stringValue(TripstarSettingKeys.OPENAI_MODEL).orElse("qwen4-max");
        String fastModel = "qwen3.8-flash";

        TripstarMetrics metrics = new TripstarMetrics();
        AiTextService aiTextService = new AiTextService(settingsService, fastModel, true, metrics);
        AiPromptTraceService traceService = new AiPromptTraceService(true, "./logs/ai-trace", "./logs");
        AiAgentService aiAgentService = new AiAgentService(aiTextService, traceService, metrics);
        AiStructuredOutputService structuredOutputService =
            new AiStructuredOutputService(aiAgentService, aiTextService, traceService);
        PromptResourceService promptResourceService = new PromptResourceService();

        AmapMapContextService amapService = new AmapMapContextService(settingsService, metrics);
        ReflectionTestUtils.setField(amapService, "enabled", true);
        ReflectionTestUtils.setField(amapService, "baseUrl", "https://restapi.amap.com");
        ReflectionTestUtils.setField(amapService, "minIntervalMs", 150L);
        ReflectionTestUtils.setField(amapService, "rateLimitRetries", 2);
        ReflectionTestUtils.setField(amapService, "rateLimitRetryDelayMs", 1000L);

        boolean hasAmapKey = settingsService.hasText(TripstarSettingKeys.AMAP_WEB_KEY);
        boolean forceFixture = Boolean.getBoolean("l2.useFixture");
        TripResearchService researchService = new HybridResearchWithFixtureFallback(amapService, hasAmapKey && !forceFixture);

        RouteSkeletonBuilder skeletonBuilder = new RouteSkeletonBuilder(new RouteQualityScorer());
        RoutePostProcessor postProcessor = new RoutePostProcessor();
        PlanConsistencyChecker consistencyChecker = new PlanConsistencyChecker();
        PlanRepairService repairService = new PlanRepairService(structuredOutputService, promptResourceService);
        boolean ragEnabled = Boolean.parseBoolean(System.getProperty("l2.ragEnabled", "false"));
        boolean ragEmbeddingEnabled = Boolean.parseBoolean(System.getProperty("l2.ragEmbedding", "false"));
        HybridTravelKnowledgeRetriever ragRetriever = null;
        int embeddedChunks = 0;
        if (ragEnabled) {
            KnowledgeEmbeddingClient embClient = new KnowledgeEmbeddingClient(
                settingsService, metrics, ragEmbeddingEnabled,
                KnowledgeEmbeddingClient.DEFAULT_EMBEDDING_MODEL, 1024);
            ragRetriever = new HybridTravelKnowledgeRetriever(
                new TravelKnowledgeSeeder(), embClient, metrics, true);
            ragRetriever.refreshIndex();
            if (ragEmbeddingEnabled && embClient.isAvailable()) {
                embeddedChunks = ragRetriever.warmupInMemoryEmbeddings(null);
            }
        }

        HybridRoutePlanningStrategy hybridStrategy = new HybridRoutePlanningStrategy(
            skeletonBuilder, new RouteQualityScorer(), structuredOutputService, promptResourceService);
        if (ragRetriever != null) {
            hybridStrategy.setTravelKnowledgeRetriever(ragRetriever);
        }
        AiFreeRoutePlanningStrategy aiFreeStrategy = new AiFreeRoutePlanningStrategy(
            skeletonBuilder, new RouteQualityScorer(), consistencyChecker, repairService,
            postProcessor, structuredOutputService, promptResourceService);
        AiRoutePlanningStrategy aiStrategy = new AiRoutePlanningStrategy(structuredOutputService, promptResourceService);
        RuleRoutePlanningStrategy ruleStrategy = new RuleRoutePlanningStrategy();

        PlanningStrategySelector selector = new PlanningStrategySelector(
            aiFreeStrategy, hybridStrategy, aiStrategy, ruleStrategy, "hybrid");
        PlanQualityReviewService reviewService = new PlanQualityReviewService(structuredOutputService, promptResourceService);
        if (ragRetriever != null) {
            reviewService.setTravelKnowledgeRetriever(ragRetriever);
        }
        PlanAssembler assembler = new PlanAssembler(new TripPlanValidator(), new TicketPriceCatalog());

        PlanningOrchestrator orchestrator = new PlanningOrchestrator(
            researchService,
            new CandidatePoolBuilder(),
            selector,
            postProcessor,
            consistencyChecker,
            new DeterministicRouteRepairer(skeletonBuilder),
            reviewService,
            repairService,
            new ReviewGate(),
            assembler,
            new PlanningEventPublisher(),
            metrics,
            null
        );
        ReflectionTestUtils.setField(orchestrator, "intentCompiler", new IntentCompiler(structuredOutputService));
        ReflectionTestUtils.setField(orchestrator, "constraintVerifier", new ConstraintVerifier());

        List<EvalScenario> scenarios = buildSixCityScenarios();
        List<Map<String, Object>> scenarioResults = new ArrayList<>();
        Map<String, Integer> strategyDistribution = new LinkedHashMap<>();

        long totalElapsedMs = 0;
        long totalPromptTokens = 0;
        long totalCompletionTokens = 0;
        double totalCostCny = 0.0;
        int totalBlockingDefects = 0;
        int passedCount = 0;
        double scoreSum = 0.0;
        int scoreCount = 0;

        try {
            for (EvalScenario sc : scenarios) {
                long startedAt = System.currentTimeMillis();
                PlanningJob job = orchestrator.createJob(sc.requirements(), "l2-eval-" + sc.id(), 1L);
                PlanningJob finished = awaitJob(orchestrator, job.id(), 150_000L);
                long elapsedMs = Math.max(1L, System.currentTimeMillis() - startedAt);

                RunMetricsSnapshot snap = metrics.getRunMetricsRegistry().recentSnapshots().stream()
                    .filter(s -> job.id().equals(s.runId()))
                    .findFirst()
                    .orElse(null);

                long pTok = snap != null ? snap.promptTokens() : 0L;
                long cTok = snap != null ? snap.completionTokens() : 0L;
                long tTok = pTok + cTok;
                double cost = snap != null ? snap.costCny() : 0.0;

                String strategy = finished.strategyUsed() == null || finished.strategyUsed().isBlank()
                    ? (snap != null ? snap.strategy() : "unknown")
                    : finished.strategyUsed();
                strategyDistribution.merge(strategy, 1, Integer::sum);

                QualityReview review = finished.review();
                int score = review != null ? review.score() : 0;
                String verdict = review != null ? review.verdict() : "unknown";
                String reviewStatus = review != null ? review.status() : "unknown";
                List<PlanDefect> issues = review != null ? review.safeIssues() : List.of();
                List<String> riskNotes = review != null ? review.safeRiskNotes() : List.of();
                long groundedRiskNotes = riskNotes.stream().filter(n -> n != null && n.contains("[本地攻略参考")).count();
                int blockingCount = (int) issues.stream().filter(d -> "high".equalsIgnoreCase(d.severity())).count();

                boolean completed = "completed".equals(finished.status()) && finished.plan() != null;
                boolean passed = completed && score >= 75 && blockingCount == 0;

                if (passed) {
                    passedCount++;
                }
                if (completed) {
                    scoreSum += score;
                    scoreCount++;
                }
                totalElapsedMs += elapsedMs;
                totalPromptTokens += pTok;
                totalCompletionTokens += cTok;
                totalCostCny += cost;
                totalBlockingDefects += blockingCount;

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", sc.id());
                item.put("city", sc.city());
                item.put("title", sc.title());
                item.put("jobId", finished.id());
                item.put("status", finished.status());
                item.put("passed", passed);
                item.put("strategy", strategy);
                item.put("score", score);
                item.put("verdict", verdict);
                item.put("reviewStatus", reviewStatus);
                item.put("elapsedMs", elapsedMs);
                item.put("promptTokens", pTok);
                item.put("completionTokens", cTok);
                item.put("totalTokens", tTok);
                item.put("costCny", Math.round(cost * 100000.0) / 100000.0);
                item.put("blockingDefectCount", blockingCount);
                item.put("issueCount", issues.size());
                item.put("riskNoteCount", riskNotes.size());
                item.put("groundedRiskNoteCount", groundedRiskNotes);
                item.put("riskNotes", riskNotes);
                item.put("daysCount", finished.plan() == null ? 0 : finished.plan().days().size());
                item.put("error", finished.error() == null ? "" : finished.error());
                scenarioResults.add(item);
            }
        } finally {
            orchestrator.shutdown();
        }

        int totalScenarios = scenarios.size();
        double passRate = totalScenarios == 0 ? 0.0 : Math.round(passedCount * 10000.0 / totalScenarios) / 100.0;
        double avgScore = scoreCount == 0 ? 0.0 : Math.round(scoreSum * 100.0 / scoreCount) / 100.0;
        double avgElapsedMs = totalScenarios == 0 ? 0.0 : Math.round(totalElapsedMs * 100.0 / totalScenarios) / 100.0;

        String nowIso = Instant.now().toString();
        String tsSuffix = FILE_TS.format(Instant.now());

        long totalGroundedRiskNotes = scenarioResults.stream()
            .mapToLong(m -> ((Number) m.getOrDefault("groundedRiskNoteCount", 0L)).longValue())
            .sum();
        long[] sortedElapsed = scenarioResults.stream()
            .mapToLong(m -> ((Number) m.getOrDefault("elapsedMs", 0L)).longValue())
            .sorted()
            .toArray();
        long p95ElapsedMs = sortedElapsed.length == 0
            ? 0L
            : sortedElapsed[(int) Math.floor(0.95 * (sortedElapsed.length - 1))];

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generatedAt", nowIso);
        report.put("ragEnabled", ragEnabled);
        report.put("ragEmbeddingEnabled", ragEmbeddingEnabled);
        report.put("embeddedChunks", embeddedChunks);
        report.put("model", primaryModel);
        report.put("fastModel", fastModel);
        report.put("totalScenarios", totalScenarios);
        report.put("passedScenarios", passedCount);
        report.put("passRate", passRate);
        report.put("avgScore", avgScore);
        report.put("avgElapsedMs", avgElapsedMs);
        report.put("p95ElapsedMs", p95ElapsedMs);
        report.put("totalPromptTokens", totalPromptTokens);
        report.put("totalCompletionTokens", totalCompletionTokens);
        report.put("totalTokens", totalPromptTokens + totalCompletionTokens);
        report.put("totalCostCny", Math.round(totalCostCny * 100000.0) / 100000.0);
        report.put("blockingDefectCount", totalBlockingDefects);
        report.put("totalGroundedRiskNotes", totalGroundedRiskNotes);
        report.put("strategyDistribution", strategyDistribution);
        report.put("scenarios", scenarioResults);

        Path evalDir = resolveEvalOutputDir();
        Files.createDirectories(evalDir);
        String json = JsonUtils.getObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report);
        String customName = System.getProperty("l2.reportName", "").trim();
        if (!customName.isBlank()) {
            Files.writeString(evalDir.resolve(customName), json, StandardCharsets.UTF_8);
        }
        Files.writeString(evalDir.resolve("l2-eval-report-" + tsSuffix + ".json"), json, StandardCharsets.UTF_8);
        Files.writeString(evalDir.resolve("l2-eval-latest.json"), json, StandardCharsets.UTF_8);

        assertThat(totalScenarios).isGreaterThanOrEqualTo(6);
        assertThat(scoreCount).as("至少有完成生成的真模型规划场景").isGreaterThanOrEqualTo(5);
        assertThat(totalPromptTokens + totalCompletionTokens)
            .as("必须真实调用千问大模型消耗 Token")
            .isGreaterThan(0L);
    }

    private List<EvalScenario> buildSixCityScenarios() {
        LocalDate nextMonday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        String mondayStr = nextMonday.toString();
        String weekendStr = nextMonday.plusDays(5).toString();

        return List.of(
            new EvalScenario(
                "L2-HZ-01",
                "杭州",
                "杭州钱江新城灯光秀与西湖微醺2日",
                new TripRequirements(
                    List.of(new CityStay("杭州", 2)),
                    weekendStr, 3000, "total", "公共交通", "舒适型酒店",
                    Companions.unknown(), "normal",
                    List.of("自然风光", "夜景"), List.of("西湖风景名胜区", "钱江新城灯光秀"), List.of(),
                    "想看钱江新城灯光秀，晚上想去清吧喝一杯，23:00回酒店",
                    0.95, UserConstraints.empty()
                )
            ),
            new EvalScenario(
                "L2-CD-01",
                "成都",
                "成都亲子大熊猫与九眼桥微醺2日",
                new TripRequirements(
                    List.of(new CityStay("成都", 2)),
                    weekendStr, 3200, "total", "公共交通", "舒适型酒店",
                    new Companions("亲子", 3), "relaxed",
                    List.of("亲子", "历史文化"), List.of("成都大熊猫繁育研究基地", "成都博物馆"), List.of(),
                    "带娃慢游，不吃辣，少走路",
                    0.95, UserConstraints.empty()
                )
            ),
            new EvalScenario(
                "L2-BJ-01",
                "北京",
                "北京故宫博物院周一闭馆避让与中轴线2日",
                new TripRequirements(
                    List.of(new CityStay("北京", 2)),
                    mondayStr, 3600, "total", "公共交通", "舒适型酒店",
                    Companions.unknown(), "normal",
                    List.of("历史文化"), List.of("故宫博物院", "中国国家博物馆"), List.of(),
                    "必去故宫博物院和国家博物馆，注意周一闭馆合理排天",
                    0.95, UserConstraints.empty()
                )
            ),
            new EvalScenario(
                "L2-XA-01",
                "西安",
                "西安兵马俑与回民街大唐不夜城2日",
                new TripRequirements(
                    List.of(new CityStay("西安", 2)),
                    weekendStr, 2800, "total", "公共交通", "舒适型酒店",
                    Companions.unknown(), "normal",
                    List.of("历史文化", "美食"), List.of("秦始皇帝陵博物院(兵马俑)", "大唐不夜城"), List.of(),
                    "想去兵马俑和回民街，不吃猪肉",
                    0.95, UserConstraints.empty()
                )
            ),
            new EvalScenario(
                "L2-SZ-01",
                "苏州",
                "杭州转苏州高铁衔接园林2日",
                new TripRequirements(
                    List.of(new CityStay("杭州", 1), new CityStay("苏州", 1)),
                    weekendStr, 3500, "total", "公共交通", "舒适型酒店",
                    Companions.unknown(), "normal",
                    List.of("历史文化", "园林"), List.of("西湖风景名胜区", "拙政园"), List.of(),
                    "体验杭州西湖与苏州园林双城高铁衔接",
                    0.95, UserConstraints.empty()
                )
            ),
            new EvalScenario(
                "L2-SZX-01",
                "深圳",
                "深圳商场购物与银勺咖啡2日",
                new TripRequirements(
                    List.of(new CityStay("深圳", 2)),
                    weekendStr, 3200, "total", "打车", "舒适型酒店",
                    Companions.unknown(), "normal",
                    List.of("购物", "美食"), List.of("深圳湾公园"), List.of(),
                    "想去香蜜湖的银勺喝咖啡，还想去KK ONE和卓悦汇逛街购物",
                    0.95, UserConstraints.empty()
                )
            )
        );
    }

    private PlanningJob awaitJob(PlanningOrchestrator orchestrator, String jobId, long timeoutMs)
        throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            PlanningJob job = orchestrator.require(jobId);
            if (job.isTerminal()) {
                return job;
            }
            Thread.sleep(250L);
        }
        return orchestrator.require(jobId);
    }

    private void ensureSettingsFileProperty() {
        String existing = System.getProperty("tripstar.runtime.settings-file");
        if (existing != null && !existing.isBlank()) {
            return;
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (Path cand : List.of(
            cwd.resolve("runtime_settings.json"),
            cwd.resolve("../runtime_settings.json").normalize(),
            cwd.resolve("TripStar-Java/runtime_settings.json")
        )) {
            if (Files.isRegularFile(cand)) {
                System.setProperty("tripstar.runtime.settings-file", cand.toString());
                return;
            }
        }
    }

    private Path resolveEvalOutputDir() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("app/pom.xml")) && Files.exists(cwd.resolve("modules/planning/pom.xml"))) {
            return cwd.resolve("target/eval");
        }
        Path parent = cwd.resolve("..").normalize();
        if (Files.exists(parent.resolve("app/pom.xml")) && Files.exists(parent.resolve("modules/planning/pom.xml"))) {
            return parent.resolve("target/eval");
        }
        return cwd.resolve("target/eval");
    }

    /**
     * 优先尝试真实高德研究服务；若未配置高德 Key 或联网失败/超限，自动回退 6 城高保真 {@link MapCityContext} 夹具。
     */
    private static final class HybridResearchWithFixtureFallback extends TripResearchService {
        private final boolean tryAmap;

        HybridResearchWithFixtureFallback(AmapMapContextService amapMapContextService, boolean tryAmap) {
            super(amapMapContextService);
            this.tryAmap = tryAmap;
        }

        @Override
        public ResearchContext research(String taskId, TripRequest request, List<String> mustSee) {
            if (tryAmap) {
                try {
                    ResearchContext live = super.research(taskId, request, mustSee);
                    if (live != null && live.mapContext() != null && !live.mapContext().safeCities().isEmpty()) {
                        return mergeMissingMustSeeFixtures(live, request);
                    }
                } catch (Exception ignored) {
                    // 回退高保真 6 城夹具配合真实千问大模型
                }
            }
            List<MapCityContext> contexts = new ArrayList<>();
            for (CityStay stay : request.normalizedCities()) {
                contexts.add(fixtureCity(stay.city(), request.start_date(), stay.safeDays()));
            }
            return new ResearchContext(new MapPlanningContext(contexts, false, "fixture-6cities", "l2-eval"));
        }

        private ResearchContext mergeMissingMustSeeFixtures(ResearchContext live, TripRequest request) {
            Map<String, MapCityContext> liveMap = new LinkedHashMap<>();
            for (MapCityContext c : live.mapContext().safeCities()) {
                liveMap.put(c.city(), c);
            }
            List<MapCityContext> merged = new ArrayList<>();
            for (CityStay stay : request.normalizedCities()) {
                MapCityContext lc = liveMap.get(stay.city());
                if (lc == null || lc.safeAttractions().size() < 4 || lc.safeHotels().isEmpty() || lc.safeRestaurants().size() < 2) {
                    merged.add(fixtureCity(stay.city(), request.start_date(), stay.safeDays()));
                } else {
                    merged.add(lc);
                }
            }
            return new ResearchContext(new MapPlanningContext(merged, live.mapContext().realData(), live.mapContext().source(), "l2-eval"));
        }

        private MapCityContext fixtureCity(String city, String startDate, int days) {
            LocalDate start;
            try {
                start = startDate == null || startDate.isBlank() ? LocalDate.now().plusDays(1) : LocalDate.parse(startDate);
            } catch (Exception ex) {
                start = LocalDate.now().plusDays(1);
            }
            List<MapWeatherForecast> weathers = new ArrayList<>();
            for (int i = 0; i < Math.max(2, days); i++) {
                String d = start.plusDays(i).toString();
                boolean rainy = "北京".equals(city) && i == 0;
                weathers.add(new MapWeatherForecast(
                    d, city, rainy ? "中雨" : "晴", rainy ? "小雨" : "多云",
                    12, 4, "微风", "3级", "qweather", rainy ? 80 : 10, ""
                ));
            }
            return switch (city) {
                case "杭州" -> new MapCityContext(
                    "杭州", new MapPoint(120.155, 30.250),
                    List.of(
                        poi("西湖风景名胜区", "杭州市西湖区龙井路1号", 120.148732, 30.242945, "风景名胜;公园广场", "4.9", "00:00-24:00"),
                        poi("灵隐飞来峰景区", "杭州市西湖区灵隐路法云弄1号", 120.10142, 30.24089, "风景名胜;寺庙", "4.8", "07:00-17:30"),
                        poi("浙江省博物馆(之江馆)", "杭州市西湖区文景路", 120.09561, 30.16182, "科教文化服务;博物馆", "4.9", "09:00-17:00"),
                        poi("清河坊历史文化特色街区", "杭州市上城区河坊街", 120.170, 30.241, "风景名胜;历史街区", "4.7", "00:00-24:00"),
                        poi("钱江新城灯光秀", "杭州市上城区解放东路城市阳台", 120.214, 30.246, "风景名胜;夜景", "4.6", "18:30-21:00"),
                        poi("东河TAPROOM", "杭州市上城区东河边", 120.172, 30.255, "休闲娱乐;酒吧;清吧", "4.8", "18:00-02:00")
                    ),
                    List.of(
                        poi("亚朵酒店(杭州西湖湖滨店)", "杭州市上城区延安路", 120.16421, 30.25542, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 420.0)
                    ),
                    List.of(
                        poi("外婆家(湖滨店)", "杭州市上城区湖滨路", 120.161, 30.254, "餐饮服务;江浙菜", "4.6", "10:30-21:30", 75.0),
                        poi("知味观(仁和路店)", "杭州市上城区仁和路", 120.162, 30.255, "餐饮服务;江浙菜", "4.7", "07:00-21:00", 65.0),
                        poi("楼外楼(孤山路店)", "杭州市西湖区孤山路30号", 120.14568, 30.25219, "餐饮服务;江浙菜", "4.6", "10:30-20:30", 140.0),
                        poi("绿茶餐厅(龙井路店)", "杭州市西湖区龙井路", 120.128, 30.232, "餐饮服务;江浙菜", "4.7", "10:30-21:30", 70.0)
                    ),
                    weathers
                );
                case "成都" -> new MapCityContext(
                    "成都", new MapPoint(104.07, 30.66),
                    List.of(
                        poi("成都大熊猫繁育研究基地", "成都市成华区熊猫大道1375号", 104.14562, 30.73784, "风景名胜;动物园", "4.9", "07:30-18:00"),
                        poi("成都博物馆", "成都市青羊区小河街1号", 104.06264, 30.65792, "科教文化服务;博物馆", "4.9", "09:00-17:00"),
                        poi("锦里古街", "成都市武侯区武侯祠大街231号", 104.04982, 30.64586, "风景名胜;古街", "4.7", "09:00-22:00"),
                        poi("宽窄巷子", "成都市青羊区金河路口", 104.053, 30.663, "风景名胜;历史街区", "4.8", "00:00-24:00"),
                        poi("九眼桥微醺清吧", "成都市锦江区九眼桥", 104.088, 30.641, "休闲娱乐;酒吧;清吧", "4.7", "18:00-02:00")
                    ),
                    List.of(
                        poi("亚朵酒店(成都春熙路太古里店)", "成都市锦江区东大街", 104.08123, 30.65431, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 360.0)
                    ),
                    List.of(
                        poi("银杏金阁粤菜茶点", "成都市青羊区临江西路", 104.066, 30.646, "餐饮服务;粤菜;茶点", "4.8", "10:30-21:30", 110.0),
                        poi("点都德(太古里店)", "成都市锦江区中纱帽街", 104.082, 30.653, "餐饮服务;粤菜;早茶", "4.7", "09:00-21:30", 85.0),
                        poi("陈麻婆豆腐", "成都市青羊区西玉龙街", 104.07, 30.66, "餐饮服务;川菜", "4.7", "11:00-21:30", 75.0),
                        poi("小龙坎老火锅(春熙路店)", "成都市锦江区下东大街36号", 104.08251, 30.65314, "餐饮服务;川菜;麻辣火锅", "4.7", "11:00-23:30", 110.0)
                    ),
                    weathers
                );
                case "北京" -> new MapCityContext(
                    "北京", new MapPoint(116.40, 39.91),
                    List.of(
                        poi("故宫博物院", "北京市东城区景山前街4号", 116.397026, 39.918058, "风景名胜;博物馆", "4.9", "08:30-16:30"),
                        poi("中国国家博物馆", "北京市东城区东长安街16号", 116.401394, 39.905514, "科教文化服务;博物馆", "4.9", "09:00-17:00"),
                        poi("天坛公园", "北京市东城区天坛东里甲1号", 116.410886, 39.881949, "风景名胜;公园", "4.8", "06:30-21:00"),
                        poi("景山公园", "北京市西城区景山西街44号", 116.396574, 39.924885, "风景名胜;公园", "4.8", "06:30-20:00"),
                        poi("首都博物馆", "北京市西城区复兴门外大街16号", 116.342275, 39.906172, "科教文化服务;博物馆", "4.7", "09:00-17:00")
                    ),
                    List.of(
                        poi("全季酒店(北京王府井店)", "北京市东城区王府井大街", 116.41268, 39.91452, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 420.0)
                    ),
                    List.of(
                        poi("四季民福烤鸭店(故宫店)", "北京市东城区南池子大街11号", 116.40415, 39.91542, "餐饮服务;北京菜", "4.8", "10:30-21:30", 130.0),
                        poi("护国寺小吃(总店)", "北京市西城区护国寺大街93号", 116.37364, 39.93259, "餐饮服务;小吃", "4.5", "07:00-21:00", 45.0),
                        poi("全聚德烤鸭店(前门店)", "北京市东城区前门大街", 116.398, 39.898, "餐饮服务;北京菜", "4.6", "11:00-21:00", 140.0),
                        poi("锦芳小吃(磁器口店)", "北京市东城区珠市口东大街", 116.416, 39.893, "餐饮服务;小吃", "4.6", "06:30-20:30", 40.0)
                    ),
                    weathers
                );
                case "西安" -> new MapCityContext(
                    "西安", new MapPoint(108.95, 34.26),
                    List.of(
                        poi("秦始皇帝陵博物院(兵马俑)", "西安市临潼区秦陵北路", 109.278, 34.384, "风景名胜;博物馆", "4.9", "08:30-17:00"),
                        poi("回民街", "西安市莲湖区西大街", 108.943, 34.263, "风景名胜;历史街区", "4.7", "00:00-24:00"),
                        poi("大雁塔", "西安市雁塔区慈恩路", 108.964, 34.219, "风景名胜;古迹", "4.8", "08:30-18:00"),
                        poi("大唐不夜城", "西安市雁塔区慈恩路", 108.964, 34.211, "风景名胜;步行街", "4.9", "00:00-24:00"),
                        poi("西安城墙", "西安市碑林区南大街", 108.947, 34.251, "风景名胜;古迹", "4.8", "08:00-22:00")
                    ),
                    List.of(
                        poi("全季酒店(西安钟楼店)", "西安市碑林区东大街", 108.948, 34.260, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 350.0)
                    ),
                    List.of(
                        poi("老孙家羊肉泡馍(回民街店)", "西安市莲湖区北院门", 108.943, 34.263, "餐饮服务;清真菜;陕菜", "4.7", "10:00-22:00", 55.0),
                        poi("伊香清真牛肉面馆", "西安市莲湖区西羊市", 108.944, 34.264, "餐饮服务;清真菜", "4.6", "08:00-21:30", 35.0),
                        poi("西安饭庄(钟楼店)", "西安市碑林区东大街", 108.948, 34.259, "餐饮服务;陕菜", "4.7", "11:00-21:30", 95.0),
                        poi("长安大牌档(赛格店)", "西安市雁塔区小寨", 108.947, 34.222, "餐饮服务;陕菜", "4.7", "11:00-22:00", 85.0)
                    ),
                    weathers
                );
                case "苏州" -> new MapCityContext(
                    "苏州", new MapPoint(120.62, 31.32),
                    List.of(
                        poi("拙政园", "苏州市姑苏区东北街178号", 120.629, 31.324, "风景名胜;园林", "4.9", "07:30-17:30"),
                        poi("苏州博物馆", "苏州市姑苏区东北街204号", 120.627, 31.323, "科教文化服务;博物馆", "4.9", "09:00-17:00"),
                        poi("平江路历史街区", "苏州市姑苏区平江路", 120.633, 31.316, "风景名胜;历史街区", "4.8", "00:00-24:00"),
                        poi("寒山寺", "苏州市姑苏区寒山寺弄24号", 120.568, 31.311, "风景名胜;寺庙", "4.7", "07:30-17:00"),
                        poi("金鸡湖景区", "苏州市工业园区星港街", 120.686, 31.315, "风景名胜;公园", "4.8", "00:00-24:00")
                    ),
                    List.of(
                        poi("全季酒店(苏州观前街店)", "苏州市姑苏区观前街", 120.624, 31.313, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 380.0)
                    ),
                    List.of(
                        poi("松鹤楼菜馆(观前店)", "苏州市姑苏区太监弄72号", 120.623, 31.314, "餐饮服务;苏帮菜", "4.7", "11:00-21:00", 130.0),
                        poi("得月楼(太监弄店)", "苏州市姑苏区太监弄43号", 120.621, 31.312, "餐饮服务;苏帮菜", "4.6", "11:00-21:00", 120.0),
                        poi("同得兴精品面馆", "苏州市姑苏区十全街", 120.626, 31.317, "餐饮服务;面馆", "4.7", "07:00-14:00", 45.0),
                        poi("裕兴记面馆", "苏州市姑苏区西北街", 120.625, 31.315, "餐饮服务;面馆", "4.6", "07:00-20:00", 45.0)
                    ),
                    weathers
                );
                default -> new MapCityContext(
                    "深圳", new MapPoint(114.05, 22.54),
                    List.of(
                        poi("深圳湾公园", "深圳市南山区滨海大道", 113.99, 22.52, "风景名胜;公园", "4.9", "00:00-24:00"),
                        poi("深圳博物馆(历史民俗馆)", "深圳市福田区市民中心", 114.060, 22.543, "科教文化服务;博物馆", "4.8", "10:00-18:00"),
                        poi("Silver spoon 银勺", "深圳市福田区香蜜湖", 114.02, 22.54, "餐饮服务;咖啡厅", "4.7", "10:00-22:00"),
                        poi("KK one时尚潮流购物中心", "深圳市福田区滨河大道9289号", 114.027, 22.528, "购物服务;购物中心", "4.7", "10:00-22:00"),
                        poi("卓悦汇购物中心", "深圳市福田区梅林街道中康路", 114.060, 22.565, "购物服务;购物中心", "4.8", "10:00-22:00")
                    ),
                    List.of(
                        poi("全季酒店(深圳福田市民中心店)", "深圳市福田区福中一路", 114.058, 22.545, "住宿服务;宾馆酒店", "4.8", "00:00-24:00", 420.0)
                    ),
                    List.of(
                        poi("润园四季椰子鸡", "深圳市福田区香蜜湖", 114.055, 22.542, "餐饮服务;粤菜", "4.8", "11:00-22:00", 110.0),
                        poi("点都德(卓悦中心店)", "深圳市福田区福华一路", 114.062, 22.536, "餐饮服务;粤菜;早茶", "4.7", "09:00-21:30", 85.0),
                        poi("陈鹏鹏潮汕菜", "深圳市福田区购物公园", 114.052, 22.538, "餐饮服务;粤菜", "4.6", "11:00-22:00", 90.0),
                        poi("胜记饭店(八卦岭店)", "深圳市福田区八卦一路", 114.095, 22.560, "餐饮服务;粤菜", "4.7", "11:00-22:00", 120.0)
                    ),
                    weathers
                );
            };
        }

        private MapPoi poi(String name, String addr, double lng, double lat, String type, String rating, String open) {
            return poi(name, addr, lng, lat, type, rating, open, null);
        }

        private MapPoi poi(String name, String addr, double lng, double lat, String type, String rating, String open, Double cost) {
            return new MapPoi(name, addr, new MapPoint(lng, lat), type, rating, "", "", open, open, true, "", cost, "", "");
        }
    }
}
