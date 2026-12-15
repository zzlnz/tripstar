package com.zkry.planning.domain;

import com.zkry.map.dto.MapPoint;
import java.util.List;

/**
 * 算法骨架中的一天：城市、片区、配额、短名单、酒店与餐食全部由 Java 决定。
 *
 * <p>AI 只能在本天的短名单内选景点与主题，不能修改这里的任何结构字段。
 */
public record DaySkeleton(
    int dayIndex,
    String city,
    String zoneName,
    MapPoint zoneAnchor,
    List<String> shortlistAttractionIds,
    List<String> lockedAttractionIds,
    int minStops,
    int maxStops,
    boolean remoteDay,
    boolean transferDay,
    String hotelId,
    List<String> mealPoiIds,
    String themeHint
) {

    public List<String> safeShortlist() {
        return shortlistAttractionIds == null ? List.of() : shortlistAttractionIds;
    }

    public List<String> safeLocked() {
        return lockedAttractionIds == null ? List.of() : lockedAttractionIds;
    }

    public List<String> safeMealPoiIds() {
        return mealPoiIds == null ? List.of() : mealPoiIds;
    }

    public String safeZoneName() {
        return zoneName == null || zoneName.isBlank() ? city : zoneName;
    }

    public String safeThemeHint() {
        return themeHint == null ? "" : themeHint;
    }
}
