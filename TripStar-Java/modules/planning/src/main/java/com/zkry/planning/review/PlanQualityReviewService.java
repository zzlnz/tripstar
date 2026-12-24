package com.zkry.planning.review;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.prompt.TripstarPrompt;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.RequirementsFormatter;
import com.zkry.planning.support.RouteSummaryFormatter;
import com.zkry.trip.knowledge.TravelKnowledgeHit;
import com.zkry.trip.knowledge.TravelKnowledgeQuery;
import com.zkry.trip.knowledge.TravelKnowledgeRetriever;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 混合独立审核服务：确定性客观基线（距离/时间轴/预算/偏好）+ AI 语义定性微调。
 *
 * <p>AI 只能在有界范围内对客观五维分做体验微调（常规维度默认 [-12, +8]，预算维度 [-5, +4]），
 * 防止大模型凭空猜测预算超支或餐厅绕路；AI 不可用时退化为纯客观基线评分（status=degraded）。
 */
@Service
public class PlanQualityReviewService {

    private static final Logger log = LoggerFactory.getLogger(PlanQualityReviewService.class);

    private static final Duration REVIEW_TIMEOUT = Duration.ofSeconds(35);

    /** 强类型五维反序列化 DTO，避免 Map&lt;String,Integer&gt; 生成空 Schema 导致模型输出 dimensions:{}。 */
    record ReviewDimensions(int feasibility, int reasonableness, int time_fit, int budget_fit, int adaptation) {
        Map<String, Integer> toMap() {
            Map<String, Integer> map = new LinkedHashMap<>();
            map.put("feasibility", feasibility);
            map.put("reasonableness", reasonableness);
            map.put("time_fit", time_fit);
            map.put("budget_fit", budget_fit);
            map.put("adaptation", adaptation);
            return map;
        }
    }

    record ReviewPayload(
        int score,
        ReviewDimensions dimensions,
        List<PlanDefect> issues,
        String verdict,
        String summary,
        List<String> riskNotes
    ) {
        QualityReview toQualityReview() {
            return new QualityReview(
                score,
                dimensions == null ? Map.of() : dimensions.toMap(),
                issues == null ? List.of() : issues,
                verdict,
                summary,
                riskNotes == null ? List.of() : riskNotes,
                "ai"
            );
        }
    }

    private final AiStructuredOutputService structuredOutputService;
    private final PromptResourceService promptResourceService;
    private final ReviewCalibrationConfig calibrationConfig;

    @Autowired(required = false)
    private TravelKnowledgeRetriever travelKnowledgeRetriever;

    public void setTravelKnowledgeRetriever(TravelKnowledgeRetriever travelKnowledgeRetriever) {
        this.travelKnowledgeRetriever = travelKnowledgeRetriever;
    }

    /** 兼容所有单测直接 new 的 2 参数构造器。 */
    public PlanQualityReviewService(
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService
    ) {
        this(structuredOutputService, promptResourceService, ReviewCalibrationConfig.defaults());
    }

    /** Spring 主构造器：支持可选注入校准配置，未配置时自动使用默认参数。 */
    @Autowired
    public PlanQualityReviewService(
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService,
        ObjectProvider<ReviewCalibrationConfig> calibrationConfigProvider
    ) {
        this(
            structuredOutputService,
            promptResourceService,
            calibrationConfigProvider == null ? null : calibrationConfigProvider.getIfAvailable()
        );
    }

    /** 支持显式指定校准配置的构造器（供校准 Runner 与参数寻优使用）。 */
    public PlanQualityReviewService(
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService,
        ReviewCalibrationConfig calibrationConfig
    ) {
        this.structuredOutputService = structuredOutputService;
        this.promptResourceService = promptResourceService;
        this.calibrationConfig = calibrationConfig == null ? ReviewCalibrationConfig.defaults() : calibrationConfig;
    }

    public ReviewCalibrationConfig calibrationConfig() {
        return calibrationConfig;
    }

    public QualityReview review(PlanningContext context, PlannedRoute route, List<PlanDefect> defects) {
        long startedAt = System.currentTimeMillis();
        List<PlanDefect> safeDefects = defects == null ? List.of() : defects;
        ObjectiveReviewBaseline.Result baseline = ObjectiveReviewBaseline.evaluate(context, route, safeDefects);

        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("requirements", RequirementsFormatter.format(context.requirements()));
        variables.put("plan_summary", RouteSummaryFormatter.format(context, route));
        variables.put("defects", formatDefects(safeDefects));
        List<TravelKnowledgeHit> ragHits = retrieveReviewKnowledge(context, route);
        String localTipsBlock = ragHits.isEmpty() || travelKnowledgeRetriever == null
            ? ""
            : travelKnowledgeRetriever.formatForPrompt(ragHits, 420);
        Optional<QualityReview> rawReview = invokeRawReview(
            promptResourceService.load(TripstarPrompt.PLAN_V2_REVIEW_SYSTEM),
            variables,
            localTipsBlock,
            "plan-v2-review"
        );
        if (rawReview.isEmpty()) {
            return appendGroundedRiskNotes(
                degraded(baseline, safeDefects, "AI 审核调用失败或未返回结果", calibrationConfig),
                ragHits
            );
        }
        QualityReview review = appendGroundedRiskNotes(
            fuse(baseline, rawReview.get(), safeDefects, calibrationConfig),
            ragHits
        );
        log.info("[PlanV2][Review] 混合审核完成 score={} (obj={}, aiRaw={}) verdict={} issues={} ragHits={} elapsedMs={}",
            review.score(), baseline.score(), rawReview.get().score(), review.verdict(),
            review.safeIssues().size(), ragHits.size(), System.currentTimeMillis() - startedAt);
        return review;
    }

    /** 供校准评估 Runner 调用：直接传入系统提示词与格式化文本变量，获取原始 AI 审核结果。 */
    Optional<QualityReview> invokeRawReview(
        String baseSystemPrompt,
        Map<String, String> variables,
        String threadId
    ) {
        return invokeRawReview(baseSystemPrompt, variables, "", threadId);
    }

    Optional<QualityReview> invokeRawReview(
        String baseSystemPrompt,
        Map<String, String> variables,
        String localTipsBlock,
        String threadId
    ) {
        String systemPrompt = AiStructuredOutputService.composeStableSystemPrompt(
            baseSystemPrompt,
            structuredOutputService.format(ReviewPayload.class));
        String userPrompt = promptResourceService.render(TripstarPrompt.PLAN_V2_REVIEW_USER, variables);
        if (localTipsBlock != null && !localTipsBlock.isBlank()) {
            userPrompt = userPrompt + "\n\n本地攻略补充参考（仅供风险提示与写入 riskNotes 溯源使用；"
                + "除非行程实际命中闭馆日/预约缺失/场次时段冲突等硬伤，否则不要仅凭补充建议扣分或降级）：\n"
                + localTipsBlock;
        }
        try {
            Optional<ReviewPayload> answer = structuredOutputService.callDirectForObjectFast(
                TripstarAgent.TRIP_QUALITY_REVIEW_V2,
                ReviewPayload.class,
                systemPrompt,
                userPrompt,
                threadId == null || threadId.isBlank() ? "plan-v2-review" : threadId,
                0.2,
                REVIEW_TIMEOUT
            );
            return answer.map(ReviewPayload::toQualityReview);
        } catch (Exception ex) {
            log.warn("[PlanV2][Review] AI 审核调用异常 reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    private List<TravelKnowledgeHit> retrieveReviewKnowledge(PlanningContext context, PlannedRoute route) {
        if (travelKnowledgeRetriever == null || !travelKnowledgeRetriever.isEnabled()
            || context == null || route == null || route.safeDays().isEmpty()) {
            return List.of();
        }
        try {
            Map<String, List<String>> poisByCity = new LinkedHashMap<>();
            for (var day : route.safeDays()) {
                int idx = day.dayIndex();
                String city = (idx >= 0 && idx < context.dayCities().size())
                    ? context.dayCities().get(idx)
                    : (context.requirements() == null ? "" : context.requirements().primaryCity());
                if (city == null || city.isBlank()) {
                    continue;
                }
                List<String> list = poisByCity.computeIfAbsent(city, k -> new ArrayList<>());
                for (var stop : day.safeStops()) {
                    context.catalog().attraction(stop.poiId()).map(p -> p.name()).ifPresent(list::add);
                }
            }
            if (poisByCity.isEmpty()) {
                return List.of();
            }
            var req = context.requirements();
            StringBuilder qText = new StringBuilder();
            if (req != null) {
                if (req.companions() != null && req.companions().type() != null) {
                    qText.append(req.companions().type()).append(' ');
                }
                if (!req.safeNotes().isBlank()) {
                    qText.append(req.safeNotes()).append(' ');
                }
            }
            qText.append("闭馆 预约 灯光秀 时段 避坑 雨天 老人 亲子");

            List<TravelKnowledgeHit> hits = new ArrayList<>();
            int perCityK = poisByCity.size() == 1 ? 5 : 3;
            for (Map.Entry<String, List<String>> entry : poisByCity.entrySet()) {
                hits.addAll(travelKnowledgeRetriever.retrieve(
                    new TravelKnowledgeQuery(
                        entry.getKey(),
                        qText.toString(),
                        entry.getValue(),
                        Set.of("night_show", "booking_rule", "timing_crowd", "crowd_elder_kid", "weather_rain", "food_pitfall"),
                        "",
                        perCityK,
                        420,
                        TravelKnowledgeQuery.DEFAULT_MIN_SCORE_THRESHOLD
                    )
                ));
            }
            return hits.size() <= 5 ? hits : hits.subList(0, 5);
        } catch (Exception ex) {
            log.debug("[PlanV2][Review][RAG] 审核知识检索降级跳过 reason={}", ex.getMessage());
            return List.of();
        }
    }

    private QualityReview appendGroundedRiskNotes(QualityReview review, List<TravelKnowledgeHit> ragHits) {
        if (review == null || ragHits == null || ragHits.isEmpty()) {
            return review;
        }
        List<String> merged = new ArrayList<>(review.safeRiskNotes());
        int added = 0;
        for (TravelKnowledgeHit hit : ragHits) {
            if (added >= 2 || merged.size() >= 5) {
                break;
            }
            // 仅将与已选景点强关联（entityBoost >= 0.45）的高可信避坑/时段贴士作为溯源补充
            if (hit.entityBoost() < 0.45) {
                continue;
            }
            String cited = hit.toCitedLine(92);
            boolean duplicate = merged.stream().anyMatch(existing ->
                existing != null && !hit.relatedPois().isEmpty() && existing.contains(hit.relatedPois().getFirst()));
            if (!duplicate) {
                merged.add(cited);
                added++;
            }
        }
        if (added == 0) {
            return review;
        }
        return new QualityReview(
            review.score(),
            review.safeDimensions(),
            review.safeIssues(),
            review.verdict(),
            review.summary(),
            merged,
            review.status()
        );
    }

    /** 融合「客观基线五维」与「AI 定性评审」：过滤事实幻觉、做有界微调、统一总分与结论。 */
    QualityReview fuse(
        ObjectiveReviewBaseline.Result baseline,
        QualityReview raw,
        List<PlanDefect> deterministicDefects
    ) {
        return fuse(baseline, raw, deterministicDefects, calibrationConfig);
    }

    /** 支持指定校准参数 {@link ReviewCalibrationConfig} 的融合方法（用于参数寻优与 A/B 对比）。 */
    public QualityReview fuse(
        ObjectiveReviewBaseline.Result baseline,
        QualityReview raw,
        List<PlanDefect> deterministicDefects,
        ReviewCalibrationConfig config
    ) {
        ReviewCalibrationConfig cfg = config == null ? ReviewCalibrationConfig.defaults() : config;
        List<PlanDefect> safeDetDefects = deterministicDefects == null ? List.of() : deterministicDefects;
        int rawScore = Math.max(0, Math.min(100, raw.score()));
        Map<String, Integer> aiDimensions = normalizeDimensions(raw.safeDimensions(), rawScore);
        List<PlanDefect> aiIssues = raw.safeIssues().stream()
            .filter(item -> item != null && item.code() != null && !item.code().isBlank())
            .limit(12)
            .map(this::sanitizeDefect)
            .filter(item -> !isFactualHallucination(item, baseline))
            .toList();

        Map<String, Integer> fusedDimensions = new LinkedHashMap<>();
        for (String key : List.of("feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation")) {
            int obj = baseline.dimensions().getOrDefault(key, 85);
            int ai = aiDimensions.getOrDefault(key, obj);
            int maxDeduct = ("budget_fit".equals(key) && baseline.budget().hasTarget())
                ? cfg.budgetAiMaxDeduct()
                : cfg.aiMaxDeduct();
            int maxBoost = ("budget_fit".equals(key) && baseline.budget().hasTarget())
                ? cfg.budgetAiMaxBoost()
                : cfg.aiMaxBoost();
            int delta = Math.max(-maxDeduct, Math.min(maxBoost, ai - obj));
            fusedDimensions.put(key, clamp(obj + delta));
        }

        // AI 发现的、未被确定性校验覆盖的真实高危缺陷，额外扣分，避免高危漏放。
        Set<String> deterministicCodes = safeDetDefects.stream()
            .filter(d -> d != null && d.code() != null)
            .map(d -> d.code().toUpperCase() + ":" + d.dayIndex())
            .collect(Collectors.toSet());
        long extraAiBlocking = aiIssues.stream()
            .filter(PlanDefect::blocking)
            .filter(d -> !deterministicCodes.contains(d.code().toUpperCase() + ":" + d.dayIndex()))
            .count();
        int extraPenalty = (int) Math.min(cfg.maxExtraPenalty(), extraAiBlocking * cfg.extraBlockingPenalty());

        int score = clamp(cfg.weightedScore(fusedDimensions) - extraPenalty);
        boolean hasDetBlocking = safeDetDefects.stream().anyMatch(PlanDefect::blocking);
        boolean hasAiBlocking = aiIssues.stream().anyMatch(PlanDefect::blocking);
        if (hasDetBlocking || hasAiBlocking) {
            score = Math.min(score, cfg.blockingScoreCap());
        }

        String rawVerdict = raw.verdict() == null ? "" : raw.verdict().trim().toLowerCase();
        String verdict;
        if (hasDetBlocking || hasAiBlocking) {
            verdict = (score < 45 || "fail".equals(rawVerdict)) ? "fail" : "needs_repair";
        } else if (score >= cfg.passThreshold()) {
            verdict = "pass";
        } else {
            verdict = "fail".equals(rawVerdict) && score < 50 ? "fail" : "needs_repair";
        }

        String summary = raw.summary() == null ? "" : truncate(raw.summary().trim(), 120);
        List<String> risks = raw.safeRiskNotes().stream().limit(5).toList();
        return new QualityReview(score, fusedDimensions, aiIssues, verdict, summary, risks, "ai");
    }

    /**
     * 拦截与程序已核算事实直接矛盾的 AI 幻觉缺陷：
     * 1) 已核算未超预算（<=105%）却报「预算未核实/超支」高/中危；
     * 2) 全部餐厅实测距锚点 <=2.2km 却报「餐食过远/跨区就餐」。
     */
    private boolean isFactualHallucination(PlanDefect issue, ObjectiveReviewBaseline.Result baseline) {
        if (issue == null || "low".equalsIgnoreCase(issue.severity())) {
            return false;
        }
        String code = issue.code() == null ? "" : issue.code().toUpperCase();
        String text = (issue.detail() == null ? "" : issue.detail())
            + (issue.safeCause());

        if (baseline.budget().hasTarget() && baseline.budget().ratio() <= 1.05) {
            boolean budgetClaim = code.contains("BUDGET")
                || text.contains("预算未")
                || text.contains("未给出预算")
                || text.contains("无法确认是否超支")
                || text.contains("预算超支")
                || text.contains("超出预算");
            if (budgetClaim) {
                log.debug("[PlanV2][Review] 拦截预算幻觉缺陷 code={} actualRatio={}",
                    issue.code(), baseline.budget().ratioPercent());
                return true;
            }
        }
        if (baseline.maxMealKm() > 0 && baseline.maxMealKm() <= 2.2) {
            boolean mealFarClaim = code.contains("MEAL_FAR")
                || code.contains("MEAL_DETOUR")
                || code.contains("DINING_FAR")
                || text.contains("餐食过远")
                || text.contains("跨区就餐")
                || text.contains("餐厅过远");
            if (mealFarClaim) {
                log.debug("[PlanV2][Review] 拦截餐食距离幻觉缺陷 code={} maxMealKm={}",
                    issue.code(), baseline.maxMealKm());
                return true;
            }
        }
        if ((code.contains("OPEN_TIME") || code.contains("CLOSED"))
            && (text.contains("全天开放") || text.contains("24小时"))) {
            log.debug("[PlanV2][Review] 拦截全天开放夜游误报缺陷 code={}", issue.code());
            return true;
        }
        return false;
    }

    /** 三段式字段截断：detail 保留 120 字，cause/impact/advice 各 60 字，避免审核卡过长。 */
    private PlanDefect sanitizeDefect(PlanDefect defect) {
        String severity = defect.severity() == null ? "medium" : defect.severity().trim().toLowerCase();
        if (!List.of("high", "medium", "low").contains(severity)) {
            severity = "medium";
        }
        // 审核提示词约定 day_index 从 1 开始、全程填 0；内部统一转成 0 基，前端只做 +1 展示。
        int dayIndex = defect.dayIndex() <= 0 ? -1 : defect.dayIndex() - 1;
        return new PlanDefect(
            defect.code().trim(),
            severity,
            dayIndex,
            defect.target() == null ? "" : truncate(defect.target().trim(), 40),
            defect.detail() == null ? "" : truncate(defect.detail().trim(), 120),
            truncate(defect.safeCause(), 60),
            truncate(defect.safeImpact(), 60),
            truncate(defect.safeAdvice(), 60)
        );
    }

    /**
     * 固定输出五维评分：模型偶尔沿用旧版 key（节奏/通勤/天气），这里统一别名，
     * 保证前端审核卡与验收报告始终有可行性/合理性/时间匹配/预算匹配/适配性。
     */
    Map<String, Integer> normalizeDimensions(Map<String, Integer> raw, int score) {
        Map<String, Integer> source = raw == null ? Map.of() : raw;
        Map<String, Integer> dimensions = new LinkedHashMap<>();
        dimensions.put("feasibility", pick(source, score, "feasibility", "可行性", "transport", "通勤", "交通"));
        dimensions.put("reasonableness", pick(source, score, "reasonableness", "合理性", "pace", "节奏"));
        dimensions.put("time_fit", pick(source, score, "time_fit", "时间匹配", "weather", "天气"));
        dimensions.put("budget_fit", pick(source, score, "budget_fit", "预算匹配", "budget", "预算"));
        dimensions.put("adaptation", pick(source, score, "adaptation", "适配性", "适配"));
        return dimensions;
    }

    private int pick(Map<String, Integer> source, int fallback, String... keys) {
        for (String key : keys) {
            Integer value = source.get(key);
            if (value != null) {
                return clamp(value);
            }
        }
        return clamp(fallback);
    }

    /** 降级评分：直接采用确定性客观基线五维与加权总分。 */
    private QualityReview degraded(
        ObjectiveReviewBaseline.Result baseline,
        List<PlanDefect> defects,
        String reason,
        ReviewCalibrationConfig config
    ) {
        ReviewCalibrationConfig cfg = config == null ? ReviewCalibrationConfig.defaults() : config;
        boolean hasHigh = defects.stream().anyMatch(PlanDefect::blocking);
        int score = hasHigh ? Math.min(baseline.score(), cfg.blockingScoreCap()) : baseline.score();
        String verdict = (hasHigh || score < cfg.passThreshold()) ? "needs_repair" : "pass";
        return new QualityReview(
            score,
            baseline.dimensions(),
            List.copyOf(defects),
            verdict,
            reason + "，已按客观指标给出五维评分。",
            List.of("本次未完成 AI 语义复核，建议出行前人工确认"),
            "degraded"
        );
    }

    private String formatDefects(List<PlanDefect> defects) {
        if (defects == null || defects.isEmpty()) {
            return "（无）";
        }
        List<String> lines = new ArrayList<>();
        for (PlanDefect defect : defects) {
            lines.add("- [" + defect.severity() + "] " + defect.code()
                + " Day " + (defect.dayIndex() < 0 ? "-" : defect.dayIndex() + 1)
                + (defect.target() == null || defect.target().isBlank() ? "" : " " + defect.target())
                + "：" + defect.detail());
        }
        return String.join("\n", lines);
    }

    private int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }

    private String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
