package com.zkry.trip.dto;

/**
 * AI 行程调整的最小操作单元。
 *
 * <p>AI 只负责把自然语言翻译成这里的白名单操作，真正的落库由
 * {@code TripPlanAdjustService} 的确定性逻辑执行。
 */
public record AiAdjustOp(
    String type,
    Integer day_index,
    Integer item_index,
    Integer target_day_index,
    String keyword
) {
    public String safeType() {
        return type == null ? "" : type.trim().toLowerCase();
    }
}
