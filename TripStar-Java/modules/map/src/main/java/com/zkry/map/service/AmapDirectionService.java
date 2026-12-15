package com.zkry.map.service;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 两点通勤的统一入口：优先高德真实路径，失败时按直线距离降级估算。
 *
 * <p>整理引擎会高频查询同一批点之间的通勤，因此在服务内做一层短缓存，
 * 避免重复请求高德。
 */
@Service
public class AmapDirectionService {

    private static final Logger log = LoggerFactory.getLogger(AmapDirectionService.class);
    private static final int MAX_CACHE_ENTRIES = 600;

    private final AmapMapContextService mapContextService;
    private final Map<String, TravelLeg> cache = new ConcurrentHashMap<>();

    public AmapDirectionService(AmapMapContextService mapContextService) {
        this.mapContextService = mapContextService;
    }

    public TravelLeg leg(String mode, MapPoint origin, MapPoint destination, String city) {
        if (origin == null || destination == null || !origin.available() || !destination.available()) {
            return null;
        }
        String normalized = normalizeMode(mode);
        // 距离小于 900 米时，公共交通直接优先按步行规划，更符合真实出行习惯。
        if ("transit".equals(normalized) && haversineKm(origin, destination) < 0.9) {
            normalized = "walking";
        }
        String key = normalized + "|" + origin.longitude() + "," + origin.latitude()
            + "|" + destination.longitude() + "," + destination.latitude();
        TravelLeg cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            TravelLeg leg = fetch(normalized, origin, destination, city);
            if (leg != null) {
                remember(key, leg);
                return leg;
            }
        } catch (Exception ex) {
            log.warn("[AMap-DIRECTION] 真实路径失败，降级估算 mode={} reason={}", normalized, ex.getMessage());
        }
        TravelLeg estimate = estimate(normalized, origin, destination);
        remember(key, estimate);
        return estimate;
    }

    /** 底层 AmapMapContextService 已统一做 6 小时缓存与 350ms 路径槽位节流，命中预热缓存时零延迟返回。 */
    private TravelLeg fetch(
        String mode,
        MapPoint origin,
        MapPoint destination,
        String city
    ) throws Exception {
        return mapContextService.direction(mode, origin, destination, city);
    }

    /** 直线距离 × 1.35 作为路网系数，按距离分档取平均速度（远端走快速路/市郊铁路更快）。 */
    private TravelLeg estimate(String mode, MapPoint origin, MapPoint destination) {
        double km = haversineKm(origin, destination) * 1.35;
        double speed;
        int overhead;
        switch (mode) {
            case "walking" -> {
                speed = 4.5;
                overhead = 0;
            }
            case "transit" -> {
                speed = km < 3 ? 12.0 : (km < 12 ? 20.0 : 32.0);
                overhead = 6;
            }
            default -> {
                speed = km < 4 ? 20.0 : (km < 15 ? 26.0 : 45.0);
                overhead = 0;
            }
        }
        int minutes = Math.max(1, (int) Math.round(km / speed * 60) + overhead);
        int meters = (int) Math.round(km * 1000);
        int walking = "walking".equals(mode) ? meters : 0;
        int costYuan = switch (mode) {
            case "walking" -> 0;
            case "transit" -> km < 1.2 ? 0 : (km < 8 ? 3 : 5);
            default -> Math.max(12, (int) Math.round(km * 2.5));
        };
        String summary = switch (mode) {
            case "walking" -> String.format("步行 %.1f 公里", km);
            case "transit" -> String.format("公交/地铁 %.1f 公里", km);
            default -> String.format("驾车/打车 %.1f 公里", km);
        };
        return new TravelLeg(minutes, meters, walking, 0, "estimate", costYuan, summary);
    }

    private double haversineKm(MapPoint a, MapPoint b) {
        double lat1 = Math.toRadians(a.latitude());
        double lat2 = Math.toRadians(b.latitude());
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private void remember(String key, TravelLeg leg) {
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
        cache.put(key, leg);
    }

    private String normalizeMode(String mode) {
        String value = mode == null ? "" : mode.trim().toLowerCase();
        return switch (value) {
            case "walking", "transit" -> value;
            default -> "drive";
        };
    }
}
