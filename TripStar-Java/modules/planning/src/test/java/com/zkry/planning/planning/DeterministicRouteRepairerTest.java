package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 确定性修复：空天、重复、避开、必去缺失、超量与餐食。 */
class DeterministicRouteRepairerTest {

    private final RequirementsMerger merger = new RequirementsMerger();
    private final DeterministicRouteRepairer repairer =
        new DeterministicRouteRepairer(new RouteSkeletonBuilder(new RouteQualityScorer()));

    private MapPoi poi(String name, String rating, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), "风景名胜", rating, "", "");
    }

    private TripRequirements requirements(List<String> mustSee, List<String> avoid) {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, null, null, null, null, null,
                List.of(), mustSee, avoid, null
            )
        );
    }

    private PlanningContext context(List<String> mustSee, List<String> avoid) {
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", "4.9", 116.405, 39.905));
        catalog.addAttraction("北京", poi("景山公园", "4.8", 116.406, 39.906));
        catalog.addAttraction("北京", poi("北海公园", "4.7", 116.404, 39.904));
        catalog.addAttraction("北京", poi("天坛", "4.6", 116.403, 39.903));
        catalog.addAttraction("北京", poi("颐和园", "4.5", 116.30, 39.99));
        catalog.addAttraction("北京", poi("圆明园", "4.4", 116.31, 39.995));
        catalog.addAttraction("北京", poi("环球影城", "4.9", 116.407, 39.907));
        catalog.addHotel("北京", poi("北京饭店", "4.8", center.longitude(), center.latitude()));
        catalog.addRestaurant("北京", poi("午餐铺", "4.5", center.longitude() + 0.001, center.latitude()));
        catalog.addRestaurant("北京", poi("晚餐铺", "4.6", center.longitude() - 0.001, center.latitude()));
        catalog.addRestaurant("北京", poi("面馆", "4.4", center.longitude() + 0.002, center.latitude()));
        catalog.addRestaurant("北京", poi("烤鸭店", "4.7", center.longitude() - 0.002, center.latitude()));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements(mustSee, avoid), mapContext, catalog);
    }

    private List<PlanDefect> defects(String code) {
        return List.of(new PlanDefect(code, "high", 1, "", "测试缺陷"));
    }

    private List<String> stopIds(PlannedRoute route, int dayIndex) {
        return route.safeDays().stream()
            .filter(day -> day.dayIndex() == dayIndex)
            .findFirst()
            .orElseThrow()
            .safeStops().stream()
            .map(PlannedStop::poiId)
            .toList();
    }

    @Test
    void fillsEmptyDayAndMissingMeals() {
        PlanningContext context = context(List.of(), List.of());
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                    List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(), List.of(), "H1", "主题")
            ),
            "hybrid-algo"
        );

        PlannedRoute repaired = repairer.repair(context, route, defects("EMPTY_DAY")).route();

        List<String> day1 = stopIds(repaired, 1);
        assertThat(day1).hasSizeGreaterThanOrEqualTo(2);
        assertThat(repaired.safeDays().stream().filter(day -> day.dayIndex() == 1).findFirst()
            .orElseThrow().safeMealPoiIds()).hasSize(2);
        Set<String> all = new HashSet<>();
        repaired.safeDays().forEach(day ->
            day.safeStops().forEach(stop -> assertThat(all.add(stop.poiId())).isTrue()));
        assertThat(repaired.strategyId()).isEqualTo("hybrid-algo");
    }

    @Test
    void removesDuplicatesAndAvoidedAttraction() {
        PlanningContext context = context(List.of(), List.of("环球影城"));
        // A7=环球影城，是被用户明确避开的候选。
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A1"), new PlannedStop("A7")),
                    List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(new PlannedStop("A2"), new PlannedStop("A3")),
                    List.of("R1", "R2"), "H1", "主题")
            ),
            "hybrid-ai"
        );

        PlannedRoute repaired = repairer.repair(context, route, defects("AVOID_INCLUDED")).route();

        Set<String> all = new HashSet<>();
        repaired.safeDays().forEach(day ->
            day.safeStops().forEach(stop -> assertThat(all.add(stop.poiId())).isTrue()));
        assertThat(all).doesNotContain("A7");
        assertThat(stopIds(repaired, 0)).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void insertsMissingMustSeeIntoNearestDay() {
        PlanningContext context = context(List.of("故宫"), List.of());
        // A1=故宫，故意不安排。
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A2"), new PlannedStop("A3")),
                    List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(new PlannedStop("A4"), new PlannedStop("A5")),
                    List.of("R1", "R2"), "H1", "主题")
            ),
            "hybrid-ai"
        );

        PlannedRoute repaired = repairer.repair(context, route, defects("MUST_SEE_MISSING")).route();

        assertThat(stopIds(repaired, 0)).contains("A1");
    }

    @Test
    void trimsOverCapacityDayAndFillsShortDay() {
        PlanningContext context = context(List.of(), List.of());
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2"),
                    new PlannedStop("A3"), new PlannedStop("A4"), new PlannedStop("A5")),
                    List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(new PlannedStop("A6")), List.of("R1", "R2"), "H1", "主题")
            ),
            "hybrid-ai"
        );

        PlannedRoute repaired = repairer.repair(context, route, defects("TOO_MANY_STOPS")).route();

        assertThat(stopIds(repaired, 0)).hasSizeLessThanOrEqualTo(4);
        assertThat(stopIds(repaired, 1)).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void keepsRouteUnchangedWhenNothingToFix() {
        PlanningContext context = context(List.of(), List.of());
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                    List.of("R1", "R2"), "H1", "主题"),
                new PlannedDay(1, List.of(new PlannedStop("A3"), new PlannedStop("A4")),
                    List.of("R1", "R2"), "H1", "主题")
            ),
            "hybrid-ai"
        );

        assertThat(repairer.repair(context, route, defects("LEG_TOO_LONG")).route()).isSameAs(route);
    }

    @Test
    void doesNotFillNonEmptyDayWithFarCommercialStreetBeyond10Km() {
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(108.94, 34.26);
        catalog.center("西安", center);
        catalog.addAttraction("西安", poi("大雁塔", "4.8", 108.964, 34.219));
        catalog.addAttraction("西安", poi("陕西历史博物馆", "4.8", 108.955, 34.224));
        catalog.addAttraction("西安", poi("西安钟楼", "4.8", 108.947, 34.259));
        // 约 14km 外的普通步行街，不应被强塞进已有大雁塔的当天。
        catalog.addAttraction("西安", new MapPoi("普华浅水湾步行商业街", "地址",
            new MapPoint(109.08, 34.31), "购物服务;特色商业街;步行街", "4.5", "", ""));
        catalog.addHotel("西安", poi("亚朵酒店", "4.8", 108.945, 34.259));
        catalog.addRestaurant("西安", poi("午餐店", "4.5", 108.96, 34.22));
        catalog.addRestaurant("西安", poi("晚餐店", "4.5", 108.95, 34.25));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("西安", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("西安", 2)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        PlanningContext ctx = PlanningContext.of(req, mapContext, catalog);
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A2"), new PlannedStop("A3")),
                    List.of("R1", "R2"), "H1", "主题1"),
                new PlannedDay(1, List.of(new PlannedStop("A1")),
                    List.of("R1", "R2"), "H1", "主题2")
            ),
            "hybrid-ai+repair"
        );

        PlannedRoute repaired = repairer.repair(ctx, route, List.of()).route();

        assertThat(stopIds(repaired, 1)).containsExactly("A1").doesNotContain("A4");
    }
}
