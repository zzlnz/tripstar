package com.zkry.planning.support;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapMapContextService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 真实路网耗时：自驾 / 步行 / 公交都优先走高德真实路径，失败时回退估算。
 *
 * <p>两级缓存架构（彻底移除手写 LRU 与本地磁盘落盘）：
 * <ol>
 *   <li>L1 本地热缓存：Caffeine（上限 4000 条、写入 6 小时过期），无全局锁竞争；</li>
 *   <li>L2 跨实例共享缓存：Redis String（key={@code tripstar:route-time:v1:...}，TTL 7 天 ±5% 随机抖动），
 *       多实例共享且重启不丢；Redis 不可用或未配置时自动降级纯 L1；</li>
 *   <li>并发防击穿：同一路段高并发回源经由 {@link SingleFlightGroup} 合并为单次高德查询；
 *       高德连续失败 2 次熔断 5 分钟，绝不阻塞规划。</li>
 * </ol>
 */
@Service
public class RouteTimeService {

    private static final Logger log = LoggerFactory.getLogger(RouteTimeService.class);
    static final String REDIS_KEY_PREFIX = "tripstar:route-time:v1:";
    private static final int L1_MAX_SIZE = 4000;
    private static final Duration L1_TTL = Duration.ofHours(6);
    private static final Duration L2_TTL = Duration.ofDays(7);
    private static final double L2_TTL_JITTER = 0.05;
    private static final int FAILURE_THRESHOLD = 2;
    private static final long COOLDOWN_MS = 5 * 60 * 1000L;
    private static final int PRECOMPUTE_LIMIT = 24;
    private static final Duration PRECOMPUTE_PER_LEG_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration PRECOMPUTE_TOTAL_BUDGET = Duration.ofSeconds(8);

    private final AmapMapContextService amap;
    private final RedisUtils redisUtils;
    private final TripstarMetrics tripstarMetrics;
    private final Cache<String, Integer> l1Cache;
    private final SingleFlightGroup singleFlight = new SingleFlightGroup();

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile long cooldownUntil;

    @Autowired
    public RouteTimeService(
        AmapMapContextService amap,
        ObjectProvider<RedisUtils> redisUtilsProvider,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider
    ) {
        this(
            amap,
            redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(),
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable()
        );
    }

    /** 兼容原有 2 参数注入构造。 */
    public RouteTimeService(
        AmapMapContextService amap,
        ObjectProvider<RedisUtils> redisUtilsProvider
    ) {
        this(amap, redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(), null);
    }

    /** 兼容无 Redis 单测构造。 */
    public RouteTimeService(AmapMapContextService amap) {
        this(amap, (RedisUtils) null, null);
    }

    /** 供单测直接注入 RedisUtils。 */
    RouteTimeService(AmapMapContextService amap, RedisUtils redisUtils) {
        this(amap, redisUtils, null);
    }

    RouteTimeService(AmapMapContextService amap, RedisUtils redisUtils, TripstarMetrics tripstarMetrics) {
        this.amap = amap;
        this.redisUtils = redisUtils;
        this.tripstarMetrics = tripstarMetrics;
        this.l1Cache = Caffeine.newBuilder()
            .maximumSize(L1_MAX_SIZE)
            .expireAfterWrite(L1_TTL)
            .recordStats()
            .build();
        if (this.tripstarMetrics != null) {
            this.tripstarMetrics.registerCaffeineCache("route_time_l1", this.l1Cache);
        }
    }

    /**
     * @param mode drive / walking / transit
     * @return 分钟数，保证 > 0
     */
    public int minutes(String mode, MapPoint from, MapPoint to, String city) {
        String normalized = mode == null ? "drive" : mode.trim().toLowerCase(Locale.ROOT);
        boolean drive = "drive".equals(normalized);
        boolean supported = drive || "walking".equals(normalized) || "transit".equals(normalized);
        if (!supported) {
            return GeoUtils.minutes(from, to, false);
        }
        if (!available(from) || !available(to)) {
            return GeoUtils.minutes(from, to, drive);
        }
        String key = key(normalized, from, to, city);
        Integer cached = readCache(key);
        if (cached != null) {
            return cached;
        }
        if (System.currentTimeMillis() < cooldownUntil || amap == null) {
            return GeoUtils.minutes(from, to, drive);
        }
        Integer resolved = singleFlight.executeUnchecked(key, () -> {
            Integer recheck = readCache(key);
            if (recheck != null) {
                return recheck;
            }
            if (System.currentTimeMillis() < cooldownUntil) {
                return null;
            }
            try {
                TravelLeg leg = amap.direction(normalized, from, to, city);
                if (leg != null && leg.durationMinutes() > 0) {
                    writeCache(key, leg.durationMinutes());
                    consecutiveFailures.set(0);
                    return leg.durationMinutes();
                }
                recordFailure("空路线");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                recordFailure("被中断");
            } catch (Exception ex) {
                recordFailure(ex.getMessage());
            }
            return null;
        });
        return resolved != null && resolved > 0 ? resolved : GeoUtils.minutes(from, to, drive);
    }

    /**
     * 按天实际行程链预热真实路网耗时（酒店 → 站1 → ... → 酒店），限 2 并发虚拟线程请求高德并带独立超时与总预算。
     */
    public int precomputeDaily(List<List<MapPoint>> dayChains, String mode, String city) {
        if (dayChains == null || dayChains.isEmpty()) {
            return 0;
        }
        Set<String> pairs = new LinkedHashSet<>();
        for (List<MapPoint> chain : dayChains) {
            if (chain == null) {
                continue;
            }
            List<MapPoint> points = chain.stream().filter(this::available).toList();
            for (int i = 0; i + 1 < points.size(); i++) {
                pairs.add(pairKey(points.get(i), points.get(i + 1)));
            }
        }
        return executePrecompute(pairs, PRECOMPUTE_LIMIT, mode, city, "日内路段预热");
    }

    /**
     * 跨天路径矩阵预热：相邻天所有站点两两组合 + 当天相邻段。
     *
     * @return 实际尝试的路段数
     */
    public int precomputeCrossDay(List<List<MapPoint>> days, String mode, String city) {
        if (days == null || days.isEmpty()) {
            return 0;
        }
        Set<String> pairs = new LinkedHashSet<>();
        List<MapPoint> previousDay = List.of();
        for (List<MapPoint> day : days) {
            List<MapPoint> points = day == null ? List.of() : day.stream()
                .filter(this::available)
                .toList();
            if (points.isEmpty()) {
                continue;
            }
            for (int i = 0; i + 1 < points.size(); i++) {
                pairs.add(pairKey(points.get(i), points.get(i + 1)));
            }
            for (MapPoint from : previousDay) {
                for (MapPoint to : points) {
                    pairs.add(pairKey(from, to));
                }
            }
            previousDay = points;
        }
        return executePrecompute(pairs, PRECOMPUTE_LIMIT, mode, city, "跨天路段预热");
    }

    private int executePrecompute(Set<String> pairs, int limit, String mode, String city, String tag) {
        if (pairs.isEmpty()) {
            return 0;
        }
        List<String> batch = pairs.stream().limit(limit).toList();
        Semaphore permits = new Semaphore(2);
        long deadlineMs = System.currentTimeMillis() + PRECOMPUTE_TOTAL_BUDGET.toMillis();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("route-precompute")) {
            List<ParallelTaskRunner.TaskHandle<Void>> handles = new ArrayList<>(batch.size());
            for (int i = 0; i < batch.size(); i++) {
                String pair = batch.get(i);
                String[] parts = pair.split("\\|");
                MapPoint from = new MapPoint(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
                MapPoint to = new MapPoint(Double.parseDouble(parts[2]), Double.parseDouble(parts[3]));
                long remainingMs = Math.max(200L, deadlineMs - System.currentTimeMillis());
                Duration legTimeout = Duration.ofMillis(Math.min(PRECOMPUTE_PER_LEG_TIMEOUT.toMillis(), remainingMs));
                handles.add(runner.submitRunnable("leg-" + i, legTimeout, () -> {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        return;
                    }
                    boolean acquired = false;
                    try {
                        permits.acquire();
                        acquired = true;
                        if (System.currentTimeMillis() < deadlineMs) {
                            minutes(mode, from, to, city);
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquired) {
                            permits.release();
                        }
                    }
                }));
            }
            for (var handle : handles) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    runner.cancelAll();
                    break;
                }
                handle.await();
            }
        }
        log.debug("[PlanV2][RouteTime] {} attempted={} mode={}", tag, batch.size(), mode);
        return batch.size();
    }

    /** 观察指标：L1 本地热缓存条目数。 */
    public int cacheSize() {
        l1Cache.cleanUp();
        return (int) l1Cache.estimatedSize();
    }

    private Integer readCache(String key) {
        Integer l1 = l1Cache.getIfPresent(key);
        if (l1 != null && l1 > 0) {
            return l1;
        }
        if (redisUtils == null) {
            recordL2Request("bypass");
            return null;
        }
        try {
            String raw = redisUtils.getString(REDIS_KEY_PREFIX + key);
            if (raw != null && !raw.isBlank()) {
                int minutes = Integer.parseInt(raw.trim());
                if (minutes > 0) {
                    l1Cache.put(key, minutes);
                    recordL2Request("hit");
                    return minutes;
                }
            }
            recordL2Request("miss");
        } catch (Exception ex) {
            recordL2Request("bypass");
            log.debug("[PlanV2][RouteTime] Redis L2 读取跳过 key={} reason={}", key, ex.getMessage());
        }
        return null;
    }

    private void recordL2Request(String result) {
        if (tripstarMetrics != null) {
            tripstarMetrics.recordL2CacheRequest("route_time", result);
        }
    }

    private void writeCache(String key, int minutes) {
        l1Cache.put(key, minutes);
        if (redisUtils == null) {
            return;
        }
        try {
            redisUtils.setString(
                REDIS_KEY_PREFIX + key,
                Integer.toString(minutes),
                RedisUtils.jitter(L2_TTL, L2_TTL_JITTER)
            );
        } catch (Exception ex) {
            log.debug("[PlanV2][RouteTime] Redis L2 写入跳过 key={} reason={}", key, ex.getMessage());
        }
    }

    private void recordFailure(String reason) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD) {
            cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS;
            log.warn("[PlanV2][RouteTime] 高德路径连续失败 {} 次，熔断 {} 分钟 reason={}",
                failures, COOLDOWN_MS / 60000, reason);
            consecutiveFailures.set(0);
        } else {
            log.debug("[PlanV2][RouteTime] 路径查询失败，回退估算 reason={}", reason);
        }
    }

    private boolean available(MapPoint point) {
        return point != null && point.available();
    }

    static String key(String mode, MapPoint from, MapPoint to, String city) {
        return mode + "|"
            + String.format(Locale.ROOT, "%.4f,%.4f", from.longitude(), from.latitude()) + "|"
            + String.format(Locale.ROOT, "%.4f,%.4f", to.longitude(), to.latitude()) + "|"
            + (city == null ? "" : city.trim());
    }

    private String pairKey(MapPoint from, MapPoint to) {
        return String.format(Locale.ROOT, "%.4f|%.4f|%.4f|%.4f",
            from.longitude(), from.latitude(), to.longitude(), to.latitude());
    }
}
