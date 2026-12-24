package com.zkry.common.redis.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.common.core.concurrency.SingleFlightGroup;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LogicalExpireCacheTest {

    record SampleItem(String name, int version) {
    }

    @Test
    void returnsStaleValueImmediatelyAndRebuildsOnceOnLogicalExpiration() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        Map<String, String> locks = new ConcurrentHashMap<>();
        RedisUtils redisUtils = mockRedis(store, locks);

        AtomicLong now = new AtomicLong(1_000_000L);
        CountDownLatch rebuildStarted = new CountDownLatch(1);
        CountDownLatch allowRebuildFinish = new CountDownLatch(1);
        CountDownLatch rebuildFinished = new CountDownLatch(1);
        AtomicInteger dbLoads = new AtomicInteger();

        LogicalExpireCache cache = new LogicalExpireCache(
            redisUtils,
            new SingleFlightGroup(),
            Executors.newVirtualThreadPerTaskExecutor(),
            now::get
        );

        // 1. 冷启动加载 v1
        SampleItem first = cache.getOrLoad("hot:item:1", SampleItem.class, Duration.ofMinutes(10), null, () -> {
            dbLoads.incrementAndGet();
            return new SampleItem("故宫", 1);
        });
        assertThat(first).isEqualTo(new SampleItem("故宫", 1));
        assertThat(dbLoads.get()).isEqualTo(1);

        // 2. 推进逻辑时钟超过 10 分钟，触发逻辑过期；20 并发请求应全部立刻拿到旧值 v1，且后台仅重建 1 次
        now.addAndGet(Duration.ofMinutes(11).toMillis());
        int concurrency = 20;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SampleItem>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return cache.getOrLoad("hot:item:1", SampleItem.class, Duration.ofMinutes(10), null, () -> {
                        dbLoads.incrementAndGet();
                        rebuildStarted.countDown();
                        try {
                            allowRebuildFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } finally {
                            rebuildFinished.countDown();
                        }
                        return new SampleItem("故宫", 2);
                    });
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<SampleItem> f : futures) {
                assertThat(f.get(2, TimeUnit.SECONDS)).isEqualTo(new SampleItem("故宫", 1));
            }
        }

        assertThat(rebuildStarted.await(2, TimeUnit.SECONDS)).isTrue();
        allowRebuildFinish.countDown();
        assertThat(rebuildFinished.await(2, TimeUnit.SECONDS)).isTrue();
        // 等待异步回填落盘和锁释放
        Thread.sleep(60);

        // 3. 再次读取命中刷新后的 v2，不再打库，且锁已释放
        SampleItem refreshed = cache.getOrLoad("hot:item:1", SampleItem.class, Duration.ofMinutes(10), null, () -> {
            dbLoads.incrementAndGet();
            return new SampleItem("故宫", 3);
        });
        assertThat(refreshed).isEqualTo(new SampleItem("故宫", 2));
        assertThat(dbLoads.get()).isEqualTo(2);
        assertThat(cache.asyncRebuildSubmitted()).isEqualTo(1);
        assertThat(locks).isEmpty();
    }

    @Test
    void mergesColdStartConcurrentLoadsWithSingleFlightAndCachesNullSentinel() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        Map<String, String> locks = new ConcurrentHashMap<>();
        RedisUtils redisUtils = mockRedis(store, locks);
        AtomicInteger dbLoads = new AtomicInteger();

        LogicalExpireCache cache = new LogicalExpireCache(
            redisUtils, new SingleFlightGroup(), Runnable::run, System::currentTimeMillis);

        int concurrency = 16;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SampleItem>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return cache.getOrLoad("missing:999", SampleItem.class, Duration.ofMinutes(10), Duration.ofSeconds(60), () -> {
                        dbLoads.incrementAndGet();
                        try {
                            Thread.sleep(40);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    });
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<SampleItem> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isNull();
            }
        }
        assertThat(dbLoads.get()).isEqualTo(1);
        // 第二次读命中空值哨兵，不再查库
        SampleItem again = cache.getOrLoad("missing:999", SampleItem.class, Duration.ofMinutes(10), Duration.ofSeconds(60), () -> {
            dbLoads.incrementAndGet();
            return new SampleItem("不应触发", 1);
        });
        assertThat(again).isNull();
        assertThat(dbLoads.get()).isEqualTo(1);
    }

    @Test
    void degradesGracefullyWithoutRedis() {
        AtomicInteger dbLoads = new AtomicInteger();
        LogicalExpireCache cache = new LogicalExpireCache(null);
        List<SampleItem> list = cache.getOrLoadList("city-stats", SampleItem.class, Duration.ofMinutes(10), () -> {
            dbLoads.incrementAndGet();
            return List.of(new SampleItem("北京", 1));
        });
        assertThat(list).containsExactly(new SampleItem("北京", 1));
        assertThat(dbLoads.get()).isEqualTo(1);
    }

    private RedisUtils mockRedis(Map<String, String> store, Map<String, String> locks) {
        RedisUtils redis = mock(RedisUtils.class);
        when(redis.getString(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(redis).setString(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0)) != null);
        when(redis.tryLock(anyString(), anyString(), any(Duration.class))).thenAnswer(inv ->
            locks.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        when(redis.releaseLock(anyString(), anyString())).thenAnswer(inv ->
            locks.remove(inv.getArgument(0), inv.getArgument(1)));
        return redis;
    }
}
