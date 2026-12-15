package com.zkry.planning.validation;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
import com.zkry.planning.support.RouteTimeService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 确定性硬校验：在 AI 审核之前先拦住「肯定不合理」的问题。 */
@Component
public class PlanConsistencyChecker {

    private final RouteTimeService routeTimeService;

    /** 单测/旧调用入口：没有真实路网时退回 GeoUtils 估算。 */
    public PlanConsistencyChecker() {
        this(null);
    }

    @Autowired
    public PlanConsistencyChecker(RouteTimeService routeTimeService) {
        this.routeTimeService = routeTimeService;
    }

    public List<PlanDefect> check(PlanningContext context, com.zkry.planning.domain.PlannedRoute route) {
        List<PlanDefect> defects = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> mustSee = new LinkedHashSet<>(context.requirements().safeMustSee());
        List<String> avoid = context.requirements().safeAvoid();
        int maxStops = context.requirements().maxStopsPerDay();
        int remoteDays = 0;
        for (var day : route.safeDays()) {
            int dayNo = day.dayIndex() + 1;
            if (day.safeStops().isEmpty()) {
                defects.add(new PlanDefect("EMPTY_DAY", "high", day.dayIndex(), "", "Day " + dayNo + " 没有安排景点"));
                continue;
            }
            boolean hasCustomActivityStop = day.safeStops().stream()
                .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
                .anyMatch(poi -> poi != null && !"sightseeing".equals(PlanningContext.classifyActivityKind(poi)));
            int effectiveMaxStops = hasCustomActivityStop ? Math.min(5, maxStops + 1) : maxStops;
            if (day.safeStops().size() > effectiveMaxStops) {
                defects.add(new PlanDefect("TOO_MANY_STOPS", day.safeStops().size() > effectiveMaxStops + 1 ? "high" : "medium",
                    day.dayIndex(), "", "Day " + dayNo + " 安排了 " + day.safeStops().size() + " 个景点，超过 " + effectiveMaxStops));
            }
            if (day.safeMealPoiIds().size() < 2) {
                defects.add(new PlanDefect("MEAL_MISSING", "medium", day.dayIndex(), "", "Day " + dayNo + " 缺少午餐或晚餐"));
            }
            MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
            String city = cityOf(context, day);
            var current = hotel == null ? context.catalog().center(city) : hotel.location();
            boolean remote = false;
            for (var stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                if (!seen.add(stop.poiId())) {
                    defects.add(new PlanDefect("DUPLICATE_STOP", "high", day.dayIndex(), poi.name(), "景点重复出现：" + poi.name()));
                }
                if (mustSee.stream().anyMatch(item -> poi.name().contains(item))) {
                    mustSee.removeIf(item -> poi.name().contains(item));
                }
                if (avoid.stream().anyMatch(item -> poi.name().contains(item))) {
                    defects.add(new PlanDefect("AVOID_INCLUDED", "high", day.dayIndex(), poi.name(), "包含用户明确避开的：" + poi.name()));
                }
                if (hotel != null) {
                    double km = GeoUtils.km(hotel.location(), poi.location());
                    if (km > PlanningGeoPolicy.remoteKm(context.drive())) {
                        remote = true;
                    }
                }
                int minutes = travelMinutes(context, current, poi.location(), city);
                int limit = PlanningGeoPolicy.maxLegMinutes(context.drive());
                if (minutes > limit) {
                    defects.add(new PlanDefect("LEG_TOO_LONG", "medium", day.dayIndex(), poi.name(),
                        "单程约 " + minutes + " 分钟，超过 " + limit + " 分钟"));
                }
                current = poi.location();
            }
            if (remote) {
                remoteDays++;
            }
        }
        for (String name : mustSee) {
            defects.add(new PlanDefect("MUST_SEE_MISSING", "high", -1, name, "未安排用户必去的：" + name));
        }
        int maxRemoteDays = PlanningGeoPolicy.maxRemoteDays(context.dayCities().size());
        if (remoteDays > maxRemoteDays) {
            defects.add(new PlanDefect("REMOTE_DAY_OVERFLOW", "medium", -1, "",
                "有 " + remoteDays + " 天包含远郊景点，建议不超过 " + maxRemoteDays + " 天"));
        }
        // 时间轴判官：开放时间、用餐窗口、20:00 收尾与步行强度。
        // 按当天实际链路（酒店 → 各站 → 酒店）并发预热真实路网耗时，避免无谓跨天笛卡尔积请求。
        if (routeTimeService != null) {
            routeTimeService.precomputeDaily(dayChains(context, route),
                context.drive() ? "drive" : "transit", context.requirements().primaryCity());
        }
        defects.addAll(TimelineJudge.check(context, route, routeTimeService));
        return List.copyOf(defects);
    }

    /** 提取每天实际行程链（含酒店起讫点），供日内真实路网并发预热。 */
    private List<List<MapPoint>> dayChains(PlanningContext context,
        com.zkry.planning.domain.PlannedRoute route) {
        List<List<MapPoint>> chains = new ArrayList<>();
        for (var day : route.safeDays()) {
            if (day.safeStops().isEmpty()) {
                continue;
            }
            String city = cityOf(context, day);
            MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
            MapPoint anchor = hotel != null && hotel.location() != null && hotel.location().available()
                ? hotel.location()
                : context.catalog().center(city);
            List<MapPoint> chain = new ArrayList<>();
            if (anchor != null && anchor.available()) {
                chain.add(anchor);
            }
            for (var stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId())
                    .map(MapPoi::location)
                    .filter(MapPoint::available)
                    .ifPresent(chain::add);
            }
            if (anchor != null && anchor.available()) {
                chain.add(anchor);
            }
            if (chain.size() >= 2) {
                chains.add(chain);
            }
        }
        return chains;
    }

    /** 自驾查驾车路径，公交查公交路径；失败时服务内部自动回退估算。 */
    private int travelMinutes(PlanningContext context, MapPoint from, MapPoint to, String city) {
        if (routeTimeService != null) {
            return routeTimeService.minutes(context.drive() ? "drive" : "transit", from, to, city);
        }
        return GeoUtils.minutes(from, to, context.drive());
    }

    private String cityOf(PlanningContext context, com.zkry.planning.domain.PlannedDay day) {
        return day.dayIndex() < context.dayCities().size() ? context.dayCities().get(day.dayIndex()) : "";
    }
}
