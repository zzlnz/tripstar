package com.zkry.map.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class WeatherAggregationServiceParallelTest {

    @Test
    @SuppressWarnings("unchecked")
    void fetchesOpenMeteoAndAmapInParallelInsteadOfSerially() throws Exception {
        LocalDate today = LocalDate.now();
        String todayStr = today.toString();

        // 使用 CountDownLatch 确定性验证两路并发执行，避免受 CI 机器冷启动抖动影响
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicBoolean ranConcurrently = new AtomicBoolean(false);

        AmapMapContextService amap = mock(AmapMapContextService.class);
        when(amap.weatherForecasts(eq("北京"), eq("110000"))).thenAnswer(inv -> {
            bothStarted.countDown();
            if (bothStarted.await(2, TimeUnit.SECONDS)) {
                ranConcurrently.set(true);
            }
            return List.of(new MapWeatherForecast(todayStr, "北京", "晴", "多云", 20, 8, "北风", "3级"));
        });

        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<byte[]> omResponse = mock(HttpResponse.class);
        String omBody = """
            {
              "daily": {
                "time": ["%s"],
                "weather_code": [0],
                "temperature_2m_max": [21.0],
                "temperature_2m_min": [9.0],
                "precipitation_probability_max": [15],
                "wind_speed_10m_max": [10.0],
                "wind_direction_10m_dominant": [0.0]
              }
            }
            """.formatted(todayStr);
        when(omResponse.statusCode()).thenReturn(200);
        when(omResponse.body()).thenReturn(omBody.getBytes(StandardCharsets.UTF_8));
        when(omResponse.headers()).thenReturn(HttpHeaders.of(Map.of(), (k, v) -> true));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            bothStarted.countDown();
            if (bothStarted.await(2, TimeUnit.SECONDS)) {
                ranConcurrently.set(true);
            }
            return omResponse;
        });

        TripstarRuntimeSettingsService settings = mock(TripstarRuntimeSettingsService.class);
        when(settings.hasText(any())).thenReturn(false);
        when(settings.stringValue(any())).thenReturn(Optional.empty());

        WeatherAggregationService service = new WeatherAggregationService(amap, settings, httpClient);
        List<MapWeatherForecast> result = service.forecastForTrip(
            "北京", "110000", new MapPoint(116.40, 39.90), today, 2);

        assertThat(result).hasSize(1);
        // 高德覆盖实况天气，同时融合 Open-Meteo 降水概率
        assertThat(result.getFirst().source()).isEqualTo("amap");
        assertThat(result.getFirst().precipProb()).isEqualTo(15);
        // 两路必须同时进入后才放行，确定性证明并发执行而非串行
        assertThat(ranConcurrently.get()).isTrue();
    }
}
