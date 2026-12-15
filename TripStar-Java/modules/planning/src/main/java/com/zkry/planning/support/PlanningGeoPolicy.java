package com.zkry.planning.support;

import com.zkry.map.dto.MapPoint;

/**
 * 规划层统一的地理阈值：远郊判定、单程上限、远郊日上限。
 *
 * <p>骨架生成、确定性校验与修复必须共用同一套口径，避免「骨架认为是市区、校验认为是远郊」。
 */
public final class PlanningGeoPolicy {

    private static final double REMOTE_KM_TRANSIT = 25;
    private static final double REMOTE_KM_DRIVE = 35;
    private static final double TIGHT_CLUSTER_KM_TRANSIT = 10;
    private static final double TIGHT_CLUSTER_KM_DRIVE = 18;
    private static final double MEAL_ANCHOR_MAX_KM = 2.0;
    private static final double HOTEL_CENTROID_MAX_KM = 4.0;
    private static final int MAX_LEG_MINUTES_TRANSIT = 120;
    private static final int MAX_LEG_MINUTES_DRIVE = 90;

    private PlanningGeoPolicy() {
    }

    /** 距酒店/城市中心超过该距离即视为远郊点。 */
    public static double remoteKm(boolean drive) {
        return drive ? REMOTE_KM_DRIVE : REMOTE_KM_TRANSIT;
    }

    /** 单日同片区紧密半径（km）：超出该半径尽量拆到不同天，避免日内跨区折返。 */
    public static double tightClusterKm(boolean drive) {
        return drive ? TIGHT_CLUSTER_KM_DRIVE : TIGHT_CLUSTER_KM_TRANSIT;
    }

    /** 餐厅距锚点的理想距离上限（km），超出后触发高德周边搜重锚。 */
    public static double mealAnchorMaxKm() {
        return MEAL_ANCHOR_MAX_KM;
    }

    /** 酒店距行程重心的理想距离上限（km），超出后触发高德重心周边搜。 */
    public static double hotelCentroidMaxKm() {
        return HOTEL_CENTROID_MAX_KM;
    }

    /** 单程通勤上限（分钟）。 */
    public static int maxLegMinutes(boolean drive) {
        return drive ? MAX_LEG_MINUTES_DRIVE : MAX_LEG_MINUTES_TRANSIT;
    }

    /** 全程允许的远郊日上限，与校验口径一致。 */
    public static int maxRemoteDays(int totalDays) {
        return Math.max(1, totalDays / 3);
    }

    public static boolean remote(boolean drive, MapPoint anchor, MapPoint poi) {
        if (anchor == null || poi == null || !anchor.available() || !poi.available()) {
            return false;
        }
        return GeoUtils.km(anchor, poi) > remoteKm(drive);
    }
}
