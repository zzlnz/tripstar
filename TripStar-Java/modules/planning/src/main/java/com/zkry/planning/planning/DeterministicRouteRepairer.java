package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
import com.zkry.planning.support.PlanningSignalSupport;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 确定性修复器：只修结构性问题（空天、超量、重复、必去缺失、避开、餐食、单程过长）。
 *
 * <p>在确定性校验之后、AI 审核之前执行；AI 修复只处理剩余的定性/偏好问题。
 */
@Component
public class DeterministicRouteRepairer {

    private static final Logger log = LoggerFactory.getLogger(DeterministicRouteRepairer.class);
    private static final int DEFAULT_MIN_STOPS = 2;

    private final RouteSkeletonBuilder skeletonBuilder;

    public DeterministicRouteRepairer(RouteSkeletonBuilder skeletonBuilder) {
        this.skeletonBuilder = skeletonBuilder;
    }

    /**
     * 修复结构缺陷；即使缺陷列表为空也会做一次结构归一化（补足每日最少景点、餐食）。
     *
     * @return 修复后的路线与改动天数；未改动时返回原路线实例。
     */
    public RepairOutcome repair(PlanningContext context, PlannedRoute route, List<PlanDefect> defects) {
        if (context.dayCities().isEmpty()) {
            return new RepairOutcome(route, 0);
        }
        RouteSkeleton skeleton = skeletonBuilder.build(context);
        List<MutableDay> days = initDays(context, route, skeleton);
        removeInvalid(context, days);
        trimOverflow(context, days, skeleton);
        Set<String> used = collectUsed(days);
        fillUnderflow(context, days, skeleton, used);
        insertMustSee(context, days, skeleton, used);
        fixLongLegs(context, days, skeleton, used);
        fillMeals(context, days);
        List<PlannedDay> repaired = days.stream().map(MutableDay::toDay).toList();
        int changedDays = countChangedDays(route.safeDays(), repaired);
        if (changedDays == 0) {
            log.info("[PlanV2][AutoFix] 无确定性修复项 defects={}", defects == null ? 0 : defects.size());
            return new RepairOutcome(route, 0);
        }
        log.info("[PlanV2][AutoFix] 确定性修复完成 defects={} changedDays={}",
            defects == null ? 0 : defects.size(), changedDays);
        return new RepairOutcome(new PlannedRoute(repaired, route.strategyId(), route.safeTitle()), changedDays);
    }

    /** 修复结果：fixed 为改动过的天数（0 表示无需改动）。 */
    public record RepairOutcome(PlannedRoute route, int fixed) {
    }

    private List<MutableDay> initDays(PlanningContext context, PlannedRoute route, RouteSkeleton skeleton) {
        int totalDays = context.dayCities().size();
        List<MutableDay> days = new ArrayList<>();
        for (int index = 0; index < totalDays; index++) {
            PlannedDay existing = null;
            for (PlannedDay day : route.safeDays()) {
                if (day.dayIndex() == index) {
                    existing = day;
                    break;
                }
            }
            DaySkeleton daySkeleton = skeleton.day(index);
            String hotelId = existing == null ? null : existing.hotelPoiId();
            if (hotelId == null || context.catalog().hotel(hotelId).isEmpty()) {
                hotelId = daySkeleton == null ? null : daySkeleton.hotelId();
            }
            if (hotelId == null || context.catalog().hotel(hotelId).isEmpty()) {
                hotelId = context.catalog().hotelIds(context.dayCities().get(index)).stream().findFirst().orElse(null);
            }
            if (existing == null) {
                days.add(new MutableDay(index, new ArrayList<>(), new ArrayList<>(), hotelId,
                    context.dayCities().get(index), "", ""));
            } else {
                days.add(new MutableDay(index, new ArrayList<>(existing.safeStops().stream()
                    .map(PlannedStop::poiId).toList()), new ArrayList<>(existing.safeMealPoiIds()),
                    hotelId, existing.safeTheme(), existing.safeNarrative(), existing.safeBreakfastPoiId()));
            }
        }
        return days;
    }

    /** 移除未知/跨城/避开/重复的景点。 */
    private void removeInvalid(PlanningContext context, List<MutableDay> days) {
        Set<String> used = new HashSet<>();
        for (MutableDay day : days) {
            String city = context.dayCities().get(day.dayIndex);
            List<String> kept = new ArrayList<>();
            for (String id : day.stopIds) {
                MapPoi poi = context.catalog().attraction(id).orElse(null);
                if (poi == null || !city.equals(context.catalog().cityOfAttraction(id))) {
                    continue;
                }
                if (avoided(context, poi) || !used.add(id)) {
                    continue;
                }
                kept.add(id);
            }
            day.mealIds.removeIf(id -> !context.catalog().restaurantIds(city).contains(id));
            day.stopIds = kept;
        }
    }

    /** 超量：保留必去与高评分点，裁到该天上限。 */
    private void trimOverflow(PlanningContext context, List<MutableDay> days, RouteSkeleton skeleton) {
        for (MutableDay day : days) {
            DaySkeleton quota = skeleton.day(day.dayIndex);
            int max = quota == null ? context.requirements().maxStopsPerDay() : quota.maxStops();
            if (day.stopIds.size() <= max) {
                continue;
            }
            List<String> locked = quota == null ? List.of() : quota.safeLocked();
            List<String> sorted = new ArrayList<>(day.stopIds);
            sorted.sort(Comparator
                .comparingInt((String id) -> locked.contains(id) ? 0 : 1)
                .thenComparingDouble(id -> -rating(context, id))
                .thenComparingDouble(id -> distanceToAnchor(context, day, id)));
            day.stopIds = new ArrayList<>(sorted.subList(0, max));
        }
    }

    /** 空天/不足：优先同片区近距离高分景点，禁止从跨区远端（>10km）盲目抓取普通步行街凑数。 */
    private void fillUnderflow(
        PlanningContext context,
        List<MutableDay> days,
        RouteSkeleton skeleton,
        Set<String> used
    ) {
        double tightKm = context.drive() ? 10.0 : 6.0;
        double maxFillKm = context.drive() ? 15.0 : 10.0;
        for (MutableDay day : days) {
            String city = context.dayCities().get(day.dayIndex);
            DaySkeleton quota = skeleton.day(day.dayIndex);
            int min = quota == null ? DEFAULT_MIN_STOPS : quota.minStops();
            if (day.stopIds.size() >= min) {
                continue;
            }
            boolean hasExisting = !day.stopIds.isEmpty();
            List<String> ordered = new ArrayList<>();
            if (quota != null) {
                ordered.addAll(quota.safeShortlist());
            }
            ordered.addAll(sortedCityCandidates(context, city));
            List<Double> thresholds = hasExisting
                ? List.of(tightKm, maxFillKm)
                : List.of(Double.MAX_VALUE);
            for (double maxKm : thresholds) {
                if (day.stopIds.size() >= min) {
                    break;
                }
                for (String id : ordered) {
                    if (day.stopIds.size() >= min) {
                        break;
                    }
                    if (used.contains(id)) {
                        continue;
                    }
                    MapPoi poi = context.catalog().attraction(id).orElse(null);
                    if (poi == null || avoided(context, poi) || !city.equals(context.catalog().cityOfAttraction(id))) {
                        continue;
                    }
                    if (hasExisting && distanceToAnchor(context, day, poi.location()) > maxKm) {
                        continue;
                    }
                    day.stopIds.add(id);
                    used.add(id);
                }
            }
        }
    }

    /** 必去缺失：插到离必去点最近、且同城的未满员天；满员则替换该天评分最低的非必去点。 */
    private void insertMustSee(
        PlanningContext context,
        List<MutableDay> days,
        RouteSkeleton skeleton,
        Set<String> used
    ) {
        for (String item : context.requirements().safeMustSee()) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String name = item.trim();
            String candidateId = null;
            String candidateCity = null;
            for (String city : context.dayCities().stream().distinct().toList()) {
                for (String id : context.catalog().attractionIds(city)) {
                    MapPoi poi = context.catalog().attraction(id).orElse(null);
                    if (poi != null && poi.name() != null && poi.name().contains(name)) {
                        candidateId = id;
                        candidateCity = city;
                        break;
                    }
                }
                if (candidateId != null) {
                    break;
                }
            }
            if (candidateId == null) {
                continue;
            }
            String mustSeeId = candidateId;
            boolean present = days.stream().anyMatch(day -> day.stopIds.contains(mustSeeId));
            if (present) {
                continue;
            }
            String city = candidateCity;
            MapPoint mustPoint = context.catalog().attraction(mustSeeId).map(MapPoi::location).orElse(null);
            MutableDay target = null;
            double bestKm = Double.MAX_VALUE;
            for (MutableDay day : days) {
                if (!context.dayCities().get(day.dayIndex).equals(city)) {
                    continue;
                }
                DaySkeleton quota = skeleton.day(day.dayIndex);
                int max = quota == null ? context.requirements().maxStopsPerDay() : quota.maxStops();
                if (day.stopIds.size() >= max) {
                    continue;
                }
                double km = distanceToAnchor(context, day, mustPoint);
                if (km < bestKm) {
                    bestKm = km;
                    target = day;
                }
            }
            if (target == null) {
                target = nearestDay(context, days, city, mustPoint);
            }
            if (target == null) {
                continue;
            }
            DaySkeleton quota = skeleton.day(target.dayIndex);
            int max = quota == null ? context.requirements().maxStopsPerDay() : quota.maxStops();
            if (target.stopIds.size() >= max && !target.stopIds.isEmpty()) {
                String lowest = target.stopIds.stream()
                    .min(Comparator.comparingDouble(id -> rating(context, id)))
                    .orElse(null);
                if (lowest != null && !quotaSafe(quota, lowest)) {
                    used.remove(lowest);
                    target.stopIds.remove(lowest);
                }
            }
            target.stopIds.add(mustSeeId);
            used.add(mustSeeId);
        }
    }

    private MutableDay nearestDay(PlanningContext context, List<MutableDay> days, String city, MapPoint point) {
        MutableDay target = null;
        double bestKm = Double.MAX_VALUE;
        for (MutableDay day : days) {
            if (!context.dayCities().get(day.dayIndex).equals(city)) {
                continue;
            }
            double km = distanceToAnchor(context, day, point);
            if (km < bestKm) {
                bestKm = km;
                target = day;
            }
        }
        return target;
    }

    /** 单程过长：用更近的短名单候选替换，仍未超限才算修复成功。 */
    private void fixLongLegs(
        PlanningContext context,
        List<MutableDay> days,
        RouteSkeleton skeleton,
        Set<String> used
    ) {
        int limit = PlanningGeoPolicy.maxLegMinutes(context.drive());
        for (MutableDay day : days) {
            for (int i = 0; i < day.stopIds.size(); i++) {
                String id = day.stopIds.get(i);
                MapPoi poi = context.catalog().attraction(id).orElse(null);
                if (poi == null) {
                    continue;
                }
                MapPoint previous = previousPoint(context, day, i);
                if (GeoUtils.minutes(previous, poi.location(), context.drive()) <= limit) {
                    continue;
                }
                String replacement = closerCandidate(context, day, skeleton, used, previous, id);
                if (replacement == null) {
                    continue;
                }
                used.remove(id);
                used.add(replacement);
                day.stopIds.set(i, replacement);
            }
        }
    }

    private String closerCandidate(
        PlanningContext context,
        MutableDay day,
        RouteSkeleton skeleton,
        Set<String> used,
        MapPoint previous,
        String currentId
    ) {
        String city = context.dayCities().get(day.dayIndex);
        int limit = PlanningGeoPolicy.maxLegMinutes(context.drive());
        DaySkeleton quota = skeleton.day(day.dayIndex);
        List<String> pool = new ArrayList<>();
        if (quota != null) {
            pool.addAll(quota.safeShortlist());
        }
        pool.addAll(sortedCityCandidates(context, city));
        for (String id : pool) {
            if (used.contains(id) || id.equals(currentId) || day.stopIds.contains(id)) {
                continue;
            }
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (poi == null || avoided(context, poi)) {
                continue;
            }
            if (GeoUtils.minutes(previous, poi.location(), context.drive()) <= limit) {
                return id;
            }
        }
        return null;
    }

    private MapPoint previousPoint(PlanningContext context, MutableDay day, int index) {
        if (index > 0) {
            return context.catalog().attraction(day.stopIds.get(index - 1))
                .map(MapPoi::location).orElse(null);
        }
        MapPoi hotel = day.hotelId == null ? null : context.catalog().hotel(day.hotelId).orElse(null);
        return hotel != null ? hotel.location() : context.catalog().center(context.dayCities().get(day.dayIndex));
    }

    /** 餐食缺失：午餐贴首站、晚餐贴酒店；品牌去重，候选不足允许复用。 */
    private void fillMeals(PlanningContext context, List<MutableDay> days) {
        Set<String> usedMeals = new HashSet<>();
        Set<String> usedBrands = new LinkedHashSet<>();
        for (MutableDay day : days) {
            usedMeals.addAll(day.mealIds);
            day.mealIds.forEach(id -> context.catalog().restaurant(id)
                .ifPresent(poi -> usedBrands.add(stripBranch(poi.name()))));
        }
        for (MutableDay day : days) {
            if (day.mealIds.size() >= 2) {
                continue;
            }
            String city = context.dayCities().get(day.dayIndex);
            List<String> restaurants = context.catalog().restaurantIds(city);
            if (restaurants.isEmpty()) {
                continue;
            }
            MapPoi hotel = day.hotelId == null ? null : context.catalog().hotel(day.hotelId).orElse(null);
            MapPoint center = context.catalog().center(city);
            MapPoint lunchAnchor = day.stopIds.isEmpty()
                ? (hotel != null ? hotel.location() : center)
                : context.catalog().attraction(day.stopIds.getFirst()).map(MapPoi::location).orElse(center);
            MapPoint dinnerAnchor = hotel != null ? hotel.location() : lunchAnchor;
            String lunch = day.mealIds.isEmpty()
                ? pickMeal(context, restaurants, lunchAnchor, usedMeals, usedBrands, null)
                : day.mealIds.get(0);
            if (lunch != null && day.mealIds.isEmpty()) {
                day.mealIds.add(lunch);
            }
            if (day.mealIds.size() < 2) {
                String dinner = pickMeal(context, restaurants, dinnerAnchor, usedMeals, usedBrands, lunch);
                if (dinner != null) {
                    day.mealIds.add(dinner);
                }
            }
        }
    }

    private String pickMeal(
        PlanningContext context,
        List<String> restaurants,
        MapPoint anchor,
        Set<String> usedMeals,
        Set<String> usedBrands,
        String excludeId
    ) {
        String best = null;
        double bestKm = Double.MAX_VALUE;
        for (String id : restaurants) {
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi == null || usedMeals.contains(id) || id.equals(excludeId)) {
                continue;
            }
            if (usedBrands.contains(stripBranch(poi.name()))) {
                continue;
            }
            double km = GeoUtils.km(anchor, poi.location());
            if (km < bestKm) {
                bestKm = km;
                best = id;
            }
        }
        if (best == null) {
            for (String id : restaurants) {
                if (id.equals(excludeId)) {
                    continue;
                }
                MapPoi poi = context.catalog().restaurant(id).orElse(null);
                if (poi == null) {
                    continue;
                }
                double km = GeoUtils.km(anchor, poi.location());
                if (km < bestKm) {
                    bestKm = km;
                    best = id;
                }
            }
        }
        if (best != null) {
            usedMeals.add(best);
            context.catalog().restaurant(best).ifPresent(poi -> usedBrands.add(stripBranch(poi.name())));
        }
        return best;
    }

    private List<String> sortedCityCandidates(PlanningContext context, String city) {
        MapPoint center = context.catalog().center(city);
        List<String> ids = new ArrayList<>(context.catalog().attractionIds(city));
        ids.sort(Comparator
            .comparing((String id) -> {
                MapPoi poi = context.catalog().attraction(id).orElse(null);
                return PlanningSignalSupport.isGenericCommercialStreet(poi);
            })
            .thenComparingDouble(id -> -rating(context, id))
            .thenComparingDouble(id -> GeoUtils.km(center, context.catalog().attraction(id)
                .map(MapPoi::location).orElse(center))));
        return ids;
    }

    private Set<String> collectUsed(List<MutableDay> days) {
        Set<String> used = new HashSet<>();
        days.forEach(day -> used.addAll(day.stopIds));
        return used;
    }

    private boolean avoided(PlanningContext context, MapPoi poi) {
        if (context.requirements().safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return context.requirements().safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    private boolean quotaSafe(DaySkeleton quota, String id) {
        return quota != null && quota.safeLocked().contains(id);
    }

    private double distanceToAnchor(PlanningContext context, MutableDay day, String id) {
        return distanceToAnchor(context, day, context.catalog().attraction(id).map(MapPoi::location).orElse(null));
    }

    private double distanceToAnchor(PlanningContext context, MutableDay day, MapPoint point) {
        MapPoint anchor = null;
        if (!day.stopIds.isEmpty()) {
            anchor = context.catalog().attraction(day.stopIds.getFirst()).map(MapPoi::location).orElse(null);
        }
        if (anchor == null) {
            MapPoi hotel = day.hotelId == null ? null : context.catalog().hotel(day.hotelId).orElse(null);
            anchor = hotel != null ? hotel.location() : context.catalog().center(context.dayCities().get(day.dayIndex));
        }
        return GeoUtils.km(anchor, point);
    }

    private int countChangedDays(List<PlannedDay> before, List<PlannedDay> after) {
        int count = 0;
        int size = Math.max(before.size(), after.size());
        for (int i = 0; i < size; i++) {
            if (i >= before.size() || i >= after.size() || !sameDay(before.get(i), after.get(i))) {
                count++;
            }
        }
        return count;
    }

    private boolean sameDay(PlannedDay left, PlannedDay right) {
        return left.dayIndex() == right.dayIndex()
            && left.safeStops().equals(right.safeStops())
            && left.safeMealPoiIds().equals(right.safeMealPoiIds())
            && Objects.equals(left.hotelPoiId(), right.hotelPoiId())
            && left.safeTheme().equals(right.safeTheme());
    }

    private double rating(PlanningContext context, String id) {
        MapPoi poi = context.catalog().attraction(id).orElse(null);
        if (poi == null || poi.rating() == null || poi.rating().isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(poi.rating().trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private String stripBranch(String name) {
        return name == null ? "" : name.replaceAll("[（(].*?[)）]", "").trim();
    }

    /** 修复用的可变天：只存候选 ID，最终再转回不可变记录。 */
    private static final class MutableDay {
        private final int dayIndex;
        private List<String> stopIds;
        private List<String> mealIds;
        private final String hotelId;
        private final String theme;
        private final String narrative;
        private final String breakfastPoiId;
        private final List<String> originalStopIds;

        private MutableDay(int dayIndex, List<String> stopIds, List<String> mealIds, String hotelId,
                           String theme, String narrative, String breakfastPoiId) {
            this.dayIndex = dayIndex;
            this.stopIds = stopIds;
            this.mealIds = mealIds;
            this.hotelId = hotelId;
            this.theme = theme;
            this.narrative = narrative;
            this.breakfastPoiId = breakfastPoiId == null ? "" : breakfastPoiId;
            this.originalStopIds = List.copyOf(stopIds);
        }

        private PlannedDay toDay() {
            boolean stopsChanged = !new HashSet<>(originalStopIds).equals(new HashSet<>(stopIds));
            return new PlannedDay(
                dayIndex,
                stopIds.stream().map(PlannedStop::new).toList(),
                List.copyOf(mealIds),
                hotelId,
                theme,
                stopsChanged ? "" : narrative,
                breakfastPoiId
            );
        }
    }
}
