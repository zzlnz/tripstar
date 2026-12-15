package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 跨天联动重排：只接受时间轴缺陷下降的移动。 */
class CrossDayRebalancerTest {

    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, String type, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), type, "4.6", "", "");
    }

    private PlanningContext context() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, "自驾", null, null, null, "normal",
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", "风景名胜", 116.397, 39.917));
        catalog.addAttraction("北京", poi("景山公园", "公园", 116.396, 39.925));
        catalog.addAttraction("北京", poi("北海公园", "公园", 116.390, 39.925));
        catalog.addAttraction("北京", poi("天坛", "风景名胜", 116.410, 39.882));
        catalog.addHotel("北京", poi("北京饭店", "酒店", 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", 116.398, 39.910));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", 116.399, 39.920));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    private PlannedRoute route() {
        PlannedDay day0 = new PlannedDay(
            0,
            List.of(
                new PlannedStop("A1", 9 * 60, 12 * 60),
                new PlannedStop("A2", 12 * 60 + 10, 16 * 60 + 30),
                new PlannedStop("A3", 16 * 60 + 40, 19 * 60)
            ),
            List.of("R1", "R2"),
            "H1",
            "第一天"
        );
        PlannedDay day1 = new PlannedDay(
            1,
            List.of(new PlannedStop("A4", 9 * 60, 10 * 60)),
            List.of("R1", "R2"),
            "H1",
            "第二天"
        );
        return new PlannedRoute(List.of(day0, day1), "ai-free");
    }

    @Test
    void movesLastStopToNextDayWhenItReducesTimelineDefects() {
        CrossDayRebalancer.Result result = CrossDayRebalancer.rebalance(context(), route());

        assertThat(result.moves()).isEqualTo(1);
        assertThat(result.route().safeDays().get(0).safeStops()).hasSize(2);
        assertThat(result.route().safeDays().get(1).safeStops()).hasSize(2);
        assertThat(result.trace()).containsExactly("Day 1→Day 2");
    }

    @Test
    void keepsRouteWhenThereIsNoTimelineProblem() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1", 9 * 60, 10 * 60)),
                List.of("R1", "R2"), "H1", ""),
                new PlannedDay(1, List.of(new PlannedStop("A2", 9 * 60, 10 * 60)),
                    List.of("R1", "R2"), "H1", "")),
            "ai-free"
        );

        CrossDayRebalancer.Result result = CrossDayRebalancer.rebalance(context(), route);

        assertThat(result.moves()).isZero();
        assertThat(result.route()).isSameAs(route);
    }

    @Test
    void rejectsMoveWhenTargetDayIsGeographicallyTooFar() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, "公共交通", null, null, null, "normal",
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", "风景名胜", 116.397, 39.917));
        catalog.addAttraction("北京", poi("景山公园", "公园", 116.396, 39.925));
        catalog.addAttraction("北京", poi("北海公园", "公园", 116.390, 39.925));
        // Day 2 景点在 25km 外的远郊片区
        catalog.addAttraction("北京", poi("远郊公园", "公园", 116.650, 40.050));
        catalog.addHotel("北京", poi("北京饭店", "酒店", 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", 116.398, 39.910));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", 116.399, 39.920));
        PlanningContext ctx = PlanningContext.of(
            requirements,
            new MapPlanningContext(
                List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );

        CrossDayRebalancer.Result result = CrossDayRebalancer.rebalance(ctx, route());

        // 虽然挪点能降时间轴缺陷，但目标天在 25km 外，地理感知重排必须拒绝。
        assertThat(result.moves()).isZero();
    }

    @Test
    void doesNotExceedDayMaxStopsForElderlyOrRelaxedPace() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("杭州", 2)),
                null, null, "公共交通", null, "带老人", 2, "relaxed",
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(120.15, 30.25);
        catalog.center("杭州", center);
        catalog.addAttraction("杭州", poi("西湖", "风景名胜", 120.150, 30.250));
        catalog.addAttraction("杭州", poi("灵隐寺", "风景名胜", 120.100, 30.240));
        catalog.addAttraction("杭州", poi("宋城", "风景名胜", 120.110, 30.180));
        catalog.addAttraction("杭州", poi("丝绸博物馆", "博物馆", 120.155, 30.230));
        catalog.addHotel("杭州", poi("杭州酒店", "酒店", 120.152, 30.252));
        catalog.addRestaurant("杭州", poi("午餐铺", "餐饮", 120.151, 30.251));
        catalog.addRestaurant("杭州", poi("晚餐铺", "餐饮", 120.152, 30.253));
        PlanningContext ctx = PlanningContext.of(
            requirements,
            new MapPlanningContext(
                List.of(new MapCityContext("杭州", center, List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );
        // Day 1 已有 2 站（达到老人上限 2 站），Day 2 有 2 站且过载；绝不能把 Day 2 末站移回 Day 1 导致 Day 1 变成 3 站！
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(
                    new PlannedStop("A1", 9 * 60 + 20, 11 * 60 + 20),
                    new PlannedStop("A2", 14 * 60, 15 * 60 + 30)
                ), List.of("R1", "R2"), "H1", "第一天"),
                new PlannedDay(1, List.of(
                    new PlannedStop("A3", 9 * 60 + 30, 13 * 60 + 30),
                    new PlannedStop("A4", 15 * 60, 18 * 60 + 30)
                ), List.of("R1", "R2"), "H1", "第二天")
            ),
            "hybrid"
        );

        CrossDayRebalancer.Result result = CrossDayRebalancer.rebalance(ctx, route);

        assertThat(result.route().safeDays().get(0).safeStops()).hasSizeLessThanOrEqualTo(2);
    }
}
