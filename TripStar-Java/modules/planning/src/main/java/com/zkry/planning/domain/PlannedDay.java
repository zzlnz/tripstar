package com.zkry.planning.domain;

import java.util.List;

/** 规划结果中的一天：景点顺序、餐食与酒店都只存候选 ID。 */
public record PlannedDay(
    int dayIndex,
    List<PlannedStop> stops,
    List<String> mealPoiIds,
    String hotelPoiId,
    String theme,
    String narrative,
    String breakfastPoiId
) {
    /** 兼容旧构造：没有安排说明时 narrative 与 breakfastPoiId 为空。 */
    public PlannedDay(
        int dayIndex,
        List<PlannedStop> stops,
        List<String> mealPoiIds,
        String hotelPoiId,
        String theme
    ) {
        this(dayIndex, stops, mealPoiIds, hotelPoiId, theme, "", "");
    }

    /** 兼容旧 6 参数构造：没有早餐字段。 */
    public PlannedDay(
        int dayIndex,
        List<PlannedStop> stops,
        List<String> mealPoiIds,
        String hotelPoiId,
        String theme,
        String narrative
    ) {
        this(dayIndex, stops, mealPoiIds, hotelPoiId, theme, narrative, "");
    }

    public List<PlannedStop> safeStops() {
        return stops == null ? List.of() : stops;
    }

    public List<String> safeMealPoiIds() {
        return mealPoiIds == null ? List.of() : mealPoiIds;
    }

    public String safeTheme() {
        return theme == null ? "" : theme;
    }

    public String safeNarrative() {
        return narrative == null ? "" : narrative;
    }

    public String safeBreakfastPoiId() {
        return breakfastPoiId == null ? "" : breakfastPoiId;
    }
}
