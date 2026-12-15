package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 路线质量评分（算法口径）：先判硬约束，再算 0~100 多维软评分。
 *
 * <p>九维合计 100 分：commute(22) + rating(14) + preference(12) + balance(8)
 * + meal(10) + hotel(10) + must_see(6) + budget(10) + feasibility(8)。
 */
@Component
public class RouteQualityScorer {

    private static final int COMMUTE_FULL_MINUTES = 180;
    private static final double MEAL_FULL_KM = 4.0;
    private static final double HOTEL_FULL_KM_TRANSIT = 10.0;
    private static final double HOTEL_FULL_KM_DRIVE = 14.0;

    private final TicketPriceCatalog ticketPrices;

    public RouteQualityScorer() {
        this(null);
    }

    @Autowired
    public RouteQualityScorer(@Autowired(required = false) TicketPriceCatalog ticketPrices) {
        this.ticketPrices = ticketPrices;
    }

    public RouteScore score(PlanningContext context, PlannedRoute route) {
        List<PlannedDay> days = route == null ? List.of() : route.safeDays();
        Map<String, Integer> breakdown = new LinkedHashMap<>();
        breakdown.put("commute", commuteScore(context, days));
        breakdown.put("rating", ratingScore(context, days));
        breakdown.put("preference", preferenceScore(context, days));
        breakdown.put("balance", balanceScore(context, days));
        breakdown.put("meal", mealScore(context, days));
        breakdown.put("hotel", hotelScore(context, days));
        breakdown.put("must_see", mustSeeScore(context, days));
        breakdown.put("budget", budgetScore(context, route));
        breakdown.put("feasibility", feasibilityScore(context, route));
        int total = breakdown.values().stream().mapToInt(Integer::intValue).sum();
        return new RouteScore(total, breakdown, hardValid(context, days));
    }

    /** 硬约束：任何一条不满足，路线直接判为不可用。 */
    boolean hardValid(PlanningContext context, List<PlannedDay> days) {
        int totalDays = context.dayCities().size();
        if (days.isEmpty() || days.size() != totalDays) {
            return false;
        }
        int maxStops = context.requirements().maxStopsPerDay();
        Set<String> seen = new HashSet<>();
        Set<String> mustSee = enforcedMustSee(context);
        List<String> avoid = context.requirements().safeAvoid();
        for (PlannedDay day : days) {
            if (day.dayIndex() < 0 || day.dayIndex() >= totalDays) {
                return false;
            }
            String city = context.dayCities().get(day.dayIndex());
            List<PlannedStop> stops = day.safeStops();
            if (stops.isEmpty() || stops.size() > maxStops) {
                return false;
            }
            if (day.safeMealPoiIds().size() < 2) {
                return false;
            }
            for (PlannedStop stop : stops) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null || !city.equals(context.catalog().cityOfAttraction(stop.poiId()))) {
                    return false;
                }
                if (!seen.add(stop.poiId())) {
                    return false;
                }
                String name = poi.name() == null ? "" : poi.name();
                if (avoid.stream().anyMatch(item -> !item.isBlank() && name.contains(item.trim()))) {
                    return false;
                }
                mustSee.removeIf(item -> name.contains(item));
            }
        }
        return mustSee.isEmpty();
    }

    /** 只强制校验「候选池里确实存在」的必去项，避免无法满足的文本要求让路线永远无效。 */
    Set<String> enforcedMustSee(PlanningContext context) {
        Set<String> result = new LinkedHashSet<>();
        for (String item : context.requirements().safeMustSee()) {
            if (item == null || item.isBlank()) {
                continue;
            }
            if (anyCatalogMatch(context, item)) {
                result.add(item.trim());
            }
        }
        return result;
    }

    private boolean anyCatalogMatch(PlanningContext context, String item) {
        for (String city : context.dayCities().stream().distinct().toList()) {
            for (String id : context.catalog().attractionIds(city)) {
                MapPoi poi = context.catalog().attraction(id).orElse(null);
                if (poi != null && poi.name() != null && poi.name().contains(item.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 通勤 22 分 = 日均通勤（14 分） + 最差单段惩罚（5 分） + 动线顺路度（3 分）。
     * 避免某一天出现极长跨城绕路被其余轻松天稀释。
     */
    private int commuteScore(PlanningContext context, List<PlannedDay> days) {
        long totalMinutes = 0;
        int countedDays = 0;
        int maxLegMinutes = 0;
        double detourSum = 0;
        int detourDays = 0;

        for (PlannedDay day : days) {
            if (day.safeStops().isEmpty()) {
                continue;
            }
            String city = cityOf(context, day);
            MapPoi hotel = hotelOf(context, day);
            MapPoint current = hotel != null ? hotel.location() : context.catalog().center(city);
            int minutes = 0;
            List<MapPoint> stopPoints = new ArrayList<>();
            for (PlannedStop stop : day.safeStops()) {
                MapPoint point = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
                if (point != null) {
                    int leg = GeoUtils.minutes(current, point, context.drive());
                    minutes += leg;
                    maxLegMinutes = Math.max(maxLegMinutes, leg);
                    current = point;
                    stopPoints.add(point);
                }
            }
            if (hotel != null && current != null) {
                int back = GeoUtils.minutes(current, hotel.location(), context.drive());
                minutes += back;
                maxLegMinutes = Math.max(maxLegMinutes, back);
            }
            totalMinutes += minutes;
            countedDays++;

            if (stopPoints.size() >= 2) {
                double pathKm = 0;
                for (int i = 1; i < stopPoints.size(); i++) {
                    pathKm += GeoUtils.km(stopPoints.get(i - 1), stopPoints.get(i));
                }
                double directKm = GeoUtils.km(stopPoints.getFirst(), stopPoints.getLast());
                double compactLimit = context.drive() ? 14.0 : 8.0;
                if (pathKm <= compactLimit) {
                    detourSum += 1.0;
                } else {
                    double ratio = directKm < 0.5 ? pathKm / compactLimit : pathKm / Math.max(0.5, directKm);
                    detourSum += Math.max(0.0, Math.min(1.0, 2.0 - ratio));
                }
                detourDays++;
            }
        }
        if (countedDays == 0) {
            return 0;
        }
        double average = (double) totalMinutes / countedDays;
        int avgScore = clamp((int) Math.round(14 * Math.max(0, 1 - average / COMMUTE_FULL_MINUTES)), 14);
        int worstLegScore;
        if (maxLegMinutes <= 30) {
            worstLegScore = 5;
        } else if (maxLegMinutes <= 45) {
            worstLegScore = 4;
        } else if (maxLegMinutes <= 60) {
            worstLegScore = 3;
        } else if (maxLegMinutes <= 75) {
            worstLegScore = 2;
        } else if (maxLegMinutes <= 95) {
            worstLegScore = 1;
        } else {
            worstLegScore = 0;
        }
        int smoothScore = detourDays == 0
            ? 3
            : clamp((int) Math.round(3.0 * (detourSum / detourDays)), 3);
        return clamp(avgScore + worstLegScore + smoothScore, 22);
    }

    /** 评分 14 分：将高德评分映射到 [3.5, 5.0] 有效区间拉开梯度，缺省给中性 4.2。 */
    private int ratingScore(PlanningContext context, List<PlannedDay> days) {
        double sum = 0;
        int count = 0;
        for (PlannedDay day : days) {
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                sum += rating(poi);
                count++;
            }
        }
        if (count == 0) {
            return 0;
        }
        double avg = sum / count;
        double normalized = Math.max(0.0, Math.min(1.0, (avg - 3.5) / 1.5));
        return clamp((int) Math.round(14.0 * normalized), 14);
    }

    /** 偏好 12 分：通过同义词映射判断命中率，70% 以上景点命中即给满分。 */
    private int preferenceScore(PlanningContext context, List<PlannedDay> days) {
        List<String> preferences = context.requirements().safePreferences().stream()
            .filter(item -> item != null && !item.isBlank())
            .map(String::trim)
            .toList();
        if (preferences.isEmpty()) {
            return 12;
        }
        int matched = 0;
        int count = 0;
        for (PlannedDay day : days) {
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                count++;
                if (PreferenceMatcher.matchesAny(poi, preferences)) {
                    matched++;
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        double coverage = Math.min(1.0, matched / Math.max(1.0, count * 0.7));
        return clamp((int) Math.round(12.0 * coverage), 12);
    }

    /** 均衡 8 分：衡量每天「游览 + 通勤」总负荷标准差，不再惩罚“大景区单日 1 站 + 市区 2 站”。 */
    private int balanceScore(PlanningContext context, List<PlannedDay> days) {
        List<Double> loads = new ArrayList<>();
        for (PlannedDay day : days) {
            if (day.safeStops().isEmpty()) {
                loads.add(0.0);
                continue;
            }
            String city = cityOf(context, day);
            MapPoi hotel = hotelOf(context, day);
            MapPoint current = hotel != null ? hotel.location() : context.catalog().center(city);
            int load = 0;
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                load += GeoUtils.minutes(current, poi.location(), context.drive());
                load += stop.hasTime()
                    ? Math.max(30, stop.endMinute() - stop.startMinute())
                    : TimelineJudge.estimateVisitMinutes(poi);
                current = poi.location();
            }
            if (hotel != null && current != null) {
                load += GeoUtils.minutes(current, hotel.location(), context.drive());
            }
            loads.add((double) load);
        }
        if (loads.isEmpty()) {
            return 0;
        }
        if (loads.size() == 1) {
            return 8;
        }
        double avg = loads.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double variance = loads.stream()
            .mapToDouble(v -> (v - avg) * (v - avg))
            .average()
            .orElse(0);
        double stddev = Math.sqrt(variance);
        if (stddev <= 60) {
            return 8;
        }
        double ratio = Math.max(0.0, 1.0 - (stddev - 60.0) / 160.0);
        return clamp((int) Math.round(8.0 * ratio), 8);
    }

    /** 餐食 10 分：收紧距离曲线（<=0.8km 满分，2km 75%，>=4km 0 分）。 */
    private int mealScore(PlanningContext context, List<PlannedDay> days) {
        double scoreSum = 0;
        int count = 0;
        for (PlannedDay day : days) {
            List<String> meals = day.safeMealPoiIds();
            if (meals.isEmpty()) {
                continue;
            }
            String city = cityOf(context, day);
            MapPoi lunch = context.catalog().restaurant(meals.get(0)).orElse(null);
            MapPoint firstStop = day.safeStops().isEmpty()
                ? null
                : context.catalog().attraction(day.safeStops().getFirst().poiId()).map(MapPoi::location).orElse(null);
            if (lunch != null && firstStop != null) {
                scoreSum += mealProximity(GeoUtils.km(firstStop, lunch.location()));
                count++;
            }
            if (meals.size() > 1) {
                MapPoi dinner = context.catalog().restaurant(meals.get(1)).orElse(null);
                MapPoi hotel = hotelOf(context, day);
                MapPoint lastStop = day.safeStops().isEmpty()
                    ? null
                    : context.catalog().attraction(day.safeStops().getLast().poiId()).map(MapPoi::location).orElse(null);
                MapPoint hotelPt = hotel != null ? hotel.location() : context.catalog().center(city);
                if (dinner != null) {
                    double km = hotelPt != null ? GeoUtils.km(hotelPt, dinner.location()) : Double.MAX_VALUE;
                    if (lastStop != null) {
                        km = Math.min(km, GeoUtils.km(lastStop, dinner.location()));
                    }
                    if (km < Double.MAX_VALUE) {
                        scoreSum += mealProximity(km);
                        count++;
                    }
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        return clamp((int) Math.round(10.0 * (scoreSum / count)), 10);
    }

    private double mealProximity(double km) {
        if (km <= 0.8) {
            return 1.0;
        }
        if (km <= 2.0) {
            return 1.0 - 0.25 * (km - 0.8) / 1.2;
        }
        if (km >= MEAL_FULL_KM) {
            return 0.0;
        }
        return 0.75 * (1.0 - (km - 2.0) / (MEAL_FULL_KM - 2.0));
    }

    /** 酒店 10 分：重心距离（8 分，<=2.5km 满分） + 4 档连锁品牌可靠度与档次匹配（2 分）。 */
    private int hotelScore(PlanningContext context, List<PlannedDay> days) {
        double sum = 0;
        int count = 0;
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(
            context.requirements().safeAccommodation(),
            context.requirements().safeBudget(),
            context.totalDays()
        );
        double reliabilitySum = 0;
        int hotelDays = 0;
        for (PlannedDay day : days) {
            MapPoi hotel = hotelOf(context, day);
            if (hotel == null) {
                continue;
            }
            hotelDays++;
            if (!targetTier.isChainTier()) {
                reliabilitySum += rating(hotel) >= 4.5 ? 2.0 : 1.0;
            } else {
                int bucket = HotelBrandCatalog.chainPriorityBucket(hotel, targetTier);
                if (bucket == 0) {
                    reliabilitySum += 2.0;
                } else if (bucket == 1) {
                    reliabilitySum += 1.5;
                } else if (bucket == 2) {
                    reliabilitySum += 1.0;
                } else {
                    reliabilitySum += rating(hotel) >= 4.7 ? 1.0 : 0.0;
                }
            }
            for (PlannedStop stop : day.safeStops()) {
                MapPoint point = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
                if (point != null) {
                    sum += GeoUtils.km(hotel.location(), point);
                    count++;
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        double average = sum / count;
        int distancePts;
        if (average <= 2.5) {
            distancePts = 8;
        } else {
            double fullKm = context.drive() ? HOTEL_FULL_KM_DRIVE : HOTEL_FULL_KM_TRANSIT;
            double ratio = Math.max(0.0, 1.0 - (average - 2.5) / (fullKm - 2.5));
            distancePts = clamp((int) Math.round(8.0 * ratio), 8);
        }
        int chainPts = hotelDays == 0 ? 0 : clamp((int) Math.round(reliabilitySum / hotelDays), 2);
        return clamp(distancePts + chainPts, 10);
    }

    /** 必去/远郊 6 分：必去全覆盖 4 分 + 远郊日不超限 2 分。 */
    private int mustSeeScore(PlanningContext context, List<PlannedDay> days) {
        Set<String> required = enforcedMustSee(context);
        Set<String> names = new HashSet<>();
        for (PlannedDay day : days) {
            for (PlannedStop stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId()).map(MapPoi::name).ifPresent(names::add);
            }
        }
        boolean covered = required.stream()
            .allMatch(item -> names.stream().anyMatch(name -> name != null && name.contains(item)));
        int coverage = covered ? 4 : 0;
        int remoteDays = 0;
        for (PlannedDay day : days) {
            if (isRemoteDay(context, day)) {
                remoteDays++;
            }
        }
        int remote = remoteDays <= PlanningGeoPolicy.maxRemoteDays(context.dayCities().size()) ? 2 : 0;
        return coverage + remote;
    }

    /** 预算 10 分：基于与 PlanAssembler 同口径的真实估算花费对比目标预算。 */
    private int budgetScore(PlanningContext context, PlannedRoute route) {
        if (route == null || route.safeDays().isEmpty()) {
            return 0;
        }
        RouteBudgetEstimator.Estimate estimate = RouteBudgetEstimator.estimate(context, route, ticketPrices);
        if (!estimate.hasTarget()) {
            return 10;
        }
        double ratio = estimate.ratio();
        if (ratio <= 1.0) {
            return ratio < 0.35 ? 8 : 10;
        }
        if (ratio <= 1.10) {
            return 8;
        }
        if (ratio <= 1.25) {
            return 5;
        }
        if (ratio <= 1.45) {
            return 2;
        }
        return 0;
    }

    /** 可行性 8 分：按确定性时间轴仿真扣分（高危 -4，中危 -2），叠加暴雨天无室内兜底轻微扣分（最多 -2）。 */
    private int feasibilityScore(PlanningContext context, PlannedRoute route) {
        if (route == null || route.safeDays().isEmpty()) {
            return 0;
        }
        List<PlanDefect> timelineDefects = TimelineJudge.check(context, route);
        int score = 8;
        for (PlanDefect defect : timelineDefects) {
            if ("high".equalsIgnoreCase(defect.severity())) {
                score -= 4;
            } else if ("medium".equalsIgnoreCase(defect.severity())) {
                score -= 2;
            }
        }
        int heavyRainOutdoorPenalty = 0;
        for (PlannedDay day : route.safeDays()) {
            if (!context.isHeavyRainDay(day.dayIndex()) || day.safeStops().isEmpty()) {
                continue;
            }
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
                heavyRainOutdoorPenalty = Math.min(2, heavyRainOutdoorPenalty + 1);
            }
        }
        score -= heavyRainOutdoorPenalty;
        return clamp(score, 8);
    }

    private boolean isRemoteDay(PlanningContext context, PlannedDay day) {
        MapPoi hotel = hotelOf(context, day);
        MapPoint anchor = hotel != null ? hotel.location() : context.catalog().center(cityOf(context, day));
        for (PlannedStop stop : day.safeStops()) {
            MapPoint point = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
            if (PlanningGeoPolicy.remote(context.drive(), anchor, point)) {
                return true;
            }
        }
        return false;
    }

    private MapPoi hotelOf(PlanningContext context, PlannedDay day) {
        return day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
    }

    private String cityOf(PlanningContext context, PlannedDay day) {
        return day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
            ? context.dayCities().get(day.dayIndex())
            : "";
    }

    private double rating(MapPoi poi) {
        if (poi.rating() == null || poi.rating().isBlank()) {
            return 4.2;
        }
        try {
            double parsed = Double.parseDouble(poi.rating().trim());
            return parsed <= 0 ? 4.2 : parsed;
        } catch (NumberFormatException ex) {
            return 4.2;
        }
    }

    private int clamp(int value, int max) {
        return Math.max(0, Math.min(max, value));
    }
}
