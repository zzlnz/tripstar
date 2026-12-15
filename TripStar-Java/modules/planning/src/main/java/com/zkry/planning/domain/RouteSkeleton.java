package com.zkry.planning.domain;

import java.util.List;

/** 算法骨架：逐日结构 + 生成说明 + 贪心路线评分（用于两个变体择优）。 */
public record RouteSkeleton(
    List<DaySkeleton> days,
    String strategyNote,
    int deterministicScore
) {

    public List<DaySkeleton> safeDays() {
        return days == null ? List.of() : days;
    }

    public DaySkeleton day(int dayIndex) {
        for (DaySkeleton day : safeDays()) {
            if (day.dayIndex() == dayIndex) {
                return day;
            }
        }
        return null;
    }
}
