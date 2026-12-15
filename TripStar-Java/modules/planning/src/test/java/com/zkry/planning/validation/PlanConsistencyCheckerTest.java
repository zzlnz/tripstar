package com.zkry.planning.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.RouteTimeService;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 确定性硬校验：空天、超量、餐食缺失、重复、必去/避开。 */
class PlanConsistencyCheckerTest {

    private final PlanConsistencyChecker checker = new PlanConsistencyChecker();
    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
    }

    private PlanningContext context() {
        return context(null);
    }

    private PlanningContext context(String transportation) {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 3)),
                null, null, transportation, null, "带老人", 2, null,
                List.of(), List.of("故宫"), List.of("环球影城"), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        catalog.addAttraction("北京", poi("故宫"));
        catalog.addAttraction("北京", poi("环球影城"));
        catalog.addAttraction("北京", poi("颐和园"));
        catalog.addAttraction("北京", poi("天坛"));
        catalog.addHotel("北京", poi("北京饭店"));
        catalog.addRestaurant("北京", poi("午餐铺"));
        catalog.addRestaurant("北京", poi("晚餐铺"));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", new MapPoint(116.4, 39.9), List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    @Test
    void reportsEmptyDayOverloadMissingMealsAndAvoidedPlace() {
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", ""),
                new PlannedDay(1, List.of(), List.of(), "H1", ""),
                new PlannedDay(2, List.of(new PlannedStop("A2"), new PlannedStop("A3"), new PlannedStop("A4")),
                    List.of("R1"), "H1", "")
            ),
            "ai-led"
        );

        List<PlanDefect> defects = checker.check(context(), route);
        List<String> codes = defects.stream().map(PlanDefect::code).toList();

        assertThat(codes).contains("EMPTY_DAY", "TOO_MANY_STOPS", "MEAL_MISSING", "AVOID_INCLUDED");
        assertThat(codes).doesNotContain("MUST_SEE_MISSING", "DUPLICATE_STOP");
        assertThat(defects).anyMatch(defect ->
            "EMPTY_DAY".equals(defect.code()) && "high".equals(defect.severity()) && defect.dayIndex() == 1);
        assertThat(defects).anyMatch(defect ->
            "TOO_MANY_STOPS".equals(defect.code()) && defect.dayIndex() == 2);
    }

    @Test
    void reportsMissingMustSeeAndDuplicateStops() {
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A3"), new PlannedStop("A3")), List.of("R1", "R2"), "H1", ""),
                new PlannedDay(1, List.of(new PlannedStop("A4")), List.of("R1", "R2"), "H1", ""),
                new PlannedDay(2, List.of(new PlannedStop("A4")), List.of("R1", "R2"), "H1", "")
            ),
            "rule"
        );

        List<PlanDefect> defects = checker.check(context(), route);

        assertThat(defects).anyMatch(defect ->
            "MUST_SEE_MISSING".equals(defect.code()) && "high".equals(defect.severity()));
        assertThat(defects).anyMatch(defect ->
            "DUPLICATE_STOP".equals(defect.code()) && "high".equals(defect.severity()));
    }

    @Test
    void usesRealRouteTimeForLegLimitWhenDriving() {
        RouteTimeService routeTimes = mock(RouteTimeService.class);
        when(routeTimes.minutes(any(), any(), any(), any())).thenReturn(999);
        PlanConsistencyChecker realTimeChecker = new PlanConsistencyChecker(routeTimes);
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "")),
            "ai-free"
        );

        List<PlanDefect> defects = realTimeChecker.check(context("自驾"), route);

        assertThat(defects).anyMatch(defect -> "LEG_TOO_LONG".equals(defect.code()));
    }
}
