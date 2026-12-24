package com.zkry.trip.service;

import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapDirectionService;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.map.service.WeatherAggregationService;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.dto.ReactAdjustDtos.ReactToolStep;
import com.zkry.trip.knowledge.TravelKnowledgeHit;
import com.zkry.trip.knowledge.TravelKnowledgeQuery;
import com.zkry.trip.knowledge.TravelKnowledgeRetriever;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import com.zkry.ai.tool.AiTool;
import com.zkry.ai.tool.AiToolParam;

/**
 * 每次 ReAct 动态重规划请求创建的独立 Function Calling 工具集实例。
 *
 * <p>把高德天气、本地 MySQL 票价/余票库、高德 POI 与高德真实路网耗时暴露为框架无关的 {@code @AiTool}，
 * 并在每次工具调用时自动记录推理轨迹（名称、入参、观察摘要、耗时），供前端可视化展示。
 */
public class ReactDynamicTools {

    private static final int MAX_TOOL_CALLS = 6;
    /** 单次工具返回给 LLM 上下文的最大字符预算，防止多轮 ReAct 工具输出无节制膨胀。 */
    static final int MAX_TOOL_OUTPUT_CHARS = 560;

    private final AmapMapContextService amapMapContextService;
    private final AmapDirectionService amapDirectionService;
    private final PoiService poiService;
    private final WeatherAggregationService weatherAggregationService;
    private final LiveTravelFactService liveTravelFactService;
    private final IntercityTransportService intercityTransportService;
    private final TravelKnowledgeRetriever travelKnowledgeRetriever;
    private final TripstarMetrics tripstarMetrics;
    private final List<ReactToolStep> steps = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger toolCallCount = new AtomicInteger();

    public ReactDynamicTools(
        AmapMapContextService amapMapContextService,
        AmapDirectionService amapDirectionService,
        PoiService poiService
    ) {
        this(amapMapContextService, amapDirectionService, poiService, null, null, null, null);
    }

    public ReactDynamicTools(
        AmapMapContextService amapMapContextService,
        AmapDirectionService amapDirectionService,
        PoiService poiService,
        WeatherAggregationService weatherAggregationService,
        LiveTravelFactService liveTravelFactService,
        IntercityTransportService intercityTransportService
    ) {
        this(
            amapMapContextService,
            amapDirectionService,
            poiService,
            weatherAggregationService,
            liveTravelFactService,
            intercityTransportService,
            null
        );
    }

    public ReactDynamicTools(
        AmapMapContextService amapMapContextService,
        AmapDirectionService amapDirectionService,
        PoiService poiService,
        WeatherAggregationService weatherAggregationService,
        LiveTravelFactService liveTravelFactService,
        IntercityTransportService intercityTransportService,
        TripstarMetrics tripstarMetrics
    ) {
        this(
            amapMapContextService,
            amapDirectionService,
            poiService,
            weatherAggregationService,
            liveTravelFactService,
            intercityTransportService,
            null,
            tripstarMetrics
        );
    }

    public ReactDynamicTools(
        AmapMapContextService amapMapContextService,
        AmapDirectionService amapDirectionService,
        PoiService poiService,
        WeatherAggregationService weatherAggregationService,
        LiveTravelFactService liveTravelFactService,
        IntercityTransportService intercityTransportService,
        TravelKnowledgeRetriever travelKnowledgeRetriever,
        TripstarMetrics tripstarMetrics
    ) {
        this.amapMapContextService = amapMapContextService;
        this.amapDirectionService = amapDirectionService;
        this.poiService = poiService;
        this.weatherAggregationService = weatherAggregationService;
        this.liveTravelFactService = liveTravelFactService;
        this.intercityTransportService = intercityTransportService;
        this.travelKnowledgeRetriever = travelKnowledgeRetriever;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
    }

    public List<ReactToolStep> snapshotSteps() {
        synchronized (steps) {
            return List.copyOf(steps);
        }
    }

    @AiTool(
        name = "query_weather_forecast",
        description = "查询指定城市的多源天气预报（支持未来 16 天实时预报与降水概率；超过 16 天自动返回历年同期气候参考），用于判断是否雨雪高温并决定是否改室内景点。"
    )
    public String queryWeatherForecast(
        @AiToolParam(description = "城市名，例如：北京、杭州、成都", required = true) String city,
        @AiToolParam(description = "可选，出发日期 YYYY-MM-DD（不传则从今天起查）", required = false) String startDate,
        @AiToolParam(description = "可选，查询天数（默认 7，最多 16）", required = false) Integer days
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String safeCity = city == null ? "" : city.trim();
        LocalDate parsedStart = LocalDate.now();
        if (startDate != null && !startDate.isBlank()) {
            try {
                parsedStart = LocalDate.parse(startDate.trim());
            } catch (Exception ignored) {
                // fallback today
            }
        }
        final LocalDate targetStart = parsedStart;
        int safeDays = days == null || days <= 0 ? 7 : Math.min(days, 16);
        String inputDesc = String.format("city=%s, start=%s, days=%d", safeCity, targetStart, safeDays);
        try {
            AmapMapContextService.GeocodeResult geo = amapMapContextService.geocode(safeCity);
            List<MapWeatherForecast> list = weatherAggregationService != null
                ? weatherAggregationService.forecastForTrip(safeCity, geo.adcode(), geo.point(), targetStart, safeDays)
                : amapMapContextService.weatherForecasts(safeCity, geo.adcode());
            if (list == null || list.isEmpty()) {
                String msg = safeCity + " 暂未查到天气预报。";
                record("query_weather_forecast", "多源长周期天气预报", inputDesc, msg, start, true);
                return msg;
            }
            LocalDate windowEnd = targetStart.plusDays(safeDays - 1L);
            List<MapWeatherForecast> inWindow = list.stream()
                .filter(f -> {
                    try {
                        LocalDate d = LocalDate.parse(f.date());
                        return !d.isBefore(targetStart) && !d.isAfter(windowEnd);
                    } catch (Exception ex) {
                        return true;
                    }
                })
                .toList();
            List<MapWeatherForecast> show = (inWindow.isEmpty() ? list : inWindow).stream().limit(7).toList();
            String result = show.stream()
                .map(f -> String.format("%s(%s): %s %s~%s°C%s",
                    f.date(),
                    sourceLabel(f.safeSource()),
                    f.dayWeather(),
                    f.nightTemp() == null ? "-" : f.nightTemp(),
                    f.dayTemp() == null ? "-" : f.dayTemp(),
                    f.precipProb() != null ? " 降水" + f.precipProb() + "%" : ""))
                .collect(Collectors.joining("；"));
            record("query_weather_forecast", "多源长周期天气预报", inputDesc, truncate(result, 170), start, true);
            return truncate(safeCity + "天气预报：" + result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "天气查询失败：" + ex.getMessage();
            record("query_weather_forecast", "多源长周期天气预报", inputDesc, err, start, false);
            return err;
        }
    }

    /** 兼容单参数调用（供确定性兜底使用）。 */
    public String queryWeatherForecast(String city) {
        return queryWeatherForecast(city, null, 7);
    }

    @AiTool(
        name = "query_live_ticket_and_tips",
        description = "联网实时核验指定城市某景点的最新官方门票价格、是否需要提前实名预约、固定闭馆日（如周一闭馆）与常规开放时间。"
    )
    public String queryLiveTicketAndTips(
        @AiToolParam(description = "城市名，例如：杭州、北京", required = true) String city,
        @AiToolParam(description = "景点名称，例如：故宫博物院、灵隐寺", required = true) String spotName
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String inputDesc = "city=" + city + ", spot=" + spotName;
        if (liveTravelFactService == null) {
            String msg = "实时联网核价服务未启用。";
            record("query_live_ticket_and_tips", "实时票价与预约核验", inputDesc, msg, start, false);
            return msg;
        }
        try {
            Optional<LiveTravelFactService.SpotFact> opt = liveTravelFactService.enrichSingleSpot(city, spotName);
            if (opt.isEmpty()) {
                String msg = String.format("未检索到 %s %s 的明确官方票价（票价以官方为准）。", city, spotName);
                record("query_live_ticket_and_tips", "实时票价与预约核验", inputDesc, msg, start, true);
                return msg;
            }
            LiveTravelFactService.SpotFact f = opt.get();
            String priceText = f.hasPrice()
                ? (f.ticketPrice() == 0
                    ? ("free_reservation".equals(f.safePriceType()) ? "免费开放（需预约）"
                        : ("partial_free".equals(f.safePriceType()) ? "大门票免费" : "免费开放"))
                    : "¥" + f.ticketPrice())
                : "票价以官方为准";
            String result = String.format("%s：门票 %s（类型:%s，来源:%s）%s%s%s%s%s",
                spotName,
                priceText,
                f.safePriceType().isBlank() ? "unknown" : f.safePriceType(),
                f.priceSource(),
                f.priceNote().isBlank() ? "" : "，" + f.priceNote(),
                f.officialChannel().isBlank() ? "" : "，官方渠道:" + f.officialChannel(),
                Boolean.TRUE.equals(f.reservationRequired()) ? "，需预约" + (f.reservationTip().isBlank() ? "" : "(" + f.reservationTip() + ")") : "",
                f.closedDays().isBlank() ? "" : "，" + f.closedDays(),
                f.openHours().isBlank() ? "" : "，开放 " + f.openHours());
            record("query_live_ticket_and_tips", "实时票价与预约核验", inputDesc, truncate(result, 160), start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "实时票价核验失败：" + ex.getMessage();
            record("query_live_ticket_and_tips", "实时票价与预约核验", inputDesc, err, start, false);
            return err;
        }
    }

    @AiTool(
        name = "query_intercity_transport",
        description = "查询两个城市之间的高铁二等座与航班参考耗时、参考票价及推荐出行方式，用于跨城行程规划。"
    )
    public String queryIntercityTransport(
        @AiToolParam(description = "出发城市，例如：杭州", required = true) String fromCity,
        @AiToolParam(description = "目的城市，例如：苏州", required = true) String toCity
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String inputDesc = fromCity + " → " + toCity;
        if (intercityTransportService == null) {
            String msg = "跨城交通查询服务未启用。";
            record("query_intercity_transport", "跨城高铁/航班参考", inputDesc, msg, start, false);
            return msg;
        }
        try {
            IntercityTransport leg = intercityTransportService.lookup(fromCity, toCity);
            if (leg == null) {
                String msg = "出发地与目的地相同，无需跨城交通。";
                record("query_intercity_transport", "跨城高铁/航班参考", inputDesc, msg, start, true);
                return msg;
            }
            String result = leg.summary()
                + (leg.train_tip() != null && !leg.train_tip().isBlank() ? "；" + leg.train_tip() : "")
                + (leg.flight_tip() != null && !leg.flight_tip().isBlank() ? "；" + leg.flight_tip() : "");
            record("query_intercity_transport", "跨城高铁/航班参考", inputDesc, truncate(result, 160), start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "跨城交通查询失败：" + ex.getMessage();
            record("query_intercity_transport", "跨城高铁/航班参考", inputDesc, err, start, false);
            return err;
        }
    }

    private String sourceLabel(String source) {
        return switch (source == null ? "" : source) {
            case "qweather" -> "和风";
            case "open-meteo" -> "16天预报";
            case "historical" -> "历年气候参考";
            default -> "高德实时";
        };
    }

    @AiTool(
        name = "query_local_poi_tickets",
        description = "查询本地 MySQL 数据库中的景点候选（仅用于看室内属性/地址）或酒店房型价格与余房库存；注意：景点官方门票价格严禁信本地参考价，必须调用 query_live_ticket_and_tips 联网核验。"
    )
    public String queryLocalPoiTickets(
        @AiToolParam(description = "城市名，例如：北京", required = true) String city,
        @AiToolParam(description = "分类：ATTRACTION（景点）或 HOTEL（酒店）", required = true) String category,
        @AiToolParam(description = "是否只查室内场馆（雨天替换时传 true）", required = false) Boolean indoorOnly,
        @AiToolParam(description = "最高参考单价（元），压预算时传入", required = false) Integer maxPrice
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String safeCity = city == null ? "" : city.trim();
        String safeCat = category == null || category.isBlank() ? PoiService.CAT_ATTRACTION : category.trim().toUpperCase();
        String inputDesc = String.format("city=%s, category=%s, indoorOnly=%s, maxPrice=%s",
            safeCity, safeCat, indoorOnly, maxPrice);
        try {
            BigDecimal maxPriceDec = maxPrice != null && maxPrice > 0 ? BigDecimal.valueOf(maxPrice) : null;
            List<PoiSummaryVO> rows = poiService.listCityPois(safeCity, safeCat, indoorOnly, maxPriceDec, null, 6);
            if (rows.isEmpty()) {
                String empty = String.format("本地库未找到符合条件的 %s %s。", safeCity, safeCat);
                record("query_local_poi_tickets", "本地 POI 与票价库存库", inputDesc, empty, start, true);
                return empty;
            }
            List<String> lines = new ArrayList<>();
            for (PoiSummaryVO row : rows) {
                PoiDetailVO detail = poiService.getPoiDetail(row.getId());
                String skuSummary = detail.getSkus().isEmpty()
                    ? "参考价 ¥" + safeInt(row.getRefPrice())
                    : detail.getSkus().stream()
                        .filter(s -> s.getStatus() != null && s.getStatus() == 1)
                        .limit(2)
                        .map(s -> String.format("%s ¥%d(余%d)", s.getSkuName(), safeInt(s.getPrice()), s.getAvailableStock()))
                        .collect(Collectors.joining("/"));
                lines.add(String.format("%s[%s, 评分%s, %s]",
                    row.getName(),
                    row.getIsIndoor() != null && row.getIsIndoor() == 1 ? "室内" : "户外",
                    row.getRating(),
                    skuSummary));
            }
            String result = String.join("；", lines);
            record("query_local_poi_tickets", "本地 POI 与票价库存库", inputDesc,
                "找到 " + rows.size() + " 条：" + truncate(result, 150), start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "本地 POI 票价查询失败：" + ex.getMessage();
            record("query_local_poi_tickets", "本地 POI 与票价库存库", inputDesc, err, start, false);
            return err;
        }
    }

    @AiTool(
        name = "search_amap_poi",
        description = "当本地库存表没有足够候选时，实时调用高德地图搜索指定城市的景点或酒店 POI。"
    )
    public String searchAmapPoi(
        @AiToolParam(description = "城市名，例如：北京", required = true) String city,
        @AiToolParam(description = "搜索关键词，例如：室内博物馆、性价比酒店", required = true) String keyword
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String inputDesc = "city=" + city + ", keyword=" + keyword;
        try {
            List<MapPoi> pois = amapMapContextService.searchPois(city, keyword, 5);
            if (pois.isEmpty()) {
                String msg = "高德地图未检索到相关地点。";
                record("search_amap_poi", "高德地图 POI 检索", inputDesc, msg, start, true);
                return msg;
            }
            String result = pois.stream()
                .map(p -> String.format("%s(评%s,%s)", p.name(), p.rating(), truncate(p.address(), 24)))
                .collect(Collectors.joining("；"));
            record("search_amap_poi", "高德地图 POI 检索", inputDesc,
                "命中 " + pois.size() + " 条：" + truncate(result, 150), start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "高德 POI 搜索失败：" + ex.getMessage();
            record("search_amap_poi", "高德地图 POI 检索", inputDesc, err, start, false);
            return err;
        }
    }

    @AiTool(
        name = "estimate_route_duration",
        description = "调用高德地图路径规划 API 计算城市内两个地点之间的真实通勤耗时（分钟）和距离（公里），验证路线是否顺路。"
    )
    public String estimateRouteDuration(
        @AiToolParam(description = "城市名，例如：北京", required = true) String city,
        @AiToolParam(description = "起点名称，例如：故宫博物院", required = true) String originName,
        @AiToolParam(description = "终点名称，例如：中国国家博物馆", required = true) String destinationName,
        @AiToolParam(description = "出行方式：transit（公共交通）或 drive（驾车）", required = false) String mode
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String safeMode = mode == null || mode.isBlank() ? "transit" : mode.trim().toLowerCase();
        String inputDesc = String.format("%s: %s → %s (%s)", city, originName, destinationName, safeMode);
        try {
            MapPoint from = resolvePoint(city, originName);
            MapPoint to = resolvePoint(city, destinationName);
            if (from == null || to == null) {
                String msg = "未能解析起点或终点坐标，建议按同片区就近安排。";
                record("estimate_route_duration", "高德真实路网耗时", inputDesc, msg, start, false);
                return msg;
            }
            TravelLeg leg = amapDirectionService.leg(safeMode, from, to, city);
            if (leg == null) {
                String msg = "未能计算出路径耗时。";
                record("estimate_route_duration", "高德真实路网耗时", inputDesc, msg, start, false);
                return msg;
            }
            String result = String.format("%s 到 %s（%s）：约 %d 分钟，距离 %.1f 公里（来源：%s）",
                originName, destinationName, "drive".equals(safeMode) ? "驾车" : "公共交通",
                leg.durationMinutes(), leg.distanceMeters() / 1000.0, leg.source());
            record("estimate_route_duration", "高德真实路网耗时", inputDesc, result, start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "路网耗时查询失败：" + ex.getMessage();
            record("estimate_route_duration", "高德真实路网耗时", inputDesc, err, start, false);
            return err;
        }
    }

    @AiTool(
        name = "search_nearby_hotels",
        description = "围绕指定城市的目标景点或商圈，检索离景点更近或符合预算的知名连锁酒店（融合本地库存与高德周边真实酒店）。"
    )
    public String searchNearbyHotels(
        @AiToolParam(description = "城市名，例如：深圳、南京", required = true) String city,
        @AiToolParam(description = "核心景点或商圈名，例如：大芬油画村、总统府", required = true) String areaOrSpot,
        @AiToolParam(description = "可选，最高每晚预算（元）", required = false) Integer maxPrice
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String safeCity = city == null ? "" : city.trim();
        String safeArea = areaOrSpot == null ? "" : areaOrSpot.trim();
        String inputDesc = String.format("city=%s, area=%s, maxPrice=%s", safeCity, safeArea, maxPrice);
        try {
            Map<String, String> summaryLines = new LinkedHashMap<>();
            if (poiService != null) {
                BigDecimal cap = maxPrice != null && maxPrice > 0 ? BigDecimal.valueOf(maxPrice) : null;
                List<PoiSummaryVO> locals = poiService.listCityPois(safeCity, PoiService.CAT_HOTEL, null, cap, null, 4);
                for (PoiSummaryVO h : locals) {
                    if (h.getName() != null) {
                        summaryLines.putIfAbsent(h.getName(), String.format("%s(本地有房, 参考¥%d/晚)",
                            h.getName(), h.getMinPrice() != null ? h.getMinPrice().intValue() : safeInt(h.getRefPrice())));
                    }
                }
            }
            if (summaryLines.size() < 4 && amapMapContextService != null) {
                MapPoint center = !safeArea.isBlank() ? resolvePoint(safeCity, safeArea) : null;
                if (center == null) {
                    center = amapMapContextService.geocode(safeCity).point();
                }
                List<MapPoi> around = center != null && center.available()
                    ? amapMapContextService.searchPoisAround(safeCity, center, 3500, "100100", "", 12)
                    : amapMapContextService.searchPois(safeCity, safeCity + " 全季 亚朵 维也纳", "100100", 8);
                around.stream()
                    .filter(p -> p != null && p.name() != null && !p.name().isBlank())
                    .sorted(Comparator.comparingInt(p -> HotelBrandCatalog.chainPriorityBucket(p, HotelBrandCatalog.Tier.MID)))
                    .limit(6)
                    .forEach(p -> {
                        int est = HotelBrandCatalog.estimateNightlyPrice(safeCity, p.name(), p.type(), p.cost(), "");
                        if (maxPrice == null || maxPrice <= 0 || est <= maxPrice) {
                            summaryLines.putIfAbsent(p.name(), String.format("%s(评%s,约¥%d/晚,%s)",
                                p.name(), p.rating() == null || p.rating().isBlank() ? "4.6" : p.rating(), est, truncate(p.address(), 22)));
                        }
                    });
            }
            if (summaryLines.isEmpty()) {
                String msg = "未查到附近可用酒店，建议放宽预算后重试。";
                record("search_nearby_hotels", "商圈/景点周边酒店检索", inputDesc, msg, start, true);
                return msg;
            }
            String result = summaryLines.values().stream().limit(5).collect(Collectors.joining("；"));
            record("search_nearby_hotels", "商圈/景点周边酒店检索", inputDesc, truncate(result, 170), start, true);
            return truncate(result, MAX_TOOL_OUTPUT_CHARS);
        } catch (Exception ex) {
            String err = "周边酒店检索失败：" + ex.getMessage();
            record("search_nearby_hotels", "商圈/景点周边酒店检索", inputDesc, err, start, false);
            return err;
        }
    }

    private boolean isToolBudgetExceeded() {
        return toolCallCount.incrementAndGet() > MAX_TOOL_CALLS;
    }

    private String toolBudgetMessage() {
        return "已达到本次工具调用上限，请立即基于已查到的真实数据输出最终 JSON 方案。";
    }

    @AiTool(
        name = "search_local_tips",
        description = "检索本地非结构化旅行玩法、错峰时段、雨天备选、老人/亲子友好及避坑经验（仅返回玩法与避坑参考，不含未核验票价；覆盖杭州/成都/北京/西安/苏州/深圳及用户导入攻略）。"
    )
    public String searchLocalTips(
        @AiToolParam(description = "城市名，例如：杭州、成都、北京、西安、苏州、深圳", required = true) String city,
        @AiToolParam(description = "具体诉求或景点关键词，例如：下雨带娃室内、钱江新城灯光秀时段、河坊街避坑", required = true) String query
    ) {
        long start = System.currentTimeMillis();
        if (isToolBudgetExceeded()) {
            return toolBudgetMessage();
        }
        String safeCity = city == null ? "" : city.trim();
        String safeQuery = query == null ? "" : query.trim();
        String inputDesc = String.format("city=%s, query=%s", safeCity, safeQuery);
        if (travelKnowledgeRetriever == null || !travelKnowledgeRetriever.isEnabled()) {
            String msg = "本地玩法知识库暂未开启，请结合高德 POI 与天气工具决策。";
            record("search_local_tips", "本地攻略知识检索", inputDesc, msg, start, true);
            return msg;
        }
        try {
            List<TravelKnowledgeHit> hits = travelKnowledgeRetriever.retrieve(
                TravelKnowledgeQuery.forTool(safeCity, safeQuery));
            if (hits.isEmpty()) {
                String msg = safeCity + " 暂未检索到高相关的本地玩法贴士，请优先依据天气与真实 POI 工具判断。";
                record("search_local_tips", "本地攻略知识检索", inputDesc, msg, start, true);
                return msg;
            }
            String formatted = travelKnowledgeRetriever.formatForPrompt(hits, MAX_TOOL_OUTPUT_CHARS - 20);
            String out = truncate(formatted, MAX_TOOL_OUTPUT_CHARS);
            record("search_local_tips", "本地攻略知识检索", inputDesc, out, start, true);
            return out;
        } catch (Exception ex) {
            String msg = "本地攻略知识检索失败：" + ex.getMessage();
            record("search_local_tips", "本地攻略知识检索", inputDesc, msg, start, false);
            return msg;
        }
    }

    private MapPoint resolvePoint(String city, String name) {
        Optional<PoiDetailVO> local = poiService.findByCityAndName(city, name);
        if (local.isPresent() && local.get().getLongitude() != null && local.get().getLatitude() != null) {
            return new MapPoint(local.get().getLongitude().doubleValue(), local.get().getLatitude().doubleValue());
        }
        try {
            List<MapPoi> pois = amapMapContextService.searchPois(city, name, 1);
            if (!pois.isEmpty() && pois.getFirst().location() != null && pois.getFirst().location().available()) {
                return pois.getFirst().location();
            }
        } catch (Exception ignored) {
            // fallback null
        }
        return null;
    }

    private void record(String toolName, String label, String input, String output, long startedAt, boolean ok) {
        long elapsedMs = Math.max(1L, System.currentTimeMillis() - startedAt);
        synchronized (steps) {
            steps.add(new ReactToolStep(
                steps.size() + 1,
                toolName,
                label,
                input,
                output,
                elapsedMs,
                ok
            ));
        }
        tripstarMetrics.recordToolCall(mapMetricToolName(toolName), ok ? "ok" : "error", elapsedMs);
    }

    private static String mapMetricToolName(String toolName) {
        if (toolName == null) {
            return "react_tool";
        }
        return switch (toolName) {
            case "query_weather_forecast" -> "react_weather";
            case "query_live_ticket_and_tips" -> "react_ticket";
            case "query_intercity_transport" -> "react_intercity";
            case "query_local_poi_tickets" -> "react_local_poi";
            case "search_amap_poi" -> "react_amap_poi";
            case "estimate_route_duration" -> "react_route";
            case "search_nearby_hotels" -> "react_hotels";
            case "search_local_tips" -> "react_local_tips";
            default -> toolName;
        };
    }

    private int safeInt(BigDecimal value) {
        return value == null ? 0 : value.intValue();
    }

    private String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxLen) + "…";
    }
}
