package com.zkry.trip.dto;

/**
 * 规划前补充要求在生成结果中的命中状态与锚点映射。
 */
public record RequirementHighlight(
    String text,
    boolean matched,
    Integer day_index,
    String target_type,
    String target_name,
    String card_id
) {
}
