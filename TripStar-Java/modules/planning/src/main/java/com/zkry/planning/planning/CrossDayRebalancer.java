package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
import com.zkry.planning.validation.TimelineJudge;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 地理感知跨天联动重排：当天超时或步行强度过高时，尝试把最后一个景点挪到同城、地理就近的相邻天。
 *
 * <p>同时满足三个条件才接受移动：
 * 1) 同城且新景点距目标天质心 ≤ tightClusterKm * 1.3（不制造跨城绕路）；
 * 2) 移动后时间轴缺陷总分严格下降；
 * 3) 在可行相邻天里优先选距目标天质心更近的一天。
 */
public final class CrossDayRebalancer {

    private static final int MAX_MOVES = 3;
    private static final int MAX_STOPS_PER_DAY = 4;
    private static final Set<String> TRIGGER_CODES = Set.of(
        "DAY_OVERRUN", "WALKING_LOAD_HIGH", "MEAL_CLOSED", "MEAL_WINDOW_MISS", "OPEN_TIME_CONFLICT");

    private CrossDayRebalancer() {
    }

    public static Result rebalance(PlanningContext context, PlannedRoute route) {
        if (context == null || route == null || route.safeDays().size() < 2) {
            return new Result(route, 0, List.of());
        }
        List<PlannedDay> days = new ArrayList<>(route.safeDays());
        List<String> trace = new ArrayList<>();
        int moves = 0;
        double maxMoveKm = PlanningGeoPolicy.tightClusterKm(context.drive()) * 1.3;

        for (int dayIndex = 0; dayIndex < days.size() && moves < MAX_MOVES; dayIndex++) {
            if (!hasTrigger(context, new PlannedRoute(List.copyOf(days), route.strategyId()), dayIndex)) {
                continue;
            }
            if (days.get(dayIndex).safeStops().size() <= 1) {
                continue;
            }
            int currentScore = score(context, new PlannedRoute(List.copyOf(days), route.strategyId()));
            String fromCity = cityOf(context, days.get(dayIndex).dayIndex());
            PlannedStop movingStop = days.get(dayIndex).safeStops().getLast();
            MapPoint movingPoint = context.catalog().attraction(movingStop.poiId())
                .map(MapPoi::location).orElse(null);

            int bestTarget = -1;
            int bestCandidateScore = currentScore;
            double bestDistanceKm = Double.MAX_VALUE;
            List<PlannedDay> bestCandidate = null;

            for (int targetDay : new int[] {dayIndex + 1, dayIndex - 1}) {
                if (targetDay < 0 || targetDay >= days.size()) {
                    continue;
                }
                int targetCap = Math.min(MAX_STOPS_PER_DAY, context.maxStopsForDay(days.get(targetDay).dayIndex()));
                if (days.get(targetDay).safeStops().size() >= targetCap) {
                    continue;
                }
                String toCity = cityOf(context, days.get(targetDay).dayIndex());
                if (!fromCity.isBlank() && !toCity.isBlank() && !fromCity.equals(toCity)) {
                    continue;
                }
                double distKm = distanceToDayCentroid(context, movingPoint, days.get(targetDay));
                if (distKm > maxMoveKm) {
                    continue;
                }
                List<PlannedDay> candidate = moved(days, dayIndex, targetDay);
                int candidateScore = score(
                    context, new PlannedRoute(List.copyOf(candidate), route.strategyId()));
                if (candidateScore >= currentScore) {
                    continue;
                }
                if (candidateScore < bestCandidateScore
                    || (candidateScore == bestCandidateScore && distKm < bestDistanceKm)) {
                    bestCandidateScore = candidateScore;
                    bestDistanceKm = distKm;
                    bestTarget = targetDay;
                    bestCandidate = candidate;
                }
            }
            if (bestTarget >= 0 && bestCandidate != null) {
                days = bestCandidate;
                moves++;
                trace.add("Day " + (dayIndex + 1) + "→Day " + (bestTarget + 1));
            }
        }
        if (moves == 0) {
            return new Result(route, 0, List.of());
        }
        return new Result(
            new PlannedRoute(List.copyOf(days), route.strategyId(), route.safeTitle()),
            moves,
            List.copyOf(trace)
        );
    }

    private static String cityOf(PlanningContext context, int dayIndex) {
        return dayIndex >= 0 && dayIndex < context.dayCities().size()
            ? context.dayCities().get(dayIndex)
            : "";
    }

    private static double distanceToDayCentroid(PlanningContext context, MapPoint movingPoint, PlannedDay targetDay) {
        if (movingPoint == null || !movingPoint.available()) {
            return 0.0;
        }
        double lng = 0;
        double lat = 0;
        int count = 0;
        for (PlannedStop stop : targetDay.safeStops()) {
            MapPoint pt = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
            if (pt != null && pt.available()) {
                lng += pt.longitude();
                lat += pt.latitude();
                count++;
            }
        }
        if (count == 0) {
            return 0.0;
        }
        return GeoUtils.km(movingPoint, new MapPoint(lng / count, lat / count));
    }

    private static boolean hasTrigger(PlanningContext context, PlannedRoute route, int dayIndex) {
        return TimelineJudge.check(context, route).stream()
            .anyMatch(defect -> defect.dayIndex() == dayIndex && TRIGGER_CODES.contains(defect.code()));
    }

    private static int score(PlanningContext context, PlannedRoute route) {
        int score = 0;
        for (PlanDefect defect : TimelineJudge.check(context, route)) {
            if (!TRIGGER_CODES.contains(defect.code())) {
                continue;
            }
            score += "high".equals(defect.severity()) ? 10 : 3;
        }
        return score;
    }

    /** 把来源天最后一个景点移到目标天末尾，并清空原时间。 */
    private static List<PlannedDay> moved(List<PlannedDay> days, int fromDay, int toDay) {
        List<PlannedDay> copy = new ArrayList<>(days.size());
        for (PlannedDay day : days) {
            copy.add(day);
        }
        PlannedDay from = copy.get(fromDay);
        List<PlannedStop> fromStops = new ArrayList<>(from.safeStops());
        PlannedStop moved = fromStops.remove(fromStops.size() - 1);
        copy.set(fromDay, withStops(from, fromStops));

        PlannedDay to = copy.get(toDay);
        List<PlannedStop> toStops = new ArrayList<>(to.safeStops());
        toStops.add(new PlannedStop(moved.poiId()));
        copy.set(toDay, withStops(to, toStops));
        return copy;
    }

    private static PlannedDay withStops(PlannedDay day, List<PlannedStop> stops) {
        return new PlannedDay(
            day.dayIndex(),
            List.copyOf(stops),
            day.safeMealPoiIds(),
            day.hotelPoiId(),
            day.theme(),
            day.safeNarrative(),
            day.safeBreakfastPoiId()
        );
    }

    public record Result(PlannedRoute route, int moves, List<String> trace) {
    }
}
