package com.zkry.map.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class WeatherAggregationServiceTest {

    @Test
    void mapsWmoCodesAndWindToChinese() {
        assertEquals("晴", WeatherAggregationService.wmoCodeToChinese(0));
        assertEquals("多云", WeatherAggregationService.wmoCodeToChinese(2));
        assertEquals("小雨", WeatherAggregationService.wmoCodeToChinese(61));
        assertEquals("雷阵雨", WeatherAggregationService.wmoCodeToChinese(95));
        assertEquals("北风", WeatherAggregationService.degreesToWindDirection(0));
        assertEquals("东风", WeatherAggregationService.degreesToWindDirection(90));
        assertEquals("南风", WeatherAggregationService.degreesToWindDirection(180));
        assertEquals("3级", WeatherAggregationService.kmhToBeaufort(15));
    }

    @Test
    void buildsHelpfulAdvisoryForRainAndHistoricalClimate() {
        String rainTip = WeatherAggregationService.buildAdvisory("小雨", 22, 16, 75, "open-meteo");
        assertTrue(rainTip.contains("75%"));
        assertTrue(rainTip.contains("室内"));

        String histTip = WeatherAggregationService.buildAdvisory("晴", 28, 15, 10, "historical");
        assertTrue(histTip.contains("温差"));
        assertTrue(histTip.contains("历史气候参考"));
    }
}
