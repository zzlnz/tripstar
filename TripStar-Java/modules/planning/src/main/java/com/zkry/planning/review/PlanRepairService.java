package com.zkry.planning.review;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.prompt.TripstarPrompt;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteDayDraft;
import com.zkry.planning.domain.RouteDraftAnswer;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.RequirementsFormatter;
import com.zkry.planning.support.RouteSummaryFormatter;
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
import org.springframework.stereotype.Service;

/**
 * 缺陷修复：只重排有问题的天，不改用户硬约束。
 *
 * <p>返回 null 表示模型未给出可用修复，由编排层保留原路线并记录风险。
 */
@Service
public class PlanRepairService {

    private static final Logger log = LoggerFactory.getLogger(PlanRepairService.class);
    /** 仅当缺陷明确要求移除该景点（避开/重复/闭馆/过远）时，才在修复 merge 中禁止保留该目标；时间排班或负荷类缺陷允许保留并改排。 */
    private static final Set<String> REMOVE_TARGET_CODES = Set.of(
        "AVOID_INCLUDED", "DUPLICATE_STOP", "CLOSED_DAY", "SEASONAL_CLOSED", "INVALID_POI", "FAR", "LEG_TOO_LONG"
    );

    private final AiStructuredOutputService structuredOutputService;
    private final PromptResourceService promptResourceService;

    public PlanRepairService(
        AiStructuredOutputService structuredOutputService,
        PromptResourceService promptResourceService
    ) {
        this.structuredOutputService = structuredOutputService;
        this.promptResourceService = promptResourceService;
    }

    /**
     * 轻量局部修复（仅影响 1 天且缺陷数 <= 2 且无复杂全局缺陷）优先走 Flash，多天复杂重构保留主模型。
     */
    public boolean shouldUseFastModel(List<PlanDefect> defects) {
        if (defects == null || defects.isEmpty() || defects.size() > 2) {
            return false;
        }
        Set<Integer> affectedDays = new HashSet<>();
        for (PlanDefect d : defects) {
            if (d == null) {
                continue;
            }
            if (d.dayIndex() < 0) {
                return false;
            }
            affectedDays.add(d.dayIndex());
        }
        return affectedDays.size() == 1;
    }

    public PlannedRoute repair(PlanningContext context, PlannedRoute route, List<PlanDefect> defects) {
        if (defects == null || defects.isEmpty()) {
            return route;
        }
        long startedAt = System.currentTimeMillis();
        // 定向裁剪候选池：只传问题天所属城市，且过滤掉正常天已占用的景点，大幅压降修复轮输入 Token。
        Set<Integer> affectedDayIndices = new HashSet<>();
        for (PlanDefect d : defects) {
            if (d != null && d.dayIndex() >= 0 && d.dayIndex() < context.dayCities().size()) {
                affectedDayIndices.add(d.dayIndex());
            }
        }
        Set<String> targetCities = new java.util.LinkedHashSet<>();
        Set<String> occupiedInOtherDays = new HashSet<>();
        Set<String> priorityIds = new java.util.LinkedHashSet<>();
        for (PlannedDay day : route.safeDays()) {
            boolean affected = affectedDayIndices.isEmpty() || affectedDayIndices.contains(day.dayIndex());
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex()) : "";
            if (affected) {
                if (!city.isBlank()) {
                    targetCities.add(city);
                }
                day.safeStops().forEach(s -> priorityIds.add(s.poiId()));
            } else {
                day.safeStops().forEach(s -> occupiedInOtherDays.add(s.poiId()));
            }
        }
        String croppedCatalog = context.catalog().renderRepairPromptLines(
            targetCities, occupiedInOtherDays, priorityIds);

        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("requirements", RequirementsFormatter.format(context.requirements()));
        variables.put("route", RouteSummaryFormatter.format(context, route));
        variables.put("defects", formatDefects(defects));
        variables.put("catalog", croppedCatalog);
        String systemPrompt = AiStructuredOutputService.composeStableSystemPrompt(
            promptResourceService.load(TripstarPrompt.PLAN_V2_REPAIR_SYSTEM),
            structuredOutputService.format(RouteDraftAnswer.class));
        String userPrompt = promptResourceService.render(TripstarPrompt.PLAN_V2_REPAIR_USER, variables);
        boolean useFast = shouldUseFastModel(defects) && structuredOutputService.isSmartRoutingEnabled();
        Optional<RouteDraftAnswer> answer;
        try {
            answer = useFast
                ? structuredOutputService.callDirectForObjectFast(
                    TripstarAgent.TRIP_ROUTE_REPAIR, RouteDraftAnswer.class,
                    systemPrompt, userPrompt, "plan-v2-repair", 0.3, Duration.ofSeconds(45))
                : structuredOutputService.callDirectForObject(
                    TripstarAgent.TRIP_ROUTE_REPAIR, RouteDraftAnswer.class,
                    systemPrompt, userPrompt, "plan-v2-repair", 0.3, Duration.ofSeconds(60));
        } catch (Exception ex) {
            log.warn("[PlanV2][Repair] 调用失败 reason={}", ex.getMessage());
            return route;
        }
        if (answer.isEmpty() || answer.get().safeDays().isEmpty()) {
            log.info("[PlanV2][Repair] 模型未给出修复 days=0 elapsedMs={}", System.currentTimeMillis() - startedAt);
            return route;
        }
        PlannedRoute repaired = merge(context, route, answer.get(), defects);
        log.info("[PlanV2][Repair] 修复完成 changedDays={} fast={} elapsedMs={}",
            answer.get().safeDays().size(), useFast, System.currentTimeMillis() - startedAt);
        return repaired;
    }

    private PlannedRoute merge(
        PlanningContext context,
        PlannedRoute original,
        RouteDraftAnswer draft,
        List<PlanDefect> defects
    ) {
        Map<Integer, RouteDayDraft> changes = new LinkedHashMap<>();
        int totalDays = original.safeDays().size();
        for (RouteDayDraft day : draft.safeDays()) {
            if (day == null || day.day_index() == null) {
                continue;
            }
            int index = day.day_index();
            // 模型可能返回 1 基序号：总天数范围内且越界时归一化为 0 基。
            if (index >= totalDays && index - 1 < totalDays) {
                index -= 1;
            }
            if (index >= 0 && index < totalDays) {
                changes.put(index, day);
            }
        }
        Set<String> used = new HashSet<>();
        for (PlannedDay day : original.safeDays()) {
            if (!changes.containsKey(day.dayIndex())) {
                day.safeStops().forEach(stop -> used.add(stop.poiId()));
            }
        }
        List<PlannedDay> days = new ArrayList<>();
        for (PlannedDay day : original.safeDays()) {
            RouteDayDraft change = changes.get(day.dayIndex());
            if (change == null) {
                days.add(day);
                continue;
            }
            String city = context.dayCities().get(day.dayIndex());
            List<PlannedStop> stops = new ArrayList<>();
            for (String id : change.safeAttractionIds()) {
                if (id == null || context.catalog().attraction(id).isEmpty()) {
                    continue;
                }
                // 仅当缺陷属于必须移除类（避开/重复/闭馆/过远）且非用户必去时，才禁止该目标点在修复后继续出现；
                // 时间冲突、节奏过满、主题漂移等允许通过调整顺序或精简副景点来保留经典核心地标。
                var poi = context.catalog().attraction(id).get();
                if (!isMustSee(context, poi.name()) && shouldBanDefectTarget(defects, poi.name())) {
                    continue;
                }
                if (!city.equals(context.catalog().cityOfAttraction(id)) || used.contains(id)) {
                    continue;
                }
                used.add(id);
                stops.add(new PlannedStop(id));
                if (stops.size() >= context.requirements().maxStopsPerDay()) {
                    break;
                }
            }
            if (stops.isEmpty()) {
                days.add(day);
                continue;
            }
            List<String> meals = new ArrayList<>();
            addMeal(context, city, change.lunch_id(), meals);
            addMeal(context, city, change.dinner_id(), meals);
            String hotelId = change.hotel_id() == null ? day.hotelPoiId() : change.hotel_id();
            String theme = change.theme() == null || change.theme().isBlank() ? day.safeTheme() : change.theme().trim();
            // 景点集合变化后，AI 原来写的安排说明会失真，直接清空由前端回退到主题。
            String narrative = sameStops(day.safeStops(), stops) ? day.safeNarrative() : "";
            days.add(new PlannedDay(day.dayIndex(), List.copyOf(stops), List.copyOf(meals), hotelId, theme,
                narrative, day.safeBreakfastPoiId()));
        }
        return new PlannedRoute(List.copyOf(days), original.strategyId() + "+repair", original.safeTitle());
    }

    private boolean shouldBanDefectTarget(List<PlanDefect> defects, String poiName) {
        if (defects == null || poiName == null) {
            return false;
        }
        return defects.stream().anyMatch(defect -> {
            if (defect == null || defect.target() == null || defect.target().isBlank()
                || !poiName.contains(defect.target())) {
                return false;
            }
            String code = defect.code() == null ? "" : defect.code().trim().toUpperCase();
            if (REMOVE_TARGET_CODES.contains(code)) {
                return true;
            }
            return "OPEN_TIME_CONFLICT".equals(code)
                && defect.detail() != null
                && defect.detail().contains("闭馆规则");
        });
    }

    private boolean isMustSee(PlanningContext context, String poiName) {
        if (context == null || context.requirements() == null || poiName == null) {
            return false;
        }
        return context.requirements().safeMustSee().stream()
            .anyMatch(item -> item != null && !item.isBlank() && poiName.contains(item.trim()));
    }

    private void addMeal(PlanningContext context, String city, String id, List<String> meals) {
        if (id != null && context.catalog().restaurantIds(city).contains(id) && !meals.contains(id)) {
            meals.add(id);
        }
    }

    /** 只比较景点集合，顺序变化不影响原安排说明。 */
    private boolean sameStops(List<PlannedStop> before, List<PlannedStop> after) {
        if (before.size() != after.size()) {
            return false;
        }
        Set<String> ids = new HashSet<>();
        before.forEach(stop -> ids.add(stop.poiId()));
        return after.stream().allMatch(stop -> ids.contains(stop.poiId()));
    }

    private String formatDefects(List<PlanDefect> defects) {
        List<String> lines = new ArrayList<>();
        for (PlanDefect defect : defects) {
            lines.add("- [" + defect.severity() + "] " + defect.code()
                + " Day " + (defect.dayIndex() < 0 ? "-" : defect.dayIndex() + 1)
                + (defect.target() == null || defect.target().isBlank() ? "" : " " + defect.target())
                + "：" + defect.detail());
        }
        return String.join("\n", lines);
    }
}
