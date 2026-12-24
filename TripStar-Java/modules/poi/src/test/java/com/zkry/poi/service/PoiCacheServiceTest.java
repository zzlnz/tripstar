package com.zkry.poi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.redis.util.LogicalExpireCache;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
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

class PoiCacheServiceTest {

    @Test
    void protectsCityStatsFromCacheBreakdownWithLogicalExpiration() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        Map<String, String> locks = new ConcurrentHashMap<>();
        RedisUtils redis = mockRedis(store, locks);

        AtomicLong now = new AtomicLong(5_000_000L);
        AtomicInteger dbCalls = new AtomicInteger();
        CountDownLatch rebuildDone = new CountDownLatch(1);
        LogicalExpireCache logicalCache = new LogicalExpireCache(
            redis,
            new SingleFlightGroup(),
            Executors.newVirtualThreadPerTaskExecutor(),
            now::get
        );
        PoiCacheService cacheService = new PoiCacheService(logicalCache);

        // 冷启动写入 v1
        List<CityStatVO> initial = cacheService.getOrLoadCityStats(() -> {
            dbCalls.incrementAndGet();
            return List.of(cityStat("北京", 10));
        });
        assertThat(initial).hasSize(1);
        assertThat(initial.getFirst().getPoiCount()).isEqualTo(10);
        assertThat(dbCalls.get()).isEqualTo(1);

        // 逻辑过期后 16 并发请求：全部立即拿到旧值 10，仅触发 1 次后台 DB 重建更新为 18
        now.addAndGet(Duration.ofMinutes(12).toMillis());
        int concurrency = 16;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<CityStatVO>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return cacheService.getOrLoadCityStats(() -> {
                        dbCalls.incrementAndGet();
                        try {
                            Thread.sleep(40);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } finally {
                            rebuildDone.countDown();
                        }
                        return List.of(cityStat("北京", 18));
                    });
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<List<CityStatVO>> f : futures) {
                assertThat(f.get(3, TimeUnit.SECONDS).getFirst().getPoiCount()).isEqualTo(10);
            }
        }
        assertThat(rebuildDone.await(3, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);

        List<CityStatVO> refreshed = cacheService.getOrLoadCityStats(() -> {
            dbCalls.incrementAndGet();
            return List.of(cityStat("北京", 99));
        });
        assertThat(refreshed.getFirst().getPoiCount()).isEqualTo(18);
        assertThat(dbCalls.get()).isEqualTo(2);
    }

    @Test
    void cachesNullSentinelForMissingPoiDetailAndEvictsViaScan() {
        Map<String, String> store = new ConcurrentHashMap<>();
        Map<String, String> locks = new ConcurrentHashMap<>();
        RedisUtils redis = mockRedis(store, locks);
        when(redis.deleteByPrefixScan(anyString(), anyInt())).thenReturn(3L);

        LogicalExpireCache logicalCache = new LogicalExpireCache(
            redis, new SingleFlightGroup(), Runnable::run, System::currentTimeMillis);
        PoiCacheService cacheService = new PoiCacheService(logicalCache);
        AtomicInteger dbCalls = new AtomicInteger();

        PoiDetailVO missing1 = cacheService.getOrLoadDetail(99999L, () -> {
            dbCalls.incrementAndGet();
            return null;
        });
        PoiDetailVO missing2 = cacheService.getOrLoadDetail(99999L, () -> {
            dbCalls.incrementAndGet();
            return new PoiDetailVO();
        });
        assertThat(missing1).isNull();
        assertThat(missing2).isNull();
        assertThat(dbCalls.get()).isEqualTo(1);

        cacheService.evictAllPoiDetails();
        verify(redis).deleteByPrefixScan(PoiCacheService.DETAIL_KEY_PREFIX, 200);
        verify(redis, never()).getRedisTemplate();
    }

    private CityStatVO cityStat(String city, int count) {
        CityStatVO vo = new CityStatVO();
        vo.setCity(city);
        vo.setPoiCount(count);
        return vo;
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
