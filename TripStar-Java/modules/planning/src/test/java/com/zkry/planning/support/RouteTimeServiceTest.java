package com.zkry.planning.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapMapContextService;
import java.io.IOException;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 真实路网耗时：Caffeine L1、Redis L2 跨实例共享、降级、熔断与 Singleflight 防击穿。 */
class RouteTimeServiceTest {

    private final AmapMapContextService amap = mock(AmapMapContextService.class);
    private final MapPoint from = new MapPoint(116.400, 39.900);
    private final MapPoint to = new MapPoint(116.397, 39.917);
    private RouteTimeService service;

    @BeforeEach
    void setUp() {
        service = new RouteTimeService(amap);
    }

    @Test
    void returnsRealDurationAndCachesInCaffeineL1() throws Exception {
        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(42, 3200, 0, 0, "amap"));

        assertThat(service.minutes("drive", from, to, "北京")).isEqualTo(42);
        assertThat(service.minutes("drive", from, to, "北京")).isEqualTo(42);
        assertThat(service.cacheSize()).isEqualTo(1);

        verify(amap, times(1)).direction(eq("drive"), any(), any(), anyString());
    }

    @Test
    void sharesCacheAcrossInstancesViaRedisL2AndBackfillsL1() throws Exception {
        Map<String, String> redisStore = new ConcurrentHashMap<>();
        RedisUtils redis = mock(RedisUtils.class);
        when(redis.getString(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(redis).setString(anyString(), anyString(), any(Duration.class));

        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(42, 3200, 0, 0, "amap"));

        RouteTimeService nodeA = new RouteTimeService(amap, redis);
        assertThat(nodeA.minutes("drive", from, to, "北京")).isEqualTo(42);
        assertThat(redisStore).containsValue("42");

        // 另一台实例（全新 Caffeine L1）命中 Redis L2，零高德调用，并回填本地 L1
        AmapMapContextService nodeBAmap = mock(AmapMapContextService.class);
        RouteTimeService nodeB = new RouteTimeService(nodeBAmap, redis);
        assertThat(nodeB.minutes("drive", from, to, "北京")).isEqualTo(42);
        assertThat(nodeB.cacheSize()).isEqualTo(1);
        verifyNoInteractions(nodeBAmap);
    }

    @Test
    void degradesToL1WhenRedisThrows() throws Exception {
        RedisUtils brokenRedis = mock(RedisUtils.class);
        when(brokenRedis.getString(anyString())).thenThrow(new RuntimeException("redis down"));
        doAnswer(inv -> {
            throw new RuntimeException("redis down");
        }).when(brokenRedis).setString(anyString(), anyString(), any(Duration.class));
        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(28, 4100, 0, 0, "amap"));

        RouteTimeService resilient = new RouteTimeService(amap, brokenRedis);
        assertThat(resilient.minutes("drive", from, to, "北京")).isEqualTo(28);
        // 第二次直接命中本地 Caffeine L1，不再请求高德
        assertThat(resilient.minutes("drive", from, to, "北京")).isEqualTo(28);
        verify(amap, times(1)).direction(eq("drive"), any(), any(), anyString());
    }

    @Test
    void deduplicatesConcurrentMissesViaSingleFlight() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        when(amap.direction(eq("drive"), any(), any(), anyString())).thenAnswer(inv -> {
            upstreamCalls.incrementAndGet();
            Thread.sleep(60);
            return new TravelLeg(33, 5000, 0, 0, "amap");
        });

        int concurrency = 16;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return service.minutes("drive", from, to, "北京");
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo(33);
            }
        }
        assertThat(upstreamCalls.get()).isEqualTo(1);
    }

    @Test
    void fallsBackToEstimateWhenAmapReturnsNull() throws Exception {
        when(amap.direction(any(), any(), any(), any())).thenReturn(null);

        int actual = service.minutes("drive", from, to, "北京");

        assertThat(actual).isEqualTo(GeoUtils.minutes(from, to, true));
    }

    @Test
    void opensCircuitAfterConsecutiveFailures() throws Exception {
        when(amap.direction(any(), any(), any(), any())).thenThrow(new IOException("boom"));

        assertThat(service.minutes("drive", from, to, "北京"))
            .isEqualTo(GeoUtils.minutes(from, to, true));
        assertThat(service.minutes("drive", from, to, "北京"))
            .isEqualTo(GeoUtils.minutes(from, to, true));
        // 熔断后不再请求高德，直接估算。
        assertThat(service.minutes("drive", to, from, "北京")).isPositive();

        verify(amap, times(2)).direction(any(), any(), any(), any());
    }

    @Test
    void transitUsesRealPathInsteadOfEstimate() throws Exception {
        when(amap.direction(eq("transit"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(35, 8000, 0, 2, "amap"));

        assertThat(service.minutes("transit", from, to, "北京")).isEqualTo(35);

        verify(amap).direction(eq("transit"), any(), any(), anyString());
    }

    @Test
    void precomputesWithinDayAndCrossDayMatrix() throws Exception {
        when(amap.direction(eq("transit"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(20, 5000, 0, 1, "amap"));
        List<List<MapPoint>> days = List.of(
            List.of(from, to),
            List.of(new MapPoint(116.410, 39.910), new MapPoint(116.420, 39.920))
        );

        int attempted = service.precomputeCrossDay(days, "transit", "北京");

        assertThat(attempted).isEqualTo(6);
        service.precomputeCrossDay(days, "transit", "北京");
        verify(amap, times(6)).direction(eq("transit"), any(), any(), anyString());
    }

    @Test
    void precomputesDailyChainsWithoutCrossDayCartesianQueries() throws Exception {
        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(15, 3000, 0, 0, "amap"));
        MapPoint hotel = new MapPoint(116.405, 39.905);
        List<List<MapPoint>> chains = List.of(
            List.of(hotel, from, to, hotel),
            List.of(hotel, new MapPoint(116.410, 39.910), hotel)
        );

        int attempted = service.precomputeDaily(chains, "drive", "北京");

        assertThat(attempted).isEqualTo(5);
        verify(amap, times(5)).direction(eq("drive"), any(), any(), anyString());
    }
}
