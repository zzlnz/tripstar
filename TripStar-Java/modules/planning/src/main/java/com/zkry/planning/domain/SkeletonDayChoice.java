package com.zkry.planning.domain;

import java.util.List;

/** 骨架内选择中的一天：景点 ID 必须来自当天短名单。 */
public record SkeletonDayChoice(Integer day_index, List<String> attraction_ids, String theme) {

    public List<String> safeAttractionIds() {
        return attraction_ids == null ? List.of() : attraction_ids;
    }
}
