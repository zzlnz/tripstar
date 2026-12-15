package com.zkry.planning.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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

/** 时间轴判官：开放时间、用餐窗口、20:00 收尾与步行强度。 */
class TimelineJudgeTest {

    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, String type, String openToday, boolean known, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), type, "4.6", "", "",
            openToday, "", known);
    }

    private PlanningContext context(String companionType, String pace) {
        return context(companionType, pace, null);
    }

    private PlanningContext context(String companionType, String pace, String transportation) {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, null, transportation, null,
                companionType, companionType == null ? null : 2, pace,
                List.of(), List.of("故宫"), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", "风景名胜", "08:30-16:30", true, 116.397, 39.917));
        catalog.addAttraction("北京", poi("景山公园", "风景名胜;公园", "06:00-21:00", true, 116.396, 39.925));
        catalog.addAttraction("北京", poi("北海公园", "风景名胜;公园", "06:00-21:00", true, 116.390, 39.925));
        catalog.addHotel("北京", poi("北京饭店", "酒店", "", false, 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", "", false, 116.398, 39.910));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", "", false, 116.399, 39.920));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    private PlannedRoute route(PlannedStop... stops) {
        return new PlannedRoute(
            List.of(new PlannedDay(0, List.of(stops), List.of("R1", "R2"), "H1", "")),
            "ai-free"
        );
    }

    private List<String> codes(PlanningContext context, PlannedRoute route) {
        return TimelineJudge.check(context, route).stream().map(PlanDefect::code).toList();
    }

    @Test
    void reportsOpenTimeConflictWhenArrivingAfterClose() {
        List<String> codes = codes(context(null, "normal"), route(
            new PlannedStop("A1", 18 * 60 + 30, 19 * 60 + 30)
        ));

        assertThat(codes).contains("OPEN_TIME_CONFLICT");
    }

    @Test
    void doesNotReportOpenTimeConflictWhenOpenTimeIsUnknown() {
        PlanningContext context = context(null, "normal");
        // 把故宫替换成开放时间未知的点：高德未返回时不得误报。
        PlanningContext unknown = contextWithAttraction(context, poi("故宫", "风景名胜", "", false, 116.397, 39.917));

        List<String> codes = codes(unknown, route(new PlannedStop("A1", 18 * 60 + 30, 19 * 60 + 30)));

        assertThat(codes).doesNotContain("OPEN_TIME_CONFLICT");
    }

    private PlanningContext contextWithAttraction(PlanningContext base, MapPoi attraction) {
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        catalog.addAttraction("北京", attraction);
        catalog.addHotel("北京", poi("北京饭店", "酒店", "", false, 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", "", false, 116.398, 39.910));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", "", false, 116.399, 39.920));
        return PlanningContext.of(base.requirements(), base.mapContext(), catalog);
    }

    @Test
    void reportsMealClosedWhenRestaurantIsClosedAtMealTime() {
        PlanningContext base = context(null, "normal");
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        catalog.addAttraction("北京", poi("故宫", "风景名胜", "", false, 116.397, 39.917));
        catalog.addHotel("北京", poi("北京饭店", "酒店", "", false, 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", "11:00-14:00", true, 116.398, 39.910));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", "", false, 116.399, 39.920));
        PlanningContext context = PlanningContext.of(
            base.requirements(), base.mapContext(), catalog);

        List<PlanDefect> defects = TimelineJudge.check(
            context, route(new PlannedStop("A1", 14 * 60, 15 * 60)));

        assertThat(defects).anyMatch(defect ->
            "MEAL_CLOSED".equals(defect.code()) && defect.target().contains("午餐铺"));
    }

    @Test
    void reportsMealWindowMissWhenLunchIsTooLate() {
        List<PlanDefect> defects = TimelineJudge.check(context(null, "normal"), route(
            new PlannedStop("A1", 14 * 60, 15 * 60)
        ));

        assertThat(defects).anyMatch(defect ->
            "MEAL_WINDOW_MISS".equals(defect.code()) && defect.target().contains("午餐铺"));
    }

    @Test
    void reportsDayOverrunWhenReturningAfterEightPm() {
        List<String> codes = codes(context(null, "normal"), route(
            new PlannedStop("A1", 18 * 60, 19 * 60 + 30)
        ));

        assertThat(codes).contains("DAY_OVERRUN");
    }

    @Test
    void normalDayHasNoTimelineDefects() {
        List<PlanDefect> defects = TimelineJudge.check(context(null, "normal"), route(
            new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30),
            new PlannedStop("A2", 14 * 60, 16 * 60)
        ));

        assertThat(defects).isEmpty();
    }

    @Test
    void reportsWalkingLoadHighForElderly() {
        List<String> codes = codes(context("带老人", "normal"), route(
            new PlannedStop("A1", 9 * 60, 11 * 60 + 30),
            new PlannedStop("A2", 12 * 60, 14 * 60),
            new PlannedStop("A3", 14 * 60 + 30, 17 * 60)
        ));

        assertThat(codes).contains("WALKING_LOAD_HIGH");
    }

    @Test
    void parsesMultipleOpenRangesAndTreatsUnparseableAsOpen() {
        assertThat(TimelineJudge.openAt("08:30-12:00,13:30-17:00", 14 * 60)).isTrue();
        assertThat(TimelineJudge.openAt("08:30-12:00,13:30-17:00", 12 * 60 + 30)).isFalse();
        assertThat(TimelineJudge.openAt("全天开放", 22 * 60)).isTrue();
        assertThat(TimelineJudge.openAt("", 22 * 60)).isTrue();
        // 跨夜营业与边界时刻。
        assertThat(TimelineJudge.openAt("18:00-02:00", 23 * 60)).isTrue();
        assertThat(TimelineJudge.openAt("18:00-02:00", 3 * 60)).isFalse();
        assertThat(TimelineJudge.openAt("09:00-17:00", 9 * 60)).isTrue();
        assertThat(TimelineJudge.openAt("09:00-17:00", 17 * 60)).isFalse();
        // 高德偶尔返回全角冒号。
        assertThat(TimelineJudge.openAt("08：30-17：00", 10 * 60)).isTrue();
    }

    @Test
    void skipsEmptyDayAndMissingMeals() {
        PlanningContext context = context(null, "normal");
        PlannedRoute emptyDay = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(), List.of(), null, "")), "ai-free");
        assertThat(TimelineJudge.check(context, emptyDay)).isEmpty();

        PlannedRoute noMeals = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30)),
                List.of(), "H1", "")),
            "ai-free"
        );
        assertThat(TimelineJudge.check(context, noMeals)).isEmpty();
    }

    @Test
    void toleratesTooShortExplicitStop() {
        List<String> codes = codes(context(null, "normal"), route(
            new PlannedStop("A1", 10 * 60, 10 * 60 + 10)
        ));

        // 10 分钟按最短 30 分钟计，不抛异常也不误报开放时间。
        assertThat(codes).doesNotContain("OPEN_TIME_CONFLICT");
    }

    @Test
    void usesRealRouteTimeWhenDriving() {
        RouteTimeService routeTimes = mock(RouteTimeService.class);
        when(routeTimes.minutes(eq("drive"), any(), any(), anyString())).thenReturn(500);

        List<String> codes = TimelineJudge.check(
            context(null, "normal", "自驾"),
            route(new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30)),
            routeTimes
        ).stream().map(PlanDefect::code).toList();

        assertThat(codes).contains("OPEN_TIME_CONFLICT", "DAY_OVERRUN");
    }

    @Test
    void capsRealRouteQueriesAtFivePerDay() {
        RouteTimeService routeTimes = mock(RouteTimeService.class);
        when(routeTimes.minutes(any(), any(), any(), any())).thenReturn(5);

        TimelineJudge.check(
            context(null, "normal", "自驾"),
            route(
                new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30),
                new PlannedStop("A2", 13 * 60, 15 * 60),
                new PlannedStop("A3", 15 * 60 + 30, 17 * 60)
            ),
            routeTimes
        );

        // 3 段景点 + 1 段回酒店；餐食段仍用估算，保证每天真实查询不超过 5 段。
        verify(routeTimes, times(4)).minutes(any(), any(), any(), any());
    }

    @Test
    void estimatesVisitMinutesByType() {
        assertThat(TimelineJudge.estimateVisitMinutes(poi("博物馆", "博物馆", "", false, 0, 0))).isEqualTo(120);
        assertThat(TimelineJudge.estimateVisitMinutes(poi("公园", "风景名胜;公园", "", false, 0, 0))).isEqualTo(90);
        assertThat(TimelineJudge.estimateVisitMinutes(poi("故宫", "风景名胜", "", false, 0, 0))).isEqualTo(150);
        assertThat(TimelineJudge.estimateVisitMinutes(poi("其他", "购物", "", false, 0, 0))).isEqualTo(90);
    }

    @Test
    void allowsNightFriendlyLastStopUntilNineThirtyPm() {
        PlanningContext base = context(null, "normal");
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("景山公园", "风景名胜;公园", "06:00-21:00", true, 116.401, 39.901));
        catalog.addAttraction("北京", poi("南头古城夜市", "风景名胜;古镇", "00:00-23:59", true, 116.402, 39.902));
        catalog.addHotel("北京", poi("北京饭店", "酒店", "", false, 116.400, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", "餐饮", "", false, 116.400, 39.900));
        catalog.addRestaurant("北京", poi("晚餐铺", "餐饮", "", false, 116.400, 39.900));
        PlanningContext nightCtx = PlanningContext.of(base.requirements(), base.mapContext(), catalog);

        // 上午游园后吃午餐，傍晚游览夜游街区到 19:50 后吃晚餐，约 21:05 回酒店（晚于 20:00 但 <= 21:30）不报 DAY_OVERRUN
        List<String> codes = codes(nightCtx, route(
            new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30),
            new PlannedStop("A2", 18 * 60 + 10, 19 * 60 + 50)
        ));
        assertThat(codes).doesNotContain("DAY_OVERRUN");
    }

    @Test
    void doesNotMisreportAllDayOpenWithEveningShowHoursAndSchedulesNightSpotAfterDinner() {
        PlanningContext base = context(null, "normal");
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(108.95, 34.22);
        catalog.center("西安", center);
        catalog.addAttraction("西安", poi("大雁塔", "风景名胜;精选景点", "08:30-17:40", true, 108.964, 34.219));
        catalog.addAttraction("西安", poi("大唐不夜城", "风景名胜;精选景点", "全天开放，演出18:30-22:30", true, 108.964, 34.214));
        catalog.addAttraction("西安", poi("西安钟楼", "风景名胜;精选景点", "08:30-18:00", true, 108.947, 34.259));
        catalog.addHotel("西安", poi("亚朵酒店", "酒店", "", false, 108.945, 34.259));
        catalog.addRestaurant("西安", poi("午餐店", "餐饮", "", false, 108.960, 34.220));
        catalog.addRestaurant("西安", poi("晚餐店", "餐饮", "", false, 108.964, 34.215));
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("西安", 1)),
                null, null, null, null, null, null, "normal",
                List.of(), List.of(), List.of(), null
            )
        );
        PlanningContext xianCtx = PlanningContext.of(req, base.mapContext(), catalog);
        PlannedRoute raw = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "盛唐夜游")),
            "hybrid-ai"
        );

        assertThat(TimelineJudge.openAt("全天开放，演出18:30-22:30", 15 * 60 + 46)).isTrue();
        assertThat(TimelineJudge.estimateVisitMinutes(poi("西安钟楼", "风景名胜;精选景点", "", false, 0, 0))).isEqualTo(60);

        PlannedRoute scheduled = TimelineJudge.schedule(xianCtx, raw, null);
        PlannedStop nightStop = scheduled.safeDays().getFirst().safeStops().get(1);
        assertThat(nightStop.startMinute()).isGreaterThanOrEqualTo(18 * 60 + 30);
        assertThat(TimelineJudge.check(xianCtx, scheduled)).isEmpty();
    }
}
