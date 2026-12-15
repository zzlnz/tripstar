package com.zkry.poi.service;

import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * POI Redis 缓存层（Cache-Aside 旁路缓存模式）。
 *
 * <p>答辩亮点：热点 POI 详情与城市统计优先走 Redis 缓存（10 分钟 TTL），
 * 管理端新增/编辑/上下架/库存变更或高德同步时主动失效对应缓存，保证数据一致性；
 * 若 Redis 暂时不可用则自动降级直查 MySQL，不阻断核心业务。
 */
@Component
public class PoiCacheService {

    private static final Logger log = LoggerFactory.getLogger(PoiCacheService.class);
    private static final String DETAIL_KEY_PREFIX = "tripstar:poi:detail:";
    private static final String CITY_STATS_KEY = "tripstar:poi:city-stats";
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);

    private final RedisUtils redisUtils;

    public PoiCacheService(ObjectProvider<RedisUtils> redisUtilsProvider) {
        this.redisUtils = redisUtilsProvider.getIfAvailable();
    }

    public Optional<PoiDetailVO> getDetail(Long poiId) {
        if (redisUtils == null || poiId == null) {
            return Optional.empty();
        }
        try {
            PoiDetailVO cached = redisUtils.getObject(DETAIL_KEY_PREFIX + poiId, PoiDetailVO.class);
            if (cached != null) {
                log.debug("[POI-Cache] 命中 Redis 详情缓存 poiId={}", poiId);
            }
            return Optional.ofNullable(cached);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 读取详情缓存失败，降级查库 poiId={} reason={}", poiId, ex.getMessage());
            return Optional.empty();
        }
    }

    public void putDetail(Long poiId, PoiDetailVO detail) {
        if (redisUtils == null || poiId == null || detail == null) {
            return;
        }
        try {
            redisUtils.setObject(DETAIL_KEY_PREFIX + poiId, detail, CACHE_TTL);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 写入详情缓存失败 poiId={} reason={}", poiId, ex.getMessage());
        }
    }

    public void evictDetail(Long poiId) {
        if (redisUtils == null || poiId == null) {
            return;
        }
        try {
            redisUtils.delete(DETAIL_KEY_PREFIX + poiId);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 删除详情缓存失败 poiId={} reason={}", poiId, ex.getMessage());
        }
    }

    public Optional<List<CityStatVO>> getCityStats() {
        if (redisUtils == null) {
            return Optional.empty();
        }
        try {
            Object raw = redisUtils.getObject(CITY_STATS_KEY);
            if (!(raw instanceof List<?> list)) {
                return Optional.empty();
            }
            List<CityStatVO> result = new ArrayList<>(list.size());
            for (Object item : list) {
                CityStatVO stat = JsonUtils.convertValue(item, CityStatVO.class);
                if (stat != null) {
                    result.add(stat);
                }
            }
            return Optional.of(result);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 读取城市统计缓存失败 reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    public void putCityStats(List<CityStatVO> stats) {
        if (redisUtils == null || stats == null) {
            return;
        }
        try {
            redisUtils.setObject(CITY_STATS_KEY, stats, CACHE_TTL);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 写入城市统计缓存失败 reason={}", ex.getMessage());
        }
    }

    public void evictCityStats() {
        if (redisUtils == null) {
            return;
        }
        try {
            redisUtils.delete(CITY_STATS_KEY);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 删除城市统计缓存失败 reason={}", ex.getMessage());
        }
    }

    public void evictAllPoiDetails() {
        if (redisUtils == null) {
            return;
        }
        try {
            Set<String> keys = redisUtils.getRedisTemplate().keys(DETAIL_KEY_PREFIX + "*");
            if (keys != null && !keys.isEmpty()) {
                redisUtils.delete(keys);
            }
            redisUtils.delete(CITY_STATS_KEY);
        } catch (Exception ex) {
            log.warn("[POI-Cache] 批量清理缓存失败 reason={}", ex.getMessage());
        }
    }
}
