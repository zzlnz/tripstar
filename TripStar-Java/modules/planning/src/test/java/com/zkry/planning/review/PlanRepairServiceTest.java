package com.zkry.planning.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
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
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.RouteDayDraft;
import com.zkry.planning.domain.RouteDraftAnswer;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.trip.dto.CityStay;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 修复服务：无缺陷直通、AI 无输出保持原路线、有输出只改问题天。 */
class PlanRepairServiceTest {

    private final AiStructuredOutputService structuredOutputService = mock(AiStructuredOutputService.class);
    private final PromptResourceService promptResourceService = mock(PromptResourceService.class);
    private final PlanRepairService service = new PlanRepairService(structuredOutputService, promptResourceService);
    private final RequirementsMerger merger = new RequirementsMerger();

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
        catalog.addAttraction("北京", poi("景点1"));
        catalog.addAttraction("北京", poi("景点2"));
        catalog.addAttraction("北京", poi("景点3"));
        catalog.addHotel("北京", poi("酒店1"));
        catalog.addHotel("北京", poi("酒店2"));
        catalog.addRestaurant("北京", poi("餐厅1"));
        catalog.addRestaurant("北京", poi("餐厅2"));
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext("北京", new MapPoint(116.4, 39.9), List.of(), List.of(), List.of(), List.of())),
            true, "amap", "test"
        );
        return PlanningContext.of(requirements, mapContext, catalog);
    }

    private PlannedRoute originalRoute() {
        return new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1"), "H1", "旧主题")),
            "ai-led"
        );
    }

    private List<PlanDefect> defects() {
        return List.of(new PlanDefect("TIME_OVERLOAD", "high", 0, "Day 1", "当天太赶"));
    }

    @Test
    void returnsOriginalRouteWhenThereIsNothingToRepair() {
        PlannedRoute route = originalRoute();

        assertThat(service.repair(context(), route, List.of())).isSameAs(route);
        verifyNoInteractions(structuredOutputService, promptResourceService);
    }

    @Test
    void keepsOriginalRouteWhenModelReturnsNothing() {
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(RouteDraftAnswer.class)).thenReturn("{}");
        doReturn(Optional.empty()).when(structuredOutputService).callDirectForObject(
            any(), eq(RouteDraftAnswer.class), any(), any(), any(), any(), any(Duration.class));

        PlannedRoute route = originalRoute();

        assertThat(service.repair(context(), route, defects())).isSameAs(route);
    }

    @Test
    void appliesModelDraftToOneBasedDayIndex() {
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(RouteDraftAnswer.class)).thenReturn("{}");
        RouteDraftAnswer answer = new RouteDraftAnswer(
            List.of(new RouteDayDraft(1, List.of("A2", "A3"), "H2", "R2", "R1", "新主题")),
            "替换更近的景点"
        );
        doReturn(Optional.of(answer)).when(structuredOutputService).callDirectForObject(
            any(), eq(RouteDraftAnswer.class), any(), any(), any(), any(), any(Duration.class));

        PlannedRoute repaired = service.repair(context(), originalRoute(), defects());

        assertThat(repaired.strategyId()).isEqualTo("ai-led+repair");
        PlannedDay day = repaired.safeDays().getFirst();
        assertThat(day.safeStops()).extracting(PlannedStop::poiId).containsExactly("A2", "A3");
        assertThat(day.safeMealPoiIds()).containsExactly("R2", "R1");
        assertThat(day.hotelPoiId()).isEqualTo("H2");
        assertThat(day.safeTheme()).isEqualTo("新主题");
    }

    @Test
    void rejectsCandidatesNamedByDefectTarget() {
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(RouteDraftAnswer.class)).thenReturn("{}");
        RouteDraftAnswer answer = new RouteDraftAnswer(
            List.of(new RouteDayDraft(0, List.of("A2"), "H2", "R2", "R1", "新主题")),
            "只换掉问题景点"
        );
        doReturn(Optional.of(answer)).when(structuredOutputService).callDirectForObject(
            any(), eq(RouteDraftAnswer.class), any(), any(), any(), any(), any(Duration.class));
        List<PlanDefect> blocking = List.of(new PlanDefect("FAR", "high", 0, "景点2", "太远"));

        PlannedRoute repaired = service.repair(context(), originalRoute(), blocking);

        // 修复后没有任何合法景点时保留原天，避免把一天修成空天。
        assertThat(repaired.safeDays().getFirst().safeStops()).extracting(PlannedStop::poiId)
            .containsExactly("A1");
    }

    @Test
    void keepsIconicAttractionWhenDefectIsTimeOrPaceRatherThanRemoval() {
        when(promptResourceService.load(any())).thenReturn("system");
        when(promptResourceService.render(any(), any())).thenReturn("user");
        when(structuredOutputService.format(RouteDraftAnswer.class)).thenReturn("{}");
        RouteDraftAnswer answer = new RouteDraftAnswer(
            List.of(new RouteDayDraft(0, List.of("A1", "A2"), "H1", "R1", "R2", "保留核心")),
            "保留景点2，仅精简行程"
        );
        doReturn(Optional.of(answer)).when(structuredOutputService).callDirectForObject(
            any(), eq(RouteDraftAnswer.class), any(), any(), any(), any(), any(Duration.class));
        List<PlanDefect> scheduleDefects = List.of(
            new PlanDefect("OPEN_TIME_CONFLICT", "high", 0, "景点2", "到达时间不在开放时段内"),
            new PlanDefect("PACE_OVERLOAD", "medium", 0, "景点1", "当天步行负荷略高")
        );

        PlannedRoute repaired = service.repair(context(), originalRoute(), scheduleDefects);

        assertThat(repaired.safeDays().getFirst().safeStops())
            .extracting(PlannedStop::poiId)
            .containsExactly("A1", "A2");
    }
}
