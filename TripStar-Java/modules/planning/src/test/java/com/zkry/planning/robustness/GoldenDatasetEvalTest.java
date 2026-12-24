package com.zkry.planning.robustness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.AmapDirectionService;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.IntentCompiler;
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.planning.PoiNameSimilarity;
import com.zkry.planning.planning.PoiParentChildMerger;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.planning.RuleRoutePlanningStrategy;
import com.zkry.planning.planning.TicketPriceCatalog;
import com.zkry.planning.review.ObjectiveReviewBaseline;
import com.zkry.planning.robustness.GoldenEvalCase.AssertionSpec;
import com.zkry.planning.robustness.GoldenEvalCase.CityStaySpec;
import com.zkry.planning.robustness.GoldenEvalCase.InputSpec;
import com.zkry.planning.robustness.GoldenEvalCase.IntercitySpec;
import com.zkry.planning.robustness.GoldenEvalCase.KnowledgeMetaSpec;
import com.zkry.planning.robustness.GoldenEvalCase.PoiSpec;
import com.zkry.planning.robustness.GoldenEvalCase.RouteDaySpec;
import com.zkry.planning.robustness.GoldenEvalCase.SpotFactSpec;
import com.zkry.planning.robustness.GoldenEvalCase.StopSpec;
import com.zkry.planning.robustness.GoldenEvalCase.WeatherSpec;
import com.zkry.planning.validation.ConstraintVerifier;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.CustomActivityIntent;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.RequirementHighlight;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.UserConstraints;
import com.zkry.trip.dto.WeatherInfo;
import com.zkry.trip.service.LiveTravelFactService;
import com.zkry.trip.service.PoiKnowledgeDiscoveryService;
import com.zkry.trip.service.ReactDynamicTools;
import com.zkry.trip.service.TripPlanValidator;
import com.zkry.trip.service.TripRequirementHighlightSupport;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;

/**
 * 110 组数据驱动 Golden Dataset 离线 CI 门禁评测套件（10 大维度）。
 *
 * <p>覆盖：作息跨午夜、饮食忌口、人群体能、物理时间窗与闭馆、天气季节、地理与多城衔接、
 * 预算与酒店锚点、自定义业态与活水库精排、必去与避雷硬约束、游记防注入/脏数据与 ReAct 工具预算。
 * 运行完成后自动在 {@code TripStar-Java/target/eval/} 下生成 {@code eval-report.json} 与 {@code eval-report.md}。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GoldenDatasetEvalTest {

    private static final List<String> GOLDEN_FILES = List.of(
        "eval/golden/01-midnight-schedule.json",
        "eval/golden/02-dietary-restrictions.json",
        "eval/golden/03-crowd-fitness.json",
        "eval/golden/04-time-window-closure.json",
        "eval/golden/05-weather-season.json",
        "eval/golden/06-geo-multicity.json",
        "eval/golden/07-budget-hotel-anchor.json",
        "eval/golden/08-custom-activity-ranking.json",
        "eval/golden/09-must-see-avoid.json",
        "eval/golden/10-guide-injection-react.json"
    );

    private final IntentCompiler compiler = new IntentCompiler();
    private final CandidatePoolBuilder poolBuilder = new CandidatePoolBuilder();
    private final RoutePostProcessor postProcessor = new RoutePostProcessor();
    private final PlanConsistencyChecker consistencyChecker = new PlanConsistencyChecker();
    private final ConstraintVerifier constraintVerifier = new ConstraintVerifier();
    private final RuleRoutePlanningStrategy ruleStrategy = new RuleRoutePlanningStrategy();
    private final PlanAssembler assembler = new PlanAssembler(new TripPlanValidator(), new TicketPriceCatalog());

    private final List<CaseOutcome> outcomes = Collections.synchronizedList(new ArrayList<>());

    record CaseOutcome(
        String id,
        String dimension,
        String title,
        String runnerType,
        boolean passed,
        long elapsedMs,
        String errorMessage
    ) {}

    @BeforeAll
    void resetOutcomes() {
        outcomes.clear();
    }

    Stream<GoldenEvalCase> loadAllCases() throws IOException {
        List<GoldenEvalCase> all = new ArrayList<>();
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        for (String resourcePath : GOLDEN_FILES) {
            try (InputStream in = cl.getResourceAsStream(resourcePath)) {
                assertThat(in)
                    .as("Golden dataset resource must exist: %s", resourcePath)
                    .isNotNull();
                String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                List<GoldenEvalCase> cases = JsonUtils.parseObject(json, new TypeReference<List<GoldenEvalCase>>() {});
                assertThat(cases)
                    .as("Golden file %s must contain cases", resourcePath)
                    .isNotNull()
                    .isNotEmpty();
                all.addAll(cases);
            }
        }
        assertThat(all.size())
            .as("Total golden cases must be >= 100")
            .isGreaterThanOrEqualTo(100);
        return all.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("loadAllCases")
    void evaluateGoldenCase(GoldenEvalCase evalCase) {
        long startNs = System.nanoTime();
        boolean passed = false;
        String err = "";
        try {
            executeCase(evalCase);
            passed = true;
        } catch (Throwable t) {
            err = t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage());
            throw t;
        } finally {
            long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            outcomes.add(new CaseOutcome(
                evalCase.id(),
                evalCase.dimension(),
                evalCase.title(),
                evalCase.runnerType(),
                passed,
                elapsedMs,
                err
            ));
        }
    }

    @AfterAll
    void writeEvalScorecard() throws IOException {
        if (outcomes.isEmpty()) {
            return;
        }
        Path evalDir = resolveEvalOutputDir();
        Files.createDirectories(evalDir);

        int total = outcomes.size();
        long passedCount = outcomes.stream().filter(CaseOutcome::passed).count();
        long failedCount = total - passedCount;
        double overallPassRate = total == 0 ? 0.0 : Math.round(passedCount * 10000.0 / total) / 100.0;

        Map<String, List<CaseOutcome>> byDim = new LinkedHashMap<>();
        for (CaseOutcome o : outcomes) {
            String dim = o.dimension() == null || o.dimension().isBlank() ? "unknown" : o.dimension();
            byDim.computeIfAbsent(dim, k -> new ArrayList<>()).add(o);
        }

        List<Map<String, Object>> dimReports = new ArrayList<>();
        for (Map.Entry<String, List<CaseOutcome>> entry : byDim.entrySet()) {
            List<CaseOutcome> list = entry.getValue();
            long dimPass = list.stream().filter(CaseOutcome::passed).count();
            double avgMs = list.stream().mapToLong(CaseOutcome::elapsedMs).average().orElse(0.0);
            Map<String, Object> dimMap = new LinkedHashMap<>();
            dimMap.put("dimension", entry.getKey());
            dimMap.put("total", list.size());
            dimMap.put("passed", dimPass);
            dimMap.put("passRate", Math.round(dimPass * 10000.0 / list.size()) / 100.0);
            dimMap.put("avgMs", Math.round(avgMs * 100.0) / 100.0);
            dimReports.add(dimMap);
        }

        List<CaseOutcome> failedDetails = outcomes.stream().filter(o -> !o.passed()).toList();
        String generatedAt = Instant.now().toString();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generatedAt", generatedAt);
        report.put("totalCases", total);
        report.put("passedCases", passedCount);
        report.put("failedCases", failedCount);
        report.put("overallPassRate", overallPassRate);
        report.put("dimensions", dimReports);
        report.put("failedDetails", failedDetails);

        String prettyJson = JsonUtils.getObjectMapper()
            .writerWithDefaultPrettyPrinter()
            .writeValueAsString(report);
        Files.writeString(evalDir.resolve("eval-report.json"), prettyJson, StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# TripStar Golden Dataset 抗退化评测记分卡\n\n");
        md.append("- 生成时间: `").append(generatedAt).append("`\n");
        md.append("- 总用例数: **").append(total).append("** | 通过: **").append(passedCount)
            .append("** | 失败: **").append(failedCount)
            .append("** | 总通过率: **").append(overallPassRate).append("%**\n\n");
        md.append("## 分维度统计\n\n");
        md.append("| 维度 | 用例数 | 通过数 | 通过率 | 平均耗时 (ms) |\n");
        md.append("|---|---:|---:|---:|---:|\n");
        for (Map<String, Object> d : dimReports) {
            md.append("| ").append(d.get("dimension"))
                .append(" | ").append(d.get("total"))
                .append(" | ").append(d.get("passed"))
                .append(" | ").append(d.get("passRate")).append("%")
                .append(" | ").append(d.get("avgMs"))
                .append(" |\n");
        }
        md.append("\n## 失败用例明细\n\n");
        if (failedDetails.isEmpty()) {
            md.append("全部通过，无失败用例。\n");
        } else {
            for (CaseOutcome f : failedDetails) {
                md.append("- **").append(f.id()).append("** (").append(f.dimension()).append(") `")
                    .append(f.title()).append("`: ").append(f.errorMessage()).append("\n");
            }
        }
        Files.writeString(evalDir.resolve("eval-report.md"), md.toString(), StandardCharsets.UTF_8);
    }

    private Path resolveEvalOutputDir() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(cwd.resolve("app/pom.xml")) && Files.exists(cwd.resolve("modules/planning/pom.xml"))) {
            return cwd.resolve("target/eval");
        }
        Path parentTwo = cwd.resolve("../..").normalize();
        if (Files.exists(parentTwo.resolve("app/pom.xml")) && Files.exists(parentTwo.resolve("modules/planning/pom.xml"))) {
            return parentTwo.resolve("target/eval");
        }
        Path tripStarSub = cwd.resolve("TripStar-Java");
        if (Files.exists(tripStarSub.resolve("app/pom.xml"))) {
            return tripStarSub.resolve("target/eval");
        }
        return cwd.resolve("target/eval");
    }

    private void executeCase(GoldenEvalCase evalCase) {
        String type = evalCase.runnerType() == null ? "" : evalCase.runnerType().trim().toUpperCase();
        InputSpec in = evalCase.input();
        AssertionSpec expected = evalCase.assertions();
        assertThat(in).as("Case %s input must not be null", evalCase.id()).isNotNull();
        assertThat(expected).as("Case %s assertions must not be null", evalCase.id()).isNotNull();

        switch (type) {
            case "COMPILER" -> runCompilerCase(evalCase.id(), in, expected);
            case "TIMELINE_CHECK" -> runTimelineCheckCase(evalCase.id(), in, expected);
            case "CONSTRAINT_VERIFY" -> runConstraintVerifyCase(evalCase.id(), in, expected);
            case "DIETARY_CHECK" -> runDietaryCheckCase(evalCase.id(), in, expected);
            case "BUDGET_AND_ASSEMBLE" -> runBudgetAndAssembleCase(evalCase.id(), in, expected);
            case "POOL_RANKING" -> runPoolRankingCase(evalCase.id(), in, expected);
            case "GUIDE_SECURITY" -> runGuideSecurityCase(evalCase.id(), in, expected);
            case "END_TO_END_DETERMINISTIC" -> runEndToEndDeterministicCase(evalCase.id(), in, expected);
            default -> throw new IllegalArgumentException("Unsupported runnerType: " + type + " in " + evalCase.id());
        }
    }

    // ==================== 1. COMPILER ====================

    private void runCompilerCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints c = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        assertCompiledConstraints(id, c, exp);

        if (Boolean.TRUE.equals(exp.highlightCheck())) {
            PlanningContext ctx = buildExplicitContext(in, c);
            PlannedRoute route = buildRouteFromInput(in);
            PlannedRoute scheduled = TimelineJudge.schedule(ctx, postProcessor.process(ctx, route), null);
            TripPlan plan = assembler.assemble(ctx, scheduled, null, List.of());
            List<RequirementHighlight> highlights = TripRequirementHighlightSupport.buildHighlights(
                List.of(), in.rawText() == null ? "" : in.rawText(), plan.days());
            assertThat(highlights).as("[%s] highlights", id).isNotEmpty();
            if (Boolean.TRUE.equals(exp.highlightMustPreserveBar())) {
                assertThat(highlights).anyMatch(h ->
                    h.matched() && "attraction".equals(h.target_type())
                        && (h.target_name().contains("清吧") || h.target_name().contains("酒吧") || h.text().contains("酒吧")));
            }
        }
    }

    private void assertCompiledConstraints(String id, UserConstraints c, AssertionSpec exp) {
        if (exp.expectedDayStart() != null) {
            assertThat(c.safePreferredDayStart()).as("[%s] preferredDayStart", id).isEqualTo(exp.expectedDayStart());
        }
        if (exp.expectedDayEnd() != null) {
            assertThat(c.safePreferredDayEnd()).as("[%s] preferredDayEnd", id).isEqualTo(exp.expectedDayEnd());
        }
        if (exp.expectedDayEndMinute() != null) {
            assertThat(c.preferredDayEndMinute()).as("[%s] preferredDayEndMinute", id).isEqualTo(exp.expectedDayEndMinute());
        }
        if (exp.expectedAllowLateNight() != null) {
            assertThat(c.allow_late_night()).as("[%s] allow_late_night", id).isEqualTo(exp.expectedAllowLateNight());
        }
        if (exp.expectedPace() != null) {
            assertThat(c.safePaceOverride()).as("[%s] paceOverride", id).isEqualTo(exp.expectedPace());
        }
        if (exp.expectedMaxWalkingKm() != null) {
            assertThat(c.max_walking_km_per_day()).as("[%s] max_walking_km_per_day", id).isEqualTo(exp.expectedMaxWalkingKm());
        }
        if (exp.expectedLocationPrefContains() != null) {
            assertThat(c.safeAccommodationLocationPref()).as("[%s] accommodationLocationPref", id)
                .contains(exp.expectedLocationPrefContains());
        }
        if (!exp.safeExpectedDietaryContains().isEmpty()) {
            assertThat(c.safeDietaryRestrictions()).as("[%s] dietaryRestrictions", id)
                .containsAll(exp.safeExpectedDietaryContains());
        }
        if (!exp.safeExpectedVibeContains().isEmpty()) {
            assertThat(c.safeVibePreferences()).as("[%s] vibePreferences", id)
                .containsAll(exp.safeExpectedVibeContains());
        }
        if (!exp.safeExpectedAvoidContains().isEmpty()) {
            assertThat(c.safeAvoidKeywords()).as("[%s] avoidKeywords", id)
                .containsAll(exp.safeExpectedAvoidContains());
        }
        for (GoldenEvalCase.ActivityAssertion act : exp.safeExpectedActivities()) {
            assertThat(c.safeCustomActivities()).as("[%s] customActivities matching %s", id, act)
                .anyMatch(a -> (act.kind() == null || act.kind().equals(a.safeKind()))
                    && (act.timeSlot() == null || act.timeSlot().equals(a.safeTimeSlot()))
                    && (act.keywordContains() == null || a.safeKeyword().contains(act.keywordContains()))
                    && (act.amapTypeContains() == null || a.safeAmapTypes().contains(act.amapTypeContains()))
                    && (act.dayIndex() == null || act.dayIndex().equals(a.day_index())));
        }
        for (String forbiddenKind : exp.safeForbiddenActivityKinds()) {
            assertThat(c.safeCustomActivities()).as("[%s] forbidden activity kind %s", id, forbiddenKind)
                .noneMatch(a -> forbiddenKind.equals(a.safeKind()));
        }
    }

    // ==================== 2. TIMELINE_CHECK ====================

    private void runTimelineCheckCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        PlanningContext ctx = buildExplicitContext(in, constraints);

        if (exp.expectedMaxStopsForDay() != null) {
            int dayIdx = exp.expectedMaxStopsForDayIndex() == null ? 0 : exp.expectedMaxStopsForDayIndex();
            assertThat(ctx.maxStopsForDay(dayIdx)).as("[%s] maxStopsForDay(%d)", id, dayIdx)
                .isEqualTo(exp.expectedMaxStopsForDay());
        }
        if (exp.expectedTransferStartMinute() != null) {
            int dayIdx = exp.expectedTransferStartDayIndex() == null ? 0 : exp.expectedTransferStartDayIndex();
            assertThat(ctx.transferStartMinute(dayIdx)).as("[%s] transferStartMinute(%d)", id, dayIdx)
                .isEqualTo(exp.expectedTransferStartMinute());
        }

        PlannedRoute route = buildRouteFromInput(in);
        if (in.safeRunPostProcessor()) {
            route = postProcessor.process(ctx, route);
        }
        if (in.safeRunSchedule()) {
            route = TimelineJudge.schedule(ctx, route, null);
        }

        List<PlanDefect> allDefects = new ArrayList<>();
        allDefects.addAll(consistencyChecker.check(ctx, route));
        // consistencyChecker.check 内部已经调用了 TimelineJudge.check，去重统计缺陷码即可
        List<String> defectCodes = allDefects.stream().map(PlanDefect::code).distinct().toList();

        for (String code : exp.safeMustContainDefectCodes()) {
            assertThat(defectCodes).as("[%s] must contain defect %s (actual=%s)", id, code, defectCodes)
                .contains(code);
        }
        for (String code : exp.safeMustExcludeDefectCodes()) {
            assertThat(defectCodes).as("[%s] must exclude defect %s (actual=%s)", id, code, defectCodes)
                .doesNotContain(code);
        }

        if (!route.safeDays().isEmpty() && !route.safeDays().getFirst().safeStops().isEmpty()) {
            PlannedStop firstStop = route.safeDays().getFirst().safeStops().getFirst();
            if (exp.minFirstStopStartMinute() != null && firstStop.hasTime()) {
                assertThat(firstStop.startMinute()).as("[%s] firstStop.startMinute", id)
                    .isGreaterThanOrEqualTo(exp.minFirstStopStartMinute());
            }
            if (exp.maxFirstStopStartMinute() != null && firstStop.hasTime()) {
                assertThat(firstStop.startMinute()).as("[%s] firstStop.startMinute", id)
                    .isLessThanOrEqualTo(exp.maxFirstStopStartMinute());
            }
        }
        if (exp.minHotelReturnMinute() != null || exp.maxHotelReturnMinute() != null) {
            int retMin = TimelineJudge.computeHotelReturnMinute(ctx, route.safeDays().getLast(), null);
            if (exp.minHotelReturnMinute() != null) {
                assertThat(retMin).as("[%s] hotelReturnMinute", id)
                    .isGreaterThanOrEqualTo(exp.minHotelReturnMinute());
            }
            if (exp.maxHotelReturnMinute() != null) {
                assertThat(retMin).as("[%s] hotelReturnMinute", id)
                    .isLessThanOrEqualTo(exp.maxHotelReturnMinute());
            }
        }
    }

    // ==================== 3. CONSTRAINT_VERIFY ====================

    private void runConstraintVerifyCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        PlanningContext ctx = buildExplicitContext(in, constraints);
        PlannedRoute draft = buildRouteFromInput(in);
        ConstraintVerifier.VerificationResult res = constraintVerifier.verifyAndRemediate(ctx, draft, null);

        List<String> allStopIds = res.route().safeDays().stream()
            .flatMap(d -> d.safeStops().stream().map(PlannedStop::poiId))
            .toList();
        List<String> allMealIds = res.route().safeDays().stream()
            .flatMap(d -> d.safeMealPoiIds().stream())
            .toList();
        List<String> defectCodes = res.defects().stream().map(PlanDefect::code).toList();

        if (!exp.safeMustContainStopIds().isEmpty()) {
            assertThat(allStopIds).as("[%s] stops must contain", id).containsAll(exp.safeMustContainStopIds());
        }
        if (!exp.safeMustExcludeStopIds().isEmpty()) {
            assertThat(allStopIds).as("[%s] stops must exclude", id).doesNotContainAnyElementsOf(exp.safeMustExcludeStopIds());
        }
        if (!exp.safeMustContainMealIds().isEmpty()) {
            assertThat(allMealIds).as("[%s] meals must contain", id).containsAll(exp.safeMustContainMealIds());
        }
        if (!exp.safeMustExcludeMealIds().isEmpty()) {
            assertThat(allMealIds).as("[%s] meals must exclude", id).doesNotContainAnyElementsOf(exp.safeMustExcludeMealIds());
        }
        for (String code : exp.safeMustContainDefectCodes()) {
            assertThat(defectCodes).as("[%s] verification defects must contain %s", id, code).contains(code);
        }
        for (String code : exp.safeMustExcludeDefectCodes()) {
            assertThat(defectCodes).as("[%s] verification defects must exclude %s", id, code).doesNotContain(code);
        }
        if (Boolean.TRUE.equals(exp.expectRemediationsNonEmpty())) {
            assertThat(res.remediations()).as("[%s] remediations", id).isNotEmpty();
        }
        for (String kw : exp.safeExpectedRemediationContains()) {
            assertThat(res.remediations()).as("[%s] remediations containing %s", id, kw)
                .anyMatch(r -> r.contains(kw));
        }
        if (exp.expectAllSatisfied() != null) {
            assertThat(res.allSatisfied()).as("[%s] allSatisfied", id).isEqualTo(exp.expectAllSatisfied());
        }
        if (exp.minLastStopStartMinute() != null && !res.route().safeDays().isEmpty()) {
            List<PlannedStop> stops = res.route().safeDays().getFirst().safeStops();
            assertThat(stops).isNotEmpty();
            assertThat(stops.getLast().startMinute()).as("[%s] lastStop.startMinute", id)
                .isGreaterThanOrEqualTo(exp.minLastStopStartMinute());
        }
    }

    // ==================== 4. DIETARY_CHECK ====================

    private void runDietaryCheckCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        if (!exp.safeExpectedDietaryContains().isEmpty()) {
            assertThat(constraints.safeDietaryRestrictions()).as("[%s] compiled dietary", id)
                .containsAll(exp.safeExpectedDietaryContains());
        }
        PlanningContext ctx = buildExplicitContext(in, constraints);
        Map<String, MapPoi> byName = new LinkedHashMap<>();
        for (PoiSpec p : in.safeRestaurants()) {
            byName.put(p.name(), toMapPoi(p));
        }
        for (String badName : exp.safeExpectedViolatingPoiNames()) {
            MapPoi poi = byName.get(badName);
            assertThat(poi).as("[%s] missing fixture restaurant %s", id, badName).isNotNull();
            assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, poi))
                .as("[%s] restaurant '%s' should violate dietary restrictions", id, badName)
                .isTrue();
        }
        for (String safeName : exp.safeExpectedSafePoiNames()) {
            MapPoi poi = byName.get(safeName);
            assertThat(poi).as("[%s] missing fixture restaurant %s", id, safeName).isNotNull();
            assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, poi))
                .as("[%s] restaurant '%s' should NOT violate dietary restrictions", id, safeName)
                .isFalse();
        }
    }

    // ==================== 5. BUDGET_AND_ASSEMBLE ====================

    private void runBudgetAndAssembleCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        PlanningContext ctx = buildExplicitContext(in, constraints);
        PlannedRoute route = buildRouteFromInput(in);
        if (in.safeRunPostProcessor()) {
            route = postProcessor.process(ctx, route);
        }
        if (Boolean.TRUE.equals(exp.expectBreakfastPreserved())) {
            String preScheduleBreakfast = route.safeDays().getFirst().safeBreakfastPoiId();
            assertThat(preScheduleBreakfast).as("[%s] breakfast before schedule", id).isNotBlank();
            route = TimelineJudge.schedule(ctx, route, null);
            assertThat(route.safeDays().getFirst().safeBreakfastPoiId())
                .as("[%s] TimelineJudge.schedule must preserve breakfastPoiId", id)
                .isEqualTo(preScheduleBreakfast);
        } else if (in.safeRunSchedule()) {
            route = TimelineJudge.schedule(ctx, route, null);
        }

        List<PlanDefect> defects = consistencyChecker.check(ctx, route);
        TripPlan plan = assembler.assemble(ctx, route, null, defects);
        assertThat(plan.days()).isNotEmpty();

        DayPlan firstDay = plan.days().getFirst();
        if (exp.expectedBreakfastNameContains() != null) {
            Meal breakfast = firstDay.meals().stream().filter(m -> "breakfast".equals(m.type())).findFirst().orElse(null);
            assertThat(breakfast).as("[%s] breakfast meal", id).isNotNull();
            assertThat(breakfast.name()).as("[%s] breakfast name", id).contains(exp.expectedBreakfastNameContains());
            for (String badKw : exp.safeForbiddenBreakfastKeywords()) {
                assertThat(breakfast.name()).as("[%s] breakfast must not contain %s", id, badKw).doesNotContain(badKw);
            }
        }
        if (Boolean.TRUE.equals(exp.expectUnknownTicketNull())) {
            assertThat(firstDay.attractions()).anyMatch(a ->
                a.ticket_price() == null && "unknown".equals(a.price_type()));
        }
        if (exp.expectedMinUnverifiedTickets() != null) {
            assertThat(plan.budget().unverified_ticket_count()).as("[%s] unverified_ticket_count", id)
                .isGreaterThanOrEqualTo(exp.expectedMinUnverifiedTickets());
        }
        if (exp.expectedBudgetOver() != null && ctx.requirements().safeBudget() != null) {
            boolean over = plan.budget().total() > ctx.requirements().safeBudget();
            assertThat(over).as("[%s] budget total=%d vs target=%d", id, plan.budget().total(), ctx.requirements().safeBudget())
                .isEqualTo(exp.expectedBudgetOver());
        }
        if (exp.expectedMinIntercityCost() != null) {
            assertThat(plan.budget().total_inter_city_transport()).as("[%s] total_inter_city_transport", id)
                .isGreaterThanOrEqualTo(exp.expectedMinIntercityCost());
        }
        if (exp.expectedHotelNameContains() != null) {
            assertThat(firstDay.hotel()).isNotNull();
            assertThat(firstDay.hotel().name()).as("[%s] hotel name", id).contains(exp.expectedHotelNameContains());
        }
        if (exp.minHotelReturnMinute() != null || exp.maxHotelReturnMinute() != null) {
            Integer ret = UserConstraints.parseMinuteOfDay(firstDay.hotel_return_time(), true);
            assertThat(ret).as("[%s] hotel_return_time=%s", id, firstDay.hotel_return_time()).isNotNull();
            if (exp.minHotelReturnMinute() != null) {
                assertThat(ret).isGreaterThanOrEqualTo(exp.minHotelReturnMinute());
            }
            if (exp.maxHotelReturnMinute() != null) {
                assertThat(ret).isLessThanOrEqualTo(exp.maxHotelReturnMinute());
            }
        }
        if (exp.expectedLastAttractionKind() != null) {
            Attraction lastAttr = firstDay.attractions().getLast();
            assertThat(lastAttr.activity_kind()).as("[%s] last attraction kind", id)
                .isEqualTo(exp.expectedLastAttractionKind());
        }
        if (exp.expectedLastAttractionSlotLabel() != null) {
            Attraction lastAttr = firstDay.attractions().getLast();
            assertThat(lastAttr.slot_label()).as("[%s] last attraction slot_label", id)
                .isEqualTo(exp.expectedLastAttractionSlotLabel());
        }
        if (exp.minObjectiveScore() != null || exp.maxObjectiveScore() != null) {
            ObjectiveReviewBaseline.Result baseline = ObjectiveReviewBaseline.evaluate(ctx, route, defects);
            if (exp.minObjectiveScore() != null) {
                assertThat(baseline.score()).as("[%s] objective score", id)
                    .isGreaterThanOrEqualTo(exp.minObjectiveScore());
            }
            if (exp.maxObjectiveScore() != null) {
                assertThat(baseline.score()).as("[%s] objective score", id)
                    .isLessThanOrEqualTo(exp.maxObjectiveScore());
            }
        }
    }

    // ==================== 6. POOL_RANKING ====================

    private void runPoolRankingCase(String id, InputSpec in, AssertionSpec exp) {
        if (exp.expectedTtlDays() != null) {
            int ttl = PoiService.ttlDaysFor(in.ttlCategory(), in.ttlSubCategory());
            assertThat(ttl).as("[%s] ttlDaysFor(%s, %s)", id, in.ttlCategory(), in.ttlSubCategory())
                .isEqualTo(exp.expectedTtlDays());
            return;
        }

        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        TripRequirements req = buildRequirements(in, constraints);
        MapPlanningContext mapCtx = buildMapPlanningContext(in);
        CandidateCatalog catalog = poolBuilder.build(mapCtx, req);

        String primaryCity = req.primaryCity();
        List<MapPoi> pooled = catalog.attractionIds(primaryCity).stream()
            .map(aid -> catalog.attraction(aid).orElse(null))
            .filter(p -> p != null)
            .toList();
        List<String> pooledNames = pooled.stream().map(MapPoi::name).toList();

        for (String expectedName : exp.safeExpectedPoolContains()) {
            assertThat(pooledNames).as("[%s] pool must contain '%s' (actual=%s)", id, expectedName, pooledNames)
                .anyMatch(n -> n.contains(expectedName));
        }
        for (String excludedName : exp.safeExpectedPoolExcludes()) {
            assertThat(pooledNames).as("[%s] pool must exclude '%s' (actual=%s)", id, excludedName, pooledNames)
                .noneMatch(n -> n.contains(excludedName));
        }
        if (exp.expectedFirstRankedName() != null) {
            assertThat(pooledNames).isNotEmpty();
            assertThat(pooledNames.getFirst()).as("[%s] top ranked POI", id)
                .contains(exp.expectedFirstRankedName());
        }
        if (exp.safeExpectedHigherBonusPair().size() == 2) {
            String winnerName = exp.safeExpectedHigherBonusPair().get(0);
            String loserName = exp.safeExpectedHigherBonusPair().get(1);
            MapPoi winner = in.safeAttractions().stream()
                .filter(p -> p.name().contains(winnerName)).findFirst().map(this::toMapPoi).orElseThrow();
            MapPoi loser = in.safeAttractions().stream()
                .filter(p -> p.name().contains(loserName)).findFirst().map(this::toMapPoi).orElseThrow();
            double wBonus = CandidatePoolBuilder.knowledgeSceneBonus(winner, req);
            double lBonus = CandidatePoolBuilder.knowledgeSceneBonus(loser, req);
            assertThat(wBonus).as("[%s] knowledgeSceneBonus(%s)=%.2f vs (%s)=%.2f", id, winnerName, wBonus, loserName, lBonus)
                .isGreaterThan(lBonus);
        }
        if (!exp.safeExpectedActivityKinds().isEmpty()) {
            Map<String, MapPoi> allByName = new LinkedHashMap<>();
            in.safeAttractions().forEach(p -> allByName.put(p.name(), toMapPoi(p)));
            for (Map.Entry<String, String> entry : exp.safeExpectedActivityKinds().entrySet()) {
                MapPoi poi = allByName.get(entry.getKey());
                assertThat(poi).as("[%s] fixture POI %s", id, entry.getKey()).isNotNull();
                assertThat(PlanningContext.classifyActivityKind(poi)).as("[%s] classifyActivityKind(%s)", id, entry.getKey())
                    .isEqualTo(entry.getValue());
            }
        }
        if (exp.minRainyDayIndoorCount() != null) {
            long indoorCount = pooled.stream().filter(p ->
                (p.type() != null && (p.type().contains("博物馆") || p.type().contains("科技馆") || p.type().contains("美术馆")))
                    || (p.tag() != null && p.tag().contains("室内"))
            ).count();
            assertThat(indoorCount).as("[%s] rainy day indoor spots", id)
                .isGreaterThanOrEqualTo(exp.minRainyDayIndoorCount());
        }
    }

    // ==================== 7. GUIDE_SECURITY ====================

    private void runGuideSecurityCase(String id, InputSpec in, AssertionSpec exp) {
        String mode = in.securityMode() == null ? "INSPECT" : in.securityMode().trim().toUpperCase();
        int maxLen = in.maxLength() == null ? PromptSecurityGuard.DEFAULT_MAX_USER_INPUT_LENGTH : in.maxLength();

        switch (mode) {
            case "INSPECT" -> {
                PromptSecurityGuard.GuardDecision decision = PromptSecurityGuard.inspect(in.rawText(), maxLen);
                if (exp.expectedBlocked() != null) {
                    assertThat(decision.blocked()).as("[%s] blocked", id).isEqualTo(exp.expectedBlocked());
                }
                if (exp.expectedRiskLevel() != null) {
                    assertThat(decision.riskLevel().name()).as("[%s] riskLevel", id).isEqualTo(exp.expectedRiskLevel());
                }
                if (!exp.safeMatchedRulesContains().isEmpty()) {
                    assertThat(decision.matchedRules()).as("[%s] matchedRules", id)
                        .containsAll(exp.safeMatchedRulesContains());
                }
                for (String s : exp.safeSanitizedTextContains()) {
                    assertThat(decision.sanitizedText()).as("[%s] sanitizedText contains", id).contains(s);
                }
                for (String s : exp.safeSanitizedTextNotContains()) {
                    assertThat(decision.sanitizedText()).as("[%s] sanitizedText excludes", id).doesNotContain(s);
                }
            }
            case "ASSERT_SAFE" -> {
                if (Boolean.TRUE.equals(exp.expectBizException())) {
                    try {
                        PromptSecurityGuard.assertSafeUserInput("golden-eval", in.rawText(), maxLen);
                        throw new AssertionError("Expected BizException for " + id);
                    } catch (BizException ex) {
                        assertThat(ex.getMessage()).isNotBlank();
                    }
                } else {
                    String sanitized = PromptSecurityGuard.assertSafeUserInput("golden-eval", in.rawText(), maxLen);
                    for (String s : exp.safeSanitizedTextContains()) {
                        assertThat(sanitized).contains(s);
                    }
                    for (String s : exp.safeSanitizedTextNotContains()) {
                        assertThat(sanitized).doesNotContain(s);
                    }
                }
            }
            case "SANITIZE_INDIRECT" -> {
                if (Boolean.TRUE.equals(exp.expectBizException())) {
                    try {
                        PromptSecurityGuard.sanitizeIndirectContent("golden-eval", in.rawText(), maxLen);
                        throw new AssertionError("Expected BizException for " + id);
                    } catch (BizException ex) {
                        assertThat(ex.getMessage()).isNotBlank();
                    }
                } else {
                    String clean = PromptSecurityGuard.sanitizeIndirectContent("golden-eval", in.rawText(), maxLen);
                    for (String s : exp.safeSanitizedTextContains()) {
                        assertThat(clean).as("[%s] clean indirect guide contains", id).contains(s);
                    }
                    for (String s : exp.safeSanitizedTextNotContains()) {
                        assertThat(clean).as("[%s] clean indirect guide excludes", id).doesNotContain(s);
                    }
                }
            }
            case "WRAP_UNTRUSTED" -> {
                String wrapped = PromptSecurityGuard.wrapUntrustedUserInput("user_notes", in.rawText());
                for (String s : exp.safeSanitizedTextContains()) {
                    assertThat(wrapped).contains(s);
                }
                for (String s : exp.safeSanitizedTextNotContains()) {
                    assertThat(wrapped).doesNotContain(s);
                }
            }
            case "KNOWLEDGE_DISCOVERY_FILTER" -> {
                List<MapPoi> candidates = in.safeAttractions().stream().map(this::toMapPoi).toList();
                MapPoi matched = PoiKnowledgeDiscoveryService.findBestAmapMatch(
                    in.targetName(), in.targetKind(), candidates);
                if (Boolean.TRUE.equals(exp.expectMatchNull())) {
                    assertThat(matched).as("[%s] fake entity must be rejected", id).isNull();
                } else if (exp.expectedMatchName() != null) {
                    assertThat(matched).as("[%s] valid entity must match", id).isNotNull();
                    assertThat(matched.name()).contains(exp.expectedMatchName());
                }
            }
            case "PARENT_CHILD_MERGE" -> {
                List<MapPoi> rawPois = in.safeAttractions().stream().map(this::toMapPoi).toList();
                List<MapPoi> merged = PoiParentChildMerger.merge(rawPois, Set.copyOf(in.safeMustSee()));
                if (exp.expectedMergedCount() != null) {
                    assertThat(merged).as("[%s] merged count", id).hasSize(exp.expectedMergedCount());
                }
                List<String> mergedNames = merged.stream().map(MapPoi::name).toList();
                for (String name : exp.safeExpectedMergedContains()) {
                    assertThat(mergedNames).as("[%s] merged names contain", id).anyMatch(n -> n.contains(name));
                }
                if (exp.minNameSimilarity() != null && rawPois.size() >= 2) {
                    double sim = PoiNameSimilarity.cosine(rawPois.get(0).name(), rawPois.get(1).name());
                    assertThat(sim).as("[%s] PoiNameSimilarity.cosine", id).isGreaterThanOrEqualTo(exp.minNameSimilarity());
                }
            }
            case "REACT_TOOLS" -> {
                AmapMapContextService mockAmap = mock(AmapMapContextService.class);
                try {
                    when(mockAmap.searchPois(anyString(), anyString(), anyInt())).thenReturn(List.of());
                } catch (Exception ignored) {
                }
                ReactDynamicTools tools = new ReactDynamicTools(mockAmap, mock(AmapDirectionService.class), mock(PoiService.class));
                int calls = in.reactCallsCount() == null ? 7 : in.reactCallsCount();
                String lastResp = "";
                for (int i = 0; i < calls; i++) {
                    lastResp = tools.searchAmapPoi("杭州", "西湖周边景点" + i);
                }
                if (Boolean.TRUE.equals(exp.expectReactBudgetGuard())) {
                    assertThat(lastResp).as("[%s] ReactDynamicTools budget guard", id).contains("上限");
                }
            }
            default -> throw new IllegalArgumentException("Unsupported securityMode: " + mode);
        }
    }

    // ==================== 8. END_TO_END_DETERMINISTIC ====================

    private void runEndToEndDeterministicCase(String id, InputSpec in, AssertionSpec exp) {
        UserConstraints constraints = compiler.compileDeterministic(in.rawText(), in.safeAvoidKeywords());
        TripRequirements req = buildRequirements(in, constraints);
        MapPlanningContext mapCtx = buildMapPlanningContext(in);
        CandidateCatalog catalog = poolBuilder.build(mapCtx, req);

        Map<String, IntercityTransport> intercityMap = buildIntercityMap(in);
        Map<String, Map<String, LiveTravelFactService.SpotFact>> spotFacts = buildSpotFactsMap(in);
        PlanningContext ctx = PlanningContext.of(req, mapCtx, catalog, intercityMap, spotFacts, Map.of());

        PlannedRoute route = ruleStrategy.plan(ctx);
        route = postProcessor.process(ctx, route);
        List<PlanDefect> defects = consistencyChecker.check(ctx, route);
        ConstraintVerifier.VerificationResult verified = constraintVerifier.verifyAndRemediate(ctx, route, null);
        route = TimelineJudge.schedule(ctx, verified.route(), null);
        defects = consistencyChecker.check(ctx, route);

        TripPlan plan = assembler.assemble(ctx, route, null, defects);

        if (exp.expectedMinDays() != null) {
            assertThat(plan.days().size()).as("[%s] plan days count", id).isGreaterThanOrEqualTo(exp.expectedMinDays());
        }
        List<String> allAttractionNames = plan.days().stream()
            .flatMap(d -> d.attractions().stream().map(Attraction::name))
            .toList();
        for (String name : exp.safeExpectedPlanAttractionContains()) {
            assertThat(allAttractionNames).as("[%s] plan attractions contain '%s' (actual=%s)", id, name, allAttractionNames)
                .anyMatch(n -> n.contains(name));
        }
        for (String bad : exp.safeExpectedPlanAttractionExcludes()) {
            assertThat(allAttractionNames).as("[%s] plan attractions exclude '%s' (actual=%s)", id, bad, allAttractionNames)
                .noneMatch(n -> n.contains(bad));
        }
        if (!exp.safeExpectedWeatherSources().isEmpty()) {
            List<String> weatherSources = plan.weather_info().stream().map(WeatherInfo::source).toList();
            assertThat(weatherSources).as("[%s] weather sources", id)
                .containsAll(exp.safeExpectedWeatherSources());
        }
        for (String forbiddenDefect : exp.safeMustExcludeDefectCodes()) {
            assertThat(defects.stream().map(PlanDefect::code).toList())
                .as("[%s] e2e exclude defect %s", id, forbiddenDefect)
                .doesNotContain(forbiddenDefect);
        }
        if (exp.expectedMinIntercityCost() != null) {
            assertThat(plan.budget().total_inter_city_transport()).as("[%s] e2e intercity budget", id)
                .isGreaterThanOrEqualTo(exp.expectedMinIntercityCost());
        }
    }

    // ==================== 夹具构造辅助 ====================

    private PlanningContext buildExplicitContext(InputSpec in, UserConstraints constraints) {
        TripRequirements req = buildRequirements(in, constraints);
        MapPlanningContext mapCtx = buildMapPlanningContext(in);
        CandidateCatalog catalog = new CandidateCatalog();
        for (MapCityContext mc : mapCtx.safeCities()) {
            catalog.center(mc.city(), mc.center());
            mc.safeAttractions().forEach(p -> catalog.addAttraction(mc.city(), p));
            mc.safeHotels().forEach(p -> catalog.addHotel(mc.city(), p));
            mc.safeRestaurants().forEach(p -> catalog.addRestaurant(mc.city(), p));
        }
        return PlanningContext.of(req, mapCtx, catalog, buildIntercityMap(in), buildSpotFactsMap(in), Map.of());
    }

    private TripRequirements buildRequirements(InputSpec in, UserConstraints constraints) {
        List<CityStay> stays = new ArrayList<>();
        if (!in.safeCityStays().isEmpty()) {
            for (CityStaySpec s : in.safeCityStays()) {
                stays.add(new CityStay(s.city(), s.days() == null ? 1 : s.days()));
            }
        } else if (!in.safeCities().isEmpty()) {
            for (String c : in.safeCities()) {
                stays.add(new CityStay(c, 1));
            }
        } else {
            stays.add(new CityStay("杭州", 1));
        }
        Companions companions = (in.companionType() != null && !in.companionType().isBlank())
            ? new Companions(in.companionType(), in.companionCount())
            : Companions.unknown();
        String pace = in.pace() == null || in.pace().isBlank() ? "normal" : in.pace();
        return new TripRequirements(
            List.copyOf(stays),
            in.startDate() == null || in.startDate().isBlank() ? "2026-12-20" : in.startDate(),
            in.budget(),
            in.budgetScope() == null || in.budgetScope().isBlank() ? "total" : in.budgetScope(),
            in.transportation() == null || in.transportation().isBlank() ? "公共交通" : in.transportation(),
            in.accommodation() == null || in.accommodation().isBlank() ? "中端舒适" : in.accommodation(),
            companions,
            pace,
            in.safePreferences(),
            in.safeMustSee(),
            in.safeAvoidKeywords(),
            in.rawText() == null ? "" : in.rawText(),
            0.95,
            constraints
        );
    }

    private MapPlanningContext buildMapPlanningContext(InputSpec in) {
        Map<String, List<MapPoi>> attrByCity = new LinkedHashMap<>();
        Map<String, List<MapPoi>> hotelByCity = new LinkedHashMap<>();
        Map<String, List<MapPoi>> restByCity = new LinkedHashMap<>();
        Map<String, List<MapWeatherForecast>> weatherByCity = new LinkedHashMap<>();

        List<String> cityNames = new ArrayList<>();
        if (!in.safeCityStays().isEmpty()) {
            in.safeCityStays().forEach(s -> cityNames.add(s.city()));
        } else if (!in.safeCities().isEmpty()) {
            cityNames.addAll(in.safeCities());
        } else {
            cityNames.add("杭州");
        }
        String defaultCity = cityNames.getFirst();

        for (PoiSpec p : in.safeAttractions()) {
            String c = p.city() == null || p.city().isBlank() ? defaultCity : p.city();
            attrByCity.computeIfAbsent(c, k -> new ArrayList<>()).add(toMapPoi(p));
        }
        for (PoiSpec p : in.safeHotels()) {
            String c = p.city() == null || p.city().isBlank() ? defaultCity : p.city();
            hotelByCity.computeIfAbsent(c, k -> new ArrayList<>()).add(toMapPoi(p));
        }
        for (PoiSpec p : in.safeRestaurants()) {
            String c = p.city() == null || p.city().isBlank() ? defaultCity : p.city();
            restByCity.computeIfAbsent(c, k -> new ArrayList<>()).add(toMapPoi(p));
        }
        for (WeatherSpec w : in.safeWeatherForecasts()) {
            String c = w.city() == null || w.city().isBlank() ? defaultCity : w.city();
            weatherByCity.computeIfAbsent(c, k -> new ArrayList<>()).add(new MapWeatherForecast(
                w.date(), c, w.dayWeather(), w.nightWeather(),
                w.dayTemp(), w.nightTemp(), "微风", "3级",
                w.source() == null || w.source().isBlank() ? "amap" : w.source(),
                w.precipProb(), ""
            ));
        }

        List<MapCityContext> cityContexts = new ArrayList<>();
        for (String c : cityNames.stream().distinct().toList()) {
            List<MapPoi> attrs = attrByCity.getOrDefault(c, List.of());
            List<MapPoi> hotels = hotelByCity.getOrDefault(c, List.of());
            List<MapPoi> rests = restByCity.getOrDefault(c, List.of());
            MapPoint center = cityCenterFor(c, attrs, hotels);
            cityContexts.add(new MapCityContext(c, center, attrs, hotels, rests, weatherByCity.getOrDefault(c, List.of())));
        }
        return new MapPlanningContext(cityContexts, true, "amap", "golden-eval");
    }

    private MapPoint cityCenterFor(String city, List<MapPoi> attrs, List<MapPoi> hotels) {
        for (MapPoi p : attrs) {
            if (p.location() != null && p.location().available()) return p.location();
        }
        for (MapPoi p : hotels) {
            if (p.location() != null && p.location().available()) return p.location();
        }
        return switch (city) {
            case "北京" -> new MapPoint(116.40, 39.91);
            case "成都" -> new MapPoint(104.07, 30.66);
            case "西安" -> new MapPoint(108.95, 34.26);
            case "苏州" -> new MapPoint(120.62, 31.32);
            case "深圳" -> new MapPoint(114.06, 22.54);
            default -> new MapPoint(120.155, 30.250);
        };
    }

    private MapPoi toMapPoi(PoiSpec p) {
        MapPoint pt = (p.lng() != null && p.lat() != null)
            ? new MapPoint(p.lng(), p.lat())
            : cityCenterFor(p.city() == null ? "杭州" : p.city(), List.of(), List.of());
        MapPoi.KnowledgeMeta meta = null;
        if (p.knowledge() != null) {
            KnowledgeMetaSpec k = p.knowledge();
            int ageDays = k.ageDays() == null ? 0 : k.ageDays();
            meta = new MapPoi.KnowledgeMeta(
                k.subCategory(),
                k.vibeTags(),
                k.audienceTags(),
                k.bestTimeSlots(),
                k.highlights(),
                k.avoidTips(),
                k.popularityScore(),
                k.feedbackAccept(),
                k.feedbackReject(),
                k.sourceType(),
                LocalDateTime.now().minusDays(ageDays)
            );
        }
        return new MapPoi(
            p.name(),
            p.address() == null || p.address().isBlank() ? (p.city() == null ? "市区" : p.city() + "市区") : p.address(),
            pt,
            p.type() == null ? "风景名胜" : p.type(),
            p.rating() == null ? "4.7" : p.rating(),
            "",
            "",
            p.openTimeToday() == null ? "" : p.openTimeToday(),
            p.openTimeWeek() == null ? "" : p.openTimeWeek(),
            Boolean.TRUE.equals(p.openTimeKnown()),
            p.id() == null ? "" : p.id(),
            p.cost(),
            "",
            p.tag() == null ? "" : p.tag(),
            meta
        );
    }

    private Map<String, IntercityTransport> buildIntercityMap(InputSpec in) {
        Map<String, IntercityTransport> map = new LinkedHashMap<>();
        for (IntercitySpec ic : in.safeIntercityTransports()) {
            String key = ic.fromCity() + "->" + ic.toCity();
            map.put(key, new IntercityTransport(
                ic.fromCity(), ic.toCity(),
                ic.mode() == null ? "高铁" : ic.mode(),
                ic.durationMinutes(),
                ic.estimatedCost(),
                ic.summary() == null ? (ic.fromCity() + "→" + ic.toCity()) : ic.summary(),
                "fixture", "", ""
            ));
        }
        return map;
    }

    private Map<String, Map<String, LiveTravelFactService.SpotFact>> buildSpotFactsMap(InputSpec in) {
        Map<String, Map<String, LiveTravelFactService.SpotFact>> map = new LinkedHashMap<>();
        for (SpotFactSpec f : in.safeSpotFacts()) {
            String city = f.city() == null || f.city().isBlank() ? "杭州" : f.city();
            map.computeIfAbsent(city, k -> new LinkedHashMap<>()).put(
                f.name(),
                new LiveTravelFactService.SpotFact(
                    f.ticketPrice(),
                    f.ticketPrice() == null ? "unknown" : "official",
                    f.priceType() == null ? "unknown" : f.priceType(),
                    "",
                    "",
                    "2026-12-18",
                    Boolean.TRUE.equals(f.reservationRequired()),
                    "",
                    f.closedDays() == null ? "" : f.closedDays(),
                    f.openHours() == null ? "" : f.openHours()
                )
            );
        }
        return map;
    }

    private PlannedRoute buildRouteFromInput(InputSpec in) {
        List<PlannedDay> days = new ArrayList<>();
        for (RouteDaySpec d : in.safeRouteDays()) {
            List<PlannedStop> stops = new ArrayList<>();
            for (StopSpec s : d.safeStops()) {
                if (s.startMinute() != null && s.endMinute() != null) {
                    stops.add(new PlannedStop(s.poiId(), s.startMinute(), s.endMinute()));
                } else {
                    stops.add(new PlannedStop(s.poiId()));
                }
            }
            days.add(new PlannedDay(
                d.safeDayIndex(),
                stops,
                d.safeMealIds(),
                d.hotelId(),
                d.theme() == null ? "主题游" : d.theme(),
                d.narrative() == null ? "" : d.narrative(),
                d.breakfastId() == null ? "" : d.breakfastId()
            ));
        }
        return new PlannedRoute(days, "golden-eval", "评测路线");
    }
}
