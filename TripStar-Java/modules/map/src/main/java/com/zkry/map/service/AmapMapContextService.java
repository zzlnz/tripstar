package com.zkry.map.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.dto.TravelLeg;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 高德 REST API 访问层。
 *
 * <p>这里放确定性、可测试的 HTTP 能力：地理编码、POI、天气。上层通过业务工具层
 * 暴露给 Agent 调用，不复制高德请求逻辑。
 */
@Service
public class AmapMapContextService {

    private static final Logger log = LoggerFactory.getLogger(AmapMapContextService.class);
    private static final String AMAP_RATE_LIMIT_INFOCODE = "10021";
    private static final long GEOCODE_CACHE_TTL_MS = Duration.ofHours(6).toMillis();
    private static final long POI_CACHE_TTL_MS = Duration.ofMinutes(20).toMillis();
    private static final long WEATHER_CACHE_TTL_MS = Duration.ofMinutes(30).toMillis();
    private static final long DIRECTION_CACHE_TTL_MS = Duration.ofHours(6).toMillis();
    private static final long DIRECTION_MIN_INTERVAL_MS = 350L;
    private static final int MAX_CACHE_ENTRIES = 4000;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(4))
        .build();
    private final ReentrantLock rateLimitLock = new ReentrantLock();
    private final SingleFlightGroup singleFlight = new SingleFlightGroup();
    private final Cache<String, CacheEntry<?>> cache = Caffeine.newBuilder()
        .maximumSize(MAX_CACHE_ENTRIES)
        .expireAfter(new Expiry<String, CacheEntry<?>>() {
            @Override
            public long expireAfterCreate(String key, CacheEntry<?> value, long currentTime) {
                return TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, value.ttlMs()));
            }

            @Override
            public long expireAfterUpdate(String key, CacheEntry<?> value, long currentTime, long currentDuration) {
                return TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, value.ttlMs()));
            }

            @Override
            public long expireAfterRead(String key, CacheEntry<?> value, long currentTime, long currentDuration) {
                return currentDuration;
            }
        })
        .recordStats()
        .build();

    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final TripstarMetrics tripstarMetrics;
    private long lastRequestAt;

    public AmapMapContextService(TripstarRuntimeSettingsService runtimeSettingsService) {
        this(runtimeSettingsService, (TripstarMetrics) null);
    }

    @Autowired
    public AmapMapContextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider
    ) {
        this(runtimeSettingsService, tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable());
    }

    public AmapMapContextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        TripstarMetrics tripstarMetrics
    ) {
        this.runtimeSettingsService = runtimeSettingsService;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.tripstarMetrics.registerCaffeineCache("amap_context", this.cache);
    }

    @Value("${tripstar.map.amap.enabled:false}")
    private boolean enabled;

    @Value("${tripstar.map.amap.base-url:https://restapi.amap.com}")
    private String baseUrl;

    @Value("${tripstar.map.amap.min-interval-ms:120}")
    private long minIntervalMs;

    @Value("${tripstar.map.amap.rate-limit-retries:2}")
    private int rateLimitRetries;

    @Value("${tripstar.map.amap.rate-limit-retry-delay-ms:1000}")
    private long rateLimitRetryDelayMs;

    public GeocodeResult geocode(String city) throws IOException, InterruptedException {
        validateReady();
        String cacheKey = "geo:" + (city == null ? "" : city.trim());
        GeocodeResult cached = getCached(cacheKey, GeocodeResult.class);
        if (cached != null) {
            log.debug("[AMap] 地理编码命中缓存 city={}", city);
            return cached;
        }
        return executeSingleFlight(cacheKey, () -> {
            GeocodeResult recheck = getCached(cacheKey, GeocodeResult.class);
            if (recheck != null) {
                return recheck;
            }
            log.info("[AMap] 地理编码 city={}", city);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("address", city);
            params.put("city", city);
            params.put("output", "JSON");
            JsonNode root = get("/v3/geocode/geo", params);
            JsonNode geocodes = root.path("geocodes");
            if (!geocodes.isArray() || geocodes.isEmpty()) {
                log.info("[AMap] 地理编码无结果 city={}", city);
                return new GeocodeResult("", null);
            }
            JsonNode first = geocodes.get(0);
            GeocodeResult result = new GeocodeResult(text(first.path("adcode")), parsePoint(text(first.path("location"))));
            putCache(cacheKey, result, GEOCODE_CACHE_TTL_MS);
            log.info("[AMap] 地理编码成功 city={} adcode={} location={}",
                city, result.adcode(), result.point() == null ? "-" : result.point().longitude() + "," + result.point().latitude());
            return result;
        });
    }

    public List<MapPoi> searchPois(String city, String keywords, int limit) throws IOException, InterruptedException {
        return searchPois(city, keywords, "", limit);
    }

    /**
     * 按高德 POI 类型代码搜索。
     *
     * <p>酒店和餐饮属于明确的数据类别，必须在请求高德时限定类型，避免关键词相似的景区、
     * 商场或夜市进入错误数组。普通景点校准仍调用不带类型的重载方法。
     */
    public List<MapPoi> searchPois(
        String city,
        String keywords,
        String types,
        int limit
    ) throws IOException, InterruptedException {
        return searchPois(city, keywords, types, limit, 1);
    }

    public List<MapPoi> searchPois(
        String city,
        String keywords,
        String types,
        int limit,
        int pageNum
    ) throws IOException, InterruptedException {
        validateReady();
        int safePage = Math.max(1, pageNum);
        String cacheKey = "poi:" + (city == null ? "" : city.trim()) + "|"
            + (keywords == null ? "" : keywords.trim()) + "|"
            + (types == null ? "" : types.trim()) + "|" + limit + "|p" + safePage;
        @SuppressWarnings("unchecked")
        List<MapPoi> cached = getCached(cacheKey, List.class);
        if (cached != null) {
            log.debug("[AMap] POI 搜索命中缓存 city={} keywords={} types={} page={} count={}",
                city, keywords, types, safePage, cached.size());
            return cached;
        }
        return executeSingleFlight(cacheKey, () -> {
            @SuppressWarnings("unchecked")
            List<MapPoi> recheck = getCached(cacheKey, List.class);
            if (recheck != null) {
                return recheck;
            }
            log.info("[AMap] POI 搜索 city={} keywords={} types={} limit={} page={}",
                city, keywords, types == null || types.isBlank() ? "-" : types, limit, safePage);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("keywords", keywords);
            params.put("region", city);
            params.put("city_limit", "true");
            params.put("page_size", String.valueOf(limit));
            if (safePage > 1) {
                params.put("page_num", String.valueOf(safePage));
            }
            if (types != null && !types.isBlank()) {
                params.put("types", types);
            }
            params.put("show_fields", "business,photos");
            params.put("output", "JSON");
            JsonNode root = get("/v5/place/text", params);
            JsonNode pois = root.path("pois");
            if (!pois.isArray()) {
                log.info("[AMap] POI 搜索无数组结果 city={} keywords={}", city, keywords);
                return List.of();
            }

            List<MapPoi> immutable = parsePois(root.path("pois"), limit);
            putCache(cacheKey, immutable, POI_CACHE_TTL_MS);
            log.info("[AMap] POI 搜索完成 city={} keywords={} types={} resultCount={}",
                city, keywords, types == null || types.isBlank() ? "-" : types, immutable.size());
            return immutable;
        });
    }

    /**
     * 以某个坐标为中心搜索周边 POI，用于把餐厅重锚到当天动线附近。
     */
    public List<MapPoi> searchPoisAround(
        String city,
        MapPoint center,
        int radiusMeters,
        String types,
        String keywords,
        int limit
    ) throws IOException, InterruptedException {
        validateReady();
        if (center == null || !center.available()) {
            return List.of();
        }
        String cacheKey = "poi-around:" + (city == null ? "" : city.trim()) + "|"
            + center.longitude() + "," + center.latitude() + "|" + radiusMeters + "|"
            + (types == null ? "" : types.trim()) + "|" + (keywords == null ? "" : keywords.trim()) + "|" + limit;
        @SuppressWarnings("unchecked")
        List<MapPoi> cached = getCached(cacheKey, List.class);
        if (cached != null) {
            return cached;
        }
        return executeSingleFlight(cacheKey, () -> {
            @SuppressWarnings("unchecked")
            List<MapPoi> recheck = getCached(cacheKey, List.class);
            if (recheck != null) {
                return recheck;
            }
            log.info("[AMap] 周边 POI 搜索 city={} center={},{} radius={} types={} keywords={}",
                city, center.longitude(), center.latitude(), radiusMeters, types, keywords);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("location", center.longitude() + "," + center.latitude());
            params.put("radius", String.valueOf(Math.max(100, radiusMeters)));
            params.put("page_size", String.valueOf(limit));
            if (types != null && !types.isBlank()) {
                params.put("types", types);
            }
            if (keywords != null && !keywords.isBlank()) {
                params.put("keywords", keywords);
            }
            params.put("show_fields", "business,photos");
            params.put("output", "JSON");
            JsonNode root = get("/v5/place/around", params);
            List<MapPoi> result = parsePois(root.path("pois"), limit);
            putCache(cacheKey, result, POI_CACHE_TTL_MS);
            log.info("[AMap] 周边 POI 完成 city={} resultCount={}", city, result.size());
            return result;
        });
    }

    /**
     * 两点通勤：drive 走驾车、transit 走公交、walking 走步行。
     * 返回 null 表示高德无可用路线，上层需自行降级估算。
     */
    public TravelLeg direction(
        String mode,
        MapPoint origin,
        MapPoint destination,
        String city
    ) throws IOException, InterruptedException {
        validateReady();
        if (origin == null || destination == null || !origin.available() || !destination.available()) {
            return null;
        }
        String normalized = mode == null ? "drive" : mode.trim().toLowerCase();
        String cacheKey = "dir:" + normalized + "|"
            + String.format(Locale.ROOT, "%.4f,%.4f|%.4f,%.4f|",
                origin.longitude(), origin.latitude(), destination.longitude(), destination.latitude())
            + (city == null ? "" : city.trim());
        TravelLeg cached = getCached(cacheKey, TravelLeg.class);
        if (cached != null) {
            return cached;
        }
        return executeSingleFlight(cacheKey, () -> {
            TravelLeg recheck = getCached(cacheKey, TravelLeg.class);
            if (recheck != null) {
                return recheck;
            }
            String path = switch (normalized) {
                case "walking" -> "/v5/direction/walking";
                case "transit" -> "/v5/direction/transit/integrated";
                default -> "/v5/direction/driving";
            };
            Map<String, String> params = new LinkedHashMap<>();
            params.put("origin", origin.longitude() + "," + origin.latitude());
            params.put("destination", destination.longitude() + "," + destination.latitude());
            params.put("show_fields", "cost");
            if ("transit".equals(normalized)) {
                String cityCode = "";
                try {
                    cityCode = geocode(city).adcode();
                } catch (Exception ignore) {
                    // 地理编码失败时退回城市名，仍有机会命中。
                }
                if (cityCode == null || cityCode.isBlank()) {
                    cityCode = city == null ? "" : city.trim();
                }
                params.put("city1", cityCode);
                params.put("city2", cityCode);
            }
            params.put("output", "JSON");
            JsonNode root = get(path, params);
            TravelLeg leg = parseTravelLeg(root, normalized);
            if (leg != null) {
                putCache(cacheKey, leg, DIRECTION_CACHE_TTL_MS);
            }
            log.debug("[AMap] 路径查询完成 mode={} origin={},{} destination={},{} leg={}",
                normalized, origin.longitude(), origin.latitude(),
                destination.longitude(), destination.latitude(), leg);
            return leg;
        });
    }

    private List<MapPoi> parsePois(JsonNode pois, int limit) {
        if (pois == null || !pois.isArray()) {
            return List.of();
        }
        List<MapPoi> result = new ArrayList<>();
        for (JsonNode poi : pois) {
            if (result.size() >= limit) {
                break;
            }
            String name = text(poi.path("name"));
            if (name.isBlank()) {
                continue;
            }
            JsonNode business = poi.path("business");
            if (business.isArray() && !business.isEmpty()) {
                business = business.get(0);
            }
            JsonNode bizExt = poi.path("biz_ext");
            String openToday = firstNonBlank(
                text(business.path("opentime_today")),
                text(bizExt.path("opentime2"))
            );
            String openWeek = firstNonBlank(
                text(business.path("opentime_week")),
                text(bizExt.path("opentime_week"))
            );
            boolean openKnown = !openToday.isBlank() || !openWeek.isBlank();
            Double cost = parseDouble(firstNonBlank(
                text(business.path("cost")),
                text(bizExt.path("cost"))
            ));
            String tel = firstNonBlank(
                text(business.path("tel")),
                text(poi.path("tel"))
            );
            String tag = firstNonBlank(
                text(business.path("keytag")),
                text(business.path("rectag"))
            );
            result.add(new MapPoi(
                name,
                text(poi.path("address")),
                parsePoint(text(poi.path("location"))),
                text(poi.path("type")),
                firstNonBlank(text(business.path("rating")), text(bizExt.path("rating"))),
                text(poi.path("distance")),
                firstPhoto(poi.path("photos")),
                openToday,
                openWeek,
                openKnown,
                text(poi.path("id")),
                cost,
                tel,
                tag
            ));
        }
        return List.copyOf(result);
    }

    private TravelLeg parseTravelLeg(JsonNode root, String mode) {
        if (root == null) {
            return null;
        }
        JsonNode route = root.path("route");
        JsonNode first;
        int distance;
        int walking = 0;
        int transfers = 0;
        int costYuan = 0;
        String summary;
        if ("transit".equals(mode)) {
            JsonNode transits = route.path("transits");
            if (!transits.isArray() || transits.isEmpty()) {
                return null;
            }
            first = transits.get(0);
            distance = intValue(first.path("distance"));
            walking = intValue(first.path("walking_distance"));
            JsonNode segments = first.path("segments");
            List<String> lineNames = new ArrayList<>();
            if (segments.isArray()) {
                for (JsonNode seg : segments) {
                    JsonNode buslines = seg.path("bus").path("buslines");
                    if (buslines.isArray() && !buslines.isEmpty()) {
                        String rawName = text(buslines.get(0).path("name"));
                        String shortName = simplifyTransitLineName(rawName);
                        if (!shortName.isBlank() && !lineNames.contains(shortName)) {
                            lineNames.add(shortName);
                        }
                    }
                }
            }
            transfers = Math.max(0, lineNames.size() - 1);
            Double fee = parseDouble(firstNonBlank(
                text(first.path("cost").path("transit_fee")),
                text(first.path("cost"))
            ));
            costYuan = fee == null ? (lineNames.isEmpty() ? 0 : 4) : (int) Math.round(fee);
            summary = lineNames.isEmpty()
                ? String.format("步行 %.1f 公里", distance / 1000.0)
                : String.join(" → ", lineNames);
        } else {
            JsonNode paths = route.path("paths");
            if (!paths.isArray() || paths.isEmpty()) {
                return null;
            }
            first = paths.get(0);
            distance = intValue(first.path("distance"));
            Double tolls = parseDouble(text(first.path("cost").path("tolls")));
            if ("walking".equals(mode)) {
                walking = distance;
                costYuan = 0;
                summary = String.format("步行 %.1f 公里", distance / 1000.0);
            } else {
                int tollCost = tolls == null ? 0 : (int) Math.round(tolls);
                int taxiOrFuel = Math.max(12, (int) Math.round(distance / 1000.0 * 2.5));
                costYuan = tollCost > 0 ? tollCost + taxiOrFuel : taxiOrFuel;
                summary = String.format("驾车/打车 %.1f 公里", distance / 1000.0);
            }
        }
        int seconds = durationSeconds(first);
        if (seconds <= 0) {
            return null;
        }
        int minutes = Math.max(1, (int) Math.round(seconds / 60.0));
        return new TravelLeg(minutes, distance, walking, transfers, "amap", costYuan, summary);
    }

    private String simplifyTransitLineName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        int idx = raw.indexOf('(');
        int idxCn = raw.indexOf('（');
        int cut = -1;
        if (idx > 0 && idxCn > 0) {
            cut = Math.min(idx, idxCn);
        } else if (idx > 0) {
            cut = idx;
        } else if (idxCn > 0) {
            cut = idxCn;
        }
        return (cut > 0 ? raw.substring(0, cut) : raw).trim();
    }

    private Double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 高德 v5 把耗时放在 cost.duration，旧结构仍可能直接给 duration。 */
    private int durationSeconds(JsonNode node) {
        Integer value = parseInteger(text(node.path("cost").path("duration")));
        if (value == null || value <= 0) {
            value = parseInteger(text(node.path("duration")));
        }
        return value == null ? 0 : value;
    }

    private int intValue(JsonNode node) {
        Integer value = parseInteger(text(node));
        return value == null ? 0 : value;
    }

    public List<MapWeatherForecast> weatherForecasts(String city, String adcode) throws IOException, InterruptedException {
        validateReady();
        String cityCode = firstNonBlank(adcode, city);
        if (cityCode.isBlank()) {
            log.info("[AMap] 天气查询跳过 city={} reason=cityCodeBlank", city);
            return List.of();
        }
        String cacheKey = "weather:" + cityCode.trim();
        @SuppressWarnings("unchecked")
        List<MapWeatherForecast> cached = getCached(cacheKey, List.class);
        if (cached != null) {
            log.debug("[AMap] 天气查询命中缓存 city={} cityCode={} count={}", city, cityCode, cached.size());
            return cached;
        }
        return executeSingleFlight(cacheKey, () -> {
            @SuppressWarnings("unchecked")
            List<MapWeatherForecast> recheck = getCached(cacheKey, List.class);
            if (recheck != null) {
                return recheck;
            }
            log.info("[AMap] 天气查询 city={} cityCode={}", city, cityCode);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("city", cityCode);
            params.put("extensions", "all");
            params.put("output", "JSON");
            JsonNode root = get("/v3/weather/weatherInfo", params);
            JsonNode forecasts = root.path("forecasts");
            if (!forecasts.isArray() || forecasts.isEmpty()) {
                log.info("[AMap] 天气查询无 forecasts city={}", city);
                return List.of();
            }
            JsonNode casts = forecasts.get(0).path("casts");
            if (!casts.isArray()) {
                log.info("[AMap] 天气查询无 casts city={}", city);
                return List.of();
            }

            List<MapWeatherForecast> result = new ArrayList<>();
            for (JsonNode cast : casts) {
                result.add(new MapWeatherForecast(
                    text(cast.path("date")),
                    city,
                    text(cast.path("dayweather")),
                    text(cast.path("nightweather")),
                    parseInteger(text(cast.path("daytemp"))),
                    parseInteger(text(cast.path("nighttemp"))),
                    text(cast.path("daywind")),
                    text(cast.path("daypower"))
                ));
            }
            List<MapWeatherForecast> immutable = List.copyOf(result);
            putCache(cacheKey, immutable, WEATHER_CACHE_TTL_MS);
            log.info("[AMap] 天气查询完成 city={} forecastDays={}", city, immutable.size());
            return immutable;
        });
    }

    private JsonNode get(String path, Map<String, String> params) throws IOException, InterruptedException {
        String toolName = resolveToolName(path);
        long callStartedAt = System.currentTimeMillis();
        String outcome = "error";
        try {
            Map<String, String> finalParams = new LinkedHashMap<>();
            finalParams.put("key", apiKey());
            finalParams.putAll(params);
            URI requestUri = uri(path, finalParams);
            int maxAttempts = Math.max(1, rateLimitRetries + 1);
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                waitForAmapSlot(path, attempt);
                HttpRequest request = HttpRequest.newBuilder(requestUri)
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
                long startedAt = System.currentTimeMillis();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                log.debug("[AMap] HTTP GET path={} status={} attempt={}/{} elapsedMs={} bodyLength={}",
                    path,
                    response.statusCode(),
                    attempt,
                    maxAttempts,
                    System.currentTimeMillis() - startedAt,
                    response.body() == null ? 0 : response.body().length());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    log.warn("[AMap] HTTP 状态异常 path={} status={} attempt={}/{}",
                        path, response.statusCode(), attempt, maxAttempts);
                    throw new BizException("高德 HTTP 状态异常 path=" + path + " status=" + response.statusCode());
                }
                JsonNode root = JsonUtils.getObjectMapper().readTree(response.body());
                if (!"0".equals(root.path("status").asText(""))) {
                    outcome = "ok";
                    return root;
                }
                String infocode = text(root.path("infocode"));
                String info = text(root.path("info"));
                if (isRateLimited(infocode) && attempt < maxAttempts) {
                    log.warn("[AMap] 触发高德 QPS 限流，等待后重试 path={} infocode={} info={} attempt={}/{} retryDelayMs={}",
                        path, infocode, info, attempt, maxAttempts, safeRetryDelayMs());
                    Thread.sleep(safeRetryDelayMs());
                    continue;
                }
                log.warn("[AMap] 业务状态失败 path={} infocode={} info={} attempt={}/{}",
                    path, infocode, info, attempt, maxAttempts);
                throw new BizException("高德接口返回失败 path=" + path
                    + " infocode=" + infocode
                    + " info=" + info);
            }
            throw new BizException("高德接口调用失败 path=" + path);
        } catch (HttpTimeoutException ex) {
            outcome = "timeout";
            throw ex;
        } finally {
            tripstarMetrics.recordToolCall(toolName, outcome, System.currentTimeMillis() - callStartedAt);
        }
    }

    private static String resolveToolName(String path) {
        if (path == null) {
            return "amap_poi";
        }
        if (path.startsWith("/v3/geocode")) {
            return "amap_geocode";
        }
        if (path.startsWith("/v3/weather")) {
            return "amap_weather";
        }
        if (path.startsWith("/v5/direction")) {
            return "amap_direction";
        }
        return "amap_poi";
    }

    private void waitForAmapSlot(String path, int attempt) throws InterruptedException {
        long interval = Math.max(0, minIntervalMs);
        if (path != null && path.startsWith("/v5/direction/")) {
            interval = Math.max(interval, DIRECTION_MIN_INTERVAL_MS);
        }
        if (interval <= 0) {
            return;
        }
        long waitMs;
        rateLimitLock.lock();
        try {
            long now = System.currentTimeMillis();
            long scheduledAt = Math.max(now, lastRequestAt + interval);
            lastRequestAt = scheduledAt;
            waitMs = scheduledAt - now;
        } finally {
            rateLimitLock.unlock();
        }
        if (waitMs > 0) {
            log.debug("[AMap] 请求节流等待 path={} attempt={} waitMs={}", path, attempt, waitMs);
            Thread.sleep(waitMs);
        }
    }

    private boolean isRateLimited(String infocode) {
        return AMAP_RATE_LIMIT_INFOCODE.equals(infocode);
    }

    private long safeRetryDelayMs() {
        return Math.max(0, rateLimitRetryDelayMs);
    }

    private URI uri(String path, Map<String, String> params) {
        String query = params.entrySet().stream()
            .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
            .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
            .collect(Collectors.joining("&"));
        String normalizedBaseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(normalizedBaseUrl + path + "?" + query);
    }

    private String apiKey() {
        return runtimeSettingsService.stringValue(TripstarSettingKeys.AMAP_WEB_KEY).orElse("");
    }

    public void validateReady() {
        String apiKey = apiKey();
        if (!enabled) {
            log.warn("[AMap] 高德地图未启用 enabled={}", enabled);
            throw new BizException("高德地图未启用，请检查 tripstar.map.amap.enabled 配置。");
        }
        if (apiKey.isBlank()) {
            log.warn("[AMap] 高德地图 Web Service Key 未配置");
            throw new BizException("高德地图 Web Service Key 未配置，请先在设置页填写“高德地图 Web Service Key”。");
        }
    }

    private MapPoint parsePoint(String location) {
        if (location == null || location.isBlank() || !location.contains(",")) {
            return null;
        }
        String[] parts = location.split(",");
        if (parts.length < 2) {
            return null;
        }
        try {
            return new MapPoint(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String firstPhoto(JsonNode photos) {
        if (photos == null || !photos.isArray() || photos.isEmpty()) {
            return "";
        }
        return text(photos.get(0).path("url"));
    }

    private String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isArray()) {
            List<String> values = new ArrayList<>();
            for (JsonNode item : node) {
                String value = text(item);
                if (!value.isBlank()) {
                    values.add(value);
                }
            }
            return String.join("、", values);
        }
        return node.asText("");
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second == null ? "" : second;
    }

    private Integer parseInteger(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private <T> T executeSingleFlight(String key, SingleFlightGroup.CheckedSupplier<T> loader)
        throws IOException, InterruptedException {
        try {
            return singleFlight.execute(key, loader);
        } catch (IOException | InterruptedException | RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException(ex.getMessage(), ex);
        }
    }

    private <T> T getCached(String key, Class<T> type) {
        CacheEntry<?> entry = cache.getIfPresent(key);
        if (entry == null) {
            return null;
        }
        return type.isInstance(entry.value()) ? type.cast(entry.value()) : null;
    }

    private void putCache(String key, Object value, long ttlMs) {
        cache.put(key, new CacheEntry<>(value, ttlMs));
    }

    private record CacheEntry<T>(T value, long ttlMs) {
    }

    public record GeocodeResult(String adcode, MapPoint point) {
    }
}
