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
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.domain.SkeletonChoiceAnswer;
import com.zkry.planning.domain.SkeletonDayChoice;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Hybrid 策略：AI 合法选点被采纳、非法 ID 被纠正、AI 失败回退贪心、评分低时被拒绝。 */
class HybridRoutePlanningStrategyTest {

    private final RouteSkeletonBuilder skeletonBuilder = mock(RouteSkeletonBuilder.class);
    private final RouteQualityScorer scorer = mock(RouteQualityScorer.class);
    private final AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
    private final PromptResourceService promptResourceService = mock(PromptResourceService.class);
    private final RequirementsMerger merger = new RequirementsMerger();

    private final HybridRoutePlanningStrategy strategy = new HybridRoutePlanningStrategy(
        skeletonBuilder, scorer, structuredOutputService, promptResourceService);

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.6", "", "");
    }

    private PlanningContext context() {
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        for (String name : List.of("故宫", "景山公园", "北海公园", "天坛", "颐和园")) {
            catalog.addAttraction("北京", poi(name));
        }
        catalog.addHotel("北京", poi("北京饭店"));
        catalog.addRestaurant("北京", poi("午餐铺"));
        catalog.addRestaurant("北京", poi("晚餐铺"));
        return PlanningContext.of(requirements, MapPlanningContext.empty("amap", "test"), catalog);
    }

    private RouteSkeleton skeleton() {
        DaySkeleton day0 = new DaySkeleton(0, "北京", "故宫·景山", new MapPoint(116.4, 39.9),
            List.of("A1", "A2", "A3"), List.of("A1"), 2, 3, false, false,
            "H1", List.of("R1", "R2"), "中轴线");
        DaySkeleton day1 = new DaySkeleton(1, "北京", "颐和园", new MapPoint(116.35, 39.95),
            List.of("A4", "A5"), List.of(), 2, 3, false, false,
            "H1", List.of("R1", "R2"), "皇家园林");
        return new RouteSkeleton(List.of(day0, day1), "算法骨架", 70);
    }

    private PlannedRoute greedy() {
        return new PlannedRoute(
            List.of(
                new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2"), new PlannedStop("A3")),
                    List.of("R1", "R2"), "H1", "中轴线"),
                new PlannedDay(1, List.of(new PlannedStop("A4"), new PlannedStop("A5")),
                    List.of("R1", "R2"), "H1", "皇家园林")
            ),
            "hybrid-algo"
        );
    }

    private void stubPrompts() {
        when(structuredOutputService.format(eq(SkeletonChoiceAnswer.class))).thenReturn("format");
        when(promptResourceService.load(anyString())).thenReturn("system");
        when(promptResourceService.render(anyString(), anyMap())).thenReturn("user");
    }

    private void stubAi(SkeletonChoiceAnswer answer) {
        stubPrompts();
        when(structuredOutputService.callDirectForObject(
            any(), eq(SkeletonChoiceAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenReturn(Optional.of(answer));
    }

    private void stubScores(int aiScore, int greedyScore) {
        when(scorer.score(any(), any())).thenAnswer(invocation -> {
            PlannedRoute route = invocation.getArgument(1);
            int total = "hybrid-ai".equals(route.strategyId()) ? aiScore : greedyScore;
            return new RouteScore(total, Map.of(), true);
        });
    }

    @Test
    void acceptsAiRouteWhenScoreIsNotLower() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubAi(new SkeletonChoiceAnswer(List.of(
            new SkeletonDayChoice(0, List.of("A1", "A2"), "中轴线漫步"),
            new SkeletonDayChoice(1, List.of("A4", "A5"), "皇家园林")
        ), "ok"));
        stubScores(80, 70);

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-ai");
        assertThat(route.safeDays().get(0).safeStops())
            .extracting(PlannedStop::poiId).containsExactly("A1", "A2");
        assertThat(route.safeDays().get(0).safeTheme()).isEqualTo("中轴线漫步");
        assertThat(route.safeDays().get(1).safeMealPoiIds()).containsExactly("R1", "R2");
    }

    @Test
    void rejectsAiRouteWhenScoreIsLower() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubAi(new SkeletonChoiceAnswer(List.of(
            new SkeletonDayChoice(0, List.of("A1", "A2"), "中轴线"),
            new SkeletonDayChoice(1, List.of("A4"), "皇家园林")
        ), "ok"));
        stubScores(40, 90);

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-algo");
        assertThat(route.safeDays().get(0).safeStops()).hasSize(3);
    }

    @Test
    void dropsIllegalIdsKeepsLockedAndFillsMinimum() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubAi(new SkeletonChoiceAnswer(List.of(
            new SkeletonDayChoice(0, List.of("A999", "A2"), "主题"),
            new SkeletonDayChoice(1, List.of(), "主题")
        ), "ok"));
        stubScores(80, 70);

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-ai");
        List<String> day0 = route.safeDays().get(0).safeStops().stream().map(PlannedStop::poiId).toList();
        assertThat(day0).contains("A1", "A2").doesNotContain("A999");
        List<String> day1 = route.safeDays().get(1).safeStops().stream().map(PlannedStop::poiId).toList();
        assertThat(day1).containsExactlyInAnyOrder("A4", "A5");
        assertThat(route.safeDays().get(0).safeStops().size()).isBetween(2, 3);
    }

    @Test
    void fallsBackToGreedyWhenAiReturnsNothing() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubPrompts();
        when(structuredOutputService.callDirectForObject(
            any(), eq(SkeletonChoiceAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenReturn(Optional.empty());

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-algo");
        assertThat(route.safeDays()).hasSize(2);
    }

    @Test
    void fallsBackToGreedyWhenAiThrows() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubPrompts();
        when(structuredOutputService.callDirectForObject(
            any(), eq(SkeletonChoiceAnswer.class), anyString(), anyString(), anyString(), any(), any()))
            .thenThrow(new RuntimeException("AI 超时"));

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-algo");
    }

    @Test
    void acceptsAiRouteWithinCurationMargin() {
        when(skeletonBuilder.build(any())).thenReturn(skeleton());
        when(skeletonBuilder.greedyRoute(any())).thenReturn(greedy());
        stubAi(new SkeletonChoiceAnswer(List.of(
            new SkeletonDayChoice(0, List.of("A1", "A2"), "中轴线漫步"),
            new SkeletonDayChoice(1, List.of("A4", "A5"), "皇家园林")
        ), "ok"));
        stubScores(78, 80);

        PlannedRoute route = strategy.plan(context());

        assertThat(route.strategyId()).isEqualTo("hybrid-ai");
    }
}
