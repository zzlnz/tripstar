package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 路线收口：酒店按质心、景点就近排序、午晚餐不重复品牌。 */
class RoutePostProcessorTest {

    private final RoutePostProcessor processor = new RoutePostProcessor();
    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), "景点", "4.5", "", "");
    }

    private PlanningContext context() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.40, 39.90));
        catalog.addAttraction("北京", poi("景点A", 116.401, 39.901));
        catalog.addAttraction("北京", poi("景点B", 116.410, 39.910));
        catalog.addAttraction("北京", poi("景点C", 116.420, 39.920));
        catalog.addHotel("北京", poi("近酒店", 116.4005, 39.9005));
        catalog.addHotel("北京", poi("远酒店", 116.800, 39.900));
        catalog.addRestaurant("北京", poi("午餐铺", 116.4015, 39.9015));
        catalog.addRestaurant("北京", poi("晚餐铺", 116.4025, 39.9025));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", new MapPoint(116.40, 39.90), List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    @Test
    void selectsNearestHotelAndOrdersStopsFromHotel() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(
                0,
                List.of(new PlannedStop("A3"), new PlannedStop("A1"), new PlannedStop("A2")),
                List.of(),
                null,
                "旧主题"
            )),
            "ai-led"
        );

        PlannedRoute processed = processor.process(context(), route);

        assertThat(processed.strategyId()).isEqualTo("ai-led");
        PlannedDay day = processed.safeDays().getFirst();
        assertThat(day.hotelPoiId()).isEqualTo("H1");
        assertThat(day.safeStops()).extracting(PlannedStop::poiId).containsExactly("A1", "A2", "A3");
        assertThat(day.safeMealPoiIds()).containsExactly("R1", "R2");
        assertThat(day.safeTheme()).isEqualTo("旧主题");
    }

    @Test
    void dropsDaysOutsideTheTravelRange() {
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1")), List.of(), "H1", ""),
                new PlannedDay(9, List.of(new PlannedStop("A2")), List.of(), "H1", "")
            ),
            "rule"
        );

        PlannedRoute processed = processor.process(context(), route);

        assertThat(processed.safeDays()).hasSize(1);
        assertThat(processed.safeDays().getFirst().safeStops()).extracting(PlannedStop::poiId)
            .containsExactly("A1");
    }

    @Test
    void enrichesCentroidHotelAndNearbyMealsViaAmapAroundSearch() throws Exception {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        MapPoi centroidHotel = new MapPoi(
            "南山重心亚朵酒店", "南山区中心路", new MapPoint(113.930, 22.532),
            "住宿服务;宾馆酒店", "4.8", "", "", "", "", false, "H_CENTROID", 420.0, "", ""
        );
        MapPoi lunchNearby = new MapPoi(
            "南头古城茶楼", "南山区南头街", new MapPoint(113.921, 22.531),
            "餐饮服务;中餐厅", "4.7", "", "", "10:00-22:00", "10:00-22:00", true, "R_NEAR_1", 75.0, "", ""
        );
        MapPoi dinnerNearby = new MapPoi(
            "海岸城粤菜馆", "南山区文心五路", new MapPoint(113.941, 22.535),
            "餐饮服务;中餐厅", "4.8", "", "", "11:00-22:30", "11:00-22:30", true, "R_NEAR_2", 95.0, "", ""
        );
        when(amap.searchPoisAround(eq("深圳"), any(), eq(3500), anyString(), anyString(), anyInt()))
            .thenReturn(List.of(centroidHotel));
        when(amap.searchPoisAround(eq("深圳"), any(), eq(1800), eq("050000"), anyString(), anyInt()))
            .thenReturn(List.of(lunchNearby), List.of(dinnerNearby));

        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("深圳", 1)),
                null, 3000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("深圳", new MapPoint(114.057, 22.543));
        catalog.addAttraction("深圳", poi("南头古城", 113.920, 22.530));
        catalog.addAttraction("深圳", poi("深圳湾公园", 113.940, 22.534));
        // 初始目录里的酒店与餐厅都在 15km 外的福田/罗湖
        catalog.addHotel("深圳", poi("罗湖老牌酒店", 114.120, 22.545));
        catalog.addRestaurant("深圳", poi("岗厦北点都德", 114.065, 22.538));
        catalog.addRestaurant("深圳", poi("东门早茶店", 114.118, 22.546));

        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(
                List.of(new MapCityContext("深圳", new MapPoint(114.057, 22.543), List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "南山海滨")),
            "ai-free"
        );

        RoutePostProcessor amapProcessor = new RoutePostProcessor(amap);
        PlannedRoute processed = amapProcessor.process(ctx, route);
        PlannedDay day = processed.safeDays().getFirst();

        assertThat(ctx.catalog().hotel(day.hotelPoiId()).orElseThrow().name()).isEqualTo("南山重心亚朵酒店");
        assertThat(day.safeMealPoiIds()).hasSize(2);
        assertThat(ctx.catalog().restaurant(day.safeMealPoiIds().get(0)).orElseThrow().name()).isEqualTo("南头古城茶楼");
        assertThat(ctx.catalog().restaurant(day.safeMealPoiIds().get(1)).orElseThrow().name()).isEqualTo("海岸城粤菜馆");
    }

    @Test
    void flipsToFarToNearWhenEveningStopIsFarFromHotel() {
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("深圳", 1)),
                null, 3000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("深圳", new MapPoint(114.04, 22.55));
        // 酒店在福田景田，A1 华侨城距酒店约 5.5km，A2 南头古城距酒店约 11.5km（同方向一条线）
        catalog.addAttraction("深圳", poi("华侨城创意园", 113.99, 22.54));
        catalog.addAttraction("深圳", poi("南头古城", 113.92, 22.54));
        catalog.addHotel("深圳", poi("景田酒店", 114.04, 22.55));
        catalog.addRestaurant("深圳", poi("南头茶楼", 113.921, 22.541));
        catalog.addRestaurant("深圳", poi("华侨城餐厅", 113.991, 22.541));
        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(
                List.of(new MapCityContext("深圳", new MapPoint(114.04, 22.55), List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "南山人文")),
            "hybrid"
        );

        PlannedRoute processed = processor.process(ctx, route);

        // 先去远的南头古城，再回近的华侨城，傍晚离酒店近一半！
        assertThat(processed.safeDays().getFirst().safeStops())
            .extracting(PlannedStop::poiId)
            .containsExactly("A2", "A1");
    }

    @Test
    void diversifiesSameCityMealCategoriesAcrossDaysAndReanchorsFarSuburbDinnerToHotel() {
        // 固定选未来周三起行（周三、周四均非周一闭馆日），避免日期过期被顺延后在不同时区落到周一触发整日互换
        java.time.LocalDate futureWednesday = java.time.LocalDate.now().plusDays(1)
            .with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.WEDNESDAY));
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("西安", 2)),
                futureWednesday.toString(), 5000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("西安", new MapPoint(108.947, 34.259));
        // Day 1: 市区钟楼 + 回民街；Day 2: 远郊兵马俑 + 华清宫（距酒店 > 25km）
        catalog.addAttraction("西安", poi("西安钟楼", 108.947, 34.259));
        catalog.addAttraction("西安", poi("回民街", 108.944, 34.262));
        catalog.addAttraction("西安", poi("秦始皇帝陵博物院", 109.278, 34.384));
        catalog.addAttraction("西安", poi("华清宫", 109.211, 34.365));
        catalog.addHotel("西安", poi("钟楼亚朵酒店", 108.945, 34.259));

        // Day 1 选了水盆羊肉与陕菜；同片区另有一家重复的羊肉泡馍馆（近）与一家面馆（略远但在2km内），第二天应避开再吃泡馍/水盆羊肉
        catalog.addRestaurant("西安", new MapPoi("水盆羊肉总店", "地址", new MapPoint(108.947, 34.260), "餐饮", "4.8", "", ""));
        catalog.addRestaurant("西安", new MapPoi("钟楼陕菜馆", "地址", new MapPoint(108.945, 34.258), "餐饮", "4.7", "", ""));
        catalog.addRestaurant("西安", new MapPoi("临潼秦悦府餐厅", "地址", new MapPoint(109.277, 34.383), "餐饮", "4.5", "", ""));
        catalog.addRestaurant("西安", new MapPoi("临潼泡馍馆", "地址", new MapPoint(109.212, 34.364), "餐饮", "4.7", "", ""));
        catalog.addRestaurant("西安", new MapPoi("酒店旁泡馍馆", "地址", new MapPoint(108.946, 34.259), "餐饮", "4.8", "", ""));
        catalog.addRestaurant("西安", new MapPoi("酒店旁BiangBiang面馆", "地址", new MapPoint(108.948, 34.259), "餐饮", "4.7", "", ""));

        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(
                List.of(new MapCityContext("西安", new MapPoint(108.947, 34.259), List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );
        PlannedRoute route = new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                    List.of("R1", "R2"), "H1", "钟楼回坊"),
                new PlannedDay(1, List.of(new PlannedStop("A3"), new PlannedStop("A4")),
                    List.of("R3", "R4"), "H1", "秦陵华清")
            ),
            "hybrid"
        );

        PlannedRoute processed = processor.process(ctx, route);
        PlannedDay day2 = processed.safeDays().get(1);
        // 远郊日晚餐应回锚到市区酒店周边，且避开已选过的水盆羊肉/泡馍品类
        String day2DinnerName = ctx.catalog().restaurant(day2.safeMealPoiIds().get(1)).orElseThrow().name();
        assertThat(day2DinnerName).isEqualTo("酒店旁BiangBiang面馆");
    }

    @Test
    void avoidsFastFoodMalatangForDinnerWhenLocalDiningExistsNearby() {
        TripRequirements req = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("杭州", 1)),
                null, 5000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.17, 30.24));
        catalog.addAttraction("杭州", poi("西湖", 120.15, 30.24));
        catalog.addAttraction("杭州", poi("钱江新城公园", 120.19, 30.245));
        // 酒店靠近 A1 西湖（order 保持 A1 -> A2，末站 A2 距酒店约 4km < 6km 不会触发反转）
        catalog.addHotel("杭州", poi("西湖亚朵酒店", 120.148, 30.240));
        catalog.addRestaurant("杭州", new MapPoi("西湖小馆", "地址", new MapPoint(120.151, 30.241), "餐饮;杭帮菜", "4.8", "", ""));
        // 麻辣烫离末站 A2 更近，但本地正餐也在 1km 内，晚餐必须优先选正餐而非麻辣烫。
        catalog.addRestaurant("杭州", new MapPoi("杨国福麻辣烫(钱江路店)", "地址", new MapPoint(120.190, 30.245), "餐饮", "4.7", "", ""));
        catalog.addRestaurant("杭州", new MapPoi("杭帮菜馆(钱江路店)", "地址", new MapPoint(120.193, 30.246), "餐饮;中餐厅", "4.7", "", ""));
        PlanningContext ctx = PlanningContext.of(
            req,
            new MapPlanningContext(
                List.of(new MapCityContext("杭州", new MapPoint(120.17, 30.24), List.of(), List.of(), List.of(), List.of())),
                true, "amap", "test"
            ),
            catalog
        );
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of(), "H1", "钱江漫步")),
            "hybrid"
        );

        PlannedRoute processed = processor.process(ctx, route);
        String dinnerName = ctx.catalog().restaurant(processed.safeDays().getFirst().safeMealPoiIds().get(1))
            .orElseThrow().name();
        assertThat(dinnerName).isEqualTo("杭帮菜馆(钱江路店)");
    }
}
