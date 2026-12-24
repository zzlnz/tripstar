package com.zkry.common.redis.util;

import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 面向热点缓存的「逻辑过期 + 异步重建 + Singleflight 冷启动防击穿」组件。
 *
 * <p>核心防击穿策略：
 * <ol>
 *   <li>缓存值包装为 {@code Envelope(payloadJson, expireAt)} 写入 Redis 字符串（物理 TTL = 逻辑 TTL × 3，带 ±10% 抖动）；</li>
 *   <li>未过逻辑期：直接命中返回；</li>
 *   <li>已过逻辑期：<b>立即返回旧值零阻塞</b>，并通过 {@link RedisUtils#tryLock}（UUID + Lua 原子释放）
 *       只放行全集群单线程在后台虚拟线程异步回源重建；</li>
 *   <li>冷启动（物理不存在）或 Redis 不可用：走进程内 {@link SingleFlightGroup} 合并并发回源，避免并发穿透 DB/外部 API。</li>
 * </ol>
 */
public class LogicalExpireCache {

    private static final Logger log = LoggerFactory.getLogger(LogicalExpireCache.class);
    private static final String REBUILD_LOCK_PREFIX = "tripstar:cache:rebuild-lock:";
    private static final Duration DEFAULT_REBUILD_LOCK_TTL = Duration.ofSeconds(15);
    private static final int PHYSICAL_TTL_MULTIPLIER = 3;
    private static final double TTL_JITTER_RATIO = 0.10;
    private static final String NULL_SENTINEL = "__NULL__";
    private static final String DEFAULT_CACHE_NAME = "poi_logical";

    private static final Executor DEFAULT_REBUILD_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final RedisUtils redisUtils;
    private final SingleFlightGroup singleFlight;
    private final Executor rebuildExecutor;
    private final LongSupplier clock;
    private final TripstarMetrics tripstarMetrics;
    private final String cacheName;
    private final AtomicLong asyncRebuildSubmitted = new AtomicLong();

    public LogicalExpireCache(RedisUtils redisUtils) {
        this(redisUtils, new SingleFlightGroup(), DEFAULT_REBUILD_EXECUTOR, System::currentTimeMillis, null, DEFAULT_CACHE_NAME);
    }

    public LogicalExpireCache(RedisUtils redisUtils, TripstarMetrics tripstarMetrics) {
        this(redisUtils, new SingleFlightGroup(), DEFAULT_REBUILD_EXECUTOR, System::currentTimeMillis, tripstarMetrics, DEFAULT_CACHE_NAME);
    }

    public LogicalExpireCache(RedisUtils redisUtils, String cacheName, TripstarMetrics tripstarMetrics) {
        this(redisUtils, new SingleFlightGroup(), DEFAULT_REBUILD_EXECUTOR, System::currentTimeMillis, tripstarMetrics, cacheName);
    }

    public LogicalExpireCache(
        RedisUtils redisUtils,
        SingleFlightGroup singleFlight,
        Executor rebuildExecutor,
        LongSupplier clock
    ) {
        this(redisUtils, singleFlight, rebuildExecutor, clock, null, DEFAULT_CACHE_NAME);
    }

    public LogicalExpireCache(
        RedisUtils redisUtils,
        SingleFlightGroup singleFlight,
        Executor rebuildExecutor,
        LongSupplier clock,
        TripstarMetrics tripstarMetrics,
        String cacheName
    ) {
        this.redisUtils = redisUtils;
        this.singleFlight = Objects.requireNonNull(singleFlight, "singleFlight must not be null");
        this.rebuildExecutor = Objects.requireNonNull(rebuildExecutor, "rebuildExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.cacheName = (cacheName == null || cacheName.isBlank()) ? DEFAULT_CACHE_NAME : cacheName.trim();
    }

    /**
     * 读取或加载单个对象（不支持缓存 null 时传入 nullTtl = null；传入正数 nullTtl 则对缺失值写入短哨兵防穿透）。
     */
    public <T> T getOrLoad(
        String key,
        Class<T> type,
        Duration logicalTtl,
        Duration nullTtl,
        Supplier<T> loader
    ) {
        return getOrLoadInternal(
            key,
            json -> JsonUtils.parseObject(json, type),
            logicalTtl,
            nullTtl,
            loader
        );
    }

    /**
     * 读取或加载列表对象（避免泛型擦除与 LinkedHashMap 反序列化漂移）。
     */
    public <E> List<E> getOrLoadList(
        String key,
        Class<E> elementType,
        Duration logicalTtl,
        Supplier<List<E>> loader
    ) {
        return getOrLoadInternal(
            key,
            json -> JsonUtils.parseArray(json, elementType),
            logicalTtl,
            null,
            loader
        );
    }

    /**
     * 主动写入逻辑过期缓存（适用于写后预热或兼容外部 put 调用）。
     */
    public <T> void put(String key, T value, Duration logicalTtl) {
        if (redisUtils == null || key == null || value == null || logicalTtl == null) {
            return;
        }
        writeEnvelope(key, value, logicalTtl);
    }

    public void evict(String key) {
        if (redisUtils == null || key == null) {
            return;
        }
        try {
            redisUtils.delete(key);
        } catch (Exception ex) {
            log.warn("[LogicalCache] 删除缓存失败 key={} reason={}", key, ex.getMessage());
        }
    }

    public long evictByPrefix(String prefix) {
        if (redisUtils == null || prefix == null || prefix.isBlank()) {
            return 0;
        }
        try {
            return redisUtils.deleteByPrefixScan(prefix, 200);
        } catch (Exception ex) {
            log.warn("[LogicalCache] SCAN 前缀清理缓存失败 prefix={} reason={}", prefix, ex.getMessage());
            return 0;
        }
    }

    public long asyncRebuildSubmitted() {
        return asyncRebuildSubmitted.get();
    }

    public SingleFlightGroup singleFlight() {
        return singleFlight;
    }

    private <T> T getOrLoadInternal(
        String key,
        JsonParser<T> parser,
        Duration logicalTtl,
        Duration nullTtl,
        Supplier<T> loader
    ) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(logicalTtl, "logicalTtl must not be null");
        Objects.requireNonNull(loader, "loader must not be null");

        if (redisUtils != null) {
            try {
                String raw = redisUtils.getString(key);
                if (raw != null && !raw.isBlank()) {
                    if (NULL_SENTINEL.equals(raw)) {
                        tripstarMetrics.recordL2CacheRequest(cacheName, "hit");
                        return null;
                    }
                    Envelope env = JsonUtils.parseObject(raw, Envelope.class);
                    if (env != null && env.payloadJson() != null) {
                        T decoded = parser.parse(env.payloadJson());
                        if (decoded != null) {
                            if (clock.getAsLong() <= env.expireAt()) {
                                tripstarMetrics.recordL2CacheRequest(cacheName, "hit");
                                return decoded;
                            }
                            tripstarMetrics.recordL2CacheRequest(cacheName, "stale_hit");
                            triggerAsyncRebuild(key, logicalTtl, nullTtl, loader);
                            return decoded;
                        }
                    }
                }
                tripstarMetrics.recordL2CacheRequest(cacheName, "miss");
            } catch (Exception ex) {
                tripstarMetrics.recordL2CacheRequest(cacheName, "bypass");
                log.warn("[LogicalCache] 读取缓存异常，降级 Singleflight 回源 key={} reason={}", key, ex.getMessage());
            }
        } else {
            tripstarMetrics.recordL2CacheRequest(cacheName, "bypass");
        }

        return singleFlight.executeUnchecked(key, () -> {
            // 双重检查：等待期间若前序请求已完成回填，直接复用，避免二次打库
            if (redisUtils != null) {
                try {
                    String recheck = redisUtils.getString(key);
                    if (recheck != null && !recheck.isBlank()) {
                        if (NULL_SENTINEL.equals(recheck)) {
                            return null;
                        }
                        Envelope env = JsonUtils.parseObject(recheck, Envelope.class);
                        if (env != null && env.payloadJson() != null && clock.getAsLong() <= env.expireAt()) {
                            T decoded = parser.parse(env.payloadJson());
                            if (decoded != null) {
                                return decoded;
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // fall through to loader
                }
            }
            T loaded = loader.get();
            if (redisUtils != null) {
                if (loaded != null) {
                    writeEnvelope(key, loaded, logicalTtl);
                } else if (nullTtl != null && !nullTtl.isZero() && !nullTtl.isNegative()) {
                    writeNullSentinel(key, nullTtl);
                }
            }
            return loaded;
        });
    }

    private <T> void triggerAsyncRebuild(
        String key,
        Duration logicalTtl,
        Duration nullTtl,
        Supplier<T> loader
    ) {
        String lockKey = REBUILD_LOCK_PREFIX + key;
        String token = UUID.randomUUID().toString();
        boolean locked;
        try {
            locked = redisUtils.tryLock(lockKey, token, DEFAULT_REBUILD_LOCK_TTL);
        } catch (Exception ex) {
            tripstarMetrics.recordL2Rebuild(cacheName, "lock_skipped");
            log.debug("[LogicalCache] 抢占异步重建锁异常 key={} reason={}", key, ex.getMessage());
            return;
        }
        if (!locked) {
            tripstarMetrics.recordL2Rebuild(cacheName, "lock_skipped");
            return;
        }
        asyncRebuildSubmitted.incrementAndGet();
        tripstarMetrics.recordL2Rebuild(cacheName, "submitted");
        try {
            rebuildExecutor.execute(TripstarContextPropagation.wrap(() -> {
                try {
                    T refreshed = loader.get();
                    if (refreshed != null) {
                        writeEnvelope(key, refreshed, logicalTtl);
                    } else if (nullTtl != null && !nullTtl.isZero() && !nullTtl.isNegative()) {
                        writeNullSentinel(key, nullTtl);
                    } else {
                        redisUtils.delete(key);
                    }
                    tripstarMetrics.recordL2Rebuild(cacheName, "success");
                } catch (Exception ex) {
                    tripstarMetrics.recordL2Rebuild(cacheName, "failed");
                    log.warn("[LogicalCache] 异步重建缓存失败 key={} reason={}", key, ex.getMessage());
                } finally {
                    try {
                        redisUtils.releaseLock(lockKey, token);
                    } catch (Exception ex) {
                        log.debug("[LogicalCache] 释放重建锁失败 key={} reason={}", key, ex.getMessage());
                    }
                }
            }));
        } catch (Throwable ex) {
            tripstarMetrics.recordL2Rebuild(cacheName, "failed");
            try {
                redisUtils.releaseLock(lockKey, token);
            } catch (Exception releaseEx) {
                log.debug("[LogicalCache] 提交失败后释放重建锁异常 key={} reason={}", key, releaseEx.getMessage());
            }
            log.warn("[LogicalCache] 提交异步重建任务失败 key={} reason={}", key, ex.getMessage());
        }
    }

    private void writeEnvelope(String key, Object value, Duration logicalTtl) {
        try {
            String payloadJson = JsonUtils.toJsonString(value);
            if (payloadJson == null) {
                return;
            }
            long expireAt = clock.getAsLong() + logicalTtl.toMillis();
            String wrapped = JsonUtils.toJsonString(new Envelope(payloadJson, expireAt));
            if (wrapped != null) {
                Duration physicalTtl = RedisUtils.jitter(
                    logicalTtl.multipliedBy(PHYSICAL_TTL_MULTIPLIER), TTL_JITTER_RATIO);
                redisUtils.setString(key, wrapped, physicalTtl);
            }
        } catch (Exception ex) {
            log.warn("[LogicalCache] 写入逻辑过期缓存失败 key={} reason={}", key, ex.getMessage());
        }
    }

    private void writeNullSentinel(String key, Duration nullTtl) {
        try {
            redisUtils.setString(key, NULL_SENTINEL, RedisUtils.jitter(nullTtl, TTL_JITTER_RATIO));
        } catch (Exception ex) {
            log.debug("[LogicalCache] 写入空值哨兵失败 key={} reason={}", key, ex.getMessage());
        }
    }

    @FunctionalInterface
    private interface JsonParser<T> {
        T parse(String json);
    }

    private record Envelope(String payloadJson, long expireAt) {
    }
}
