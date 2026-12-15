package com.zkry.map.service;

import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 多源气象数据聚合服务。
 *
 * <p>解决高德天气仅返回 4 天的限制，按日期距离自动融合多源真实气象：
 * 1. 若运行时配置了和风天气 Key，优先拉取和风 15 天（免费版自动回退 7 天）精准国内预报；
 * 2. 融合高德实时预报（1~4 天）与 Open-Meteo 16 天免费逐日预报（补充降水概率、5~16 天逐日天气）；
 * 3. 若出发日期超过未来 16 天，自动查询 Open-Meteo Archive 去年同期真实历史气象，标注为「历年同期气候参考」。
 */
@Service
public class WeatherAggregationService {

    private static final Logger log = LoggerFactory.getLogger(WeatherAggregationService.class);
    private static final String OPEN_METEO_FORECAST_URL = "https://api.open-meteo.com/v1/forecast";
    private static final String OPEN_METEO_ARCHIVE_URL = "https://archive-api.open-meteo.com/v1/archive";
    private static final long FORECAST_CACHE_TTL_MS = Duration.ofMinutes(30).toMillis();
    private static final long ARCHIVE_CACHE_TTL_MS = Duration.ofHours(24).toMillis();
    private static final int OPEN_METEO_MAX_DAYS = 16;

    private final AmapMapContextService amapMapContextService;
    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Autowired
    public WeatherAggregationService(
        AmapMapContextService amapMapContextService,
        TripstarRuntimeSettingsService runtimeSettingsService
    ) {
        this(
            amapMapContextService,
            runtimeSettingsService,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()
        );
    }

    WeatherAggregationService(
        AmapMapContextService amapMapContextService,
        TripstarRuntimeSettingsService runtimeSettingsService,
        HttpClient httpClient
    ) {
        this.amapMapContextService = amapMapContextService;
        this.runtimeSettingsService = runtimeSettingsService;
        this.httpClient = httpClient;
    }

    /**
     * 查询某城市覆盖指定行程日期窗口的完整逐日天气预报（支持 16 天实时 + >16 天历史同期气候参考）。
     */
    public List<MapWeatherForecast> forecastForTrip(
        String city,
        String adcode,
        MapPoint center,
        LocalDate startDate,
        int days
    ) {
        String safeCity = city == null ? "" : city.trim();
        LocalDate safeStart = startDate == null ? LocalDate.now() : startDate;
        int safeDays = Math.max(1, Math.min(days <= 0 ? 7 : days, 30));
        LocalDate endDate = safeStart.plusDays(safeDays - 1L);
        LocalDate today = LocalDate.now();

        MapPoint resolvedCenter = center;
        String resolvedAdcode = adcode;
        if ((resolvedCenter == null || !resolvedCenter.available()) && amapMapContextService != null && !safeCity.isBlank()) {
            try {
                AmapMapContextService.GeocodeResult geo = amapMapContextService.geocode(safeCity);
                resolvedCenter = geo.point();
                if (resolvedAdcode == null || resolvedAdcode.isBlank()) {
                    resolvedAdcode = geo.adcode();
                }
            } catch (Exception ex) {
                log.debug("[Weather] 地理编码补充失败 city={} reason={}", safeCity, ex.getMessage());
            }
        }

        Map<String, MapWeatherForecast> merged = new LinkedHashMap<>();

        // 1. Open-Meteo 16 天免费逐日预报（覆盖今天起 16 天，含降水概率）
        List<MapWeatherForecast> openMeteo = resolvedCenter != null && resolvedCenter.available()
            ? fetchOpenMeteoForecast(safeCity, resolvedCenter)
            : List.of();
        Map<String, MapWeatherForecast> openMeteoByDate = new LinkedHashMap<>();
        for (MapWeatherForecast item : openMeteo) {
            openMeteoByDate.put(item.date(), item);
            merged.put(item.date(), item);
        }

        // 2. 和风天气（如用户配置了 QWeather API Key，优先级高于 Open-Meteo）
        if (hasQWeatherKey() && resolvedCenter != null && resolvedCenter.available()) {
            List<MapWeatherForecast> qweather = fetchQWeatherForecast(safeCity, resolvedCenter);
            for (MapWeatherForecast item : qweather) {
                MapWeatherForecast om = openMeteoByDate.get(item.date());
                Integer precip = item.precipProb() != null ? item.precipProb() : (om == null ? null : om.precipProb());
                merged.put(item.date(), new MapWeatherForecast(
                    item.date(),
                    safeCity,
                    item.dayWeather(),
                    item.nightWeather(),
                    item.dayTemp(),
                    item.nightTemp(),
                    item.windDirection(),
                    item.windPower(),
                    "qweather",
                    precip,
                    buildAdvisory(item.dayWeather(), item.dayTemp(), item.nightTemp(), precip, "qweather")
                ));
            }
        }

        // 3. 高德实时预报（1~4 天国内实况最贴合），融合 Open-Meteo 降水概率
        if (amapMapContextService != null) {
            try {
                List<MapWeatherForecast> amapList = amapMapContextService.weatherForecasts(safeCity, resolvedAdcode);
                for (MapWeatherForecast amap : amapList) {
                    if (amap == null || amap.date() == null || amap.date().isBlank()) {
                        continue;
                    }
                    MapWeatherForecast om = openMeteoByDate.get(amap.date());
                    Integer precip = om != null ? om.precipProb() : amap.precipProb();
                    String advisory = buildAdvisory(amap.dayWeather(), amap.dayTemp(), amap.nightTemp(), precip, "amap");
                    // 若已配置和风天气，保留和风；否则高德 1~4 天覆盖 Open-Meteo，并保留降水概率
                    if (!merged.containsKey(amap.date()) || !"qweather".equals(merged.get(amap.date()).safeSource())) {
                        merged.put(amap.date(), new MapWeatherForecast(
                            amap.date(),
                            safeCity,
                            amap.dayWeather(),
                            amap.nightWeather(),
                            amap.dayTemp(),
                            amap.nightTemp(),
                            amap.windDirection(),
                            amap.windPower(),
                            "amap",
                            precip,
                            advisory
                        ));
                    }
                }
            } catch (Exception ex) {
                log.warn("[Weather] 高德天气查询失败，已由多源兜底 city={} reason={}", safeCity, ex.getMessage());
            }
        }

        // 4. 若行程包含超过未来 16 天的日期，拉取 Open-Meteo Archive 去年同期气候参考
        LocalDate maxLiveDate = today.plusDays(OPEN_METEO_MAX_DAYS - 1L);
        if (endDate.isAfter(maxLiveDate) && resolvedCenter != null && resolvedCenter.available()) {
            LocalDate missingStart = safeStart.isAfter(maxLiveDate) ? safeStart : maxLiveDate.plusDays(1);
            List<MapWeatherForecast> historical = fetchHistoricalClimate(safeCity, resolvedCenter, missingStart, endDate);
            for (MapWeatherForecast item : historical) {
                merged.putIfAbsent(item.date(), item);
            }
        }

        List<MapWeatherForecast> ordered = new ArrayList<>(merged.values());
        ordered.sort(Comparator.comparing(MapWeatherForecast::date));
        log.info("[Weather] 多源天气聚合完成 city={} targetWindow={}..{} totalDays={} sources={}",
            safeCity, safeStart, endDate, ordered.size(),
            ordered.stream().map(MapWeatherForecast::safeSource).distinct().toList());
        return List.copyOf(ordered);
    }

    public boolean hasQWeatherKey() {
        return runtimeSettingsService != null && runtimeSettingsService.hasText(TripstarSettingKeys.QWEATHER_API_KEY);
    }

    private List<MapWeatherForecast> fetchOpenMeteoForecast(String city, MapPoint center) {
        String coordKey = roundCoord(center.latitude()) + "," + roundCoord(center.longitude());
        String cacheKey = "om-forecast:" + coordKey;
        List<MapWeatherForecast> cached = getCached(cacheKey);
        if (cached != null) {
            return rebindCity(cached, city);
        }
        String url = String.format(
            Locale.ROOT,
            "%s?latitude=%.4f&longitude=%.4f&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,wind_speed_10m_max,wind_direction_10m_dominant&timezone=Asia%%2FShanghai&forecast_days=%d",
            OPEN_METEO_FORECAST_URL,
            center.latitude(),
            center.longitude(),
            OPEN_METEO_MAX_DAYS
        );
        try {
            JsonNode root = getJson(url, Map.of());
            List<MapWeatherForecast> parsed = parseOpenMeteoDaily(city, root.path("daily"), "open-meteo", null);
            if (!parsed.isEmpty()) {
                putCache(cacheKey, parsed, FORECAST_CACHE_TTL_MS);
            }
            return parsed;
        } catch (Exception ex) {
            log.warn("[Weather] Open-Meteo 16天预报失败 city={} reason={}", city, ex.getMessage());
            return List.of();
        }
    }

    private List<MapWeatherForecast> fetchHistoricalClimate(
        String city,
        MapPoint center,
        LocalDate targetStart,
        LocalDate targetEnd
    ) {
        long span = Math.max(0, ChronoUnit.DAYS.between(targetStart, targetEnd));
        LocalDate refStart = shiftYearsBack(targetStart, 1);
        // 若目标日期太靠未来导致一年前仍在未来，继续向前退到最近已发生的同年同月日
        LocalDate yesterday = LocalDate.now().minusDays(2);
        while (refStart.plusDays(span).isAfter(yesterday)) {
            refStart = shiftYearsBack(refStart, 1);
        }
        LocalDate refEnd = refStart.plusDays(span);

        String cacheKey = "om-archive:" + roundCoord(center.latitude()) + "," + roundCoord(center.longitude())
            + ":" + refStart + ":" + refEnd;
        List<MapWeatherForecast> cached = getCached(cacheKey);
        if (cached != null) {
            return remapDates(cached, city, targetStart);
        }

        String url = String.format(
            Locale.ROOT,
            "%s?latitude=%.4f&longitude=%.4f&start_date=%s&end_date=%s&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,wind_speed_10m_max,wind_direction_10m_dominant&timezone=Asia%%2FShanghai",
            OPEN_METEO_ARCHIVE_URL,
            center.latitude(),
            center.longitude(),
            refStart,
            refEnd
        );
        try {
            JsonNode root = getJson(url, Map.of());
            List<MapWeatherForecast> raw = parseOpenMeteoDaily(city, root.path("daily"), "historical", targetStart);
            if (!raw.isEmpty()) {
                putCache(cacheKey, raw, ARCHIVE_CACHE_TTL_MS);
            }
            return raw;
        } catch (Exception ex) {
            log.warn("[Weather] Open-Meteo 历史同期气候查询失败 city={} window={}..{} reason={}",
                city, refStart, refEnd, ex.getMessage());
            return List.of();
        }
    }

    private List<MapWeatherForecast> fetchQWeatherForecast(String city, MapPoint center) {
        String apiKey = runtimeSettingsService.stringValue(TripstarSettingKeys.QWEATHER_API_KEY).orElse("");
        if (apiKey.isBlank()) {
            return List.of();
        }
        String host = runtimeSettingsService.stringValue(TripstarSettingKeys.QWEATHER_API_HOST)
            .orElse("https://devapi.qweather.com")
            .replaceAll("/+$", "");
        if (!host.startsWith("http://") && !host.startsWith("https://")) {
            host = "https://" + host;
        }
        String loc = String.format(Locale.ROOT, "%.2f,%.2f", center.longitude(), center.latitude());
        String cacheKey = "qweather:" + loc;
        List<MapWeatherForecast> cached = getCached(cacheKey);
        if (cached != null) {
            return rebindCity(cached, city);
        }

        // 先尝试 15d，免费套餐若不支持则自动回退 7d
        for (String endpoint : List.of("/v7/weather/15d", "/v7/weather/7d")) {
            String url = host + endpoint + "?location=" + loc;
            try {
                JsonNode root = getJson(url, Map.of("X-QW-Api-Key", apiKey, "Accept-Encoding", "gzip"));
                if (!"200".equals(root.path("code").asText(""))) {
                    log.debug("[Weather] 和风天气 {} 返回 code={}", endpoint, root.path("code").asText(""));
                    continue;
                }
                JsonNode daily = root.path("daily");
                if (!daily.isArray() || daily.isEmpty()) {
                    continue;
                }
                List<MapWeatherForecast> result = new ArrayList<>();
                for (JsonNode item : daily) {
                    String date = item.path("fxDate").asText("");
                    if (date.isBlank()) {
                        continue;
                    }
                    String dayW = item.path("textDay").asText("晴");
                    String nightW = item.path("textNight").asText(dayW);
                    Integer maxT = parseInteger(item.path("tempMax").asText(""));
                    Integer minT = parseInteger(item.path("tempMin").asText(""));
                    String windDir = item.path("windDirDay").asText("");
                    String windScale = item.path("windScaleDay").asText("");
                    String windPower = windScale.isBlank() ? "" : (windScale.endsWith("级") ? windScale : windScale + "级");
                    Double precipMm = parseDouble(item.path("precip").asText(""));
                    Integer precipProb = precipMm == null ? null : (precipMm >= 5.0 ? 80 : (precipMm >= 0.5 ? 55 : 10));
                    result.add(new MapWeatherForecast(
                        date,
                        city,
                        dayW,
                        nightW,
                        maxT,
                        minT,
                        windDir,
                        windPower,
                        "qweather",
                        precipProb,
                        buildAdvisory(dayW, maxT, minT, precipProb, "qweather")
                    ));
                }
                if (!result.isEmpty()) {
                    putCache(cacheKey, result, FORECAST_CACHE_TTL_MS);
                    log.info("[Weather] 和风天气命中 endpoint={} city={} days={}", endpoint, city, result.size());
                    return result;
                }
            } catch (Exception ex) {
                log.warn("[Weather] 和风天气调用失败 endpoint={} city={} reason={}", endpoint, city, ex.getMessage());
            }
        }
        return List.of();
    }

    private List<MapWeatherForecast> parseOpenMeteoDaily(
        String city,
        JsonNode daily,
        String source,
        LocalDate targetStartOverride
    ) {
        JsonNode times = daily.path("time");
        if (!times.isArray() || times.isEmpty()) {
            return List.of();
        }
        JsonNode codes = daily.path("weather_code");
        JsonNode maxTemps = daily.path("temperature_2m_max");
        JsonNode minTemps = daily.path("temperature_2m_min");
        JsonNode precipProbs = daily.path("precipitation_probability_max");
        JsonNode precipSums = daily.path("precipitation_sum");
        JsonNode windSpeeds = daily.path("wind_speed_10m_max");
        JsonNode windDirs = daily.path("wind_direction_10m_dominant");

        List<MapWeatherForecast> result = new ArrayList<>(times.size());
        for (int i = 0; i < times.size(); i++) {
            String rawDate = times.get(i).asText("");
            String date = targetStartOverride != null
                ? targetStartOverride.plusDays(i).toString()
                : rawDate;
            if (date.isBlank()) {
                continue;
            }
            int code = i < codes.size() && !codes.get(i).isNull() ? codes.get(i).asInt(0) : 0;
            String weatherCn = wmoCodeToChinese(code);
            Integer maxT = i < maxTemps.size() && !maxTemps.get(i).isNull()
                ? (int) Math.round(maxTemps.get(i).asDouble())
                : null;
            Integer minT = i < minTemps.size() && !minTemps.get(i).isNull()
                ? (int) Math.round(minTemps.get(i).asDouble())
                : null;
            Integer precipProb = null;
            if (precipProbs.isArray() && i < precipProbs.size() && !precipProbs.get(i).isNull()) {
                precipProb = precipProbs.get(i).asInt();
            } else if (precipSums.isArray() && i < precipSums.size() && !precipSums.get(i).isNull()) {
                double mm = precipSums.get(i).asDouble(0.0);
                precipProb = mm >= 5.0 ? 75 : (mm >= 0.5 ? 45 : 15);
            }
            String windDir = windDirs.isArray() && i < windDirs.size() && !windDirs.get(i).isNull()
                ? degreesToWindDirection(windDirs.get(i).asDouble())
                : "";
            String windPower = windSpeeds.isArray() && i < windSpeeds.size() && !windSpeeds.get(i).isNull()
                ? kmhToBeaufort(windSpeeds.get(i).asDouble())
                : "";
            result.add(new MapWeatherForecast(
                date,
                city,
                weatherCn,
                weatherCn,
                maxT,
                minT,
                windDir,
                windPower,
                source,
                precipProb,
                buildAdvisory(weatherCn, maxT, minT, precipProb, source)
            ));
        }
        return List.copyOf(result);
    }

    private JsonNode getJson(String url, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(6))
            .GET();
        headers.forEach(builder::header);
        HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP status=" + response.statusCode());
        }
        byte[] raw = response.body();
        boolean gzip = response.headers().firstValue("Content-Encoding")
            .map(v -> v.toLowerCase(Locale.ROOT).contains("gzip"))
            .orElse(false)
            || (raw != null && raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B);
        String body;
        if (gzip && raw != null) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                body = new String(gis.readAllBytes(), StandardCharsets.UTF_8);
            }
        } else {
            body = raw == null ? "{}" : new String(raw, StandardCharsets.UTF_8);
        }
        return JsonUtils.getObjectMapper().readTree(body);
    }

    static String wmoCodeToChinese(int code) {
        return switch (code) {
            case 0 -> "晴";
            case 1 -> "少云";
            case 2 -> "多云";
            case 3 -> "阴";
            case 45, 48 -> "雾";
            case 51, 53, 55 -> "毛毛雨";
            case 56, 57 -> "冻雨";
            case 61 -> "小雨";
            case 63 -> "中雨";
            case 65 -> "大雨";
            case 66, 67 -> "冻雨";
            case 71 -> "小雪";
            case 73 -> "中雪";
            case 75 -> "大雪";
            case 77 -> "雪粒";
            case 80 -> "阵雨";
            case 81 -> "中阵雨";
            case 82 -> "强阵雨";
            case 85, 86 -> "阵雪";
            case 95 -> "雷阵雨";
            case 96, 99 -> "雷阵雨伴冰雹";
            default -> "多云";
        };
    }

    static String degreesToWindDirection(double degrees) {
        String[] dirs = {"北风", "东北风", "东风", "东南风", "南风", "西南风", "西风", "西北风"};
        int idx = (int) Math.round((((degrees % 360) + 360) % 360) / 45.0) % 8;
        return dirs[idx];
    }

    static String kmhToBeaufort(double kmh) {
        if (kmh < 1) return "≤1级";
        if (kmh < 6) return "1级";
        if (kmh < 12) return "2级";
        if (kmh < 20) return "3级";
        if (kmh < 29) return "4级";
        if (kmh < 39) return "5级";
        if (kmh < 50) return "6级";
        if (kmh < 62) return "7级";
        return "8级+";
    }

    static String buildAdvisory(String weather, Integer dayTemp, Integer nightTemp, Integer precipProb, String source) {
        List<String> tips = new ArrayList<>();
        String w = weather == null ? "" : weather;
        if (w.contains("雨") || w.contains("雪") || (precipProb != null && precipProb >= 50)) {
            tips.add(precipProb != null && precipProb >= 40
                ? String.format("降水概率 %d%%，建议备伞并优先安排室内场馆", precipProb)
                : "有降水可能，建议备雨具并留好室内备选");
        }
        if (dayTemp != null && dayTemp >= 33) {
            tips.add("白天气温较高，注意防晒补水、避开正午暴晒");
        } else if (dayTemp != null && dayTemp <= 5) {
            tips.add("气温偏低，注意防风保暖");
        } else if (dayTemp != null && nightTemp != null && (dayTemp - nightTemp) >= 11) {
            tips.add(String.format("昼夜温差 %d°C，建议分层穿搭", dayTemp - nightTemp));
        }
        if ("historical".equals(source)) {
            tips.add("基于去年同期历史气候参考，临近出发请复查实时预报");
        }
        return String.join("；", tips);
    }

    private LocalDate shiftYearsBack(LocalDate date, int years) {
        try {
            return date.minusYears(years);
        } catch (Exception ex) {
            return date.minusDays(365L * years);
        }
    }

    private List<MapWeatherForecast> rebindCity(List<MapWeatherForecast> list, String city) {
        return list.stream()
            .map(f -> new MapWeatherForecast(
                f.date(), city, f.dayWeather(), f.nightWeather(),
                f.dayTemp(), f.nightTemp(), f.windDirection(), f.windPower(),
                f.source(), f.precipProb(), f.advisory()
            ))
            .toList();
    }

    private List<MapWeatherForecast> remapDates(List<MapWeatherForecast> list, String city, LocalDate targetStart) {
        List<MapWeatherForecast> remapped = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            MapWeatherForecast f = list.get(i);
            remapped.add(new MapWeatherForecast(
                targetStart.plusDays(i).toString(),
                city,
                f.dayWeather(),
                f.nightWeather(),
                f.dayTemp(),
                f.nightTemp(),
                f.windDirection(),
                f.windPower(),
                "historical",
                f.precipProb(),
                f.advisory()
            ));
        }
        return List.copyOf(remapped);
    }

    private String roundCoord(double val) {
        return String.format(Locale.ROOT, "%.2f", val);
    }

    private Integer parseInteger(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private List<MapWeatherForecast> getCached(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() > entry.expiresAt) {
            cache.remove(key, entry);
            return null;
        }
        return entry.data;
    }

    private void putCache(String key, List<MapWeatherForecast> data, long ttlMs) {
        if (cache.size() >= 500) {
            cache.clear();
        }
        cache.put(key, new CacheEntry(data, System.currentTimeMillis() + ttlMs));
    }

    private record CacheEntry(List<MapWeatherForecast> data, long expiresAt) {
    }
}
