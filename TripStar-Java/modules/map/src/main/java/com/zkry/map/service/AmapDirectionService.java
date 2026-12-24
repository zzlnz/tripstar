package com.zkry.map.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import java.time.Duration;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 两点通勤的统一入口：优先高德真实路径，失败时按直线距离降级估算。
 *
 * <p>升级为 Caffeine L1 + Redis L2 共享缓存 + Singleflight 并发防击穿：
 * <ul>
 *   <li>L1 Caffeine（上限 2000 条、6 小时过期），消除原有满 600 条全清导致的缓存抖动；</li>
 *   <li>L2 Redis 仅缓存 {@code source="amap"} 的高德真实路径（TTL 6 小时 ±5% 抖动），多实例共享且不让降级估算污染集群；</li>
 *   <li>坐标归一化至 4 位小数（约 10m 网格），显著提升相邻点位复用率。</li>
 * </ul>
 */
@Service
public class AmapDirectionService {

    private static final Logger log = LoggerFactory.getLogger(AmapDirectionService.class);
    static final String REDIS_KEY_PREFIX = "tripstar:direction:v1:";
    private static final int L1_MAX_SIZE = 2000;
    private static final Duration L1_TTL = Duration.ofHours(6);
    private static final Duration L2_TTL = Duration.ofHours(6);
    private static final Duration ESTIMATE_L1_TTL = Duration.ofMinutes(15);
    private static final double TTL_JITTER = 0.05;

    private final AmapMapContextService mapContextService;
    private final RedisUtils redisUtils;
    private final TripstarMetrics tripstarMetrics;
    private final Cache<String, TravelLeg> realLegL1;
    private final Cache<String, TravelLeg> estimateL1;
    private final SingleFlightGroup singleFlight = new SingleFlightGroup();

    @Autowired
    public AmapDirectionService(
        AmapMapContextService mapContextService,
        ObjectProvider<RedisUtils> redisUtilsProvider,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider
    ) {
        this(
            mapContextService,
            redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(),
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable()
        );
    }

    public AmapDirectionService(
        AmapMapContextService mapContextService,
        ObjectProvider<RedisUtils> redisUtilsProvider
    ) {
        this(mapContextService, redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(), null);
    }

    public AmapDirectionService(AmapMapContextService mapContextService) {
        this(mapContextService, (RedisUtils) null, (TripstarMetrics) null);
    }

    AmapDirectionService(AmapMapContextService mapContextService, RedisUtils redisUtils) {
        this(mapContextService, redisUtils, null);
    }

    AmapDirectionService(
        AmapMapContextService mapContextService,
        RedisUtils redisUtils,
        TripstarMetrics tripstarMetrics
    ) {
        this.mapContextService = mapContextService;
        this.redisUtils = redisUtils;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.realLegL1 = Caffeine.newBuilder()
            .maximumSize(L1_MAX_SIZE)
            .expireAfterWrite(L1_TTL)
            .recordStats()
            .build();
        this.estimateL1 = Caffeine.newBuilder()
            .maximumSize(500)
            .expireAfterWrite(ESTIMATE_L1_TTL)
            .recordStats()
            .build();
        this.tripstarMetrics.registerCaffeineCache("amap_direction_real_l1", this.realLegL1);
        this.tripstarMetrics.registerCaffeineCache("amap_direction_estimate_l1", this.estimateL1);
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
        String key = buildKey(normalized, origin, destination);
        TravelLeg cached = readCache(key);
        if (cached != null) {
            return cached;
        }

        final String effectiveMode = normalized;
        return singleFlight.executeUnchecked(key, () -> {
            TravelLeg recheck = readCache(key);
            if (recheck != null) {
                return recheck;
            }
            long startedAt = System.currentTimeMillis();
            try {
                TravelLeg leg = fetch(effectiveMode, origin, destination, city);
                if (leg != null) {
                    writeRealLeg(key, leg);
                    return leg;
                }
            } catch (Exception ex) {
                log.warn("[AMap-DIRECTION] 真实路径失败，降级估算 mode={} reason={}", effectiveMode, ex.getMessage());
            }
            TravelLeg estimate = estimate(effectiveMode, origin, destination);
            estimateL1.put(key, estimate);
            tripstarMetrics.recordToolCall("amap_direction", "fallback", System.currentTimeMillis() - startedAt);
            return estimate;
        });
    }

    private TravelLeg readCache(String key) {
        TravelLeg l1 = realLegL1.getIfPresent(key);
        if (l1 != null) {
            return l1;
        }
        // 15 分钟本地估算缓存命中时直接返回，避免无谓触发 Redis L2 miss 探测。
        TravelLeg estimate = estimateL1.getIfPresent(key);
        if (estimate != null) {
            return estimate;
        }
        if (redisUtils != null) {
            try {
                String raw = redisUtils.getString(REDIS_KEY_PREFIX + key);
                if (raw != null && !raw.isBlank()) {
                    TravelLeg restored = JsonUtils.parseObject(raw, TravelLeg.class);
                    if (restored != null && restored.durationMinutes() > 0) {
                        tripstarMetrics.recordL2CacheRequest("amap_direction", "hit");
                        realLegL1.put(key, restored);
                        return restored;
                    }
                }
                tripstarMetrics.recordL2CacheRequest("amap_direction", "miss");
            } catch (Exception ex) {
                tripstarMetrics.recordL2CacheRequest("amap_direction", "bypass");
                log.debug("[AMap-DIRECTION] Redis L2 读取跳过 key={} reason={}", key, ex.getMessage());
            }
        } else {
            tripstarMetrics.recordL2CacheRequest("amap_direction", "bypass");
        }
        return null;
    }

    private void writeRealLeg(String key, TravelLeg leg) {
        realLegL1.put(key, leg);
        estimateL1.invalidate(key);
        if (redisUtils == null || !"amap".equalsIgnoreCase(leg.source())) {
            return;
        }
        try {
            String json = JsonUtils.toJsonString(leg);
            if (json != null && !json.isBlank()) {
                redisUtils.setString(REDIS_KEY_PREFIX + key, json, RedisUtils.jitter(L2_TTL, TTL_JITTER));
            }
        } catch (Exception ex) {
            log.debug("[AMap-DIRECTION] Redis L2 写入跳过 key={} reason={}", key, ex.getMessage());
        }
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

    static String buildKey(String mode, MapPoint origin, MapPoint destination) {
        return mode + "|"
            + String.format(Locale.ROOT, "%.4f,%.4f", origin.longitude(), origin.latitude()) + "|"
            + String.format(Locale.ROOT, "%.4f,%.4f", destination.longitude(), destination.latitude());
    }

    private String normalizeMode(String mode) {
        String value = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "walking", "transit" -> value;
            default -> "drive";
        };
    }
}
