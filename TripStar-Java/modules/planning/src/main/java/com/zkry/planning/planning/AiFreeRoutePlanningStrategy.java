package com.zkry.planning.planning;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.prompt.TripstarPrompt;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.FreeRouteAnswer;
import com.zkry.planning.domain.FreeRouteDay;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.support.RequirementsFormatter;
import com.zkry.planning.validation.PlanConsistencyChecker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 默认策略（ai-free）：AI 自由编写完整行程，程序只做归一化、校验、定向返修与骨架兜底。
 *
 * <p>AI 可以决定每天的景点、顺序、主题、安排说明、酒店与午晚餐；程序负责事实数据、
 * 硬约束与择优，保证 AI 不可用或输出不可用时仍有可用路线。
 */
@Component
public class AiFreeRoutePlanningStrategy implements PlanningStrategy {

    private static final Logger log = LoggerFactory.getLogger(AiFreeRoutePlanningStrategy.class);
    private static final Duration AI_TIMEOUT = Duration.ofSeconds(60);
    private static final int SCORE_TOLERANCE = 3;
    private static final int MAX_REPAIR_ROUNDS = 2;
    private static final int THEME_MAX_LENGTH = 10;
    private static final int NARRATIVE_MAX_LENGTH = 80;
    private static final int MIN_STOP_MINUTES = 30;
    private static final int MAX_STOP_MINUTES = 240;
    private static final Set<String> STRUCTURAL_CODES = Set.of(
        "EMPTY_DAY", "TOO_MANY_STOPS", "DUPLICATE_STOP", "MUST_SEE_MISSING",
        "AVOID_INCLUDED", "MEAL_MISSING", "LEG_TOO_LONG");

    private final RouteSkeletonBuilder skeletonBuilder;
    private final RouteQualityScorer scorer;
    private final PlanConsistencyChecker checker;
    private final PlanRepairService repairService;
    private final RoutePostProcessor postProcessor;
    private final AiStructuredOutputService structuredOutputService;
    private final PromptResourceService promptResourceService;

    public AiFreeRoutePlanningStrategy(
        RouteSkeletonBuilder skeletonBuilder,
        RouteQualityScorer scorer,
        PlanConsistencyChecker checker,
        PlanRepairService repairService,
        RoutePostProcessor postProcessor,
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService
    ) {
        this.skeletonBuilder = skeletonBuilder;
        this.scorer = scorer;
        this.checker = checker;
        this.repairService = repairService;
        this.postProcessor = postProcessor;
        this.structuredOutputService = structuredOutputService;
        this.promptResourceService = promptResourceService;
    }

    @Override
    public String id() {
        return "ai-free";
    }

    @Override
    public PlannedRoute plan(PlanningContext context) {
        long startedAt = System.currentTimeMillis();
        RouteSkeleton skeleton = skeletonBuilder.build(context);
        PlannedRoute fallback = skeletonBuilder.greedyRoute(skeleton);
        Optional<FreeRouteAnswer> answer = callDraft(context, skeleton);
        if (answer.isEmpty()) {
            log.warn("[PlanV2][AiFree] AI 未返回可用草案，使用算法骨架兜底 elapsedMs={}",
                System.currentTimeMillis() - startedAt);
            return withStrategy(fallback, "skeleton-fallback");
        }
        PlannedRoute draft = postProcessor.process(context, toRoute(context, skeleton, answer.get()));
        Prepared prepared = prepare(context, draft);
        RouteScore aiScore = scorer.score(context, prepared.route());
        PlannedRoute fallbackPrepared = postProcessor.process(context, fallback);
        RouteScore fallbackScore = scorer.score(context, fallbackPrepared);
        int aiConstraintHits = countConstraintHits(context, prepared.route());
        int fallbackConstraintHits = countConstraintHits(context, fallbackPrepared);
        // 约束满足度优先于纯几何分：当 AI 方案满足了更多用户自定义活动/必去要求时，放宽几何分容忍度，避免被纯贪心骨架一票否决。
        int tolerance = aiConstraintHits > fallbackConstraintHits ? 18 : SCORE_TOLERANCE;
        boolean accept = !prepared.failed() && aiScore.hardValid()
            && (aiConstraintHits > fallbackConstraintHits || aiScore.total() >= fallbackScore.total() - tolerance);
        log.info("[PlanV2][AiFree] 择优 accept={} aiScore={} fallbackScore={} aiConstraints={} fallbackConstraints={} aiValid={} failed={} strategy={} elapsedMs={}",
            accept, aiScore.total(), fallbackScore.total(), aiConstraintHits, fallbackConstraintHits,
            aiScore.hardValid(), prepared.failed(),
            accept ? prepared.route().strategyId() : "skeleton-fallback",
            System.currentTimeMillis() - startedAt);
        return accept ? prepared.route() : withStrategy(fallback, "skeleton-fallback");
    }

    /** 校验 → 定向 AI 返修（≤2 轮）；仍有 high 缺陷时判定失败，由调用方兜底。 */
    private Prepared prepare(PlanningContext context, PlannedRoute draft) {
        PlannedRoute current = draft;
        for (int round = 0; round < MAX_REPAIR_ROUNDS; round++) {
            List<PlanDefect> defects = checker.check(context, current);
            List<PlanDefect> repairable = defects.stream().filter(this::needsRepair).toList();
            if (repairable.isEmpty()) {
                return new Prepared(current, false);
            }
            PlannedRoute repaired = repairService.repair(context, current, repairable);
            if (repaired == current) {
                break;
            }
            current = postProcessor.process(context, repaired);
            if (checker.check(context, current).stream().noneMatch(PlanDefect::blocking)) {
                return new Prepared(current, false);
            }
        }
        boolean failed = checker.check(context, current).stream().anyMatch(PlanDefect::blocking);
        return new Prepared(current, failed);
    }

    private boolean needsRepair(PlanDefect defect) {
        return defect.blocking() || STRUCTURAL_CODES.contains(defect.code());
    }

    /** AI 自由稿 → 候选 ID 路线：丢弃非法 ID、去重、补酒店/餐食、统一同城酒店。 */
    PlannedRoute toRoute(PlanningContext context, RouteSkeleton skeleton, FreeRouteAnswer answer) {
        Map<Integer, FreeRouteDay> byDay = indexDays(answer, context.dayCities().size());
        Set<String> used = new HashSet<>();
        List<PlannedDay> days = new ArrayList<>();
        for (int index = 0; index < context.dayCities().size(); index++) {
            String city = context.dayCities().get(index);
            FreeRouteDay draft = byDay.get(index);
            DaySkeleton quota = skeleton.day(index);
            int baseMaxStops = quota == null ? context.requirements().maxStopsPerDay() : quota.maxStops();
            // 当用户有自定义晚间/特色活动诉求时，允许该日多容纳 1 个体验槽位，不被常规景点上限误杀。
            int maxStops = context.requirements().safeConstraints().safeCustomActivities().isEmpty()
                ? baseMaxStops
                : Math.min(5, baseMaxStops + 1);
            List<PlannedStop> stops = new ArrayList<>();
            if (draft != null) {
                List<String> visitTimes = draft.safeVisitTimes();
                int previousEnd = -1;
                List<String> attractionIds = draft.safeAttractionIds();
                for (int i = 0; i < attractionIds.size(); i++) {
                    String id = attractionIds.get(i);
                    if (id == null || !city.equals(context.catalog().cityOfAttraction(id))) {
                        continue;
                    }
                    MapPoi poi = context.catalog().attraction(id).orElse(null);
                    if (poi == null || avoided(context, poi) || used.contains(id)) {
                        continue;
                    }
                    // 时间按原始下标对齐；非法或与前一站重叠时丢弃，由组装阶段补默认作息。
                    int[] range = i < visitTimes.size() ? parseVisitTime(visitTimes.get(i)) : null;
                    Integer start = null;
                    Integer end = null;
                    if (range != null && range[0] >= previousEnd) {
                        start = range[0];
                        end = range[1];
                        previousEnd = end;
                    }
                    stops.add(new PlannedStop(id, start, end));
                    used.add(id);
                    if (stops.size() >= maxStops) {
                        break;
                    }
                }
            }
            String hotel = validHotel(context, skeleton, city, index, draft == null ? null : draft.hotel_id());
            List<String> meals = validMeals(context, city, draft);
            String theme = theme(draft, quota, city);
            String narrative = draft == null ? "" : truncate(draft.safeNarrative(), NARRATIVE_MAX_LENGTH);
            days.add(new PlannedDay(index, List.copyOf(stops), meals, hotel, theme, narrative));
        }
        enforceHotelConsistency(context, days, skeleton);
        String title = truncate(answer.safeTitle(), 24);
        return new PlannedRoute(List.copyOf(days), "ai-free", title);
    }

    private Map<Integer, FreeRouteDay> indexDays(FreeRouteAnswer answer, int totalDays) {
        Map<Integer, FreeRouteDay> byDay = new LinkedHashMap<>();
        for (FreeRouteDay day : answer.safeDays()) {
            if (day == null || day.day_index() == null) {
                continue;
            }
            int index = day.day_index();
            // 模型可能返回 1 基序号：总天数范围内且越界时归一化为 0 基。
            if (index >= totalDays && index - 1 < totalDays) {
                index -= 1;
            }
            if (index >= 0 && index < totalDays) {
                byDay.putIfAbsent(index, day);
            }
        }
        return byDay;
    }

    private String validHotel(
        PlanningContext context,
        RouteSkeleton skeleton,
        String city,
        int index,
        String candidate
    ) {
        List<String> hotels = context.catalog().hotelIds(city);
        if (candidate != null && hotels.contains(candidate)) {
            return candidate;
        }
        DaySkeleton day = skeleton.day(index);
        if (day != null && day.hotelId() != null && hotels.contains(day.hotelId())) {
            return day.hotelId();
        }
        return hotels.stream().findFirst().orElse(null);
    }

    private List<String> validMeals(PlanningContext context, String city, FreeRouteDay draft) {
        List<String> restaurants = context.catalog().restaurantIds(city);
        String lunch = draft == null ? null : draft.lunch_id();
        String dinner = draft == null ? null : draft.dinner_id();
        LinkedHashSet<String> meals = new LinkedHashSet<>();
        if (lunch != null && restaurants.contains(lunch)) {
            meals.add(lunch);
        }
        if (dinner != null && restaurants.contains(dinner)) {
            meals.add(dinner);
        }
        return List.copyOf(meals);
    }

    private String theme(FreeRouteDay draft, DaySkeleton quota, String city) {
        String theme = draft == null ? "" : truncate(draft.theme(), THEME_MAX_LENGTH);
        if (theme.isBlank()) {
            theme = quota == null ? city : quota.safeThemeHint();
        }
        return theme;
    }

    /** 同一城市连续住宿段内只保留出现次数最多的酒店。 */
    private void enforceHotelConsistency(PlanningContext context, List<PlannedDay> days, RouteSkeleton skeleton) {
        int start = 0;
        while (start < days.size()) {
            String city = context.dayCities().get(start);
            int end = start;
            while (end < days.size() && context.dayCities().get(end).equals(city)) {
                end++;
            }
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (int i = start; i < end; i++) {
                String hotel = days.get(i).hotelPoiId();
                if (hotel != null) {
                    counts.merge(hotel, 1, Integer::sum);
                }
            }
            String best = counts.entrySet().stream()
                .max(Comparator.comparingInt(Map.Entry::getValue))
                .map(Map.Entry::getKey)
                .orElse(null);
            if (best != null) {
                for (int i = start; i < end; i++) {
                    PlannedDay day = days.get(i);
                    if (!best.equals(day.hotelPoiId())) {
                        days.set(i, new PlannedDay(day.dayIndex(), day.safeStops(), day.safeMealPoiIds(),
                            best, day.safeTheme(), day.safeNarrative(), day.safeBreakfastPoiId()));
                    }
                }
            }
            start = end;
        }
    }

    private Optional<FreeRouteAnswer> callDraft(PlanningContext context, RouteSkeleton skeleton) {
        Map<String, Integer> cityDays = new LinkedHashMap<>();
        for (var stay : context.requirements().safeCities()) {
            if (stay != null && stay.city() != null && !stay.city().isBlank()) {
                cityDays.merge(stay.city().trim(), stay.safeDays(), Integer::sum);
            }
        }
        Set<String> priorityIds = new LinkedHashSet<>();
        for (DaySkeleton day : skeleton.safeDays()) {
            priorityIds.addAll(day.safeLocked());
            priorityIds.addAll(day.safeShortlist());
        }
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("requirements", RequirementsFormatter.format(context.requirements()));
        variables.put("catalog", context.catalog().renderCompactPromptLines(cityDays, priorityIds, true));
        variables.put("reference", renderReference(context, skeleton));
        String baseSystem = promptResourceService.load(TripstarPrompt.PLAN_V2_FREE_ROUTE_SYSTEM);
        String systemPrompt = AiStructuredOutputService.composeStableSystemPrompt(
            baseSystem, structuredOutputService.format(FreeRouteAnswer.class));
        String userPrompt = promptResourceService.render(TripstarPrompt.PLAN_V2_FREE_ROUTE_USER, variables);
        try {
            Optional<FreeRouteAnswer> answer = structuredOutputService.callDirectForObject(
                TripstarAgent.TRIP_ROUTE_PLANNER_V2,
                FreeRouteAnswer.class,
                systemPrompt,
                userPrompt,
                "plan-v2-free-route",
                0.5,
                AI_TIMEOUT
            );
            if (answer.isPresent()) {
                return answer;
            }
            log.warn("[PlanV2][AiFree] 首次解析失败，使用紧凑格式重试");
            String compactFormat = "{\"days\":[{\"day_index\":0,\"attraction_ids\":[\"A1\",\"A2\"],"
                + "\"hotel_id\":\"H1\",\"lunch_id\":\"R1\",\"dinner_id\":\"R2\","
                + "\"theme\":\"当天主题\",\"narrative\":\"一句话说明\","
                + "\"visit_times\":[\"09:30-11:30\",\"14:00-16:00\"]}],"
                + "\"strategy_note\":\"一句话\",\"title\":\"行程标题\"}";
            String retrySystem = AiStructuredOutputService.composeStableSystemPrompt(baseSystem, compactFormat);
            return structuredOutputService.callDirectForObject(
                TripstarAgent.TRIP_ROUTE_PLANNER_V2,
                FreeRouteAnswer.class,
                retrySystem,
                userPrompt,
                "plan-v2-free-route-retry",
                0.3,
                Duration.ofSeconds(40)
            );
        } catch (Exception ex) {
            log.warn("[PlanV2][AiFree] AI 调用失败 reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    private String renderReference(PlanningContext context, RouteSkeleton skeleton) {
        StringBuilder sb = new StringBuilder();
        sb.append("【地理聚类建议：请优先从每天同片区候选里选点，避免单日跨区折返】\n");
        for (DaySkeleton day : skeleton.safeDays()) {
            sb.append("第 ").append(day.dayIndex() + 1).append(" 天 ").append(day.city())
                .append("；参考片区：").append(day.safeZoneName())
                .append("；建议 ").append(day.minStops()).append('~').append(day.maxStops()).append(" 个");
            if (day.remoteDay()) {
                sb.append("（远郊日，只安排 1 个远郊点）");
            }
            sb.append("；同片区推荐：").append(renderAttractions(context, day.safeShortlist()));
            if (!day.safeLocked().isEmpty()) {
                sb.append("；必去锁定：").append(renderAttractions(context, day.safeLocked()));
            }
            sb.append("；参考酒店：").append(renderHotel(context, day.hotelId()))
                .append("；参考餐食：").append(renderMeals(context, day.safeMealPoiIds()))
                .append('\n');
        }
        return sb.toString().trim();
    }

    private String renderAttractions(PlanningContext context, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "无";
        }
        List<String> lines = new ArrayList<>();
        for (String id : ids) {
            context.catalog().attraction(id)
                .ifPresent(poi -> lines.add(id + "=" + poi.name()));
        }
        return lines.isEmpty() ? "无" : String.join("、", lines);
    }

    private String renderHotel(PlanningContext context, String hotelId) {
        if (hotelId == null) {
            return "无";
        }
        return context.catalog().hotel(hotelId).map(poi -> hotelId + "=" + poi.name()).orElse("无");
    }

    private String renderMeals(PlanningContext context, List<String> mealIds) {
        if (mealIds.isEmpty()) {
            return "无";
        }
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < mealIds.size(); i++) {
            String id = mealIds.get(i);
            String label = i == 0 ? "午餐 " : "晚餐 ";
            context.catalog().restaurant(id)
                .ifPresent(poi -> lines.add(label + id + "=" + poi.name()));
        }
        return lines.isEmpty() ? "无" : String.join("；", lines);
    }

    private boolean avoided(PlanningContext context, MapPoi poi) {
        if (context.requirements().safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return context.requirements().safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    /** 解析 "09:30-11:30"；格式非法、顺序倒置或时长越界都返回 null。 */
    int[] parseVisitTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.trim().split("\\s*[-~—至]\\s*");
        if (parts.length != 2) {
            return null;
        }
        Integer start = parseClock(parts[0]);
        Integer end = parseClock(parts[1]);
        if (start == null || end == null) {
            return null;
        }
        int duration = end - start;
        if (duration < MIN_STOP_MINUTES || duration > MAX_STOP_MINUTES) {
            return null;
        }
        return new int[] {start, end};
    }

    private Integer parseClock(String value) {
        String[] parts = value.trim().split(":");
        if (parts.length != 2) {
            return null;
        }
        try {
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                return null;
            }
            return hour * 60 + minute;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** 统计路线命中的用户结构化约束数（自定义业态活动 + 必去景点），用于择优时保证约束满足度高于纯几何分。 */
    private int countConstraintHits(PlanningContext context, PlannedRoute route) {
        if (context == null || context.requirements() == null || route == null) {
            return 0;
        }
        List<MapPoi> pickedPois = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            for (PlannedStop stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId()).ifPresent(pickedPois::add);
            }
        }
        int hits = 0;
        for (var act : context.requirements().safeConstraints().safeCustomActivities()) {
            if (act == null) continue;
            boolean matched = pickedPois.stream().anyMatch(poi ->
                act.safeKind().equals(PlanningContext.classifyActivityKind(poi))
                    || (poi.name() != null && !act.safeKeyword().isBlank() && poi.name().contains(act.safeKeyword()))
            );
            if (matched) {
                hits += 2;
            }
        }
        for (String must : context.requirements().safeMustSee()) {
            if (must == null || must.isBlank()) continue;
            String trimmed = must.trim();
            boolean matched = pickedPois.stream().anyMatch(poi ->
                poi.name() != null && (poi.name().contains(trimmed) || trimmed.contains(poi.name())));
            if (matched) {
                hits += 3;
            }
        }
        return hits;
    }

    private PlannedRoute withStrategy(PlannedRoute route, String strategyId) {
        return new PlannedRoute(route.safeDays(), strategyId, route.safeTitle());
    }

    private record Prepared(PlannedRoute route, boolean failed) {
    }
}
