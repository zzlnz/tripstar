package com.zkry.planning.validation;

import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.support.RouteTimeService;
import com.zkry.trip.dto.CustomActivityIntent;
import com.zkry.trip.dto.UserConstraints;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 交付前结构化约束硬验收与轻量确定性补救器（M4）。
 *
 * <p>在最终组装交付前逐条核验 {@link UserConstraints}：
 * 1. 自定义业态活动（酒吧/清吧/咖啡/SPA/特色体验等）是否落位到合理时段；若漏排但候选池已有已核验 POI，自动确定性插补并重算时间轴；
 * 2. 饮食忌口（不吃辣/不吃海鲜/清真/素食等）0 违规校验；发现违规餐厅自动替换为同城合规高分餐厅；
 * 3. 避雷关键词 0 违规校验；
 * 4. 无法确定性补救的缺口如实输出 {@link PlanDefect}，确保系统透明诚实、绝不静默糊弄用户。
 */
@Component
public class ConstraintVerifier {

    private static final Logger log = LoggerFactory.getLogger(ConstraintVerifier.class);

    public record VerificationResult(
        PlannedRoute route,
        List<PlanDefect> defects,
        List<String> remediations
    ) {
        public boolean allSatisfied() {
            return defects == null || defects.isEmpty();
        }
    }

    public VerificationResult verifyAndRemediate(
        PlanningContext context,
        PlannedRoute route,
        RouteTimeService routeTimeService
    ) {
        if (context == null || context.requirements() == null || route == null || route.safeDays().isEmpty()) {
            return new VerificationResult(route, List.of(), List.of());
        }
        UserConstraints constraints = context.requirements().safeConstraints();
        List<String> mustSeeList = context.requirements().safeMustSee();
        if (constraints.isEmpty() && mustSeeList.isEmpty()) {
            return new VerificationResult(route, List.of(), List.of());
        }

        List<PlannedDay> days = new ArrayList<>(route.safeDays());
        List<PlanDefect> remainingDefects = new ArrayList<>();
        List<String> remediations = new ArrayList<>();
        boolean mutated = false;

        // 0. 需求 11：最高优先级必去地点（想去清单）硬验收与自动补救
        Set<String> usedAttractionIds = collectUsedAttractionIds(days);
        for (String must : mustSeeList) {
            if (must == null || must.isBlank()) continue;
            String trimmedMust = must.trim();
            if (isMustSeeSatisfied(context, days, trimmedMust)) {
                continue;
            }
            // 在全部已规划城市的候选目录中查找最匹配的必去 POI，自动补入所属城市最空闲的天次
            String matchedPoiId = null;
            int matchedDayIdx = -1;
            for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                String city = days.get(dIdx).dayIndex() < context.dayCities().size()
                    ? context.dayCities().get(days.get(dIdx).dayIndex()) : "";
                String cand = findMatchingMustSeeInCity(context, city, trimmedMust, usedAttractionIds);
                if (cand != null) {
                    if (matchedPoiId == null
                        || days.get(dIdx).safeStops().size() < days.get(matchedDayIdx).safeStops().size()) {
                        matchedPoiId = cand;
                        matchedDayIdx = dIdx;
                    }
                }
            }
            if (matchedPoiId != null && matchedDayIdx >= 0) {
                PlannedDay targetDay = days.get(matchedDayIdx);
                List<PlannedStop> nextStops = new ArrayList<>(targetDay.safeStops());
                nextStops.add(new PlannedStop(matchedPoiId));
                days.set(matchedDayIdx, new PlannedDay(
                    targetDay.dayIndex(),
                    List.copyOf(nextStops),
                    targetDay.safeMealPoiIds(),
                    targetDay.hotelPoiId(),
                    targetDay.safeTheme(),
                    targetDay.safeNarrative(),
                    targetDay.safeBreakfastPoiId()
                ));
                usedAttractionIds.add(matchedPoiId);
                mutated = true;
                String poiName = context.catalog().attraction(matchedPoiId).map(MapPoi::name).orElse(trimmedMust);
                String note = "Day " + (targetDay.dayIndex() + 1) + " 高优必去保障：自动补入「" + poiName + "」";
                remediations.add(note);
                log.info("[ConstraintVerifier] {}", note);
            }
        }

        // 1. 校验并确定性补救自定义业态活动（酒吧/清吧/咖啡/SPA/商场购物等）
        for (CustomActivityIntent intent : constraints.safeCustomActivities()) {
            if (intent == null || !intent.must_include()) {
                continue;
            }
            if (isIntentSatisfied(context, days, intent)) {
                continue;
            }
            // 确定性补救：从候选目录挑选同城最高优匹配该业态且未使用的真实核验 POI
            int targetDayIdx = resolveTargetDayIndex(days, intent);
            String targetCity = targetDayIdx < context.dayCities().size() ? context.dayCities().get(targetDayIdx) : "";
            String bestPoiId = findBestMatchingAttraction(context, targetCity, intent, usedAttractionIds);
            if (bestPoiId != null) {
                PlannedDay targetDay = days.get(targetDayIdx);
                List<PlannedStop> nextStops = new ArrayList<>(targetDay.safeStops());
                if (intent.isLateNight()) {
                    nextStops.add(new PlannedStop(bestPoiId));
                } else if ("morning".equals(intent.safeTimeSlot()) && !nextStops.isEmpty()) {
                    nextStops.add(0, new PlannedStop(bestPoiId));
                } else {
                    nextStops.add(new PlannedStop(bestPoiId));
                }
                days.set(targetDayIdx, new PlannedDay(
                    targetDay.dayIndex(),
                    List.copyOf(nextStops),
                    targetDay.safeMealPoiIds(),
                    targetDay.hotelPoiId(),
                    targetDay.safeTheme(),
                    targetDay.safeNarrative(),
                    targetDay.safeBreakfastPoiId()
                ));
                usedAttractionIds.add(bestPoiId);
                mutated = true;
                String poiName = context.catalog().attraction(bestPoiId).map(MapPoi::name).orElse(bestPoiId);
                String note = "Day " + (targetDay.dayIndex() + 1) + " 自动补入已核验「" + poiName
                    + "」以满足「" + intent.safeKeyword() + "」需求";
                remediations.add(note);
                log.info("[ConstraintVerifier] {}", note);
            } else {
                remainingDefects.add(new PlanDefect(
                    "CUSTOM_ACTIVITY_MISSING",
                    "medium",
                    targetDayIdx,
                    intent.safeKeyword(),
                    "未在候选池中找到满足「" + intent.safeKeyword() + "」的合适点位",
                    "当前城市该细分业态候选不足",
                    "该定制诉求尚未落位",
                    "可在结果页手动添加或调整周边检索词"
                ));
            }
        }

        // 2. 校验并确定性替换违背饮食忌口（如不吃辣、不吃海鲜、清真、素食）的餐厅
        if (!constraints.safeDietaryRestrictions().isEmpty()) {
            Set<String> usedMeals = collectUsedMealIds(days);
            for (int i = 0; i < days.size(); i++) {
                PlannedDay day = days.get(i);
                String city = day.dayIndex() < context.dayCities().size() ? context.dayCities().get(day.dayIndex()) : "";
                List<String> mealIds = new ArrayList<>(day.safeMealPoiIds());
                boolean dayMealChanged = false;
                for (int m = 0; m < mealIds.size(); m++) {
                    String mealId = mealIds.get(m);
                    MapPoi mealPoi = context.catalog().restaurant(mealId).orElse(null);
                    if (mealPoi != null && RoutePostProcessor.violatesDietaryRestrictions(context, mealPoi)) {
                        String safeAlt = findDietarySafeRestaurant(context, city, usedMeals);
                        if (safeAlt != null) {
                            String altName = context.catalog().restaurant(safeAlt).map(MapPoi::name).orElse(safeAlt);
                            mealIds.set(m, safeAlt);
                            usedMeals.add(safeAlt);
                            dayMealChanged = true;
                            mutated = true;
                            String note = "Day " + (day.dayIndex() + 1) + " 忌口保护：将「" + mealPoi.name()
                                + "」替换为「" + altName + "」";
                            remediations.add(note);
                            log.info("[ConstraintVerifier] {}", note);
                        } else {
                            remainingDefects.add(new PlanDefect(
                                "DIETARY_VIOLATION",
                                "medium",
                                day.dayIndex(),
                                mealPoi.name(),
                                "Day " + (day.dayIndex() + 1) + " 餐厅「" + mealPoi.name() + "」可能与饮食忌口冲突",
                                "该餐厅菜系命中用户忌口",
                                "用餐体验受影响",
                                "建议在结果页点击换一家更换合口味餐厅"
                            ));
                        }
                    }
                }
                if (dayMealChanged) {
                    days.set(i, new PlannedDay(
                        day.dayIndex(), day.safeStops(), List.copyOf(mealIds),
                        day.hotelPoiId(), day.safeTheme(), day.safeNarrative(), day.safeBreakfastPoiId()
                    ));
                }
            }
        }

        // 3. 避雷关键词 0 违规校验
        if (!constraints.safeAvoidKeywords().isEmpty()) {
            for (PlannedDay day : days) {
                for (PlannedStop stop : day.safeStops()) {
                    MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                    if (poi == null || poi.name() == null) continue;
                    for (String avoid : constraints.safeAvoidKeywords()) {
                        if (!avoid.isBlank() && poi.name().contains(avoid)) {
                            remainingDefects.add(new PlanDefect(
                                "AVOID_INCLUDED",
                                "high",
                                day.dayIndex(),
                                poi.name(),
                                "Day " + (day.dayIndex() + 1) + " 仍包含避雷词「" + avoid + "」关联点位：" + poi.name(),
                                "违背用户避雷约束",
                                "包含用户明确不想去的地点",
                                "移除或替换该站点"
                            ));
                        }
                    }
                }
            }
        }

        PlannedRoute finalRoute = new PlannedRoute(List.copyOf(days), route.strategyId(), route.safeTitle());
        if (mutated) {
            // 补救过站点后重新运行时间轴判官仿真，让新插入的酒吧/清吧获得晚餐后合理起止时间
            finalRoute = TimelineJudge.schedule(context, finalRoute, routeTimeService);
        }
        return new VerificationResult(finalRoute, List.copyOf(remainingDefects), List.copyOf(remediations));
    }

    private boolean isMustSeeSatisfied(PlanningContext context, List<PlannedDay> days, String mustSee) {
        String norm = mustSee.toLowerCase().replaceAll("\\s+", "");
        for (PlannedDay day : days) {
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null || poi.name() == null) continue;
                String normPoi = poi.name().toLowerCase().replaceAll("\\s+", "");
                if (normPoi.contains(norm) || norm.contains(normPoi)) {
                    return true;
                }
            }
        }
        return false;
    }

    private String findMatchingMustSeeInCity(
        PlanningContext context,
        String city,
        String mustSee,
        Set<String> usedIds
    ) {
        String norm = mustSee.toLowerCase().replaceAll("\\s+", "");
        for (String id : context.catalog().attractionIds(city)) {
            if (usedIds.contains(id)) continue;
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (poi == null || poi.name() == null) continue;
            String normPoi = poi.name().toLowerCase().replaceAll("\\s+", "");
            if (normPoi.contains(norm) || norm.contains(normPoi)) {
                return id;
            }
        }
        return null;
    }

    private boolean isIntentSatisfied(PlanningContext context, List<PlannedDay> days, CustomActivityIntent intent) {
        for (PlannedDay day : days) {
            if (intent.day_index() != null && !intent.day_index().equals(day.dayIndex())) {
                continue;
            }
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (matchesIntent(poi, intent)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final Set<String> GENERIC_ACTIVITY_KEYWORDS = Set.of(
        "商场", "逛商场", "购物中心", "逛街", "购物", "血拼", "百货",
        "酒吧", "清吧", "小酒馆", "酒馆", "微醺", "喝酒", "精酿", "夜生活",
        "咖啡", "喝咖啡", "咖啡馆", "下午茶", "茶馆", "茶室", "饮茶",
        "spa", "按摩", "温泉", "泡汤", "旅拍", "汉服", "手作", "夜市", "宵夜"
    );

    private boolean matchesIntent(MapPoi poi, CustomActivityIntent intent) {
        if (poi == null || intent == null) return false;
        String kind = PlanningContext.classifyActivityKind(poi);
        String subCat = poi.safeKnowledge().safeSubCategory();
        String normPoi = ((poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type()))
            .toLowerCase().replaceAll("\\s+", "");
        String rawKw = intent.safeKeyword();
        // 当用户明确点名具体店铺/商场（如 KK ONE、卓悦汇、香蜜湖 银勺）时，严格按店名匹配，绝不拿无关店铺敷衍
        if (!rawKw.isBlank() && !GENERIC_ACTIVITY_KEYWORDS.contains(rawKw.toLowerCase())) {
            String normKw = rawKw.toLowerCase().replaceAll("\\s+", "");
            if (normPoi.contains(normKw)) {
                return true;
            }
            // 支持「香蜜湖 银勺」拆分核心店名「银勺」匹配「Silver spoon 银勺」
            String[] tokens = rawKw.trim().split("\\s+");
            if (tokens.length >= 2) {
                String tail = tokens[tokens.length - 1].toLowerCase();
                if (tail.length() >= 2 && normPoi.contains(tail)) {
                    return true;
                }
            }
            return false;
        }
        if (intent.safeKind().equals(kind) || intent.safeKind().equals(subCat)) {
            return true;
        }
        if (!rawKw.isBlank() && normPoi.contains(rawKw.toLowerCase().replaceAll("\\s+", ""))) {
            return true;
        }
        for (String kw : intent.safeSearchKeywords()) {
            if (kw != null && !kw.isBlank() && normPoi.contains(kw.toLowerCase().replaceAll("\\s+", ""))) {
                return true;
            }
        }
        return false;
    }

    private int resolveTargetDayIndex(List<PlannedDay> days, CustomActivityIntent intent) {
        if (intent.day_index() != null && intent.day_index() >= 0 && intent.day_index() < days.size()) {
            return intent.day_index();
        }
        // 默认选景点最少的那一天，避免单日过载
        int bestIdx = 0;
        int minStops = Integer.MAX_VALUE;
        for (int i = 0; i < days.size(); i++) {
            int sz = days.get(i).safeStops().size();
            if (sz < minStops) {
                minStops = sz;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private String findBestMatchingAttraction(
        PlanningContext context,
        String city,
        CustomActivityIntent intent,
        Set<String> usedIds
    ) {
        for (String id : context.catalog().attractionIds(city)) {
            if (usedIds.contains(id)) continue;
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (matchesIntent(poi, intent)) {
                return id;
            }
        }
        return null;
    }

    private String findDietarySafeRestaurant(PlanningContext context, String city, Set<String> usedMeals) {
        for (String id : context.catalog().restaurantIds(city)) {
            if (usedMeals.contains(id)) continue;
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi != null && !RoutePostProcessor.violatesDietaryRestrictions(context, poi)) {
                return id;
            }
        }
        return null;
    }

    private Set<String> collectUsedAttractionIds(List<PlannedDay> days) {
        Set<String> ids = new HashSet<>();
        for (PlannedDay d : days) {
            for (PlannedStop s : d.safeStops()) {
                ids.add(s.poiId());
            }
        }
        return ids;
    }

    private Set<String> collectUsedMealIds(List<PlannedDay> days) {
        Set<String> ids = new HashSet<>();
        for (PlannedDay d : days) {
            ids.addAll(d.safeMealPoiIds());
        }
        return ids;
    }
}
