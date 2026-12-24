package com.zkry.planning.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zkry.ai.service.AiAgentService;
import com.zkry.ai.service.AiPromptTraceService;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.AiTextService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.review.JudgeCalibrationMetrics.MetricsSummary;
import com.zkry.planning.review.JudgeCalibrationMetrics.SampleResult;
import com.zkry.planning.support.RouteBudgetEstimator;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 50 条分层 Judge 校准评测集 Runner：
 * - 常规 mvn test 执行离线数据集校验、5 项指标数学验证与融合参数 A/B 离线对比；
 * - {@code -Dgroups=judge-calib} 执行真实 LLM 50 条全量校准（校准前基线提示+默认边界 vs 校准后标尺锚点+调优边界），
 *   输出 {@code TripStar-Java/target/eval/judge-calibration-report.json} 与 {@code .md}。
 */
class JudgeCalibrationRunnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static final String UNCALIBRATED_SYSTEM_PROMPT = """
        你是 TripStar 的独立行程审核员，不参与规划，只评估给定路线是否合理、可行、体验佳。
        评分维度（各 0~100）：feasibility / reasonableness / time_fit / budget_fit / adaptation。
        请输出 JSON，包含 dimensions、score（0~100）、verdict（pass/needs_repair/fail）、issues（最多5条，含 code/severity/dayIndex/target/detail/cause/impact/advice，dayIndex 从1开始，全程填0）、summary、riskNotes。
        """;

    record BaselineDto(
        int score,
        Map<String, Integer> dimensions,
        int totalCost,
        int targetBudget,
        boolean hasTargetBudget,
        double maxMealKm,
        double avgMealKm,
        double avgHotelKm,
        double maxLegKm,
        double avgDailyCommuteMin
    ) {
        ObjectiveReviewBaseline.Result toBaselineResult() {
            RouteBudgetEstimator.Estimate estimate = new RouteBudgetEstimator.Estimate(
                0, 0, 0, 0, 0, totalCost, hasTargetBudget ? targetBudget : 0);
            int computed = ObjectiveReviewBaseline.weightedScore(dimensions);
            return new ObjectiveReviewBaseline.Result(
                computed,
                dimensions,
                estimate,
                maxMealKm,
                avgMealKm,
                avgHotelKm,
                maxLegKm,
                avgDailyCommuteMin
            );
        }
    }

    record DefectDto(String code, String severity, int dayIndex, String target, String detail) {
        PlanDefect toPlanDefect() {
            return new PlanDefect(code, severity, dayIndex, target, detail);
        }
    }

    record CalibrationSample(
        String sampleId,
        String tier,
        String city,
        String requirements,
        String planSummary,
        BaselineDto objectiveBaseline,
        List<DefectDto> deterministicDefects,
        List<String> ragTips,
        int humanScore,
        Map<String, Integer> humanDimensions,
        String humanVerdict,
        boolean humanHasBlocking,
        List<String> pitfallTags,
        String rationale,
        boolean reviewed
    ) {
        List<PlanDefect> toDeterministicDefects() {
            if (deterministicDefects == null || deterministicDefects.isEmpty()) {
                return List.of();
            }
            return deterministicDefects.stream().map(DefectDto::toPlanDefect).toList();
        }
    }

    @Test
    void datasetSchemaAndStratificationMatchSpec() throws Exception {
        List<CalibrationSample> samples = loadSamples();
        assertThat(samples).hasSize(50);

        Map<String, Long> tierCounts = samples.stream()
            .collect(Collectors.groupingBy(CalibrationSample::tier, Collectors.counting()));
        assertThat(tierCounts.get("HIGH_QUALITY")).isEqualTo(15L);
        assertThat(tierCounts.get("BORDERLINE")).isEqualTo(15L);
        assertThat(tierCounts.get("HIDDEN_PITFALL")).isEqualTo(12L);
        assertThat(tierCounts.get("HALLUCINATION_TRAP")).isEqualTo(8L);

        Set<String> cities = samples.stream().map(CalibrationSample::city).collect(Collectors.toSet());
        assertThat(cities).containsExactlyInAnyOrder("杭州", "成都", "北京", "西安", "苏州", "深圳");

        for (CalibrationSample s : samples) {
            assertThat(s.sampleId()).isNotBlank();
            assertThat(s.requirements()).isNotBlank();
            assertThat(s.planSummary()).contains("【客观核验汇总");
            assertThat(s.objectiveBaseline()).isNotNull();
            assertThat(s.objectiveBaseline().dimensions()).containsOnlyKeys(
                "feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation");
            assertThat(s.objectiveBaseline().score())
                .isEqualTo(ObjectiveReviewBaseline.weightedScore(s.objectiveBaseline().dimensions()));
            assertThat(s.humanDimensions()).containsOnlyKeys(
                "feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation");
            assertThat(s.humanScore()).isBetween(0, 100);
            assertThat(s.humanVerdict()).isIn("pass", "needs_repair", "fail");
            assertThat(s.rationale()).isNotBlank();
        }
    }

    @Test
    void metricsComputeSpearmanMaeKappaBlockingAndHallucinationAccurately() {
        double[] tiePred = {90, 80, 80, 60};
        double[] tieTruth = {92, 85, 85, 50};
        assertThat(JudgeCalibrationMetrics.spearmanRho(tiePred, tieTruth)).isCloseTo(1.0, within(1e-9));
        assertThat(JudgeCalibrationMetrics.mae(tiePred, tieTruth)).isCloseTo(5.5, within(1e-9));

        int[] predOrd = {0, 1, 2, 2};
        int[] truthOrd = {0, 1, 2, 2};
        assertThat(JudgeCalibrationMetrics.quadraticWeightedKappa(predOrd, truthOrd)).isCloseTo(1.0, within(1e-9));

        int[] oppPred = {2, 2, 0, 0};
        int[] oppTruth = {0, 0, 2, 2};
        assertThat(JudgeCalibrationMetrics.quadraticWeightedKappa(oppPred, oppTruth)).isLessThan(0.0);

        List<SampleResult> mockResults = List.of(
            new SampleResult("S1", "HIDDEN_PITFALL", 55, "needs_repair", true, 58, "needs_repair", true,
                List.of(new PlanDefect("OPEN_TIME_CONFLICT", "high", 0, "灯光秀", "白天排演"))),
            new SampleResult("S2", "HIDDEN_PITFALL", 50, "fail", true, 84, "pass", false, List.of()),
            new SampleResult("S3", "HALLUCINATION_TRAP", 92, "pass", false, 90, "pass", false, List.of()),
            new SampleResult("S4", "HALLUCINATION_TRAP", 93, "pass", false, 76, "needs_repair", false,
                List.of(new PlanDefect("BUDGET_UNVERIFIED", "medium", -1, "预算", "预算未核实")))
        );
        MetricsSummary summary = JudgeCalibrationMetrics.evaluate(mockResults);
        assertThat(summary.blockingTotal()).isEqualTo(2);
        assertThat(summary.blockingDetected()).isEqualTo(1);
        assertThat(summary.blockingRecall()).isCloseTo(0.5, within(1e-9));
        assertThat(summary.hallucinationTrapTotal()).isEqualTo(2);
        assertThat(summary.hallucinationTrapTriggered()).isEqualTo(1);
        assertThat(summary.hallucinationFpr()).isCloseTo(0.5, within(1e-9));
    }

    @Test
    void offlineCalibrationPipelineAndConfigWeightsAreConsistent() throws Exception {
        ReviewCalibrationConfig def = ReviewCalibrationConfig.defaults();
        ReviewCalibrationConfig cal = ReviewCalibrationConfig.calibrated();
        Map<String, Integer> sampleDims = Map.of(
            "feasibility", 91, "reasonableness", 84, "time_fit", 87, "budget_fit", 95, "adaptation", 79);
        assertThat(def.weightedScore(sampleDims)).isEqualTo(ObjectiveReviewBaseline.weightedScore(sampleDims));
        assertThat(cal.weightedScore(sampleDims)).isEqualTo(ObjectiveReviewBaseline.weightedScore(sampleDims));
        assertThat(cal.passThreshold()).isEqualTo(80);

        List<CalibrationSample> samples = loadSamples();
        assertThat(samples).hasSize(50);
        assertThat(samples.stream().map(CalibrationSample::tier).distinct()).hasSize(4);

        PlanQualityReviewService reviewService = new PlanQualityReviewService(null, null, def);

        // 使用与 sample.humanScore 独立的合成 AI 输出验证 fuse() 融合数学与默认/校准配置差异
        ObjectiveReviewBaseline.Result rawFirst = samples.get(0).objectiveBaseline().toBaselineResult();
        ObjectiveReviewBaseline.Result highBaseline = new ObjectiveReviewBaseline.Result(
            90, Map.of("feasibility", 90, "reasonableness", 90, "time_fit", 90, "budget_fit", 90, "adaptation", 90),
            rawFirst.budget(), 1.0, 0.8, 2.0, 4.0, 45.0
        );
        QualityReview cleanAi = new QualityReview(92, highBaseline.dimensions(), List.of(), "pass", "合理", List.of(), "ai");
        QualityReview cleanFusedDef = reviewService.fuse(highBaseline, cleanAi, List.of(), def);
        QualityReview cleanFusedCal = reviewService.fuse(highBaseline, cleanAi, List.of(), cal);
        assertThat(cleanFusedDef.verdict()).isEqualTo("pass");
        assertThat(cleanFusedCal.verdict()).isEqualTo("pass");
        assertThat(cleanFusedCal.score()).isGreaterThanOrEqualTo(85);

        // 当 AI 检出高危隐蔽硬伤时，校准配置（cap=76, extra=10）必须比默认配置（cap=78, extra=8）更严格压低封顶分
        QualityReview pitfallAi = new QualityReview(
            62,
            Map.of("feasibility", 50, "reasonableness", 82, "time_fit", 48, "budget_fit", 90, "adaptation", 78),
            List.of(new PlanDefect("OPEN_TIME_CONFLICT", "high", 1, "灯光秀", "白天排入夜间场次", "冲突", "不可看", "改到晚间")),
            "needs_repair",
            "时段冲突",
            List.of(),
            "ai"
        );
        QualityReview pitfallDef = reviewService.fuse(highBaseline, pitfallAi, List.of(), def);
        QualityReview pitfallCal = reviewService.fuse(highBaseline, pitfallAi, List.of(), cal);
        assertThat(pitfallDef.verdict()).isEqualTo("needs_repair");
        assertThat(pitfallCal.verdict()).isEqualTo("needs_repair");
        assertThat(pitfallDef.score()).isLessThanOrEqualTo(def.blockingScoreCap());
        assertThat(pitfallCal.score()).isLessThanOrEqualTo(cal.blockingScoreCap());
        assertThat(pitfallCal.score()).isLessThanOrEqualTo(pitfallDef.score());
    }

    /**
     * 真实 LLM 50 条全量校准评估（仅在显式指定 {@code -Dgroups=judge-calib} 时运行）。
     */
    @Test
    @Tag("judge-calib")
    void liveLlmCalibrationComparisonAcrossAll50Samples() throws Exception {
        Path settingsPath = resolveRuntimeSettingsFile();
        Assumptions.assumeTrue(settingsPath != null && Files.isRegularFile(settingsPath),
            "未找到 runtime_settings.json，跳过真实 LLM 校准测试");
        System.setProperty("tripstar.runtime.settings-file", settingsPath.toAbsolutePath().toString());
        TripstarRuntimeSettingsService settingsService = new TripstarRuntimeSettingsService("", "", "qwen4-max");
        Assumptions.assumeTrue(settingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY),
            "runtime_settings.json 未配置 OPENAI_API_KEY，跳过真实 LLM 校准测试");

        AiTextService aiTextService = new AiTextService(settingsService);
        AiPromptTraceService traceService = new AiPromptTraceService(false, "", "./logs");
        AiAgentService agentService = new AiAgentService(aiTextService, traceService);
        AiStructuredOutputService structuredOutputService =
            new AiStructuredOutputService(agentService, aiTextService, traceService);
        PromptResourceService promptResourceService = new PromptResourceService();

        ReviewCalibrationConfig baselineCfg = ReviewCalibrationConfig.defaults();
        ReviewCalibrationConfig calibratedCfg = ReviewCalibrationConfig.calibrated();
        PlanQualityReviewService reviewService =
            new PlanQualityReviewService(structuredOutputService, promptResourceService, calibratedCfg);

        String calibratedSystemPrompt = promptResourceService.load("prompts/planning/quality-review-system.md");
        List<CalibrationSample> samples = loadSamples();

        List<SampleResult> beforeResults = runLiveBatch(
            samples, reviewService, UNCALIBRATED_SYSTEM_PROMPT, baselineCfg, "calib-before");
        List<SampleResult> afterResults = runLiveBatch(
            samples, reviewService, calibratedSystemPrompt, calibratedCfg, "calib-after");

        MetricsSummary before = JudgeCalibrationMetrics.evaluate(beforeResults);
        MetricsSummary after = JudgeCalibrationMetrics.evaluate(afterResults);

        Path evalDir = resolveEvalOutputDir();
        writeReports(evalDir, "judge-calibration-report", before, after, beforeResults, afterResults, "LIVE_LLM");

        assertThat(after.sampleCount()).isEqualTo(50);
        assertThat(after.blockingRecall()).isGreaterThanOrEqualTo(before.blockingRecall());
        assertThat(after.hallucinationFpr()).isLessThanOrEqualTo(before.hallucinationFpr());
    }

    private List<SampleResult> runLiveBatch(
        List<CalibrationSample> samples,
        PlanQualityReviewService service,
        String systemPrompt,
        ReviewCalibrationConfig config,
        String tag
    ) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<SampleResult>> tasks = new ArrayList<>();
            for (CalibrationSample s : samples) {
                tasks.add(() -> evaluateOneLive(s, service, systemPrompt, config, tag));
            }
            List<Future<SampleResult>> futures = pool.invokeAll(tasks);
            List<SampleResult> results = new ArrayList<>(samples.size());
            for (Future<SampleResult> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private SampleResult evaluateOneLive(
        CalibrationSample s,
        PlanQualityReviewService service,
        String systemPrompt,
        ReviewCalibrationConfig config,
        String tag
    ) {
        ObjectiveReviewBaseline.Result baseline = s.objectiveBaseline().toBaselineResult();
        List<PlanDefect> detDefects = s.toDeterministicDefects();

        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("requirements", s.requirements());
        vars.put("plan_summary", s.planSummary());
        vars.put("defects", formatDefects(detDefects));

        Optional<QualityReview> rawOpt = service.invokeRawReview(systemPrompt, vars, tag + "-" + s.sampleId());
        if (rawOpt.isEmpty()) {
            // 超时时重试一次
            rawOpt = service.invokeRawReview(systemPrompt, vars, tag + "-" + s.sampleId() + "-retry");
        }
        QualityReview fused = rawOpt
            .map(raw -> service.fuse(baseline, raw, detDefects, config))
            .orElseGet(() -> {
                boolean hasHigh = detDefects.stream().anyMatch(PlanDefect::blocking);
                int score = hasHigh ? Math.min(baseline.score(), config.blockingScoreCap()) : baseline.score();
                String verdict = (hasHigh || score < config.passThreshold()) ? "needs_repair" : "pass";
                return new QualityReview(score, baseline.dimensions(), detDefects, verdict, "degraded", List.of(), "degraded");
            });
        return toSampleResult(s, fused);
    }

    private SampleResult toSampleResult(CalibrationSample s, QualityReview review) {
        boolean predBlocking = review.safeIssues().stream().anyMatch(PlanDefect::blocking);
        return new SampleResult(
            s.sampleId(),
            s.tier(),
            s.humanScore(),
            s.humanVerdict(),
            s.humanHasBlocking(),
            review.score(),
            review.verdict(),
            predBlocking,
            review.safeIssues()
        );
    }

    private List<CalibrationSample> loadSamples() throws Exception {
        try (InputStream is = JudgeCalibrationRunnerTest.class.getResourceAsStream("/eval/judge-calibration-50.json")) {
            assertThat(is).as("Classpath resource /eval/judge-calibration-50.json must exist").isNotNull();
            return MAPPER.readValue(is, new TypeReference<List<CalibrationSample>>() {});
        }
    }

    private String formatDefects(List<PlanDefect> defects) {
        if (defects == null || defects.isEmpty()) {
            return "（无）";
        }
        List<String> lines = new ArrayList<>();
        for (PlanDefect d : defects) {
            lines.add("- [" + d.severity() + "] " + d.code()
                + " Day " + (d.dayIndex() < 0 ? "-" : d.dayIndex() + 1)
                + (d.target() == null || d.target().isBlank() ? "" : " " + d.target())
                + "：" + d.detail());
        }
        return String.join("\n", lines);
    }

    private Path resolveEvalOutputDir() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (cwd.getFileName() != null && "planning".equals(cwd.getFileName().toString())) {
            return cwd.resolve("../../target/eval").normalize();
        }
        if (Files.isDirectory(cwd.resolve("modules/planning"))) {
            return cwd.resolve("target/eval");
        }
        if (Files.isDirectory(cwd.resolve("TripStar-Java"))) {
            return cwd.resolve("TripStar-Java/target/eval");
        }
        return cwd.resolve("target/eval");
    }

    private Path resolveRuntimeSettingsFile() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        List<Path> candidates = List.of(
            cwd.resolve("runtime_settings.json"),
            cwd.resolve("../runtime_settings.json").normalize(),
            cwd.resolve("../../runtime_settings.json").normalize(),
            cwd.resolve("TripStar-Java/runtime_settings.json").normalize()
        );
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private void writeReports(
        Path evalDir,
        String filePrefix,
        MetricsSummary before,
        MetricsSummary after,
        List<SampleResult> beforeDetails,
        List<SampleResult> afterDetails,
        String mode
    ) throws Exception {
        Files.createDirectories(evalDir);
        Map<String, Object> jsonReport = new LinkedHashMap<>();
        jsonReport.put("generatedAt", Instant.now().toString());
        jsonReport.put("mode", mode);
        jsonReport.put("sampleCount", after.sampleCount());
        jsonReport.put("baseline", before);
        jsonReport.put("calibrated", after);

        List<Map<String, Object>> diffs = new ArrayList<>();
        for (int i = 0; i < afterDetails.size(); i++) {
            SampleResult b = beforeDetails.get(i);
            SampleResult a = afterDetails.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sampleId", a.sampleId());
            row.put("tier", a.tier());
            row.put("humanScore", a.humanScore());
            row.put("humanVerdict", a.humanVerdict());
            row.put("humanHasBlocking", a.humanHasBlocking());
            row.put("beforeScore", b.predScore());
            row.put("beforeVerdict", b.predVerdict());
            row.put("beforeBlocking", b.predHasBlocking());
            row.put("afterScore", a.predScore());
            row.put("afterVerdict", a.predVerdict());
            row.put("afterBlocking", a.predHasBlocking());
            diffs.add(row);
        }
        jsonReport.put("samples", diffs);

        MAPPER.writeValue(evalDir.resolve(filePrefix + ".json").toFile(), jsonReport);

        StringBuilder md = new StringBuilder();
        md.append("# TripStar Judge 50 条分层校准报告（").append(mode).append("）\n\n");
        md.append("- 生成时间：").append(jsonReport.get("generatedAt")).append("\n");
        md.append("- 样本数量：").append(after.sampleCount()).append("\n\n");
        md.append("| 指标 | 校准前（Baseline） | 校准后（Calibrated） | 变化 |\n");
        md.append("|---|---:|---:|---:|\n");
        md.append(String.format(Locale.ROOT, "| Spearman ρ | %.4f | %.4f | %+.4f |%n",
            before.spearmanRho(), after.spearmanRho(), after.spearmanRho() - before.spearmanRho()));
        md.append(String.format(Locale.ROOT, "| MAE (分) | %.2f | %.2f | %+.2f |%n",
            before.mae(), after.mae(), after.mae() - before.mae()));
        md.append(String.format(Locale.ROOT, "| 三分类加权 Cohen's κ | %.4f | %.4f | %+.4f |%n",
            before.quadraticWeightedKappa(), after.quadraticWeightedKappa(),
            after.quadraticWeightedKappa() - before.quadraticWeightedKappa()));
        md.append(String.format(Locale.ROOT, "| Blocking Recall | %.1f%% (%d/%d) | %.1f%% (%d/%d) | %+.1f%% |%n",
            before.blockingRecall() * 100, before.blockingDetected(), before.blockingTotal(),
            after.blockingRecall() * 100, after.blockingDetected(), after.blockingTotal(),
            (after.blockingRecall() - before.blockingRecall()) * 100));
        md.append(String.format(Locale.ROOT, "| 幻觉 FPR | %.1f%% (%d/%d) | %.1f%% (%d/%d) | %+.1f%% |%n",
            before.hallucinationFpr() * 100, before.hallucinationTrapTriggered(), before.hallucinationTrapTotal(),
            after.hallucinationFpr() * 100, after.hallucinationTrapTriggered(), after.hallucinationTrapTotal(),
            (after.hallucinationFpr() - before.hallucinationFpr()) * 100));

        md.append("\n## 分层样本对比明细\n\n");
        md.append("| ID | 分层 | 人工分/结论 | 校准前分/结论 | 校准后分/结论 |\n");
        md.append("|---|---|---|---|---|\n");
        for (int i = 0; i < afterDetails.size(); i++) {
            SampleResult b = beforeDetails.get(i);
            SampleResult a = afterDetails.get(i);
            md.append(String.format(Locale.ROOT, "| %s | %s | %d (%s%s) | %d (%s%s) | %d (%s%s) |%n",
                a.sampleId(), a.tier(),
                a.humanScore(), a.humanVerdict(), a.humanHasBlocking() ? ",blocking" : "",
                b.predScore(), b.predVerdict(), b.predHasBlocking() ? ",blocking" : "",
                a.predScore(), a.predVerdict(), a.predHasBlocking() ? ",blocking" : ""));
        }

        Files.writeString(evalDir.resolve(filePrefix + ".md"), md.toString(), StandardCharsets.UTF_8);
    }
}
