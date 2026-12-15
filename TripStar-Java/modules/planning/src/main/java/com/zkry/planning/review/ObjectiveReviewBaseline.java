package com.zkry.planning.review;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningSignalSupport;
import com.zkry.planning.support.PreferenceMatcher;
import com.zkry.planning.support.RouteBudgetEstimator;
import com.zkry.planning.validation.TimelineJudge;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 确定性客观评分基线：基于真实距离、时间轴校验缺陷、预算核算与偏好命中率算出五维客观基准分，
 * 供「混合评分（客观基线 + AI 定性微调）」与「AI 降级评分」共同使用。
 */
public final class ObjectiveReviewBaseline {

    private ObjectiveReviewBaseline() {
    }

    public record Result(
        int score,
        Map<String, Integer> dimensions,
        RouteBudgetEstimator.Estimate budget,
        double maxMealKm,
        double avgMealKm,
        double avgHotelKm,
        double maxLegKm,
        double avgDailyCommuteMin
    ) {
    }

    public static Result evaluate(PlanningContext context, PlannedRoute route, List<PlanDefect> defects) {
        List<PlanDefect> safeDefects = defects == null ? List.of() : defects;
        List<PlannedDay> days = route == null ? List.of() : route.safeDays();
        RouteBudgetEstimator.Estimate budget = RouteBudgetEstimator.estimate(context, route);

        double maxLegKm = 0;
        double maxInterStopKm = 0;
        long totalCommuteMin = 0;
        int countedDays = 0;
        double mealKmSum = 0;
        double maxMealKm = 0;
        int mealKmCount = 0;
        double hotelKmSum = 0;
        int hotelKmCount = 0;
        List<Double> dailyLoads = new ArrayList<>();
        Set<String> visitedNames = new HashSet<>();
        int totalStops = 0;
        int prefMatchedStops = 0;
        List<String> preferences = context == null
            ? List.of()
            : context.requirements().safePreferences().stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .toList();

        if (context != null) {
            for (PlannedDay day : days) {
                String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                    ? context.dayCities().get(day.dayIndex())
                    : "";
                MapPoi hotel = day.hotelPoiId() == null
                    ? null
                    : context.catalog().hotel(day.hotelPoiId()).orElse(null);
                MapPoint current = hotel != null && hotel.location() != null
                    ? hotel.location()
                    : context.catalog().center(city);
                int dayCommute = 0;
                int dayVisit = 0;
                MapPoint prevStopPt = null;
                MapPoint firstStopPt = null;
                MapPoint lastStopPt = null;

                for (PlannedStop stop : day.safeStops()) {
                    MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                    if (poi == null) {
                        continue;
                    }
                    totalStops++;
                    if (poi.name() != null) {
                        visitedNames.add(poi.name());
                    }
                    if (!preferences.isEmpty() && PreferenceMatcher.matchesAny(poi, preferences)) {
                        prefMatchedStops++;
                    }
                    dayVisit += stop.hasTime()
                        ? Math.max(30, stop.endMinute() - stop.startMinute())
                        : TimelineJudge.estimateVisitMinutes(poi);

                    MapPoint pt = poi.location();
                    if (pt != null && pt.available()) {
                        if (firstStopPt == null) {
                            firstStopPt = pt;
                        }
                        lastStopPt = pt;
                        if (current != null && current.available()) {
                            double km = GeoUtils.km(current, pt);
                            maxLegKm = Math.max(maxLegKm, km);
                            dayCommute += GeoUtils.minutes(current, pt, context.drive());
                        }
                        if (prevStopPt != null) {
                            maxInterStopKm = Math.max(maxInterStopKm, GeoUtils.km(prevStopPt, pt));
                        }
                        if (hotel != null && hotel.location() != null && hotel.location().available()) {
                            hotelKmSum += GeoUtils.km(hotel.location(), pt);
                            hotelKmCount++;
                        }
                        current = pt;
                        prevStopPt = pt;
                    }
                }
                if (hotel != null && hotel.location() != null && hotel.location().available()
                    && current != null && current.available() && !day.safeStops().isEmpty()) {
                    double backKm = GeoUtils.km(current, hotel.location());
                    maxLegKm = Math.max(maxLegKm, backKm);
                    dayCommute += GeoUtils.minutes(current, hotel.location(), context.drive());
                }
                if (!day.safeStops().isEmpty()) {
                    totalCommuteMin += dayCommute;
                    countedDays++;
                    dailyLoads.add((double) (dayVisit + dayCommute));
                }

                List<String> mealIds = day.safeMealPoiIds();
                if (!mealIds.isEmpty()) {
                    MapPoi lunch = context.catalog().restaurant(mealIds.get(0)).orElse(null);
                    if (lunch != null && lunch.location() != null && lunch.location().available() && firstStopPt != null) {
                        double km = GeoUtils.km(firstStopPt, lunch.location());
                        mealKmSum += km;
                        maxMealKm = Math.max(maxMealKm, km);
                        mealKmCount++;
                    }
                }
                if (mealIds.size() > 1) {
                    MapPoi dinner = context.catalog().restaurant(mealIds.get(1)).orElse(null);
                    if (dinner != null && dinner.location() != null && dinner.location().available()) {
                        double km = Double.MAX_VALUE;
                        if (lastStopPt != null) {
                            km = Math.min(km, GeoUtils.km(lastStopPt, dinner.location()));
                        }
                        if (hotel != null && hotel.location() != null && hotel.location().available()) {
                            km = Math.min(km, GeoUtils.km(hotel.location(), dinner.location()));
                        }
                        if (km < Double.MAX_VALUE) {
                            mealKmSum += km;
                            maxMealKm = Math.max(maxMealKm, km);
                            mealKmCount++;
                        }
                    }
                }
            }
        }

        double avgCommute = countedDays == 0 ? 0 : (double) totalCommuteMin / countedDays;
        double avgMealKm = mealKmCount == 0 ? 0 : mealKmSum / mealKmCount;
        double avgHotelKm = hotelKmCount == 0 ? 0 : hotelKmSum / hotelKmCount;
        boolean drive = context != null && context.drive();

        int feasibility = computeFeasibility(safeDefects, maxInterStopKm, drive);
        int reasonableness = computeReasonableness(avgCommute, maxLegKm, avgMealKm, avgHotelKm, dailyLoads, drive);
        int timeFit = computeTimeFit(safeDefects);
        int budgetFit = computeBudgetFit(budget);
        int adaptation = computeAdaptation(context, days, visitedNames, totalStops, prefMatchedStops, preferences, safeDefects);

        Map<String, Integer> dimensions = new LinkedHashMap<>();
        dimensions.put("feasibility", feasibility);
        dimensions.put("reasonableness", reasonableness);
        dimensions.put("time_fit", timeFit);
        dimensions.put("budget_fit", budgetFit);
        dimensions.put("adaptation", adaptation);

        int weighted = weightedScore(dimensions);
        return new Result(weighted, dimensions, budget, maxMealKm, avgMealKm, avgHotelKm, maxLegKm, avgCommute);
    }

    /** 固定权重公式：保证总分与五维分严格一致。 */
    public static int weightedScore(Map<String, Integer> dimensions) {
        if (dimensions == null || dimensions.isEmpty()) {
            return 0;
        }
        int f = dimensions.getOrDefault("feasibility", 80);
        int r = dimensions.getOrDefault("reasonableness", 80);
        int t = dimensions.getOrDefault("time_fit", 80);
        int b = dimensions.getOrDefault("budget_fit", 80);
        int a = dimensions.getOrDefault("adaptation", 80);
        double weighted = f * 0.25 + r * 0.25 + t * 0.20 + b * 0.15 + a * 0.15;
        return clamp((int) Math.round(weighted));
    }

    private static int computeFeasibility(List<PlanDefect> defects, double maxInterStopKm, boolean drive) {
        int score = 100;
        for (PlanDefect d : defects) {
            if (d == null) {
                continue;
            }
            if ("high".equalsIgnoreCase(d.severity())) {
                score -= 22;
            } else if ("MEAL_CLOSED".equalsIgnoreCase(d.code())) {
                score -= 10;
            } else if ("medium".equalsIgnoreCase(d.severity())
                && !"DAY_OVERRUN".equalsIgnoreCase(d.code())
                && !"WALKING_LOAD_HIGH".equalsIgnoreCase(d.code())
                && !"MEAL_WINDOW_MISS".equalsIgnoreCase(d.code())) {
                score -= 8;
            }
        }
        double longLimit = drive ? 35.0 : 18.0;
        double extremeLimit = drive ? 55.0 : 28.0;
        if (maxInterStopKm > extremeLimit) {
            score -= 16;
        } else if (maxInterStopKm > longLimit) {
            score -= 8;
        }
        return clamp(score);
    }

    private static int computeReasonableness(
        double avgCommute,
        double maxLegKm,
        double avgMealKm,
        double avgHotelKm,
        List<Double> dailyLoads,
        boolean drive
    ) {
        int score = 98;
        if (avgCommute > 65) {
            score -= (int) Math.min(36, Math.round((avgCommute - 65) * 0.28));
        }
        double legWarn = drive ? 25.0 : 12.0;
        double legBad = drive ? 42.0 : 20.0;
        if (maxLegKm > legBad) {
            score -= 14;
        } else if (maxLegKm > legWarn) {
            score -= 7;
        }
        if (avgMealKm > 3.5) {
            score -= 18;
        } else if (avgMealKm > 2.2) {
            score -= 10;
        } else if (avgMealKm > 1.5) {
            score -= 4;
        }
        double hotelWarn = drive ? 9.0 : 5.5;
        double hotelBad = drive ? 15.0 : 9.0;
        if (avgHotelKm > hotelBad) {
            score -= 14;
        } else if (avgHotelKm > hotelWarn) {
            score -= 6;
        }
        if (dailyLoads.size() >= 2) {
            double avg = dailyLoads.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = dailyLoads.stream().mapToDouble(v -> (v - avg) * (v - avg)).average().orElse(0);
            if (Math.sqrt(var) > 120) {
                score -= 6;
            }
        }
        return clamp(score);
    }

    private static int computeTimeFit(List<PlanDefect> defects) {
        int score = 98;
        for (PlanDefect d : defects) {
            if (d == null || d.code() == null) {
                continue;
            }
            switch (d.code().toUpperCase()) {
                case "OPEN_TIME_CONFLICT", "EMPTY_DAY" -> score -= 20;
                case "DAY_OVERRUN" -> score -= 12;
                case "WALKING_LOAD_HIGH" -> score -= 10;
                case "MEAL_WINDOW_MISS" -> score -= 8;
                case "MEAL_CLOSED" -> score -= 6;
                default -> {
                    if ("high".equalsIgnoreCase(d.severity())) {
                        score -= 10;
                    }
                }
            }
        }
        return clamp(score);
    }

    private static int computeBudgetFit(RouteBudgetEstimator.Estimate budget) {
        if (budget == null || !budget.hasTarget()) {
            return 92;
        }
        double ratio = budget.ratio();
        if (ratio <= 1.0) {
            return ratio < 0.35 ? 86 : 96;
        }
        if (ratio <= 1.08) {
            return 88;
        }
        if (ratio <= 1.18) {
            return 76;
        }
        if (ratio <= 1.30) {
            return 62;
        }
        if (ratio <= 1.50) {
            return 45;
        }
        return clamp((int) Math.round(45 - (ratio - 1.50) * 40));
    }

    private static int computeAdaptation(
        PlanningContext context,
        List<PlannedDay> days,
        Set<String> visitedNames,
        int totalStops,
        int prefMatchedStops,
        List<String> preferences,
        List<PlanDefect> defects
    ) {
        if (context == null) {
            return 90;
        }
        int score = 94;
        Set<String> enforcedMustSee = new LinkedHashSet<>();
        for (String item : context.requirements().safeMustSee()) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String trimmed = item.trim();
            boolean inCatalog = context.dayCities().stream().distinct().anyMatch(city ->
                context.catalog().attractionIds(city).stream().anyMatch(id ->
                    context.catalog().attraction(id)
                        .map(MapPoi::name)
                        .filter(name -> name != null && name.contains(trimmed))
                        .isPresent()));
            if (inCatalog) {
                enforcedMustSee.add(trimmed);
            }
        }
        for (String required : enforcedMustSee) {
            boolean hit = visitedNames.stream().anyMatch(n -> n.contains(required));
            if (!hit) {
                score -= 25;
            }
        }
        for (String avoid : context.requirements().safeAvoid()) {
            if (avoid == null || avoid.isBlank()) {
                continue;
            }
            String trimmed = avoid.trim();
            if (visitedNames.stream().anyMatch(n -> n.contains(trimmed))) {
                score -= 25;
            }
        }
        if (!preferences.isEmpty() && totalStops > 0) {
            double hitRate = (double) prefMatchedStops / totalStops;
            if (hitRate >= 0.6) {
                score += 4;
            } else if (hitRate >= 0.35) {
                score -= 4;
            } else if (hitRate > 0) {
                score -= 10;
            } else {
                score -= 18;
            }
        }
        boolean sensitiveCompanion = context.requirements().safeCompanions().hasElderly()
            || context.requirements().safeCompanions().hasChild();
        if (sensitiveCompanion) {
            long loadWarnings = defects.stream()
                .filter(d -> d != null && "WALKING_LOAD_HIGH".equalsIgnoreCase(d.code()))
                .count();
            score -= (int) (loadWarnings * 10);
        }
        // 雨天室内适配 & 法定节假日客流节奏评估（实时天气/日历存在时生效）
        int rainPenalty = 0;
        int rainBonus = 0;
        int holidayPenalty = 0;
        for (PlannedDay day : days) {
            int dayIdx = day.dayIndex();
            String city = dayIdx >= 0 && dayIdx < context.dayCities().size() ? context.dayCities().get(dayIdx) : "";
            if (context.isHeavyRainDay(dayIdx) && !day.safeStops().isEmpty()) {
                boolean hasIndoor = false;
                boolean hasPureOutdoor = false;
                for (PlannedStop stop : day.safeStops()) {
                    MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                    if (PlanningSignalSupport.isIndoorFriendly(poi)) {
                        hasIndoor = true;
                    } else if (PlanningSignalSupport.isPureOutdoor(poi)) {
                        hasPureOutdoor = true;
                    }
                }
                if (!hasIndoor && hasPureOutdoor) {
                    rainPenalty = Math.min(15, rainPenalty + 6);
                } else if (hasIndoor) {
                    rainBonus = Math.min(4, rainBonus + 2);
                }
            }
            if (context.isStatutoryHoliday(dayIdx)) {
                long hqCount = day.safeStops().stream()
                    .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
                    .filter(p -> p != null && PlanningSignalSupport.isHighQueueReservationSpot(
                        p, context.spotFact(city, p.name())))
                    .count();
                if (day.safeStops().size() >= 4 || hqCount >= 2) {
                    holidayPenalty = Math.min(8, holidayPenalty + 4);
                }
            }
        }
        // 4 档连锁酒店可靠度与档次适配评估（非民宿偏好下奖励命中知名连锁，避免杂牌低分店或严重错档）
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(
            context.requirements().safeAccommodation(),
            context.requirements().safeBudget(),
            context.totalDays()
        );
        if (targetTier.isChainTier() && !days.isEmpty()) {
            int hotelDays = 0;
            int chainHitDays = 0;
            int exactTierDays = 0;
            for (PlannedDay day : days) {
                MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
                if (hotel == null) {
                    continue;
                }
                hotelDays++;
                int bucket = HotelBrandCatalog.chainPriorityBucket(hotel, targetTier);
                if (bucket <= 1) {
                    chainHitDays++;
                }
                if (bucket == 0) {
                    exactTierDays++;
                }
            }
            if (hotelDays > 0) {
                if (exactTierDays == hotelDays) {
                    score += 2;
                } else if (chainHitDays == 0) {
                    score -= 3;
                }
            }
        }
        score = score - rainPenalty + rainBonus - holidayPenalty;
        return clamp(score);
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }
}
