package com.zkry.planning.domain;

/**
 * 规划结果中的一站，只引用候选目录 ID，坐标与地址由组装阶段回填。
 *
 * <p>startMinute / endMinute 为相对 00:00 的分钟数，可空；为空时组装阶段按默认作息补齐。
 */
public record PlannedStop(String poiId, Integer startMinute, Integer endMinute) {

    /** 兼容旧构造：没有明确起止时间。 */
    public PlannedStop(String poiId) {
        this(poiId, null, null);
    }

    public boolean hasTime() {
        return startMinute != null && endMinute != null && startMinute >= 0 && endMinute > startMinute;
    }
}
