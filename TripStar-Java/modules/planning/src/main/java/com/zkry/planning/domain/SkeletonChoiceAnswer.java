package com.zkry.planning.domain;

import java.util.List;

/** AI 在算法骨架内的受限选择：只含每天的景点 ID 与主题。 */
public record SkeletonChoiceAnswer(List<SkeletonDayChoice> days, String strategy_note) {

    public List<SkeletonDayChoice> safeDays() {
        return days == null ? List.of() : days;
    }
}
