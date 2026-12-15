package com.zkry.planning.domain;

import java.util.List;

/** AI 自由编排中的一天：ID 必须来自候选目录，程序负责校验与补全。 */
public record FreeRouteDay(
    Integer day_index,
    List<String> attraction_ids,
    String hotel_id,
    String lunch_id,
    String dinner_id,
    String theme,
    String narrative,
    List<String> visit_times
) {

    /** 兼容旧构造：没有每站时间。 */
    public FreeRouteDay(
        Integer day_index,
        List<String> attraction_ids,
        String hotel_id,
        String lunch_id,
        String dinner_id,
        String theme,
        String narrative
    ) {
        this(day_index, attraction_ids, hotel_id, lunch_id, dinner_id, theme, narrative, List.of());
    }

    public List<String> safeAttractionIds() {
        return attraction_ids == null ? List.of() : attraction_ids;
    }

    /** 与 attraction_ids 等长的 "HH:mm-HH:mm" 列表，缺省或非法由程序忽略。 */
    public List<String> safeVisitTimes() {
        return visit_times == null ? List.of() : visit_times;
    }

    public String safeNarrative() {
        return narrative == null ? "" : narrative.trim();
    }
}
