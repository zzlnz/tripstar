package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 策略选择：默认 ai-free，保留 hybrid / ai-led / rule 回滚。 */
class PlanningStrategySelectorTest {

    private final RequirementsMerger merger = new RequirementsMerger();
    private final AiFreeRoutePlanningStrategy aiFreeStrategy = mock(AiFreeRoutePlanningStrategy.class);
    private final HybridRoutePlanningStrategy hybridStrategy = mock(HybridRoutePlanningStrategy.class);
    private final AiRoutePlanningStrategy aiStrategy = mock(AiRoutePlanningStrategy.class);
    private final RuleRoutePlanningStrategy ruleStrategy = mock(RuleRoutePlanningStrategy.class);

    private PlanningStrategySelector selector(String mode) {
        return new PlanningStrategySelector(aiFreeStrategy, hybridStrategy, aiStrategy, ruleStrategy, mode);
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.5", "", "");
    }

    private PlanningContext context(TripRequirements requirements, int attractions) {
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("北京", new MapPoint(116.4, 39.9));
        for (int index = 0; index < attractions; index++) {
            catalog.addAttraction("北京", poi("景点" + index));
        }
        return PlanningContext.of(requirements, MapPlanningContext.empty("amap", "test"), catalog);
    }

    private TripRequirements beijing(int days) {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", days)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
    }

    @Test
    void defaultsToAiFreeWhenCoverageIsEnough() {
        assertThat(selector("ai-free").select(context(beijing(2), 2))).isSameAs(aiFreeStrategy);
        assertThat(selector("").select(context(beijing(2), 2))).isSameAs(aiFreeStrategy);
        assertThat(selector("unknown").select(context(beijing(2), 2))).isSameAs(aiFreeStrategy);
    }

    @Test
    void selectsRuleWhenAiFreeCoverageIsThin() {
        assertThat(selector("ai-free").select(context(beijing(2), 1))).isSameAs(ruleStrategy);
    }

    @Test
    void hybridModeStillSelectsHybridStrategy() {
        assertThat(selector("hybrid").select(context(beijing(2), 2))).isSameAs(hybridStrategy);
        assertThat(selector("hybrid").select(context(beijing(2), 1))).isSameAs(ruleStrategy);
    }

    @Test
    void aiLedModeKeepsOldAiStrategyAndOldThreshold() {
        assertThat(selector("ai-led").select(context(beijing(2), 4))).isSameAs(aiStrategy);
        assertThat(selector("ai-led").select(context(beijing(2), 3))).isSameAs(ruleStrategy);
    }

    @Test
    void ruleModeAlwaysUsesRule() {
        assertThat(selector("rule").select(context(beijing(2), 10))).isSameAs(ruleStrategy);
    }

    @Test
    void selectsRuleWhenThereAreNoDayCities() {
        assertThat(selector("ai-free").select(context(merger.empty(), 10))).isSameAs(ruleStrategy);
    }
}
