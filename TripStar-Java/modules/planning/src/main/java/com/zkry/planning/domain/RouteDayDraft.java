package com.zkry.planning.domain;

import java.util.List;

/** AI 选点草案中的一天；ID 必须来自候选目录，避免编造景点。 */
public record RouteDayDraft(
    Integer day_index,
    List<String> attraction_ids,
    String hotel_id,
    String lunch_id,
    String dinner_id,
    String theme
) {
    public List<String> safeAttractionIds() {
        return attraction_ids == null ? List.of() : attraction_ids;
    }
}
