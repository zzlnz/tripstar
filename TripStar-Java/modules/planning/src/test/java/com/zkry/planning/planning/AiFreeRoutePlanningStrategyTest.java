package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.FreeRouteAnswer;
import com.zkry.planning.domain.FreeRouteDay;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** ai-free：合法草案采纳、非法 ID 过滤、同城酒店归一、失败与低分回退。 */
class AiFreeRoutePlanningStrategyTest {

    private final RouteSkeletonBuilder skeletonBuilder = mock(RouteSkeletonBuilder.class);
    private final RouteQualityScorer scorer = mock(RouteQualityScorer.class);
    private final PlanConsistencyChecker checker = mock(PlanConsistencyChecker.class);
    private final PlanRepairService repairService = mock(PlanRepairService.class);
    private final RoutePostProcessor postProcessor = mock(RoutePostProcessor.class);
    private final AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
    private final PromptResourceService promptResourceService = mock(PromptResourceService.class);
    private final RequirementsMerger merger = new RequirementsMerger();

    private final AiFreeRoutePlanningStrategy strategy = new AiFreeRoutePlanningStrategy(
        skeletonBuilder, scorer, checker, repairService, postProcessor,
        structuredOutputService, promptResourceService);

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.6", "", "");
    }

    private PlanningContext context(List<String> avoid) {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), avoid, null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        for (String name : List.of("故宫", "景山公园", "北海公园", "天坛", "颐和园", "环球影城")) {
            catalog.addAttraction("北京", poi(name));
        }
        catalog.addHotel("北京", poi("北京饭店"));
        catalog.addHotel("北京", poi("王府井酒店"));
        for (String name : List.of("午餐铺", "晚餐铺", "面馆", "烤鸭店")) {
            catalog.addRestaurant("北京", poi(name));
        }
        return PlanningContext.of(requirements, MapPlanningContext.empty("amap", "test"), catalog);
    }

    private RouteSkeleton skeleton() {
        DaySkeleton day0 = new DaySkeleton(0, "北京", "故宫·景山", new MapPoint(116.4, 39.9),
            List.of("A1", "A2", "A3"), List.of(), 2, 4, false, false,
            "H1", List.of("R1", "R2"), "中轴线");
        DaySkeleton day1 = new DaySkeleton(1, "北京", "颐和园", new MapPoint(116.3, 39.95),
            List.of("A4", "A5"), List.of(), 2, 4, false, false,
            "H1", List.of("R1", "R2"), "皇家园林");
        return new RouteSkeleton(List.of(day0, day1), "算法骨架", 70);
    }

    private PlannedRoute fallback() {
        return new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                    List.of("R1", "R2"), "H1", "中轴线"),
                new PlannedDay(1, List.of(new PlannedStop("A4"), new PlannedStop("A5")),
                    List.of("R1", "R2"), "H1", "皇家园林")
            ),
            "hybrid-algo"
        );
    }

    private void stubBase() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(fallback());
        when(postProcessor.process(any(), any())).thenAnswer(invocation -> invocation.getArgument(1));
        when(checker.check(any(), any())).thenReturn(List.of());
        when(structuredOutputService.format(eq(FreeRouteAnswer.class))).thenReturn("format");
        when(promptResourceService.load(anyString())).thenReturn("system");
        when(promptResourceService.render(anyString(), anyMap())).thenReturn("user");
        when(repairService.repair(any(), any(), any())).thenAnswer(invocation -> invocation.getArgument(1));
    }

    private void stubScores(int aiScore, int fallbackScore) {
        when(scorer.score(any(), any())).thenAnswer(invocation -> {
            PlannedRoute route = invocation.getArgument(1);
            int total = route.strategyId().startsWith("ai-free") ? aiScore : fallbackScore;
            return new RouteScore(total, Map.of(), true);
        });
    }

    private FreeRouteAnswer answer(FreeRouteDay... days) {
        return new FreeRouteAnswer(List.of(days), "ok");
    }

    private void stubAi(FreeRouteAnswer answer) {
        when(structuredOutputService.callDirectForObject(
            any(), eq(FreeRouteAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenReturn(Optional.of(answer));
    }

    @Test
    void acceptsLegalFreeDraftAndKeepsNarrative() {
        stubBase();
        stubScores(80, 70);
        stubAi(answer(
            new FreeRouteDay(0, List.of("A1", "A2"), "H1", "R1", "R2", "中轴线", "先看中轴，再去胡同"),
            new FreeRouteDay(1, List.of("A4", "A5"), "H1", "R3", "R4", "皇家园林", "把园林放在第二天")
        ));

        PlannedRoute route = strategy.plan(context(List.of()));

        assertThat(route.strategyId()).isEqualTo("ai-free");
        assertThat(route.safeDays().get(0).safeStops())
            .extracting(PlannedStop::poiId).containsExactly("A1", "A2");
        assertThat(route.safeDays().get(0).safeNarrative()).isEqualTo("先看中轴，再去胡同");
        assertThat(route.safeDays().get(0).safeMealPoiIds()).containsExactly("R1", "R2");
        assertThat(route.safeDays().get(1).safeTheme()).isEqualTo("皇家园林");
    }

    @Test
    void keepsLegalVisitTimesAndDropsOverlappingOnes() {
        stubBase();
        stubScores(80, 70);
        FreeRouteDay day0 = new FreeRouteDay(0, List.of("A1", "A2"), "H1", "R1", "R2",
            "中轴线", "", List.of("09:30-11:30", "11:00-13:00"));
        FreeRouteDay day1 = new FreeRouteDay(1, List.of("A4"), "H1", "R3", "R4", "园林", "");
        stubAi(new FreeRouteAnswer(List.of(day0, day1), "ok", "中轴线一日"));

        PlannedRoute route = strategy.plan(context(List.of()));

        assertThat(route.safeTitle()).isEqualTo("中轴线一日");
        List<PlannedStop> stops = route.safeDays().get(0).safeStops();
        assertThat(stops.get(0).startMinute()).isEqualTo(9 * 60 + 30);
        assertThat(stops.get(0).endMinute()).isEqualTo(11 * 60 + 30);
        // 第二站与第一站重叠，时间被丢弃，由组装阶段补默认作息。
        assertThat(stops.get(1).startMinute()).isNull();
        assertThat(stops.get(1).endMinute()).isNull();
    }

    @Test
    void parseVisitTimeRejectsInvalidRanges() {
        assertThat(strategy.parseVisitTime("09:30-11:30")).containsExactly(570, 690);
        assertThat(strategy.parseVisitTime("11:30-09:30")).isNull();
        assertThat(strategy.parseVisitTime("09:30-09:45")).isNull();
        assertThat(strategy.parseVisitTime("25:00-26:00")).isNull();
        assertThat(strategy.parseVisitTime("abc")).isNull();
    }

    @Test
    void dropsUnknownCrossCityAndAvoidedIds() {
        stubBase();
        stubScores(80, 70);
        stubAi(answer(
            new FreeRouteDay(0, List.of("A999", "A6", "A1"), "H1", "R1", "R2", "主题", ""),
            new FreeRouteDay(1, List.of("A4"), "H1", "R3", "R4", "主题", "")
        ));

        PlannedRoute route = strategy.plan(context(List.of("环球影城")));

        assertThat(route.strategyId()).isEqualTo("ai-free");
        assertThat(route.safeDays().get(0).safeStops())
            .extracting(PlannedStop::poiId).containsExactly("A1");
        assertThat(route.safeDays().get(1).safeStops())
            .extracting(PlannedStop::poiId).containsExactly("A4");
    }

    @Test
    void unifiesHotelWithinSameCityBlock() {
        stubBase();
        stubScores(80, 70);
        stubAi(answer(
            new FreeRouteDay(0, List.of("A1", "A2"), "H1", "R1", "R2", "主题", ""),
            new FreeRouteDay(1, List.of("A4", "A5"), "H2", "R3", "R4", "主题", "")
        ));

        PlannedRoute route = strategy.plan(context(List.of()));

        assertThat(route.safeDays()).extracting(PlannedDay::hotelPoiId).containsOnly("H1");
    }

    @Test
    void fallsBackWhenAiReturnsNothing() {
        stubBase();
        when(structuredOutputService.callDirectForObject(
            any(), eq(FreeRouteAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenReturn(Optional.empty());

        PlannedRoute route = strategy.plan(context(List.of()));

        assertThat(route.strategyId()).isEqualTo("skeleton-fallback");
        assertThat(route.safeDays().get(0).safeStops())
            .extracting(PlannedStop::poiId).containsExactly("A1", "A2");
    }

    @Test
    void fallsBackWhenAiThrows() {
        stubBase();
        when(structuredOutputService.callDirectForObject(
            any(), eq(FreeRouteAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenThrow(new RuntimeException("AI 超时"));

        assertThat(strategy.plan(context(List.of())).strategyId()).isEqualTo("skeleton-fallback");
    }

    @Test
    void fallsBackWhenBlockingDefectsRemain() {
        stubBase();
        stubScores(80, 70);
        stubAi(answer(
            new FreeRouteDay(0, List.of("A1", "A2"), "H1", "R1", "R2", "主题", ""),
            new FreeRouteDay(1, List.of(), "H1", "R3", "R4", "主题", "")
        ));
        when(checker.check(any(), any())).thenReturn(
            List.of(new PlanDefect("EMPTY_DAY", "high", 1, "", "Day 2 没有安排景点")));

        assertThat(strategy.plan(context(List.of())).strategyId()).isEqualTo("skeleton-fallback");
    }

    @Test
    void fallsBackWhenAiScoreIsClearlyLower() {
        stubBase();
        stubScores(60, 90);
        stubAi(answer(
            new FreeRouteDay(0, List.of("A1", "A2"), "H1", "R1", "R2", "主题", ""),
            new FreeRouteDay(1, List.of("A4", "A5"), "H1", "R3", "R4", "主题", "")
        ));

        assertThat(strategy.plan(context(List.of())).strategyId()).isEqualTo("skeleton-fallback");
    }
}
