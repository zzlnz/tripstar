package com.zkry.map.service;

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
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class AmapDirectionServiceTest {

    private final MapPoint from = new MapPoint(116.400, 39.900);
    private final MapPoint to = new MapPoint(116.397, 39.917);

    @Test
    void sharesRealAmapLegAcrossInstancesViaRedisL2() throws Exception {
        Map<String, String> redisStore = new ConcurrentHashMap<>();
        RedisUtils redis = mock(RedisUtils.class);
        when(redis.getString(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(redis).setString(anyString(), anyString(), any(Duration.class));

        AmapMapContextService amapA = mock(AmapMapContextService.class);
        when(amapA.direction(eq("drive"), any(), any(), eq("北京")))
            .thenReturn(new TravelLeg(24, 6100, 0, 0, "amap", 20, "驾车/打车 6.1 公里"));

        AmapDirectionService nodeA = new AmapDirectionService(amapA, redis);
        TravelLeg legA = nodeA.leg("drive", from, to, "北京");
        assertThat(legA.durationMinutes()).isEqualTo(24);
        assertThat(legA.source()).isEqualTo("amap");
        assertThat(redisStore).hasSize(1);

        AmapMapContextService amapB = mock(AmapMapContextService.class);
        AmapDirectionService nodeB = new AmapDirectionService(amapB, redis);
        TravelLeg legB = nodeB.leg("drive", from, to, "北京");
        assertThat(legB.durationMinutes()).isEqualTo(24);
        assertThat(legB.summary()).isEqualTo("驾车/打车 6.1 公里");
        verifyNoInteractions(amapB);
    }

    @Test
    void doesNotPolluteSharedRedisWithFallbackEstimate() throws Exception {
        Map<String, String> redisStore = new ConcurrentHashMap<>();
        RedisUtils redis = mock(RedisUtils.class);
        when(redis.getString(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(redis).setString(anyString(), anyString(), any(Duration.class));

        AmapMapContextService amap = mock(AmapMapContextService.class);
        when(amap.direction(any(), any(), any(), any())).thenThrow(new IOException("rate limited"));

        AmapDirectionService service = new AmapDirectionService(amap, redis);
        TravelLeg estimate = service.leg("drive", from, to, "北京");
        assertThat(estimate.source()).isEqualTo("estimate");
        assertThat(redisStore).isEmpty();
        // 本地短缓存命中估算值，避免瞬间重复打失败接口，也不得重复探测 Redis L2 miss
        int redisGetsBefore = org.mockito.Mockito.mockingDetails(redis).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("getString"))
            .mapToInt(i -> 1).sum();
        service.leg("drive", from, to, "北京");
        int redisGetsAfter = org.mockito.Mockito.mockingDetails(redis).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("getString"))
            .mapToInt(i -> 1).sum();
        assertThat(redisGetsAfter).isEqualTo(redisGetsBefore);
        verify(amap, times(1)).direction(any(), any(), any(), any());
    }

    @Test
    void normalizesShortTransitLegToWalkingAndDeduplicatesConcurrentRequests() throws Exception {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        MapPoint nearA = new MapPoint(116.4000, 39.9000);
        MapPoint nearB = new MapPoint(116.4020, 39.9010); // ~200m
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(amap.direction(eq("walking"), any(), any(), eq("北京"))).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new TravelLeg(4, 250, 0, 250, "amap", 0, "步行 0.25 公里");
        });

        AmapDirectionService service = new AmapDirectionService(amap, (RedisUtils) null);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var f1 = pool.submit(() -> service.leg("transit", nearA, nearB, "北京"));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var f2 = pool.submit(() -> service.leg("transit", nearA, nearB, "北京"));
            Thread.sleep(40);
            release.countDown();
            TravelLeg l1 = f1.get(5, java.util.concurrent.TimeUnit.SECONDS);
            TravelLeg l2 = f2.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(l1.durationMinutes()).isEqualTo(4);
            assertThat(l2.durationMinutes()).isEqualTo(4);
        }
        verify(amap, times(1)).direction(eq("walking"), any(), any(), eq("北京"));
    }
}
