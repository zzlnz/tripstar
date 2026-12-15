package com.zkry.planning.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.trip.dto.CityStay;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 五维评分归一化：兼容模型返回的旧版维度 key，保证报告结构稳定。 */
class PlanQualityReviewServiceTest {

    private final PlanQualityReviewService service = new PlanQualityReviewService(null, null);
    private final RequirementsMerger merger = new RequirementsMerger();

    @Test
    void mapsLegacyDimensionKeysToRequiredFive() {
        Map<String, Integer> dimensions = service.normalizeDimensions(
            Map.of("pace", 70, "budget", 85, "transport", 60, "weather", 40, "adaptation", 50),
            72
        );

        assertThat(dimensions).containsOnlyKeys(
            "feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation");
        assertThat(dimensions.get("feasibility")).isEqualTo(60);
        assertThat(dimensions.get("reasonableness")).isEqualTo(70);
        assertThat(dimensions.get("time_fit")).isEqualTo(40);
        assertThat(dimensions.get("budget_fit")).isEqualTo(85);
        assertThat(dimensions.get("adaptation")).isEqualTo(50);
    }

    @Test
    void keepsExplicitNewKeysAndFallsBackToScore() {
        Map<String, Integer> dimensions = service.normalizeDimensions(
            Map.of("feasibility", 90, "time_fit", 120),
            68
        );

        assertThat(dimensions.get("feasibility")).isEqualTo(90);
        assertThat(dimensions.get("time_fit")).isEqualTo(100);
        assertThat(dimensions.get("reasonableness")).isEqualTo(68);
        assertThat(dimensions.get("budget_fit")).isEqualTo(68);
        assertThat(dimensions.get("adaptation")).isEqualTo(68);
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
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
        catalog.center("北京", new MapPoint(116.4, 39.9));
        catalog.addAttraction("北京", poi("故宫"));
        catalog.addHotel("北京", poi("北京饭店"));
        catalog.addRestaurant("北京", poi("午餐铺"));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", new MapPoint(116.4, 39.9), List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    @Test
    void normalizesReviewDayIndexAndKeepsThreePartInsight() {
        AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
        PromptResourceService promptResourceService = mock(PromptResourceService.class);
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(PlanQualityReviewService.ReviewPayload.class)).thenReturn("{}");
        PlanQualityReviewService.ReviewPayload raw = new PlanQualityReviewService.ReviewPayload(
            75,
            new PlanQualityReviewService.ReviewDimensions(70, 75, 75, 75, 75),
            List.of(new PlanDefect("TIME_OVERLOAD", "high", 1, "故宫", "当天时间不够",
                "上午安排过满", "可能错过午餐", "减少一个景点")),
            "needs_repair",
            "需要修复",
            List.of()
        );
        doReturn(Optional.of(raw)).when(structuredOutputService).callDirectForObjectFast(
            any(), eq(PlanQualityReviewService.ReviewPayload.class), any(), any(), any(), any(), any(Duration.class));
        PlanQualityReviewService reviewService = new PlanQualityReviewService(
            structuredOutputService, promptResourceService);
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1"), "H1", "")),
            "ai-free"
        );

        QualityReview review = reviewService.review(context(), route, List.of());

        assertThat(review.safeIssues()).hasSize(1);
        assertThat(review.safeIssues().getFirst().dayIndex()).isZero();
        assertThat(review.safeIssues().getFirst().safeAdvice()).isEqualTo("减少一个景点");
        assertThat(review.safeIssues().getFirst().safeCause()).isEqualTo("上午安排过满");
    }

    @Test
    void degradesToDeterministicScoreWhenAiReviewFails() {
        AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
        PromptResourceService promptResourceService = mock(PromptResourceService.class);
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(PlanQualityReviewService.ReviewPayload.class)).thenReturn("{}");
        doReturn(Optional.empty()).when(structuredOutputService).callDirectForObjectFast(
            any(), eq(PlanQualityReviewService.ReviewPayload.class), any(), any(), any(), any(), any(Duration.class));
        PlanQualityReviewService reviewService = new PlanQualityReviewService(
            structuredOutputService, promptResourceService);
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1"), "H1", "")),
            "ai-led"
        );
        List<PlanDefect> defects = List.of(
            new PlanDefect("EMPTY_DAY", "high", 0, "", "Day 1 没有景点"),
            new PlanDefect("MEAL_MISSING", "medium", 0, "", "缺少晚餐")
        );

        QualityReview review = reviewService.review(context(), route, defects);

        assertThat(review.status()).isEqualTo("degraded");
        assertThat(review.score()).isLessThan(80);
        assertThat(review.verdict()).isEqualTo("needs_repair");
        assertThat(review.safeIssues()).hasSize(2);
        assertThat(review.safeDimensions()).containsOnlyKeys(
            "feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation");
    }

    @Test
    void hybridFusionBoundsAiDriftAndSuppressesBudgetAndMealHallucinations() {
        AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
        PromptResourceService promptResourceService = mock(PromptResourceService.class);
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(PlanQualityReviewService.ReviewPayload.class)).thenReturn("{}");

        // 模拟大模型凭空把合理路线打低分，并误报「预算未核实」和「餐食过远」
        PlanQualityReviewService.ReviewPayload hallucinated = new PlanQualityReviewService.ReviewPayload(
            58,
            new PlanQualityReviewService.ReviewDimensions(70, 60, 65, 40, 70),
            List.of(
                new PlanDefect("BUDGET_UNVERIFIED", "medium", 0, "总预算", "预算未给出，无法确认是否超支",
                    "未列出费用", "可能超支", "补充预算"),
                new PlanDefect("MEAL_FAR", "medium", 1, "午餐铺", "餐食过远，存在跨区就餐",
                    "餐厅偏远", "增加通勤", "更换餐厅")
            ),
            "needs_repair",
            "存在预算和餐饮风险",
            List.of()
        );
        doReturn(Optional.of(hallucinated)).when(structuredOutputService).callDirectForObjectFast(
            any(), eq(PlanQualityReviewService.ReviewPayload.class), any(), any(), any(), any(), any(Duration.class));

        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1)),
                null, 2000, null, "舒适型", null, null, null,
                List.of("历史文化"), List.of("故宫"), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", new MapPoi("故宫博物院", "地址", center, "风景名胜;博物馆", "4.9", "", ""));
        catalog.addHotel("北京", new MapPoi("北京饭店", "地址", new MapPoint(116.405, 39.902), "酒店", "4.8", "", "", "", "", false, "", 450.0, "", ""));
        catalog.addRestaurant("北京", new MapPoi("午餐铺", "地址", new MapPoint(116.401, 39.901), "餐饮", "4.6", "", "", "", "", false, "", 80.0, "", ""));
        catalog.addRestaurant("北京", new MapPoi("晚餐铺", "地址", new MapPoint(116.402, 39.901), "餐饮", "4.6", "", "", "", "", false, "", 90.0, "", ""));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        Map<String, Map<String, com.zkry.trip.service.LiveTravelFactService.SpotFact>> facts = Map.of(
            "北京", Map.of(
                "故宫博物院",
                new com.zkry.trip.service.LiveTravelFactService.SpotFact(
                    40, "web_live", "seasonal", "11-3月淡季¥40", "故宫博物院微信小程序",
                    "2026-12-13", Boolean.TRUE, "提前7天预约", "周一闭馆", "08:30-16:30"
                )
            )
        );
        PlanningContext ctx = PlanningContext.of(requirements, mapContext, catalog, Map.of(), facts, Map.of());
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "皇城文化")),
            "hybrid"
        );

        PlanQualityReviewService reviewService = new PlanQualityReviewService(
            structuredOutputService, promptResourceService);
        QualityReview review = reviewService.review(ctx, route, List.of());

        // 预算与距离幻觉被拦截，且五维被锚定在客观基线±有界微调内，干净路线直接过 80 分 pass！
        assertThat(review.safeIssues()).isEmpty();
        assertThat(review.safeDimensions().get("budget_fit")).isGreaterThanOrEqualTo(90);
        assertThat(review.score()).isGreaterThanOrEqualTo(80);
        assertThat(review.verdict()).isEqualTo("pass");
    }

    @Test
    void schemaForReviewPayloadExposesExplicitFiveDimensionFieldsAndSummaryShowsVerifiedTicketAndTime() {
        String schema = new AiStructuredOutputService(null, null, null)
            .format(PlanQualityReviewService.ReviewPayload.class);
        assertThat(schema).contains("feasibility", "reasonableness", "time_fit", "budget_fit", "adaptation");

        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("西安", 1)),
                null, 3000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(108.95, 34.22);
        catalog.center("西安", center);
        catalog.addAttraction("西安", new MapPoi("秦始皇帝陵博物院", "地址", center, "风景名胜", "4.8", "", ""));
        catalog.addHotel("西安", poi("亚朵酒店"));
        catalog.addRestaurant("西安", poi("午餐铺"));
        catalog.addRestaurant("西安", poi("晚餐铺"));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("西安", center, List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        Map<String, Map<String, com.zkry.trip.service.LiveTravelFactService.SpotFact>> facts = Map.of(
            "西安", Map.of(
                "秦始皇帝陵博物院",
                new com.zkry.trip.service.LiveTravelFactService.SpotFact(
                    120, "web_live", "fixed", "成人票¥120", "官方微信",
                    "2026-12-13", Boolean.TRUE, "实名购票", "", "08:30-17:00"
                )
            )
        );
        PlanningContext ctx = PlanningContext.of(requirements, mapContext, catalog, Map.of(), facts, Map.of());
        PlannedRoute route = new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1", 9 * 60 + 30, 12 * 60)),
                List.of("R1", "R2"), "H1", "秦陵")),
            "hybrid"
        );

        String formatted = com.zkry.planning.support.RouteSummaryFormatter.format(ctx, route);
        assertThat(formatted).contains("09:30-12:00 秦始皇帝陵博物院");
        assertThat(formatted).contains("门票¥120");
        assertThat(formatted).contains("开放 08:30-17:00");
    }
}
