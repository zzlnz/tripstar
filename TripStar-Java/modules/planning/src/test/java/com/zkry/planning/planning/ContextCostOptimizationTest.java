package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.CustomActivityIntent;
import com.zkry.trip.dto.UserConstraints;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** P1-4 上下文成本优化专项验证：候选裁剪、分类压缩、定向修复裁剪、长稳定前缀与 Flash 分级路由。 */
class ContextCostOptimizationTest {

    @Test
    void cropsCatalogAndCompressesVerboseAmapTypes() {
        CandidateCatalog catalog = new CandidateCatalog();
        for (int i = 1; i <= 40; i++) {
            catalog.addAttraction("北京", new MapPoi(
                "景点" + i, "地址" + i, new MapPoint(116.4, 39.9),
                "风景名胜;风景名胜相关;国家级景点", "4.8", "", ""
            ));
        }
        for (int i = 1; i <= 15; i++) {
            catalog.addHotel("北京", new MapPoi(
                "酒店" + i, "地址", new MapPoint(116.4, 39.9),
                "住宿服务;宾馆酒店;四星级宾馆", "4.7", "", ""
            ));
        }
        for (int i = 1; i <= 25; i++) {
            catalog.addRestaurant("北京", new MapPoi(
                "餐厅" + i, "地址", new MapPoint(116.4, 39.9),
                "餐饮服务;中餐厅;北京菜", "4.6", "", ""
            ));
        }

        // 2 天行程优先保留 A39（必去），景点上限应裁剪到 14，酒店上限 6，餐饮上限 8，且去掉“风景名胜相关”冗余段
        String compact = catalog.renderCompactPromptLines(Map.of("北京", 2), Set.of("A39"), true);
        assertThat(compact).contains("A39=景点39");
        assertThat(compact).contains("国家级景点");
        assertThat(compact).doesNotContain("风景名胜相关");
        assertThat(compact).doesNotContain("A40=景点40");
        assertThat(compact).doesNotContain("H10=酒店10");
        assertThat(compact).doesNotContain("R20=餐厅20");
    }

    @Test
    void repairPromptCropsToAffectedCityAndExcludesOtherDayOccupiedStops() {
        CandidateCatalog catalog = new CandidateCatalog();
        for (int i = 1; i <= 20; i++) {
            catalog.addAttraction("北京", new MapPoi("北京点" + i, "", new MapPoint(116.4, 39.9), "风景名胜;公园", "4.8", "", ""));
            catalog.addAttraction("上海", new MapPoi("上海点" + i, "", new MapPoint(121.4, 31.2), "风景名胜;公园", "4.8", "", ""));
        }

        String repairLines = catalog.renderRepairPromptLines(
            Set.of("北京"),
            Set.of("A1", "A3"), // 正常天已占用
            Set.of("A5")
        );
        assertThat(repairLines).contains("城市：北京");
        assertThat(repairLines).doesNotContain("城市：上海");
        assertThat(repairLines).doesNotContain("A1=北京点1");
        assertThat(repairLines).doesNotContain("A3=北京点2");
        assertThat(repairLines).contains("A5=北京点3");
    }

    @Test
    void buildsByteIdenticalStableSystemPromptPrefixForCaching() {
        String base = "你是行程规划专家。";
        String schema = "{\"type\":\"object\",\"properties\":{\"days\":{\"type\":\"array\"}}}";

        String first = AiStructuredOutputService.composeStableSystemPrompt(base, schema);
        String second = AiStructuredOutputService.composeStableSystemPrompt(base, schema);

        assertThat(first).isEqualTo(second);
        assertThat(first).startsWith(base);
        assertThat(first).contains(schema);
    }

    @Test
    void routesSimpleHybridAndSingleDayRepairToFlashAndComplexToPrimary() {
        HybridRoutePlanningStrategy hybrid = new HybridRoutePlanningStrategy(
            mock(RouteSkeletonBuilder.class),
            mock(RouteQualityScorer.class),
            mock(AiStructuredOutputService.class),
            mock(PromptResourceService.class)
        );

        TripRequirements simpleReq = new TripRequirements(
            List.of(new CityStay("杭州", 3)), "2026-12-20", null, "moderate",
            "public_transit", "mid", null, "", List.of(), List.of("西湖"), List.of(), "", 1.0, UserConstraints.empty());
        assertThat(hybrid.shouldUseFastModel(PlanningContext.of(simpleReq, null, new CandidateCatalog()))).isTrue();

        TripRequirements multiCityReq = new TripRequirements(
            List.of(new CityStay("杭州", 2), new CityStay("苏州", 2)), "2026-12-20", null, "moderate",
            "public_transit", "mid", null, "", List.of(), List.of(), List.of(), "", 1.0, UserConstraints.empty());
        assertThat(hybrid.shouldUseFastModel(PlanningContext.of(multiCityReq, null, new CandidateCatalog()))).isFalse();

        UserConstraints customConstraints = new UserConstraints(
            "10:30", "23:00", true,
            List.of(new CustomActivityIntent("nightlife", "清吧", "late_night", null, true, "080304", List.of("清吧"))),
            List.of(), "", null, "", List.of(), List.of());
        TripRequirements customReq = new TripRequirements(
            List.of(new CityStay("深圳", 2)), "2026-12-20", null, "moderate",
            "public_transit", "mid", null, "", List.of(), List.of(), List.of(), "", 1.0, customConstraints);
        assertThat(hybrid.shouldUseFastModel(PlanningContext.of(customReq, null, new CandidateCatalog()))).isFalse();

        PlanRepairService repairService = new PlanRepairService(
            mock(AiStructuredOutputService.class), mock(PromptResourceService.class));
        assertThat(repairService.shouldUseFastModel(List.of(
            new PlanDefect("LEG_TOO_LONG", "high", 1, "景点A", "距离过远")))).isTrue();
        assertThat(repairService.shouldUseFastModel(List.of(
            new PlanDefect("LEG_TOO_LONG", "high", 0, "景点A", "距离过远"),
            new PlanDefect("DAY_OVERRUN", "high", 1, "景点B", "超时")))).isFalse();
        assertThat(repairService.shouldUseFastModel(List.of(
            new PlanDefect("BUDGET_OVER", "high", -1, "", "总预算超支")))).isFalse();
    }

    @Test
    void smartRoutingDisabledFlagGloballyTurnsOffFastModelRouting() {
        var settings = mock(com.zkry.common.core.config.TripstarRuntimeSettingsService.class);
        var disabled = new com.zkry.ai.service.AiTextService(settings, "qwen3.8-flash", false);
        assertThat(disabled.isSmartRoutingEnabled()).isFalse();
    }
}
