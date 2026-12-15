package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.LiveTravelFactService;
import com.zkry.trip.service.TripPlanValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 组装：备选点过滤与安排说明回填。 */
class PlanAssemblerTest {

    private final TripPlanValidator validator = mock(TripPlanValidator.class);
    private final TicketPriceCatalog ticketPrices = mock(TicketPriceCatalog.class);
    private final PlanAssembler assembler = new PlanAssembler(validator, ticketPrices);
    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), "风景名胜", "4.5", "", "");
    }

    private PlanningContext context(List<String> avoid) {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), avoid, null
            )
        );
        MapPoint center = new MapPoint(116.4, 39.9);
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", 116.405, 39.905));
        catalog.addAttraction("北京", poi("景山公园", 116.406, 39.906));
        catalog.addAttraction("北京", poi("北海公园", 116.404, 39.904));
        catalog.addAttraction("北京", poi("天坛", 116.403, 39.903));
        catalog.addAttraction("北京", poi("环球影城", 116.407, 39.907));
        catalog.addHotel("北京", poi("北京饭店", 116.4, 39.9));
        catalog.addRestaurant("北京", poi("午餐铺", 116.401, 39.901));
        catalog.addRestaurant("北京", poi("晚餐铺", 116.402, 39.902));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test");
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    @BeforeEach
    void setUp() {
        when(ticketPrices.lookup(any(), any(), any())).thenReturn(new TicketPriceCatalog.Price(null, "unknown"));
        when(validator.calculateBudget(any(), any())).thenReturn(new Budget(0, 0, 0, 0, 0, 0, 0));
        when(validator.buildExactWeatherInfos(any(), any())).thenReturn(List.of());
    }

    @Test
    void setsUnverifiedTicketToNullAndPopulatesStructuredSpotFactWhenPresent() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        MapPoint center = new MapPoint(116.4, 39.9);
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫博物院", 116.405, 39.905));
        catalog.addAttraction("北京", poi("未知票价园", 116.406, 39.906));
        catalog.addHotel("北京", poi("北京饭店", 116.4, 39.9));
        catalog.addRestaurant("北京", poi("午餐铺", 116.401, 39.901));
        catalog.addRestaurant("北京", poi("晚餐铺", 116.402, 39.902));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test");
        Map<String, Map<String, LiveTravelFactService.SpotFact>> facts = Map.of(
            "北京", Map.of(
                "故宫博物院",
                new LiveTravelFactService.SpotFact(
                    40, "web_live", "seasonal", "11-3月淡季¥40，旺季¥60",
                    "故宫博物院微信小程序", "2026-12-13", Boolean.TRUE,
                    "提前7天预约", "周一闭馆", "08:30-16:30"
                )
            )
        );
        PlanningContext ctx = PlanningContext.of(requirements, mapContext, catalog, Map.of(), facts, Map.of());
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "中轴线")),
            "ai-free"
        );

        TripPlan plan = assembler.assemble(ctx, route, null, List.of());
        List<com.zkry.trip.dto.Attraction> attrs = plan.days().getFirst().attractions();

        assertThat(attrs.get(0).ticket_price()).isEqualTo(40);
        assertThat(attrs.get(0).price_type()).isEqualTo("seasonal");
        assertThat(attrs.get(0).price_note()).isEqualTo("11-3月淡季¥40，旺季¥60");
        assertThat(attrs.get(0).official_channel()).isEqualTo("故宫博物院微信小程序");
        assertThat(attrs.get(0).verified_at()).isEqualTo("2026-12-13");

        assertThat(attrs.get(1).ticket_price()).isNull();
        assertThat(attrs.get(1).price_type()).isEqualTo("unknown");
        assertThat(attrs.get(1).price_source()).isEqualTo("unknown");
    }

    @Test
    void fillsNarrativeAndNearbyAlternativesWithoutDuplicatesOrAvoidedPois() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "中轴线", "先看中轴，再去胡同")),
            "ai-free"
        );

        TripPlan plan = assembler.assemble(context(List.of("环球影城")), route, null, List.of());

        DayPlan day = plan.days().getFirst();
        assertThat(day.description()).isEqualTo("先看中轴，再去胡同");
        assertThat(day.safeAlternatives()).hasSize(2);
        assertThat(day.safeAlternatives()).extracting(attraction -> attraction.name())
            .doesNotContain("环球影城", "故宫", "景山公园");
        assertThat(day.safeAlternatives()).extracting(attraction -> attraction.name())
            .containsExactlyInAnyOrder("北海公园", "天坛");
    }

    @Test
    void fillsTitleSourcesAndPerStopTimes() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1", 9 * 60 + 30, 11 * 60 + 30), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "中轴线", "")),
            "ai-free",
            "北京中轴线 1 日"
        );

        TripPlan plan = assembler.assemble(context(List.of()), route, null, List.of());

        assertThat(plan.title()).isEqualTo("北京中轴线 1 日");
        assertThat(plan.safeSources()).extracting(source -> source.type())
            .containsExactly("amap", "ai");
        assertThat(plan.safeSources()).allMatch(source ->
            "高德地图 POI".equals(source.label()) || "AI 编排".equals(source.label()));
        List<com.zkry.trip.dto.Attraction> attractions = plan.days().getFirst().attractions();
        assertThat(attractions.get(0).start_time()).isEqualTo("09:30");
        assertThat(attractions.get(0).end_time()).isEqualTo("11:30");
        // AI 没给时间的第二站按默认作息补齐。
        assertThat(attractions.get(1).start_time()).isEqualTo("14:00");
        assertThat(attractions.get(1).end_time()).isEqualTo("16:00");
    }

    @Test
    void fallsBackToCityAndDaysWhenAiTitleIsBlank() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "", "")),
            "skeleton-fallback"
        );

        TripPlan plan = assembler.assemble(context(List.of()), route, null, List.of());

        assertThat(plan.title()).isEqualTo("北京 · 1 天");
    }

    @Test
    void fallsBackToThemeWhenNarrativeIsBlank() {
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "中轴线")),
            "ai-free"
        );

        TripPlan plan = assembler.assemble(context(List.of()), route, null, List.of());

        assertThat(plan.days().getFirst().description()).isEqualTo("中轴线");
    }

    @Test
    void includesHotelAdjacentBreakfastAndRequirementHighlights() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of("故宫"), List.of(), "想去天坛，晚上喝点小酒"
            )
        );
        MapPoint center = new MapPoint(116.4, 39.9);
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("故宫", 116.405, 39.905));
        catalog.addAttraction("北京", poi("天坛", 116.403, 39.903));
        catalog.addHotel("北京", poi("北京饭店", 116.4, 39.9));
        catalog.addRestaurant("北京", poi("午餐铺", 116.401, 39.901));
        catalog.addRestaurant("北京", poi("晚餐铺", 116.402, 39.902));
        String breakfastId = catalog.addRestaurant("北京", poi("老北京豆浆早点铺", 116.4005, 39.9005));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test");
        PlanningContext ctx = PlanningContext.of(requirements, mapContext, catalog);

        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0,
                List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "中轴线", "", breakfastId)),
            "ai-free"
        );

        TripPlan plan = assembler.assemble(ctx, route, null, List.of());
        DayPlan day = plan.days().getFirst();
        assertThat(day.meals()).hasSize(3);
        assertThat(day.meals().getFirst().type()).isEqualTo("breakfast");
        assertThat(day.meals().getFirst().name()).isEqualTo("老北京豆浆早点铺");
        assertThat(day.meals().getFirst().description()).contains("距酒店约");

        assertThat(plan.safeUserNotes()).contains("想去天坛");
        assertThat(plan.safeRequirementHighlights()).anyMatch(h -> h.text().equals("故宫") && h.matched() && "card-day-0-attr-0".equals(h.card_id()));
        assertThat(plan.safeRequirementHighlights()).anyMatch(h -> h.text().equals("想去天坛") && h.matched() && "card-day-0-attr-1".equals(h.card_id()));
        assertThat(plan.safeRequirementHighlights()).anyMatch(h -> h.text().equals("晚上喝点小酒") && !h.matched());
    }
}
