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
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 算法评分：硬约束判定 + 软评分择优。 */
class RouteQualityScorerTest {

    private final RouteQualityScorer scorer = new RouteQualityScorer();
    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, String rating, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), "风景名胜", rating, "", "");
    }

    private PlanningContext context(List<String> mustSee, List<String> avoid, boolean farCandidates) {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, null, null, null, null, null,
                List.of(), mustSee, avoid, null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", "4.9", 116.405, 39.905));
        catalog.addAttraction("北京", poi("景山公园", "4.8", 116.406, 39.906));
        catalog.addAttraction("北京", poi("北海公园", "4.7", 116.404, 39.904));
        catalog.addAttraction("北京", poi("天坛", "4.6", 116.403, 39.903));
        catalog.addAttraction("北京", poi("环球影城", "4.9", 116.407, 39.907));
        for (int i = 0; i < 4; i++) {
            double offset = farCandidates ? 0.25 : 0.005;
            catalog.addAttraction("北京", poi("远郊点" + (i + 1), "4.0",
                center.longitude() + offset, center.latitude() + offset * i / 2));
        }
        catalog.addHotel("北京", poi("北京饭店", "4.8", center.longitude(), center.latitude()));
        catalog.addRestaurant("北京", poi("午餐铺", "4.5", center.longitude() + 0.001, center.latitude()));
        catalog.addRestaurant("北京", poi("晚餐铺", "4.6", center.longitude() - 0.001, center.latitude()));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    private PlannedRoute route(String strategyId, List<PlannedDay> days) {
        return new PlannedRoute(days, strategyId);
    }

    private PlannedDay day(int index, String... ids) {
        return new PlannedDay(index,
            List.of(ids).stream().map(PlannedStop::new).toList(),
            List.of("R1", "R2"), "H1", "主题");
    }

    @Test
    void hardConstraintsInvalidateUnusableRoutes() {
        PlanningContext context = context(List.of("故宫"), List.of("环球影城"), false);

        assertThat(scorer.score(context, route("x", List.of(day(0, "A1"), day(1)))).hardValid()).isFalse();
        assertThat(scorer.score(context, route("x", List.of(day(0, "A1", "A1"), day(1, "A2", "A3"))))
            .hardValid()).isFalse();
        assertThat(scorer.score(context, route("x", List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")), List.of("R1"), "H1", ""),
            day(1, "A3", "A4")))).hardValid()).isFalse();
        assertThat(scorer.score(context, route("x", List.of(day(0, "A1", "A3"), day(1, "A4", "A5"))))
            .hardValid()).isFalse();
        assertThat(scorer.score(context, route("x", List.of(day(0, "A2", "A3"), day(1, "A4", "A6"))))
            .hardValid()).isFalse();
        assertThat(scorer.score(context, route("x", List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A3"),
                new PlannedStop("A6"), new PlannedStop("A7"), new PlannedStop("A8")),
                List.of("R1", "R2"), "H1", ""),
            day(1, "A2", "A4")))).hardValid()).isFalse();
    }

    @Test
    void completeRouteIsHardValid() {
        PlanningContext context = context(List.of(), List.of(), false);
        PlannedRoute route = route("valid", List.of(day(0, "A1", "A2"), day(1, "A3", "A4")));

        RouteScore score = scorer.score(context, route);

        assertThat(score.hardValid()).isTrue();
        assertThat(score.breakdown()).containsKeys(
            "commute", "rating", "preference", "balance", "meal", "hotel", "must_see", "budget", "feasibility");
        assertThat(score.total())
            .isEqualTo(score.breakdown().values().stream().mapToInt(Integer::intValue).sum());
        assertThat(score.total()).isBetween(0, 100);
    }

    @Test
    void matchesSemanticPreferencesAndPenalizesOverBudget() {
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, 800, null, "舒适型", null, null, null,
                List.of("历史文化", "自然风光"), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", new MapPoi("故宫博物院", "地址", new MapPoint(116.405, 39.905), "科教文化服务;博物馆", "4.9", "", ""));
        catalog.addAttraction("北京", new MapPoi("景山公园", "地址", new MapPoint(116.406, 39.906), "风景名胜;公园广场", "4.8", "", ""));
        catalog.addHotel("北京", new MapPoi("高价酒店", "地址", center, "住宿服务", "4.8", "", "", "", "", false, "", 900.0, "", ""));
        catalog.addRestaurant("北京", poi("午餐铺", "4.5", center.longitude() + 0.001, center.latitude()));
        catalog.addRestaurant("北京", poi("晚餐铺", "4.6", center.longitude() - 0.001, center.latitude()));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        PlanningContext ctx = PlanningContext.of(req, mapContext, catalog);
        PlannedRoute r = route("pref-budget", List.of(day(0, "A1"), day(1, "A2")));

        RouteScore score = scorer.score(ctx, r);

        // 「历史文化」「自然风光」不再字面匹配 0 分，而是命中博物馆与公园拿满 12 分。
        assertThat(score.safeBreakdown().get("preference")).isEqualTo(12);
        // 预算 ¥800 但两晚酒店 ¥1,800 严重超支，budget 维度应被显著扣分。
        assertThat(score.safeBreakdown().get("budget")).isLessThanOrEqualTo(2);
    }

    @Test
    void nearerHigherRatedRouteScoresHigher() {
        PlanningContext near = context(List.of(), List.of(), false);
        PlannedRoute nearRoute = route("near", List.of(day(0, "A1", "A2"), day(1, "A3", "A4")));
        RouteScore nearScore = scorer.score(near, nearRoute);

        PlanningContext far = context(List.of(), List.of(), true);
        // A6~A9 是远郊候选（低评分、远距离）。
        PlannedRoute farRoute = route("far", List.of(day(0, "A6", "A7"), day(1, "A8", "A9")));
        RouteScore farScore = scorer.score(far, farRoute);

        assertThat(nearScore.total()).isGreaterThan(farScore.total());
        assertThat(nearScore.safeBreakdown().get("rating")).isGreaterThan(farScore.safeBreakdown().get("rating"));
        assertThat(nearScore.safeBreakdown().get("commute"))
            .isGreaterThanOrEqualTo(farScore.safeBreakdown().get("commute"));
    }
}
