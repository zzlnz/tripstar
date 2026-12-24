package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.ai.service.PromptResourceService;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.SkeletonChoiceAnswer;
import com.zkry.planning.domain.SkeletonDayChoice;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.review.PlanQualityReviewService;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.UserConstraints;
import com.zkry.trip.knowledge.HybridTravelKnowledgeRetriever;
import com.zkry.trip.knowledge.KnowledgeEmbeddingClient;
import com.zkry.trip.knowledge.TravelKnowledgeSeeder;
import com.zkry.trip.service.ReactDynamicTools;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 验证 2C 小范围 RAG 挂载到选点策展、质量审核与 ReAct 工具三条主链路的契约：
 * - System Prompt 在 rag=off/on 下保持 100% 字节一致（不破坏 P1 前缀缓存）；
 * - User Prompt 严格遵守字符预算并带 [本地攻略参考] 溯源标记；
 * - rag=off 时零注入；ReAct search_local_tips 受单工具字数预算约束。
 */
class RagIntegrationWiringTest {

    @Test
    @DisplayName("Hybrid 选点挂载 RAG：rag=on 注入本地玩法参考且 System Prompt 100% 字节恒定，rag=off 零注入")
    void hybridStrategyInjectsRagIntoUserPromptWithoutChangingSystemPrompt() {
        PlanningContext ctx = buildHangzhouContext();
        PromptResourceService promptResourceService = new PromptResourceService();
        RouteQualityScorer scorer = new RouteQualityScorer();
        RouteSkeletonBuilder skeletonBuilder = new RouteSkeletonBuilder(scorer);

        HybridTravelKnowledgeRetriever retriever = new HybridTravelKnowledgeRetriever(
            new TravelKnowledgeSeeder(), new KnowledgeEmbeddingClient(), new TripstarMetrics(), true);
        retriever.refreshIndex();

        // 1) rag=on
        AiStructuredOutputService aiOn = mock(AiStructuredOutputService.class);
        when(aiOn.format(any(Class.class))).thenReturn("{\"schema\":\"fixed\"}");
        when(aiOn.isSmartRoutingEnabled()).thenReturn(true);
        when(aiOn.callDirectForObjectFast(
            eq(TripstarAgent.TRIP_ROUTE_PLANNER_V2), eq(SkeletonChoiceAnswer.class),
            anyString(), anyString(), anyString(), anyDouble(), any(Duration.class)))
            .thenReturn(Optional.of(new SkeletonChoiceAnswer(
                List.of(new SkeletonDayChoice(0, List.of("A1", "A2"), "钱江夜游")), "ok")));

        HybridRoutePlanningStrategy strategyOn = new HybridRoutePlanningStrategy(
            skeletonBuilder, scorer, aiOn, promptResourceService);
        strategyOn.setTravelKnowledgeRetriever(retriever);
        strategyOn.plan(ctx);

        ArgumentCaptor<String> sysOn = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userOn = ArgumentCaptor.forClass(String.class);
        verify(aiOn).callDirectForObjectFast(
            eq(TripstarAgent.TRIP_ROUTE_PLANNER_V2), eq(SkeletonChoiceAnswer.class),
            sysOn.capture(), userOn.capture(), anyString(), anyDouble(), any(Duration.class));

        // 2) rag=off
        retriever.setEnabled(false);
        AiStructuredOutputService aiOff = mock(AiStructuredOutputService.class);
        when(aiOff.format(any(Class.class))).thenReturn("{\"schema\":\"fixed\"}");
        when(aiOff.isSmartRoutingEnabled()).thenReturn(true);
        when(aiOff.callDirectForObjectFast(
            eq(TripstarAgent.TRIP_ROUTE_PLANNER_V2), eq(SkeletonChoiceAnswer.class),
            anyString(), anyString(), anyString(), anyDouble(), any(Duration.class)))
            .thenReturn(Optional.of(new SkeletonChoiceAnswer(
                List.of(new SkeletonDayChoice(0, List.of("A1", "A2"), "钱江夜游")), "ok")));

        HybridRoutePlanningStrategy strategyOff = new HybridRoutePlanningStrategy(
            skeletonBuilder, scorer, aiOff, promptResourceService);
        strategyOff.setTravelKnowledgeRetriever(retriever);
        strategyOff.plan(ctx);

        ArgumentCaptor<String> sysOff = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userOff = ArgumentCaptor.forClass(String.class);
        verify(aiOff).callDirectForObjectFast(
            eq(TripstarAgent.TRIP_ROUTE_PLANNER_V2), eq(SkeletonChoiceAnswer.class),
            sysOff.capture(), userOff.capture(), anyString(), anyDouble(), any(Duration.class));

        assertThat(sysOn.getValue()).isEqualTo(sysOff.getValue());
        assertThat(userOn.getValue()).contains("本地玩法与避坑参考");
        assertThat(userOn.getValue()).contains("[本地攻略参考·");
        assertThat(userOff.getValue()).doesNotContain("本地玩法与避坑参考");
    }

    @Test
    @DisplayName("质量审核挂载 RAG：注入景点避坑常识并向 riskNotes 追加 [本地攻略参考] 溯源提醒")
    void reviewServiceInjectsKnowledgeAndAppendsGroundedRiskNotes() {
        PlanningContext ctx = buildHangzhouContext();
        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2")),
                List.of("R1", "R2"), "H1", "西湖钱江")
        ), "hybrid");

        HybridTravelKnowledgeRetriever retriever = new HybridTravelKnowledgeRetriever(
            new TravelKnowledgeSeeder(), new KnowledgeEmbeddingClient(), new TripstarMetrics(), true);
        retriever.refreshIndex();

        AiStructuredOutputService ai = mock(AiStructuredOutputService.class);
        when(ai.format(any(Class.class))).thenReturn("{\"schema\":\"review\"}");
        when(ai.callDirectForObjectFast(
            eq(TripstarAgent.TRIP_QUALITY_REVIEW_V2), any(),
            anyString(), anyString(), anyString(), anyDouble(), any(Duration.class)))
            .thenReturn(Optional.empty()); // 即使 AI 降级也应保留本地攻略溯源风险提醒

        PlanQualityReviewService reviewService = new PlanQualityReviewService(ai, new PromptResourceService());
        reviewService.setTravelKnowledgeRetriever(retriever);

        QualityReview review = reviewService.review(ctx, route, List.of());

        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        verify(ai).callDirectForObjectFast(
            eq(TripstarAgent.TRIP_QUALITY_REVIEW_V2), any(),
            anyString(), userCaptor.capture(), anyString(), anyDouble(), any(Duration.class));

        assertThat(userCaptor.getValue()).contains("本地攻略补充参考");
        assertThat(userCaptor.getValue()).contains("钱江新城灯光秀");
        assertThat(review.safeRiskNotes()).anyMatch(n -> n.contains("[本地攻略参考·"));
    }

    @Test
    @DisplayName("ReAct search_local_tips 工具：精准命中本地攻略、无答案安全拒答并遵守 560 字硬预算")
    void reactToolSearchLocalTipsWorksWithBudgetAndRefusal() {
        TripstarMetrics metrics = new TripstarMetrics();
        HybridTravelKnowledgeRetriever retriever = new HybridTravelKnowledgeRetriever(
            new TravelKnowledgeSeeder(), new KnowledgeEmbeddingClient(), metrics, true);
        retriever.refreshIndex();

        ReactDynamicTools tools = new ReactDynamicTools(null, null, null, null, null, null, retriever, metrics);
        String hitOut = tools.searchLocalTips("杭州", "钱江新城灯光秀晚上几点亮灯");
        assertThat(hitOut).contains("[本地攻略参考·").contains("灯光秀");
        assertThat(hitOut.length()).isLessThanOrEqualTo(560);

        String missOut = tools.searchLocalTips("杭州", "深海潜水珊瑚礁考证");
        assertThat(missOut).contains("暂未检索到高相关");
        assertThat(tools.snapshotSteps()).hasSize(2);
    }

    private PlanningContext buildHangzhouContext() {
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 1)), "2026-12-20", 2500, "total",
            "公共交通", "中端舒适", new Companions("家庭", 2), "normal",
            List.of("夜景", "人文"), List.of("钱江新城灯光秀"), List.of(),
            "带父母看灯光秀和灵隐寺", 0.95, UserConstraints.empty()
        );
        MapPoi lightShow = new MapPoi("钱江新城灯光秀", "杭州市上城区", new MapPoint(120.214, 30.246),
            "风景名胜;城市广场", "4.8", "", "");
        MapPoi lingyin = new MapPoi("灵隐寺", "杭州市西湖区", new MapPoint(120.101, 30.241),
            "风景名胜;寺庙道观", "4.9", "", "");
        MapPoi hotel = new MapPoi("亚朵酒店(杭州西湖湖滨店)", "杭州市上城区", new MapPoint(120.163, 30.256),
            "住宿服务;宾馆酒店", "4.8", "", "");
        MapPoi r1 = new MapPoi("知味观(仁和路店)", "杭州市上城区", new MapPoint(120.161, 30.254),
            "餐饮服务;江浙菜", "4.7", "", "");
        MapPoi r2 = new MapPoi("楼外楼(孤山路店)", "杭州市西湖区", new MapPoint(120.147, 30.253),
            "餐饮服务;江浙菜", "4.7", "", "");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.155, 30.250));
        catalog.addAttraction("杭州", lightShow); // A1
        catalog.addAttraction("杭州", lingyin);   // A2
        catalog.addHotel("杭州", hotel);
        catalog.addRestaurant("杭州", r1);
        catalog.addRestaurant("杭州", r2);

        MapCityContext cityCtx = new MapCityContext("杭州", new MapPoint(120.155, 30.250),
            List.of(lightShow, lingyin), List.of(hotel), List.of(r1, r2), List.of());
        return PlanningContext.of(req, new MapPlanningContext(List.of(cityCtx), true, "amap", "test"), catalog);
    }
}
