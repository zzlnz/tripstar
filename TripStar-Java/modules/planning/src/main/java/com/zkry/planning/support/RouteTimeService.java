package com.zkry.planning.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapMapContextService;
import jakarta.annotation.PreDestroy;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 真实路网耗时：自驾 / 步行 / 公交都优先走高德真实路径，失败时回退估算。
 *
 * <p>缓存 key = mode|起点|终点|城市，TTL 7 天，LRU 1000 条；每 10 次写入落盘一次，
 * 进程重启后仍能复用；高德连续失败 2 次熔断 5 分钟，绝不阻塞规划。
 */
@Service
public class RouteTimeService {

    private static final Logger log = LoggerFactory.getLogger(RouteTimeService.class);
    private static final long CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L;
    private static final int CACHE_LIMIT = 1000;
    private static final int FAILURE_THRESHOLD = 2;
    private static final long COOLDOWN_MS = 5 * 60 * 1000L;
    private static final int FLUSH_EVERY = 10;
    private static final int PRECOMPUTE_LIMIT = 24;

    private final AmapMapContextService amap;
    private final ObjectMapper mapper;
    private final Path cacheFile;
    private final Map<String, CacheEntry> cache = Collections.synchronizedMap(
        new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                return size() > CACHE_LIMIT;
            }
        });

    private volatile int consecutiveFailures;
    private volatile long cooldownUntil;
    private int putsSinceFlush;

    @Autowired
    public RouteTimeService(AmapMapContextService amap) {
        this(amap, defaultCacheFile(), new ObjectMapper());
    }

    /** 单测入口：把缓存写到指定文件，避免污染用户目录。 */
    RouteTimeService(AmapMapContextService amap, Path cacheFile) {
        this(amap, cacheFile, new ObjectMapper());
    }

    private RouteTimeService(AmapMapContextService amap, Path cacheFile, ObjectMapper mapper) {
        this.amap = amap;
        this.cacheFile = cacheFile;
        this.mapper = mapper;
        loadCache();
    }

    /**
     * @param mode drive / walking / transit
     * @return 分钟数，保证 > 0
     */
    public int minutes(String mode, MapPoint from, MapPoint to, String city) {
        String normalized = mode == null ? "drive" : mode.trim().toLowerCase();
        boolean drive = "drive".equals(normalized);
        boolean supported = drive || "walking".equals(normalized) || "transit".equals(normalized);
        if (!supported) {
            return GeoUtils.minutes(from, to, false);
        }
        if (!available(from) || !available(to)) {
            return GeoUtils.minutes(from, to, drive);
        }
        String key = key(normalized, from, to, city);
        Integer cached = cached(key);
        if (cached != null) {
            return cached;
        }
        if (System.currentTimeMillis() < cooldownUntil || amap == null) {
            return GeoUtils.minutes(from, to, drive);
        }
        try {
            TravelLeg leg = amap.direction(normalized, from, to, city);
            if (leg != null && leg.durationMinutes() > 0) {
                cache.put(key, new CacheEntry(leg.durationMinutes(), System.currentTimeMillis()));
                afterPut();
                consecutiveFailures = 0;
                return leg.durationMinutes();
            }
            recordFailure("空路线");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            recordFailure("被中断");
        } catch (Exception ex) {
            recordFailure(ex.getMessage());
        }
        return GeoUtils.minutes(from, to, drive);
    }

    /**
     * 按天实际行程链预热真实路网耗时（酒店 → 站1 → ... → 酒店），限 3 并发虚拟线程请求高德。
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
     * <p>跨天重排可能把末站移到下一天，提前把两天的组合路径写入缓存，
     * 后续时间轴仿真与一致性校验可直接命中；仍只预热有上限的少量路段，
     * 避免全量笛卡尔积触发高德 QPS。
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
            // 跨天矩阵：上一天所有站点 → 当天所有站点（有向，覆盖换天后的任意落点）。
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
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(batch.size());
            for (String pair : batch) {
                String[] parts = pair.split("\\|");
                MapPoint from = new MapPoint(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
                MapPoint to = new MapPoint(Double.parseDouble(parts[2]), Double.parseDouble(parts[3]));
                futures.add(CompletableFuture.runAsync(() -> {
                    boolean acquired = false;
                    try {
                        permits.acquire();
                        acquired = true;
                        minutes(mode, from, to, city);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquired) {
                            permits.release();
                        }
                    }
                }, vt));
            }
            futures.forEach(CompletableFuture::join);
        }
        log.debug("[PlanV2][RouteTime] {} attempted={} mode={}", tag, batch.size(), mode);
        return batch.size();
    }

    /** 观察指标：命中真实路网的耗时；方便后续接入 trace。 */
    public int cacheSize() {
        return cache.size();
    }

    @PreDestroy
    public synchronized void flush() {
        if (cacheFile == null || cache.isEmpty()) {
            return;
        }
        try {
            Path parent = cacheFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            List<CacheEntryDto> entries = cache.entrySet().stream()
                .map(entry -> new CacheEntryDto(
                    entry.getKey(), entry.getValue().minutes(), entry.getValue().createdAt()))
                .toList();
            CacheFile payload = new CacheFile(System.currentTimeMillis(), entries);
            Path temp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            mapper.writeValue(temp.toFile(), payload);
            try {
                Files.move(temp, cacheFile,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
            putsSinceFlush = 0;
            log.debug("[PlanV2][RouteTime] 缓存落盘 entries={}", entries.size());
        } catch (Exception ex) {
            log.warn("[PlanV2][RouteTime] 缓存落盘失败 path={} reason={}", cacheFile, ex.getMessage());
        }
    }

    private void afterPut() {
        putsSinceFlush++;
        if (putsSinceFlush >= FLUSH_EVERY) {
            flush();
        }
    }

    private Integer cached(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() - entry.createdAt() > CACHE_TTL_MS) {
            cache.remove(key);
            return null;
        }
        return entry.minutes();
    }

    private synchronized void loadCache() {
        if (cacheFile == null || !Files.isRegularFile(cacheFile)) {
            return;
        }
        try {
            CacheFile data = mapper.readValue(cacheFile.toFile(), CacheFile.class);
            if (data == null || data.entries() == null) {
                return;
            }
            long now = System.currentTimeMillis();
            data.entries().stream()
                .filter(entry -> entry != null && entry.key() != null)
                .filter(entry -> now - entry.createdAt() <= CACHE_TTL_MS)
                .limit(CACHE_LIMIT)
                .forEach(entry -> cache.put(
                    entry.key(), new CacheEntry(entry.minutes(), entry.createdAt())));
            if (!cache.isEmpty()) {
                log.info("[PlanV2][RouteTime] 已加载持久化缓存 entries={}", cache.size());
            }
        } catch (Exception ex) {
            log.warn("[PlanV2][RouteTime] 读取缓存失败 path={} reason={}", cacheFile, ex.getMessage());
        }
    }

    private void recordFailure(String reason) {
        int failures = consecutiveFailures + 1;
        consecutiveFailures = failures;
        if (failures >= FAILURE_THRESHOLD) {
            cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS;
            log.warn("[PlanV2][RouteTime] 高德路径连续失败 {} 次，熔断 {} 分钟 reason={}",
                failures, COOLDOWN_MS / 60000, reason);
            consecutiveFailures = 0;
        } else {
            log.debug("[PlanV2][RouteTime] 路径查询失败，回退估算 reason={}", reason);
        }
    }

    private boolean available(MapPoint point) {
        return point != null && point.available();
    }

    private String key(String mode, MapPoint from, MapPoint to, String city) {
        return mode + "|"
            + String.format("%.4f,%.4f", from.longitude(), from.latitude()) + "|"
            + String.format("%.4f,%.4f", to.longitude(), to.latitude()) + "|"
            + (city == null ? "" : city.trim());
    }

    private String pairKey(MapPoint from, MapPoint to) {
        return String.format("%.4f|%.4f|%.4f|%.4f",
            from.longitude(), from.latitude(), to.longitude(), to.latitude());
    }

    private static Path defaultCacheFile() {
        String custom = System.getProperty("tripstar.route-cache.path");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom);
        }
        return Path.of(System.getProperty("user.home"), ".tripstar", "route-cache.json");
    }

    private record CacheEntry(int minutes, long createdAt) {
    }

    private record CacheEntryDto(String key, int minutes, long createdAt) {
    }

    private record CacheFile(long savedAt, List<CacheEntryDto> entries) {
    }
}
