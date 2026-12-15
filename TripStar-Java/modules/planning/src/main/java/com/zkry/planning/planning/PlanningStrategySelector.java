package com.zkry.planning.planning;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 策略选择：默认 ai-free（AI 自由编排），并保留 hybrid / ai-led / rule 回滚模式。
 *
 * <p>选择原因写入 trace，前端可展示「本次由 AI 编排 / 算法骨架 / 纯规则引擎」。
 */
@Component
public class PlanningStrategySelector {

    private static final int MIN_ATTRACTIONS_PER_CITY = 4;
    /** ai-free / hybrid 只要求每城至少 2 个候选，骨架会自行补齐短名单。 */
    private static final int FREE_MIN_ATTRACTIONS_PER_CITY = 2;

    private final AiFreeRoutePlanningStrategy aiFreeStrategy;
    private final HybridRoutePlanningStrategy hybridStrategy;
    private final AiRoutePlanningStrategy aiStrategy;
    private final RuleRoutePlanningStrategy ruleStrategy;
    private final String mode;

    public PlanningStrategySelector(
        AiFreeRoutePlanningStrategy aiFreeStrategy,
        HybridRoutePlanningStrategy hybridStrategy,
        AiRoutePlanningStrategy aiStrategy,
        RuleRoutePlanningStrategy ruleStrategy,
        @Value("${tripstar.planning.strategy:ai-free}") String mode
    ) {
        this.aiFreeStrategy = aiFreeStrategy;
        this.hybridStrategy = hybridStrategy;
        this.aiStrategy = aiStrategy;
        this.ruleStrategy = ruleStrategy;
        this.mode = mode == null || mode.isBlank() ? "ai-free" : mode.trim().toLowerCase();
    }

    public PlanningStrategy select(PlanningContext context) {
        List<String> cities = context.dayCities().stream().distinct().toList();
        if (cities.isEmpty()) {
            return ruleStrategy;
        }
        return switch (mode) {
            case "ai-led" -> context.catalog().hasMinimumCoverage(MIN_ATTRACTIONS_PER_CITY, cities)
                ? aiStrategy
                : ruleStrategy;
            case "rule" -> ruleStrategy;
            case "hybrid" -> context.catalog().hasMinimumCoverage(FREE_MIN_ATTRACTIONS_PER_CITY, cities)
                ? hybridStrategy
                : ruleStrategy;
            default -> context.catalog().hasMinimumCoverage(FREE_MIN_ATTRACTIONS_PER_CITY, cities)
                ? aiFreeStrategy
                : ruleStrategy;
        };
    }

    public PlanningStrategy rule() {
        return ruleStrategy;
    }

    public String mode() {
        return mode;
    }
}
