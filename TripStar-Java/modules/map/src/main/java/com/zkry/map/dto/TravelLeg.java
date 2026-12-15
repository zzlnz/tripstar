package com.zkry.map.dto;

/**
 * 两点之间的通勤结果；source=amap 表示高德真实路径，estimate 表示降级估算。
 */
public record TravelLeg(
    int durationMinutes,
    int distanceMeters,
    int walkingMeters,
    int transfers,
    String source,
    int costYuan,
    String summary
) {
    /** 兼容旧 5 参数构造。 */
    public TravelLeg(
        int durationMinutes,
        int distanceMeters,
        int walkingMeters,
        int transfers,
        String source
    ) {
        this(durationMinutes, distanceMeters, walkingMeters, transfers, source, 0, "");
    }

    public boolean estimated() {
        return !"amap".equalsIgnoreCase(source);
    }

    public String safeSummary() {
        return summary == null ? "" : summary.trim();
    }
}
