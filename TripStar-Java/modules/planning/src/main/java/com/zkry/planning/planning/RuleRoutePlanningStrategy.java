package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.support.GeoUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 规则策略：AI 不可用时的质量下限。
 *
 * <p>按城市块就近取点，保证每天有景点、不跨城、不超强；不做「最优解」承诺。
 */
@Component
public class RuleRoutePlanningStrategy implements PlanningStrategy {

    @Override
    public String id() {
        return "rule-based";
    }

    @Override
    public PlannedRoute plan(PlanningContext context) {
        List<String> dayCities = context.dayCities();
        int maxStops = context.requirements().maxStopsPerDay();
        Set<String> used = new HashSet<>();
        List<PlannedDay> days = new ArrayList<>();
        int index = 0;
        while (index < dayCities.size()) {
            String city = dayCities.get(index);
            int end = index;
            while (end < dayCities.size() && dayCities.get(end).equals(city)) {
                end++;
            }
            List<String> pool = new ArrayList<>();
            for (String id : context.catalog().attractionIds(city)) {
                if (!used.contains(id)) {
                    pool.add(id);
                }
            }
            String hotelId = context.catalog().hotelIds(city).stream().findFirst().orElse(null);
            MapPoi hotel = hotelId == null ? null : context.catalog().hotel(hotelId).orElse(null);
            MapPoint anchor = hotel == null ? context.catalog().center(city) : hotel.location();
            int blockSize = end - index;
            for (int offset = 0; offset < blockSize; offset++) {
                int remainingDays = blockSize - offset;
                int cap = Math.min(maxStops, Math.max(2, (int) Math.ceil((double) pool.size() / remainingDays)));
                List<PlannedStop> stops = new ArrayList<>();
                for (int k = 0; k < cap && !pool.isEmpty(); k++) {
                    String bestId = nearest(context, pool, anchor);
                    pool.remove(bestId);
                    used.add(bestId);
                    stops.add(new PlannedStop(bestId));
                    anchor = context.catalog().attraction(bestId).map(MapPoi::location).orElse(anchor);
                }
                days.add(new PlannedDay(index + offset, List.copyOf(stops), List.of(), hotelId, city));
            }
            index = end;
        }
        return new PlannedRoute(days, id());
    }

    private String nearest(PlanningContext context, List<String> pool, MapPoint anchor) {
        String best = pool.getFirst();
        double bestKm = Double.MAX_VALUE;
        for (String id : pool) {
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (poi == null) {
                continue;
            }
            double km = anchor == null ? 0 : GeoUtils.km(anchor, poi.location());
            if (km < bestKm) {
                bestKm = km;
                best = id;
            }
        }
        return best;
    }
}
