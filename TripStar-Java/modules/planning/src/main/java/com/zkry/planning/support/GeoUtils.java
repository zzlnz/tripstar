package com.zkry.planning.support;

import com.zkry.map.dto.MapPoint;

/** 规划层共用的地理计算：直线距离与估算分钟数。 */
public final class GeoUtils {

    private GeoUtils() {
    }

    public static double km(MapPoint a, MapPoint b) {
        if (a == null || b == null || !a.available() || !b.available()) {
            return 0;
        }
        double lat1 = Math.toRadians(a.latitude());
        double lat2 = Math.toRadians(b.latitude());
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    /** 与整理引擎同一套口径：直线 × 1.35 路网系数，近/中/远分档。 */
    public static int minutes(MapPoint from, MapPoint to, boolean drive) {
        double km = km(from, to) * 1.35;
        double speed;
        int overhead;
        if (drive) {
            speed = km < 4 ? 20.0 : (km < 15 ? 26.0 : 45.0);
            overhead = 0;
        } else {
            speed = km < 3 ? 12.0 : (km < 12 ? 20.0 : 32.0);
            overhead = 6;
        }
        return Math.max(1, (int) Math.round(km / speed * 60) + overhead);
    }
}
