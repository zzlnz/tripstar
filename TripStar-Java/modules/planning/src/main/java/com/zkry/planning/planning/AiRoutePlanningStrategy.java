package com.zkry.planning.planning;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.prompt.TripstarPrompt;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.common.core.exception.BizException;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteDayDraft;
import com.zkry.planning.domain.RouteDraftAnswer;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.RequirementsFormatter;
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
 * AI 选点策略：模型只从候选 ID 里选点与分天，坐标/时长/预算全部由后端回填。
 *
 * <p>模型漏选或选了非法 ID 时，用候选池补齐空天，避免产出不可用路线。
 */
@Component
public class AiRoutePlanningStrategy implements PlanningStrategy {

    private static final Logger log = LoggerFactory.getLogger(AiRoutePlanningStrategy.class);

    private final AiStructuredOutputService structuredOutputService;
    private final PromptResourceService promptResourceService;

    public AiRoutePlanningStrategy(
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService
    ) {
        this.structuredOutputService = structuredOutputService;
        this.promptResourceService = promptResourceService;
    }

    @Override
    public String id() {
        return "ai-led";
    }

    @Override
    public PlannedRoute plan(PlanningContext context) {
        long startedAt = System.currentTimeMillis();
        Map<String, Integer> cityDays = new LinkedHashMap<>();
        for (var stay : context.requirements().safeCities()) {
            if (stay != null && stay.city() != null && !stay.city().isBlank()) {
                cityDays.merge(stay.city().trim(), stay.safeDays(), Integer::sum);
            }
        }
        Set<String> priorityIds = new java.util.LinkedHashSet<>();
        for (String city : cityDays.keySet()) {
            for (String attrId : context.catalog().attractionIds(city)) {
                var poiOpt = context.catalog().attraction(attrId);
                if (poiOpt.isEmpty() || poiOpt.get().name() == null) {
                    continue;
                }
                String name = poiOpt.get().name();
                for (String mustSee : context.requirements().safeMustSee()) {
                    if (mustSee != null && !mustSee.isBlank()) {
                        String m = mustSee.trim();
                        if (name.contains(m) || m.contains(name)) {
                            priorityIds.add(attrId);
                            break;
                        }
                    }
                }
            }
        }
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("requirements", RequirementsFormatter.format(context.requirements()));
        variables.put("catalog", context.catalog().renderCompactPromptLines(cityDays, priorityIds, false));
        String baseSystem = promptResourceService.load(TripstarPrompt.PLAN_V2_ROUTE_SYSTEM);
        String systemPrompt = AiStructuredOutputService.composeStableSystemPrompt(
            baseSystem, structuredOutputService.format(RouteDraftAnswer.class));
        String userPrompt = promptResourceService.render(TripstarPrompt.PLAN_V2_ROUTE_USER, variables);

        Optional<RouteDraftAnswer> answer = callDraft(systemPrompt, userPrompt, 0.5, 60);
        if (answer.isEmpty()) {
            // 首次可能因输出过长或格式漂移被截断：用最小示例前置到稳定 System Prompt 再试一次。
            log.warn("[PlanV2][Route] 首次选点解析失败，使用紧凑格式重试");
            String compactFormat = "{\"days\":[{\"day_index\":0,\"attraction_ids\":[\"A1\",\"A2\"],"
                + "\"hotel_id\":\"H1\",\"lunch_id\":\"R1\",\"dinner_id\":\"R2\",\"theme\":\"当天主题\"}],"
                + "\"strategy_note\":\"一句话\"}";
            answer = callDraft(AiStructuredOutputService.composeStableSystemPrompt(baseSystem, compactFormat),
                userPrompt, 0.2, 40);
        }
        if (answer.isEmpty()) {
            throw new BizException("AI 选点失败");
        }
        List<PlannedDay> days = toRoute(context, answer.get());
        log.info("[PlanV2][Route] AI 选点完成 days={} elapsedMs={}",
            days.size(), System.currentTimeMillis() - startedAt);
        return new PlannedRoute(days, id());
    }

    private Optional<RouteDraftAnswer> callDraft(String systemPrompt, String userPrompt, double temperature, long timeoutSeconds) {
        return structuredOutputService.callDirectForObject(
            TripstarAgent.TRIP_ROUTE_PLANNER_V2,
            RouteDraftAnswer.class,
            systemPrompt,
            userPrompt,
            "plan-v2-route",
            temperature,
            Duration.ofSeconds(timeoutSeconds)
        );
    }

    private List<PlannedDay> toRoute(PlanningContext context, RouteDraftAnswer draft) {
        List<String> dayCities = context.dayCities();
        int maxStops = context.requirements().maxStopsPerDay();
        Set<String> used = new HashSet<>();
        List<PlannedDay> days = new ArrayList<>();
        for (int i = 0; i < dayCities.size(); i++) {
            String city = dayCities.get(i);
            RouteDayDraft dayDraft = draftFor(draft, i);
            List<PlannedStop> stops = new ArrayList<>();
            if (dayDraft != null) {
                for (String id : dayDraft.safeAttractionIds()) {
                    if (id == null || !context.catalog().attraction(id).isPresent()) {
                        continue;
                    }
                    if (!city.equals(context.catalog().cityOfAttraction(id)) || !used.add(id)) {
                        continue;
                    }
                    stops.add(new PlannedStop(id));
                    if (stops.size() >= maxStops) {
                        break;
                    }
                }
            }
            if (stops.size() < 2) {
                fillFromCatalog(context, city, used, stops, 2 - stops.size());
            }
            List<String> meals = new ArrayList<>();
            if (dayDraft != null) {
                addMeal(context, city, dayDraft.lunch_id(), meals);
                addMeal(context, city, dayDraft.dinner_id(), meals);
            }
            String hotel = dayDraft == null ? null : dayDraft.hotel_id();
            if (hotel == null || context.catalog().hotel(hotel).isEmpty()) {
                hotel = context.catalog().hotelIds(city).stream().findFirst().orElse(null);
            }
            String theme = dayDraft == null || dayDraft.theme() == null ? city : dayDraft.theme().trim();
            days.add(new PlannedDay(i, List.copyOf(stops), List.copyOf(meals), hotel, theme));
        }
        return List.copyOf(days);
    }

    private RouteDayDraft draftFor(RouteDraftAnswer draft, int dayIndex) {
        List<RouteDayDraft> drafts = draft.safeDays();
        for (RouteDayDraft item : drafts) {
            if (item != null && item.day_index() != null && item.day_index() == dayIndex) {
                return item;
            }
        }
        return dayIndex < drafts.size() ? drafts.get(dayIndex) : null;
    }

    private void addMeal(PlanningContext context, String city, String id, List<String> meals) {
        if (id == null || !context.catalog().restaurantIds(city).contains(id) || meals.contains(id)) {
            return;
        }
        meals.add(id);
    }

    /** 空天补齐：从该城候选里取离已有站点/城市中心最近的未用景点。 */
    private void fillFromCatalog(
        PlanningContext context,
        String city,
        Set<String> used,
        List<PlannedStop> stops,
        int count
    ) {
        int target = stops.size() + Math.max(0, count);
        List<String> ids = context.catalog().attractionIds(city).stream()
            .filter(id -> !used.contains(id))
            .toList();
        MapPoi anchor = stops.isEmpty()
            ? null
            : context.catalog().attraction(stops.getLast().poiId()).orElse(null);
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort((a, b) -> Double.compare(
            distance(context, anchor, city, a),
            distance(context, anchor, city, b)
        ));
        for (String id : sorted) {
            if (stops.size() >= target) {
                break;
            }
            used.add(id);
            stops.add(new PlannedStop(id));
        }
    }

    private double distance(PlanningContext context, MapPoi anchor, String city, String id) {
        Optional<MapPoi> poi = context.catalog().attraction(id);
        if (poi.isEmpty()) {
            return Double.MAX_VALUE;
        }
        var point = anchor != null ? anchor.location() : context.catalog().center(city);
        return point == null ? 0 : GeoUtils.km(point, poi.get().location());
    }
}
