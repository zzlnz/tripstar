package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.review.ObjectiveReviewBaseline;
import com.zkry.planning.support.RouteBudgetEstimator;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.service.LiveTravelFactService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 4 项基于实时外部数据的排程与评分闭环优化。 */
class DataDrivenAlgorithmOptimizationTest {

    private static final MapPoint HZ_CENTER = new MapPoint(120.155, 30.274);
    private static final MapPoint SZ_CENTER = new MapPoint(120.619, 31.299);
    private static final MapPoint BJ_CENTER = new MapPoint(116.397, 39.908);

    @Test
    void intercityTransportAdjustsTransferStartStopCapAndExactBudget() {
        TripRequirements req = requirements(
            List.of(new CityStay("杭州", 1), new CityStay("苏州", 1)),
            "2026-12-16",
            2500
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", HZ_CENTER);
        catalog.center("苏州", SZ_CENTER);
        String hzSpot = catalog.addAttraction("杭州", poi("西湖风景名胜区", "风景名胜", "4.8", HZ_CENTER, ""));
        String szSpot = catalog.addAttraction("苏州", poi("苏州博物馆", "博物馆", "4.9", SZ_CENTER, "09:00-17:00"));
        String hzHotel = catalog.addHotel("杭州", poi("全季酒店(西湖店)", "酒店", "4.7", HZ_CENTER, ""));
        String szHotel = catalog.addHotel("苏州", poi("亚朵酒店(观前街店)", "酒店", "4.8", SZ_CENTER, ""));
        String hzLunch = catalog.addRestaurant("杭州", poi("楼外楼", "餐厅", "4.6", HZ_CENTER, ""));
        String hzDinner = catalog.addRestaurant("杭州", poi("知味观", "餐厅", "4.6", HZ_CENTER, ""));
        String szLunch = catalog.addRestaurant("苏州", poi("松鹤楼", "餐厅", "4.7", SZ_CENTER, ""));
        String szDinner = catalog.addRestaurant("苏州", poi("得月楼", "餐厅", "4.7", SZ_CENTER, ""));

        IntercityTransport longLeg = new IntercityTransport(
            "杭州", "苏州", "高铁", 270, 285, "杭州 → 苏州 高铁 4小时30分 ¥285", "web_live", "", "");
        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(List.of(), true, "amap", ""),
            catalog,
            Map.of("杭州->苏州", longLeg),
            Map.of(),
            Map.of()
        );

        // 4.5h 跨城转场日：起步推迟到 14:00，景点数上限压到 1
        assertThat(ctx.transferStartMinute(1)).isEqualTo(14 * 60);
        assertThat(ctx.maxStopsForDay(1)).isEqualTo(1);

        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(hzSpot)), List.of(hzLunch, hzDinner), hzHotel, "西湖"),
            new PlannedDay(1, List.of(new PlannedStop(szSpot)), List.of(szLunch, szDinner), szHotel, "苏州")
        ), "hybrid");

        // 转场日 14:00 抵达后只排 1 站，不应误报午餐超时（途中用餐）
        List<PlanDefect> defects = TimelineJudge.check(ctx, route);
        assertThat(defects).noneMatch(d -> d.dayIndex() == 1 && "MEAL_WINDOW_MISS".equals(d.code()));

        // 预算估算直接采用真实跨城票价 ¥285（而非按直线距离拍脑袋估算的 ¥120）
        RouteBudgetEstimator.Estimate estimate = RouteBudgetEstimator.estimate(ctx, route);
        assertThat(estimate.interCity()).isEqualTo(285);
    }

    @Test
    void rainyForecastReservesIndoorCandidatesAndImpactsAdaptationScore() {
        List<MapPoi> attractions = new ArrayList<>();
        // 22 个高分纯户外公园 + 3 个评分略低的室内博物馆
        for (int i = 0; i < 22; i++) {
            attractions.add(poi("西湖生态公园" + i, "公园", "4.9",
                new MapPoint(120.15 + i * 0.002, 30.27 + i * 0.001), ""));
        }
        attractions.add(poi("浙江省博物馆", "博物馆", "4.6", new MapPoint(120.145, 30.255), ""));
        attractions.add(poi("中国丝绸博物馆", "博物馆", "4.6", new MapPoint(120.148, 30.228), ""));
        attractions.add(poi("杭州工艺美术博物馆", "博物馆", "4.5", new MapPoint(120.142, 30.318), ""));

        List<MapWeatherForecast> rainyWeathers = List.of(
            new MapWeatherForecast("2026-12-16", "杭州", "中雨", "小雨", 10, 5, "北风", "3级", "open-meteo", 92, ""),
            new MapWeatherForecast("2026-12-17", "杭州", "大雨", "中雨", 9, 4, "北风", "3级", "open-meteo", 88, "")
        );
        MapPlanningContext mapCtx = new MapPlanningContext(
            List.of(new MapCityContext("杭州", HZ_CENTER, attractions, List.of(), List.of(), rainyWeathers)),
            true, "amap", ""
        );
        TripRequirements req = requirements(List.of(new CityStay("杭州", 2)), "2026-12-16", 3000);

        CandidateCatalog built = new CandidatePoolBuilder().build(mapCtx, req);
        long indoorCount = built.attractionIds("杭州").stream()
            .map(id -> built.attraction(id).orElseThrow().name())
            .filter(name -> name.contains("博物馆"))
            .count();
        assertThat(indoorCount).isGreaterThanOrEqualTo(3);

        // 五维评分 adaptation：暴雨天安排室内馆显著高于纯户外公园
        CandidateCatalog scoreCat = new CandidateCatalog();
        scoreCat.center("杭州", HZ_CENTER);
        String parkId = scoreCat.addAttraction("杭州", poi("西溪国家湿地公园", "公园", "4.8", HZ_CENTER, ""));
        String museumId = scoreCat.addAttraction("杭州", poi("浙江省博物馆", "博物馆", "4.8", HZ_CENTER, ""));
        String hotelId = scoreCat.addHotel("杭州", poi("全季酒店", "酒店", "4.7", HZ_CENTER, ""));
        String meal1 = scoreCat.addRestaurant("杭州", poi("新白鹿", "餐厅", "4.6", HZ_CENTER, ""));
        String meal2 = scoreCat.addRestaurant("杭州", poi("绿茶餐厅", "餐厅", "4.6", HZ_CENTER, ""));

        PlanningContext rainCtx = PlanningContext.of(req, mapCtx, scoreCat);
        PlannedRoute outdoorRoute = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(parkId)), List.of(meal1, meal2), hotelId, "公园")
        ), "hybrid");
        PlannedRoute indoorRoute = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(museumId)), List.of(meal1, meal2), hotelId, "博物馆")
        ), "hybrid");

        int outdoorAdapt = ObjectiveReviewBaseline.evaluate(rainCtx, outdoorRoute, List.of()).dimensions().get("adaptation");
        int indoorAdapt = ObjectiveReviewBaseline.evaluate(rainCtx, indoorRoute, List.of()).dimensions().get("adaptation");
        assertThat(indoorAdapt).isGreaterThan(outdoorAdapt);

        // 历史气候参考（source=historical）不触发雨天误判
        MapPlanningContext histMapCtx = new MapPlanningContext(
            List.of(new MapCityContext("杭州", HZ_CENTER, attractions, List.of(), List.of(), List.of(
                new MapWeatherForecast("2026-12-16", "杭州", "大雨", "中雨", 10, 5, "北风", "3级", "historical", 95, "")
            ))),
            true, "amap", ""
        );
        PlanningContext histCtx = PlanningContext.of(req, histMapCtx, scoreCat);
        assertThat(histCtx.isRainyDay(0)).isFalse();
        assertThat(histCtx.isHeavyRainDay(0)).isFalse();
    }

    @Test
    void statutoryHolidayAddsQueueBufferAndSpreadsHighQueueVenues() {
        TripRequirements req = requirements(List.of(new CityStay("北京", 2)), "2026-10-01", 4000);
        CandidateCatalog cat = new CandidateCatalog();
        cat.center("北京", BJ_CENTER);
        String forbiddenCity = cat.addAttraction("北京", poi("故宫博物院", "博物馆", "4.9", new MapPoint(116.397, 39.916), "08:30-17:00"));
        String natMuseum = cat.addAttraction("北京", poi("中国国家博物馆", "博物馆", "4.9", new MapPoint(116.401, 39.905), "09:00-17:00"));
        String jingshan = cat.addAttraction("北京", poi("景山公园", "公园", "4.7", new MapPoint(116.397, 39.925), "06:30-21:00"));
        String beihai = cat.addAttraction("北京", poi("北海公园", "公园", "4.7", new MapPoint(116.389, 39.925), "06:30-21:00"));
        String hotelId = cat.addHotel("北京", poi("全季酒店(王府井店)", "酒店", "4.8", new MapPoint(116.410, 39.914), ""));
        String m1 = cat.addRestaurant("北京", poi("四季民福烤鸭", "餐厅", "4.8", new MapPoint(116.402, 39.915), ""));
        String m2 = cat.addRestaurant("北京", poi("便宜坊", "餐厅", "4.6", new MapPoint(116.405, 39.910), ""));

        HolidayCalendarService.HolidayInfo nationalDay = new HolidayCalendarService.HolidayInfo(
            LocalDate.of(2026, 10, 1), "周四", true, false, false, "国庆节", "客流高峰");
        HolidayCalendarService.HolidayInfo nationalDay2 = new HolidayCalendarService.HolidayInfo(
            LocalDate.of(2026, 10, 2), "周五", true, false, false, "国庆节", "客流高峰");

        PlanningContext holidayCtx = PlanningContext.of(
            req,
            new MapPlanningContext(List.of(), true, "amap", ""),
            cat,
            Map.of(),
            Map.of(),
            Map.of(0, nationalDay, 1, nationalDay2)
        );

        // 强预约大馆（故宫 + 国家博物馆）被塞在同一天时，PostProcessor 自动跨天分散
        PlannedRoute crammed = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(forbiddenCity), new PlannedStop(natMuseum)), List.of(m1, m2), hotelId, "中轴"),
            new PlannedDay(1, List.of(new PlannedStop(jingshan), new PlannedStop(beihai)), List.of(m1, m2), hotelId, "公园")
        ), "hybrid");

        PlannedRoute processed = new RoutePostProcessor().process(holidayCtx, crammed);
        long day0Hq = processed.safeDays().get(0).safeStops().stream()
            .map(s -> cat.attraction(s.poiId()).orElseThrow().name())
            .filter(n -> n.contains("故宫") || n.contains("国家博物馆"))
            .count();
        long day1Hq = processed.safeDays().get(1).safeStops().stream()
            .map(s -> cat.attraction(s.poiId()).orElseThrow().name())
            .filter(n -> n.contains("故宫") || n.contains("国家博物馆"))
            .count();
        assertThat(day0Hq).isEqualTo(1);
        assertThat(day1Hq).isEqualTo(1);
    }

    @Test
    void liveSpotFactsFlowIntoBudgetSeasonalCloseAndTuesdayClosureSwap() {
        // 2026-12-15 为周二，2026-12-16 为周三
        TripRequirements req = requirements(List.of(new CityStay("杭州", 2)), "2026-12-15", 2000);
        CandidateCatalog cat = new CandidateCatalog();
        cat.center("杭州", HZ_CENTER);
        String tuesdayClosedGallery = cat.addAttraction("杭州", poi("杭州某特色艺术馆", "景点", "4.8", HZ_CENTER, ""));
        String regularSpot = cat.addAttraction("杭州", poi("胡雪岩故居", "景点", "4.7", new MapPoint(120.175, 30.240), ""));
        String hotelId = cat.addHotel("杭州", poi("全季酒店", "酒店", "4.7", HZ_CENTER, ""));
        String m1 = cat.addRestaurant("杭州", poi("知味观", "餐厅", "4.6", HZ_CENTER, ""));
        String m2 = cat.addRestaurant("杭州", poi("外婆家", "餐厅", "4.6", HZ_CENTER, ""));

        Map<String, Map<String, LiveTravelFactService.SpotFact>> facts = Map.of(
            "杭州", Map.of(
                "杭州某特色艺术馆", new LiveTravelFactService.SpotFact(25, "web_live", true, "提前预约", "周二闭馆", "09:00-16:30"),
                "胡雪岩故居", new LiveTravelFactService.SpotFact(20, "web_live", false, "", "", "08:30-16:30")
            )
        );
        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(List.of(), true, "amap", ""),
            cat,
            Map.of(),
            facts,
            Map.of()
        );

        // 1. 预算估算直接使用实时核验门票 25 + 20 = 45（而非估算价 60+60）
        PlannedRoute onTuesday = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(tuesdayClosedGallery)), List.of(m1, m2), hotelId, "艺术"),
            new PlannedDay(1, List.of(new PlannedStop(regularSpot)), List.of(m1, m2), hotelId, "人文")
        ), "hybrid");
        RouteBudgetEstimator.Estimate est = RouteBudgetEstimator.estimate(ctx, onTuesday);
        assertThat(est.attractions()).isEqualTo(45);

        // 2. TimelineJudge 直接拦住周二闭馆 + 17:00 到达冬季 16:30 闭园的景点
        List<PlanDefect> tuesdayDefects = TimelineJudge.check(ctx, onTuesday);
        assertThat(tuesdayDefects).anyMatch(d -> "OPEN_TIME_CONFLICT".equals(d.code()) && d.detail().contains("周二闭馆"));

        PlannedRoute lateArrival = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(regularSpot, 17 * 60, 18 * 60)), List.of(m1, m2), hotelId, "人文")
        ), "hybrid");
        assertThat(TimelineJudge.check(ctx, lateArrival))
            .anyMatch(d -> "OPEN_TIME_CONFLICT".equals(d.code()) && d.detail().contains("16:30"));

        // 3. RoutePostProcessor 自动把周二闭馆的艺术馆换到周三（Day 2）
        PlannedRoute swapped = new RoutePostProcessor().process(ctx, onTuesday);
        assertThat(swapped.safeDays().get(0).safeStops().getFirst().poiId()).isEqualTo(regularSpot);
        assertThat(swapped.safeDays().get(1).safeStops().getFirst().poiId()).isEqualTo(tuesdayClosedGallery);
    }

    @Test
    void chainHotelFirstUpgradesIndependentHotelAndImprovesScores() {
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("苏州", 1)), "2026-12-16", 2000, "total",
            "公共交通", "中端舒适", Companions.unknown(), "balanced",
            List.of("历史文化"), List.of(), List.of(), "", 1.0
        );
        CandidateCatalog cat = new CandidateCatalog();
        cat.center("苏州", SZ_CENTER);
        String spot = cat.addAttraction("苏州", poi("拙政园", "风景名胜", "4.9", SZ_CENTER, "07:30-17:30"));
        // 非连锁单体酒店离景点仅 0.4km，但亚朵（目标中端连锁）距景点 1.4km，算法应优先升级为亚朵
        String unknownHotel = cat.addHotel("苏州", poi("苏州桐星国际酒店", "酒店", "4.6",
            new MapPoint(120.622, 31.300), ""));
        String atourHotel = cat.addHotel("苏州", poi("亚朵酒店(平江路店)", "酒店", "4.8",
            new MapPoint(120.630, 31.305), ""));
        String m1 = cat.addRestaurant("苏州", poi("松鹤楼", "餐厅", "4.7", SZ_CENTER, ""));
        String m2 = cat.addRestaurant("苏州", poi("得月楼", "餐厅", "4.7", SZ_CENTER, ""));

        PlanningContext ctx = PlanningContext.of(req, new MapPlanningContext(List.of(), true, "amap", ""), cat);
        PlannedRoute withUnknown = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(spot)), List.of(m1, m2), unknownHotel, "园林")
        ), "hybrid");
        PlannedRoute withChain = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop(spot)), List.of(m1, m2), atourHotel, "园林")
        ), "hybrid");

        PlannedRoute processed = new RoutePostProcessor().process(ctx, withUnknown);
        assertThat(processed.safeDays().getFirst().hotelPoiId()).isEqualTo(atourHotel);

        RouteQualityScorer scorer = new RouteQualityScorer();
        assertThat(scorer.score(ctx, withChain).safeBreakdown().get("hotel"))
            .isGreaterThan(scorer.score(ctx, withUnknown).safeBreakdown().get("hotel"));
        assertThat(ObjectiveReviewBaseline.evaluate(ctx, withChain, List.of()).dimensions().get("adaptation"))
            .isGreaterThan(ObjectiveReviewBaseline.evaluate(ctx, withUnknown, List.of()).dimensions().get("adaptation"));
    }

    private TripRequirements requirements(List<CityStay> cities, String startDate, Integer budget) {
        return new TripRequirements(
            cities, startDate, budget, "total", "公共交通", "舒适型酒店",
            Companions.unknown(), "balanced", List.of("历史文化"), List.of(), List.of(), "", 1.0
        );
    }

    private MapPoi poi(String name, String type, String rating, MapPoint pt, String openTime) {
        boolean known = openTime != null && !openTime.isBlank();
        return new MapPoi(name, "测试地址", pt, type, rating, "", "", openTime, openTime, known, "", null, "", "");
    }
}
