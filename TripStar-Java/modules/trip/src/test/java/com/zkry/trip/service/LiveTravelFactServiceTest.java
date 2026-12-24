package com.zkry.trip.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zkry.ai.service.AiTextService;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.poi.service.PoiService;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LiveTravelFactServiceTest {

    @Test
    void ignoresLocalDbAndParsesMonthAwareStructuredFactsIntoRedis() {
        AiTextService ai = mock(AiTextService.class);
        PoiService poiService = mock(PoiService.class);
        RedisUtils redis = mock(RedisUtils.class);

        when(ai.isWebSearchEnabled()).thenReturn(true);
        when(redis.getString(anyString())).thenReturn(null);
        when(ai.generateWithWebSearchFast(anyString(), contains("2026年12月"), anyDouble(), any()))
            .thenReturn(Optional.of("""
                [
                  {
                    "name": "故宫博物院",
                    "price_type": "seasonal",
                    "ticket_price": 40,
                    "price_note": "11-3月淡季¥40，旺季¥60",
                    "official_channel": "故宫博物院微信小程序",
                    "reservation_required": true,
                    "reservation_tip": "提前7天20点预约",
                    "closed_days": "周一闭馆",
                    "open_hours": "08:30-16:30"
                  },
                  {
                    "name": "中国国家博物馆",
                    "price_type": "free_reservation",
                    "ticket_price": 0,
                    "price_note": "免费开放需实名预约",
                    "official_channel": "国家博物馆公众号",
                    "reservation_required": true,
                    "reservation_tip": "提前7天放票",
                    "closed_days": "周一闭馆",
                    "open_hours": "09:00-17:00"
                  },
                  {
                    "name": "神秘新园区",
                    "price_type": "unknown",
                    "ticket_price": 88,
                    "price_note": "",
                    "official_channel": "",
                    "reservation_required": false,
                    "reservation_tip": "",
                    "closed_days": "",
                    "open_hours": ""
                  }
                ]
                """));

        LiveTravelFactService service = new LiveTravelFactService(ai, poiService, redis);
        List<MapPoi> pois = List.of(
            poi("故宫博物院"),
            poi("中国国家博物馆"),
            poi("神秘新园区")
        );

        Map<String, LiveTravelFactService.SpotFact> facts =
            service.enrichAttractions("北京", pois, LocalDate.of(2026, 12, 20));

        // 绝不从本地 POI 库读取门票
        verifyNoInteractions(poiService);

        LiveTravelFactService.SpotFact palace = facts.get("故宫博物院");
        assertEquals(40, palace.ticketPrice());
        assertEquals("seasonal", palace.priceType());
        assertEquals("web_live", palace.priceSource());
        assertEquals("11-3月淡季¥40，旺季¥60", palace.priceNote());
        assertEquals("故宫博物院微信小程序", palace.officialChannel());
        assertEquals("周一闭馆", palace.closedDays());

        LiveTravelFactService.SpotFact museum = facts.get("中国国家博物馆");
        assertEquals(0, museum.ticketPrice());
        assertEquals("free_reservation", museum.priceType());
        assertEquals(Boolean.TRUE, museum.reservationRequired());

        LiveTravelFactService.SpotFact unknownSpot = facts.get("神秘新园区");
        assertNull(unknownSpot.ticketPrice());
        assertEquals("unknown", unknownSpot.priceType());
        assertTrue(unknownSpot.isUnknownPrice());

        // 写入按月份隔离的 Redis 缓存（带 ±10% 防雪崩随机 TTL 抖动）
        verify(redis).setString(eq("tripstar:ticket:v2:北京:2026-12:故宫博物院"), anyString(),
            org.mockito.ArgumentMatchers.argThat(d -> d != null
                && d.compareTo(Duration.ofHours(108)) >= 0 && d.compareTo(Duration.ofHours(132)) <= 0));
        verify(redis).setString(eq("tripstar:ticket:v2:北京:2026-12:神秘新园区"), anyString(),
            org.mockito.ArgumentMatchers.argThat(d -> d != null
                && d.compareTo(Duration.ofMinutes(324)) >= 0 && d.compareTo(Duration.ofMinutes(396)) <= 0));
    }

    @Test
    void readsFromRedisBeforeCallingWebSearch() {
        AiTextService ai = mock(AiTextService.class);
        PoiService poiService = mock(PoiService.class);
        RedisUtils redis = mock(RedisUtils.class);

        when(ai.isWebSearchEnabled()).thenReturn(true);
        LiveTravelFactService.SpotFact cached = new LiveTravelFactService.SpotFact(
            120, "web_live", "fixed", "成人全价票", "秦始皇帝陵博物院公众号",
            "2026-12-13", Boolean.TRUE, "刷身份证入园", "", "08:30-17:00"
        );
        when(redis.getString("tripstar:ticket:v2:西安:2026-12:秦始皇帝陵博物院"))
            .thenReturn(JsonUtils.toJsonString(cached));

        LiveTravelFactService service = new LiveTravelFactService(ai, poiService, redis);
        Map<String, LiveTravelFactService.SpotFact> map = service.enrichAttractions(
            "西安", List.of(poi("秦始皇帝陵博物院")), LocalDate.of(2026, 12, 18));

        assertEquals(120, map.get("秦始皇帝陵博物院").ticketPrice());
        assertEquals("fixed", map.get("秦始皇帝陵博物院").priceType());
        verify(ai, org.mockito.Mockito.never()).generateWithWebSearchFast(anyString(), anyString(), anyDouble(), any());
        verifyNoInteractions(poiService);
    }

    @Test
    void resolveAttractionPricingNeverGuessesSixty() {
        LiveTravelFactService.SpotFact unknown = LiveTravelFactService.resolveAttractionPricing("故宫博物院", "博物馆", null);
        assertNull(unknown.ticketPrice());
        assertEquals("unknown", unknown.priceType());
        assertEquals("unknown", unknown.priceSource());

        LiveTravelFactService.SpotFact street = LiveTravelFactService.resolveAttractionPricing("清河坊历史文化特色街区", "街区", null);
        assertEquals(0, street.ticketPrice());
        assertEquals("free", street.priceType());
        assertEquals("free_rule", street.priceSource());

        LiveTravelFactService.SpotFact gallery = LiveTravelFactService.resolveAttractionPricing("印象画廊(龙岗大道店)", "文化场所", null);
        assertEquals(0, gallery.ticketPrice());
        assertEquals("free_rule", gallery.priceSource());

        LiveTravelFactService.SpotFact amapRef = LiveTravelFactService.resolveAttractionPricing("某动物园", "动物园", null, 65.0);
        assertEquals(65, amapRef.ticketPrice());
        assertEquals("amap_cost", amapRef.priceSource());
        assertEquals("fixed", amapRef.priceType());
    }

    @Test
    void deduplicatesConcurrentWebSearchForSameHotAttraction() throws Exception {
        AiTextService ai = mock(AiTextService.class);
        when(ai.isWebSearchEnabled()).thenReturn(true);
        java.util.concurrent.atomic.AtomicInteger webCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(ai.generateWithWebSearchFast(anyString(), anyString(), anyDouble(), any())).thenAnswer(inv -> {
            webCalls.incrementAndGet();
            Thread.sleep(80);
            return java.util.Optional.of("""
                [{"name":"故宫博物院","price_type":"seasonal","ticket_price":40,"price_note":"淡季¥40",
                  "official_channel":"故宫博物院小程序","reservation_required":true,"reservation_tip":"提前7天预约",
                  "closed_days":"周一闭馆","open_hours":"08:30-16:30"}]
                """);
        });

        LiveTravelFactService service = new LiveTravelFactService(ai, null, null);
        int concurrency = 16;
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(concurrency);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.List<java.util.concurrent.Future<Map<String, LiveTravelFactService.SpotFact>>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    return service.enrichAttractions("北京", List.of(poi("故宫博物院")), LocalDate.of(2026, 12, 18));
                }));
            }
            ready.await(5, java.util.concurrent.TimeUnit.SECONDS);
            go.countDown();
            for (var f : futures) {
                Map<String, LiveTravelFactService.SpotFact> m = f.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(40, m.get("故宫博物院").ticketPrice());
            }
        }
        assertEquals(1, webCalls.get());
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "地址", new MapPoint(116.4, 39.9), "风景名胜", "4.8", "", "");
    }
}
