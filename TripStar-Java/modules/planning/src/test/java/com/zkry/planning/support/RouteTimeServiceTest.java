package com.zkry.planning.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapMapContextService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 真实路网耗时：缓存、降级、熔断、公交与持久化。 */
class RouteTimeServiceTest {

    private final AmapMapContextService amap = mock(AmapMapContextService.class);
    private final MapPoint from = new MapPoint(116.400, 39.900);
    private final MapPoint to = new MapPoint(116.397, 39.917);
    private Path cacheFile;
    private RouteTimeService service;

    @BeforeEach
    void setUp() throws IOException {
        cacheFile = Files.createTempFile("route-cache", ".json");
        Files.deleteIfExists(cacheFile);
        service = new RouteTimeService(amap, cacheFile);
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(cacheFile);
        Files.deleteIfExists(cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp"));
    }

    @Test
    void returnsRealDurationAndCachesIt() throws Exception {
        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(42, 3200, 0, 0, "amap"));

        assertThat(service.minutes("drive", from, to, "北京")).isEqualTo(42);
        assertThat(service.minutes("drive", from, to, "北京")).isEqualTo(42);

        verify(amap, times(1)).direction(eq("drive"), any(), any(), anyString());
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
    void persistsCacheAcrossInstances() throws Exception {
        when(amap.direction(eq("drive"), any(), any(), anyString()))
            .thenReturn(new TravelLeg(42, 3200, 0, 0, "amap"));
        assertThat(service.minutes("drive", from, to, "北京")).isEqualTo(42);
        service.flush();

        AmapMapContextService newAmap = mock(AmapMapContextService.class);
        RouteTimeService reloaded = new RouteTimeService(newAmap, cacheFile);

        assertThat(reloaded.minutes("drive", from, to, "北京")).isEqualTo(42);
        verifyNoInteractions(newAmap);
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

        // 当天相邻 2 段 + 跨天矩阵 2×2 段。
        assertThat(attempted).isEqualTo(6);
        // 第二次全部命中缓存，不再请求高德。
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

        // Day 1: 3 段；Day 2: 2 段，合计 5 段，绝不触发跨天笛卡尔积查询。
        assertThat(attempted).isEqualTo(5);
        verify(amap, times(5)).direction(eq("drive"), any(), any(), anyString());
    }
}
