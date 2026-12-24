package com.zkry.planning.planning;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.prompt.TripstarPrompt;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.domain.SkeletonChoiceAnswer;
import com.zkry.planning.domain.SkeletonDayChoice;
import com.zkry.planning.support.RequirementsFormatter;
import com.zkry.planning.support.SeasonalPoiFilter;
import com.zkry.trip.knowledge.TravelKnowledgeHit;
import com.zkry.trip.knowledge.TravelKnowledgeQuery;
import com.zkry.trip.knowledge.TravelKnowledgeRetriever;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 默认策略（hybrid）：算法先定结构，AI 只在每日短名单内选点与主题，算法评分择优。
 *
 * <p>AI 输出非法 ID、数量越界、漏选必去或调用失败时，一律回退算法贪心路线，绝不产出不可用结果。
 */
@Component
public class HybridRoutePlanningStrategy implements PlanningStrategy {

    private static final Logger log = LoggerFactory.getLogger(HybridRoutePlanningStrategy.class);
    private static final Duration AI_TIMEOUT = Duration.ofSeconds(60);
    private static final int THEME_MAX_LENGTH = 10;
    /** 语义策展容忍度：AI 路线满足硬约束且距贪心路线在 3 分内时，保留 AI 的主题与多样性编排。 */
    private static final int AI_CURATION_MARGIN = 3;

    private final RouteSkeletonBuilder skeletonBuilder;
    private final RouteQualityScorer scorer;
    private final AiStructuredOutputService structuredOutputService;
    private final PromptResourceService promptResourceService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TravelKnowledgeRetriever travelKnowledgeRetriever;

    public void setTravelKnowledgeRetriever(TravelKnowledgeRetriever travelKnowledgeRetriever) {
        this.travelKnowledgeRetriever = travelKnowledgeRetriever;
    }

    public HybridRoutePlanningStrategy(
        RouteSkeletonBuilder skeletonBuilder,
        RouteQualityScorer scorer,
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService
    ) {
        this.skeletonBuilder = skeletonBuilder;
        this.scorer = scorer;
        this.structuredOutputService = structuredOutputService;
        this.promptResourceService = promptResourceService;
    }

    @Override
    public String id() {
        return "hybrid";
    }

    @Override
    public PlannedRoute plan(PlanningContext context) {
        long startedAt = System.currentTimeMillis();
        RouteSkeleton skeleton = skeletonBuilder.build(context);
        PlannedRoute greedy = skeletonBuilder.greedyRoute(skeleton);
        Optional<SkeletonChoiceAnswer> answer = callAiSelection(context, skeleton);
        if (answer.isEmpty()) {
            log.warn("[PlanV2][Hybrid] AI 选择不可用，使用算法贪心路线 days={} skeletonScore={} elapsedMs={}",
                greedy.safeDays().size(), skeleton.deterministicScore(), System.currentTimeMillis() - startedAt);
            return greedy;
        }
        PlannedRoute aiRoute = buildAiRoute(skeleton, answer.get());
        if (aiRoute.safeDays().stream().allMatch(day -> day.safeStops().isEmpty())) {
            log.warn("[PlanV2][Hybrid] AI 选择全部非法，回退算法贪心路线");
            return greedy;
        }
        RouteScore aiScore = scorer.score(context, aiRoute);
        RouteScore greedyScore = scorer.score(context, greedy);
        boolean acceptAi = aiScore.hardValid() && aiScore.total() >= greedyScore.total() - AI_CURATION_MARGIN;
        PlannedRoute result = acceptAi ? aiRoute : greedy;
        log.info("[PlanV2][Hybrid] 择优完成 acceptAi={} aiScore={} greedyScore={} strategy={} skeletonScore={} elapsedMs={}",
            acceptAi, aiScore.total(), greedyScore.total(), result.strategyId(),
            skeleton.deterministicScore(), System.currentTimeMillis() - startedAt);
        return result;
    }

    /**
     * 简单受限选点走 Flash（qwen3.8-flash），复杂行程（多城 / >=4天 / 必去>3 / 含自定义业态约束）保留主模型（qwen4-max）。
     */
    boolean shouldUseFastModel(PlanningContext context) {
        if (context == null || context.requirements() == null) {
            return false;
        }
        var req = context.requirements();
        int cityCount = (int) req.safeCities().stream()
            .filter(c -> c != null && c.city() != null && !c.city().isBlank())
            .map(c -> c.city().trim())
            .distinct()
            .count();
        boolean hasCustomActivities = !req.safeConstraints().safeCustomActivities().isEmpty();
        return cityCount <= 1
            && req.totalDays() <= 3
            && req.safeMustSee().size() <= 3
            && !hasCustomActivities;
    }

    private Optional<SkeletonChoiceAnswer> callAiSelection(PlanningContext context, RouteSkeleton skeleton) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("requirements", RequirementsFormatter.format(context.requirements()));
        variables.put("skeleton", renderSkeleton(context, skeleton));
        String baseSystem = promptResourceService.load(TripstarPrompt.PLAN_V2_SKELETON_SYSTEM);
        String systemPrompt = AiStructuredOutputService.composeStableSystemPrompt(
            baseSystem, structuredOutputService.format(SkeletonChoiceAnswer.class));
        String userPrompt = promptResourceService.render(TripstarPrompt.PLAN_V2_SKELETON_USER, variables);
        String localTipsBlock = buildLocalTipsBlock(context, skeleton);
        if (!localTipsBlock.isBlank()) {
            userPrompt = userPrompt + "\n\n本地玩法与避坑参考（仅用于排布时段、组合顺序与避坑，严禁编造短名单之外的景点 ID 或价格）：\n"
                + localTipsBlock;
        }
        boolean useFast = shouldUseFastModel(context) && structuredOutputService.isSmartRoutingEnabled();
        try {
            Optional<SkeletonChoiceAnswer> answer = useFast
                ? structuredOutputService.callDirectForObjectFast(
                    TripstarAgent.TRIP_ROUTE_PLANNER_V2, SkeletonChoiceAnswer.class,
                    systemPrompt, userPrompt, "plan-v2-skeleton", 0.4, AI_TIMEOUT)
                : structuredOutputService.callDirectForObject(
                    TripstarAgent.TRIP_ROUTE_PLANNER_V2, SkeletonChoiceAnswer.class,
                    systemPrompt, userPrompt, "plan-v2-skeleton", 0.4, AI_TIMEOUT);
            if (answer.isPresent()) {
                return answer;
            }
            // 首次可能因输出格式漂移被截断：用最小示例前置到稳定 System Prompt 再试一次。
            log.warn("[PlanV2][Hybrid] 首次骨架选择解析失败，使用紧凑格式重试");
            String compactFormat = "{\"days\":[{\"day_index\":0,\"attraction_ids\":[\"A1\",\"A2\"],"
                + "\"theme\":\"当天主题\"}],\"strategy_note\":\"一句话\"}";
            String retrySystem = AiStructuredOutputService.composeStableSystemPrompt(baseSystem, compactFormat);
            return useFast
                ? structuredOutputService.callDirectForObjectFast(
                    TripstarAgent.TRIP_ROUTE_PLANNER_V2, SkeletonChoiceAnswer.class,
                    retrySystem, userPrompt, "plan-v2-skeleton-retry", 0.2, Duration.ofSeconds(40))
                : structuredOutputService.callDirectForObject(
                    TripstarAgent.TRIP_ROUTE_PLANNER_V2, SkeletonChoiceAnswer.class,
                    retrySystem, userPrompt, "plan-v2-skeleton-retry", 0.2, Duration.ofSeconds(40));
        } catch (Exception ex) {
            log.warn("[PlanV2][Hybrid] AI 选择调用失败，回退算法贪心路线 reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    private String buildLocalTipsBlock(PlanningContext context, RouteSkeleton skeleton) {
        if (travelKnowledgeRetriever == null || !travelKnowledgeRetriever.isEnabled()
            || context == null || skeleton == null || skeleton.safeDays().isEmpty()) {
            return "";
        }
        try {
            List<String> cities = skeleton.safeDays().stream()
                .map(DaySkeleton::city)
                .filter(c -> c != null && !c.isBlank())
                .distinct()
                .toList();
            if (cities.isEmpty()) {
                return "";
            }
            var req = context.requirements();
            StringBuilder queryBuilder = new StringBuilder();
            if (req != null) {
                if (req.companions() != null && req.companions().type() != null && !req.companions().type().isBlank()) {
                    queryBuilder.append(req.companions().type()).append(' ');
                }
                if (req.preferences() != null && !req.preferences().isEmpty()) {
                    queryBuilder.append(String.join(" ", req.preferences())).append(' ');
                }
                if (!req.safeNotes().isBlank()) {
                    queryBuilder.append(req.safeNotes()).append(' ');
                }
                if (!req.safeMustSee().isEmpty()) {
                    queryBuilder.append(String.join(" ", req.safeMustSee())).append(' ');
                }
            }
            // 提取骨架短名单中的前 12 个真实景点名作为实体锚点
            List<String> poiNames = new ArrayList<>();
            for (DaySkeleton day : skeleton.safeDays()) {
                for (String id : day.safeShortlist()) {
                    context.catalog().attraction(id).map(MapPoi::name).ifPresent(poiNames::add);
                    if (poiNames.size() >= 12) {
                        break;
                    }
                }
                if (poiNames.size() >= 12) {
                    break;
                }
            }
            String season = inferSeasonFromDate(req == null ? "" : req.safeStartDate());
            List<TravelKnowledgeHit> collected = new ArrayList<>();
            int perCityK = cities.size() == 1 ? 4 : 2;
            for (String city : cities) {
                List<TravelKnowledgeHit> hits = travelKnowledgeRetriever.retrieve(
                    new TravelKnowledgeQuery(
                        city, queryBuilder.toString(), poiNames, Set.of(), season,
                        perCityK, 360, TravelKnowledgeQuery.DEFAULT_MIN_SCORE_THRESHOLD
                    )
                );
                collected.addAll(hits);
            }
            if (collected.isEmpty()) {
                return "";
            }
            if (collected.size() > 4) {
                collected = collected.subList(0, 4);
            }
            return travelKnowledgeRetriever.formatForPrompt(collected, 360);
        } catch (Exception ex) {
            log.debug("[PlanV2][Hybrid][RAG] 本地玩法检索降级跳过 reason={}", ex.getMessage());
            return "";
        }
    }

    private static String inferSeasonFromDate(String startDate) {
        if (startDate == null || startDate.length() < 7) {
            return "all";
        }
        try {
            int month = Integer.parseInt(startDate.substring(5, 7));
            if (month >= 3 && month <= 5) {
                return "spring";
            }
            if (month >= 6 && month <= 8) {
                return "summer";
            }
            if (month >= 9 && month <= 11) {
                return "autumn";
            }
            return "winter";
        } catch (Exception ignored) {
            return "all";
        }
    }

    /** 逐天校验：只保留短名单内、未重复的 ID；必去必须补齐；数量收敛到 min~max。 */
    PlannedRoute buildAiRoute(RouteSkeleton skeleton, SkeletonChoiceAnswer answer) {
        Map<Integer, SkeletonDayChoice> choices = new LinkedHashMap<>();
        int totalDays = skeleton.safeDays().size();
        for (SkeletonDayChoice choice : answer.safeDays()) {
            if (choice == null || choice.day_index() == null) {
                continue;
            }
            int index = choice.day_index();
            // 模型可能返回 1 基序号：总天数范围内且越界时归一化为 0 基。
            if (index >= totalDays && index - 1 < totalDays) {
                index -= 1;
            }
            if (index >= 0 && index < totalDays) {
                choices.putIfAbsent(index, choice);
            }
        }
        Set<String> used = new HashSet<>();
        List<PlannedDay> days = new ArrayList<>();
        for (DaySkeleton day : skeleton.safeDays()) {
            List<String> chosen = sanitize(day, choices.get(day.dayIndex()), used);
            used.addAll(chosen);
            List<PlannedStop> stops = chosen.stream().map(PlannedStop::new).toList();
            SkeletonDayChoice choice = choices.get(day.dayIndex());
            String theme = choice == null || choice.theme() == null || choice.theme().isBlank()
                ? day.safeThemeHint()
                : truncate(choice.theme().trim());
            days.add(new PlannedDay(day.dayIndex(), stops, day.safeMealPoiIds(), day.hotelId(), theme));
        }
        return new PlannedRoute(List.copyOf(days), "hybrid-ai");
    }

    private List<String> sanitize(DaySkeleton day, SkeletonDayChoice choice, Set<String> used) {
        List<String> shortlist = day.safeShortlist();
        List<String> chosen = new ArrayList<>();
        if (choice != null) {
            for (String id : choice.safeAttractionIds()) {
                if (id == null || !shortlist.contains(id) || used.contains(id) || chosen.contains(id)) {
                    continue;
                }
                chosen.add(id);
            }
        }
        for (String locked : day.safeLocked()) {
            if (!chosen.contains(locked) && !used.contains(locked)) {
                chosen.add(locked);
            }
        }
        if (chosen.size() > day.maxStops()) {
            List<String> lockedFirst = new ArrayList<>(day.safeLocked());
            chosen.stream().filter(id -> !lockedFirst.contains(id)).forEach(lockedFirst::add);
            chosen = new ArrayList<>(lockedFirst.subList(0, day.maxStops()));
        }
        for (String id : shortlist) {
            if (chosen.size() >= day.minStops()) {
                break;
            }
            if (!chosen.contains(id) && !used.contains(id)) {
                chosen.add(id);
            }
        }
        return chosen;
    }

    private String renderSkeleton(PlanningContext context, RouteSkeleton skeleton) {
        StringBuilder sb = new StringBuilder();
        int month = SeasonalPoiFilter.parseMonth(context.requirements().safeStartDate());
        String season = SeasonalPoiFilter.seasonLabel(month);
        if (!season.isBlank()) {
            sb.append("出行季节：").append(season).append("（请避开明显过季景点，并注意各天主题品类多样化）\n");
        }
        for (DaySkeleton day : skeleton.safeDays()) {
            sb.append("第 ").append(day.dayIndex() + 1).append(" 天 day_index=").append(day.dayIndex()).append('\n');
            sb.append("  城市：").append(day.city()).append("；片区：").append(day.safeZoneName())
                .append("；主题提示：").append(day.safeThemeHint()).append('\n');
            sb.append("  数量：").append(day.minStops()).append('~').append(day.maxStops()).append(" 个");
            if (day.remoteDay()) {
                sb.append("（远郊日，只能选 1 个）");
            }
            if (day.transferDay()) {
                sb.append("（抵达日，节奏放轻）");
            }
            sb.append('\n');
            if (!day.safeLocked().isEmpty()) {
                sb.append("  必去锁定（必须保留）：").append(renderIds(context, day.safeLocked())).append('\n');
            }
            sb.append("  住宿/餐食（已确定）：").append(renderHotel(context, day.hotelId()))
                .append(" | ").append(renderMeals(context, day.safeMealPoiIds())).append('\n');
            sb.append("  短名单（只能从这里选）：").append(renderIds(context, day.safeShortlist())).append('\n');
        }
        return sb.toString().trim();
    }

    private String renderIds(PlanningContext context, List<String> ids) {
        if (ids.isEmpty()) {
            return "无";
        }
        List<String> lines = new ArrayList<>();
        for (String id : ids) {
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (poi == null) {
                continue;
            }
            StringBuilder sb = new StringBuilder(id).append('=').append(poi.name());
            String shortType = CandidateCatalog.compactType(poi.type());
            boolean hasRating = poi.rating() != null && !poi.rating().isBlank();
            if (hasRating || !shortType.isBlank()) {
                sb.append('(');
                if (hasRating) {
                    sb.append('评').append(poi.rating());
                }
                if (!shortType.isBlank()) {
                    if (hasRating) {
                        sb.append(',');
                    }
                    sb.append(shortType);
                }
                sb.append(')');
            }
            lines.add(sb.toString());
        }
        return lines.isEmpty() ? "无" : String.join("；", lines);
    }

    private String renderHotel(PlanningContext context, String hotelId) {
        MapPoi poi = hotelId == null ? null : context.catalog().hotel(hotelId).orElse(null);
        return poi == null ? "算法未找到候选酒店" : hotelId + "=" + poi.name();
    }

    private String renderMeals(PlanningContext context, List<String> mealIds) {
        if (mealIds.isEmpty()) {
            return "算法未找到候选餐厅";
        }
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < mealIds.size(); i++) {
            MapPoi poi = context.catalog().restaurant(mealIds.get(i)).orElse(null);
            if (poi != null) {
                lines.add((i == 0 ? "午餐 " : "晚餐 ") + mealIds.get(i) + "=" + poi.name());
            }
        }
        return lines.isEmpty() ? "算法未找到候选餐厅" : String.join("；", lines);
    }

    private String truncate(String theme) {
        return theme.length() <= THEME_MAX_LENGTH ? theme : theme.substring(0, THEME_MAX_LENGTH);
    }
}
