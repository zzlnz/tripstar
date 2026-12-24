package com.zkry.poi.service;

import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.redis.util.LogicalExpireCache;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * POI Redis 缓存层（逻辑过期异步重建 + Singleflight 冷启动防击穿 + 空值短占位防穿透）。
 *
 * <p>工程演进：
 * <ul>
 *   <li>热点 POI 详情与城市统计采用 {@link LogicalExpireCache}（逻辑 10 分钟、物理 30 分钟 ±10% 抖动）：
 *       逻辑过期瞬间零阻塞返回旧值，全集群仅单线程抢锁异步回源刷新，彻底消除高并发缓存击穿；</li>
 *   <li>冷启动或无 Redis 环境自动走进程内 Singleflight 合并回源，绝不阻断核心业务；</li>
 *   <li>批量清理使用 Redis {@code SCAN} 游标分批删除，彻底消除 {@code KEYS *} 阻塞主线程风险。</li>
 * </ul>
 */
@Component
public class PoiCacheService {

    private static final Logger log = LoggerFactory.getLogger(PoiCacheService.class);
    static final String DETAIL_KEY_PREFIX = "tripstar:poi:v2:detail:";
    static final String CITY_STATS_KEY = "tripstar:poi:v2:city-stats";
    private static final String LEGACY_DETAIL_KEY_PREFIX = "tripstar:poi:detail:";
    private static final String LEGACY_CITY_STATS_KEY = "tripstar:poi:city-stats";
    private static final Duration LOGICAL_TTL = Duration.ofMinutes(10);
    private static final Duration NULL_DETAIL_TTL = Duration.ofSeconds(60);

    private final LogicalExpireCache logicalCache;

    public PoiCacheService(ObjectProvider<RedisUtils> redisUtilsProvider) {
        this(redisUtilsProvider, null);
    }

    @Autowired
    public PoiCacheService(
        ObjectProvider<RedisUtils> redisUtilsProvider,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider
    ) {
        this(new LogicalExpireCache(
            redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(),
            "poi_logical",
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable()
        ));
    }

    /** 供单元测试直接注入可控时钟/执行器的 LogicalExpireCache。 */
    PoiCacheService(LogicalExpireCache logicalCache) {
        this.logicalCache = logicalCache;
    }

    /**
     * 热点 POI 详情读取（含逻辑过期异步重建、冷启动 Singleflight 与 60s 空值防穿透）。
     */
    public PoiDetailVO getOrLoadDetail(Long poiId, Supplier<PoiDetailVO> dbLoader) {
        if (poiId == null) {
            return null;
        }
        return logicalCache.getOrLoad(
            DETAIL_KEY_PREFIX + poiId,
            PoiDetailVO.class,
            LOGICAL_TTL,
            NULL_DETAIL_TTL,
            dbLoader
        );
    }

    /**
     * 全站热点城市统计读取（含逻辑过期异步重建与冷启动 Singleflight 防击穿）。
     */
    public List<CityStatVO> getOrLoadCityStats(Supplier<List<CityStatVO>> dbLoader) {
        List<CityStatVO> stats = logicalCache.getOrLoadList(
            CITY_STATS_KEY,
            CityStatVO.class,
            LOGICAL_TTL,
            dbLoader
        );
        return stats == null ? List.of() : stats;
    }

    public Optional<PoiDetailVO> getDetail(Long poiId) {
        if (poiId == null) {
            return Optional.empty();
        }
        // 兼容直接读缓存语义（仅查缓存不触发外部回源）
        return Optional.empty();
    }

    public void putDetail(Long poiId, PoiDetailVO detail) {
        if (poiId == null || detail == null) {
            return;
        }
        logicalCache.put(DETAIL_KEY_PREFIX + poiId, detail, LOGICAL_TTL);
    }

    public void evictDetail(Long poiId) {
        if (poiId == null) {
            return;
        }
        logicalCache.evict(DETAIL_KEY_PREFIX + poiId);
        logicalCache.evict(LEGACY_DETAIL_KEY_PREFIX + poiId);
    }

    public Optional<List<CityStatVO>> getCityStats() {
        return Optional.empty();
    }

    public void putCityStats(List<CityStatVO> stats) {
        if (stats == null) {
            return;
        }
        logicalCache.put(CITY_STATS_KEY, stats, LOGICAL_TTL);
    }

    public void evictCityStats() {
        logicalCache.evict(CITY_STATS_KEY);
        logicalCache.evict(LEGACY_CITY_STATS_KEY);
    }

    public void evictAllPoiDetails() {
        long removed = logicalCache.evictByPrefix(DETAIL_KEY_PREFIX);
        logicalCache.evict(CITY_STATS_KEY);
        logicalCache.evict(LEGACY_CITY_STATS_KEY);
        log.debug("[POI-Cache] SCAN 批量清理详情缓存完成 removed={}", removed);
    }
}
