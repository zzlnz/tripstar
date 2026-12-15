package com.zkry.trip.service;

import com.zkry.ai.service.AiTextService;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.trip.dto.IntercityTransport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 跨城大交通（高铁 / 航班）查询与估算服务。
 *
 * <p>优先走 7 天缓存 → 千问联网检索 12306 高铁二等座与直飞参考价/耗时 → 高德坐标直线距离物理模型兜底，
 * 确保多城市转场或出发地→目的地大交通既有真实参考价又绝不报错阻塞。
 */
@Service
public class IntercityTransportService {

    private static final Logger log = LoggerFactory.getLogger(IntercityTransportService.class);
    private static final long CACHE_TTL_MS = Duration.ofDays(7).toMillis();
    private static final Duration WEB_TIMEOUT = Duration.ofSeconds(15);

    private static final String SYSTEM_PROMPT = """
        你是中国跨城交通（高铁与民航）参考查询助手，已开启联网搜索。
        请核实每对出发城市与目的城市之间的真实高铁（二等座常规票价与最短直达耗时）以及民航（经济舱常规均价与飞行耗时），并给出推荐出行方式（高铁 或 飞机）。
        只输出严格 JSON 数组，不要 markdown 代码块，不要解释：
        [
          {
            "from_city": "杭州",
            "to_city": "苏州",
            "mode": "高铁",
            "duration_minutes": 85,
            "estimated_cost": 118,
            "train_tip": "高铁直达约1小时25分，二等座约¥118",
            "flight_tip": "无直飞，建议高铁"
          }
        ]
        """;

    public record CityPair(String fromCity, String toCity) {
        public String key() {
            return (fromCity == null ? "" : fromCity.trim()) + "->" + (toCity == null ? "" : toCity.trim());
        }
    }

    private record CacheEntry(IntercityTransport value, long expiresAt) {
    }

    private final AiTextService aiTextService;
    private final AmapMapContextService amapMapContextService;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Autowired
    public IntercityTransportService(
        @Autowired(required = false) AiTextService aiTextService,
        @Autowired(required = false) AmapMapContextService amapMapContextService
    ) {
        this.aiTextService = aiTextService;
        this.amapMapContextService = amapMapContextService;
    }

    public IntercityTransport lookup(String fromCity, String toCity) {
        if (fromCity == null || fromCity.isBlank() || toCity == null || toCity.isBlank()
            || fromCity.trim().equals(toCity.trim())) {
            return null;
        }
        List<IntercityTransport> list = lookupAll(List.of(new CityPair(fromCity.trim(), toCity.trim())));
        return list.isEmpty() ? null : list.getFirst();
    }

    public List<IntercityTransport> lookupAll(List<CityPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return List.of();
        }
        List<CityPair> valid = pairs.stream()
            .filter(p -> p != null && p.fromCity() != null && !p.fromCity().isBlank()
                && p.toCity() != null && !p.toCity().isBlank()
                && !p.fromCity().trim().equals(p.toCity().trim()))
            .distinct()
            .toList();
        if (valid.isEmpty()) {
            return List.of();
        }

        Map<String, IntercityTransport> resolved = new LinkedHashMap<>();
        List<CityPair> pending = new ArrayList<>();
        for (CityPair pair : valid) {
            IntercityTransport cached = getCached(pair.key());
            if (cached != null) {
                resolved.put(pair.key(), cached);
            } else {
                pending.add(pair);
            }
        }

        if (!pending.isEmpty() && aiTextService != null && aiTextService.isWebSearchEnabled()) {
            Map<String, IntercityTransport> webResults = fetchViaWebSearch(pending);
            webResults.forEach((k, v) -> {
                resolved.put(k, v);
                putCached(k, v);
            });
        }

        List<IntercityTransport> ordered = new ArrayList<>(valid.size());
        for (CityPair pair : valid) {
            IntercityTransport item = resolved.get(pair.key());
            if (item == null) {
                item = estimateByDistance(pair.fromCity(), pair.toCity());
                putCached(pair.key(), item);
            }
            ordered.add(item);
        }
        return List.copyOf(ordered);
    }

    private Map<String, IntercityTransport> fetchViaWebSearch(List<CityPair> pairs) {
        Map<String, IntercityTransport> map = new LinkedHashMap<>();
        String lines = pairs.stream()
            .map(p -> "- " + p.fromCity() + " -> " + p.toCity())
            .reduce((a, b) -> a + "\n" + b)
            .orElse("");
        Optional<String> rawOpt = aiTextService.generateWithWebSearchFast(
            SYSTEM_PROMPT,
            "请查询以下跨城线路的高铁与航班参考：\n" + lines,
            0.1,
            WEB_TIMEOUT
        );
        if (rawOpt.isEmpty()) {
            return map;
        }
        try {
            JsonNode array = LiveTravelFactService.extractJsonArray(rawOpt.get());
            if (array == null || !array.isArray()) {
                return map;
            }
            for (JsonNode item : array) {
                String from = item.path("from_city").asText("").trim();
                String to = item.path("to_city").asText("").trim();
                CityPair matched = pairs.stream()
                    .filter(p -> (p.fromCity().equals(from) || p.fromCity().contains(from) || from.contains(p.fromCity()))
                        && (p.toCity().equals(to) || p.toCity().contains(to) || to.contains(p.toCity())))
                    .findFirst()
                    .orElse(null);
                if (matched == null) {
                    continue;
                }
                String mode = item.path("mode").asText("高铁").trim();
                int duration = Math.max(20, item.path("duration_minutes").asInt(120));
                int cost = Math.max(20, item.path("estimated_cost").asInt(180));
                String trainTip = item.path("train_tip").asText("").trim();
                String flightTip = item.path("flight_tip").asText("").trim();
                String summary = String.format("%s → %s：推荐%s，约 %s，参考票价 ¥%d",
                    matched.fromCity(), matched.toCity(), mode, formatDuration(duration), cost);
                map.put(matched.key(), new IntercityTransport(
                    matched.fromCity(), matched.toCity(), mode, duration, cost, summary,
                    "web_live", trainTip, flightTip
                ));
            }
            log.info("[Intercity] 跨城交通联网核验完成 requested={} matched={}", pairs.size(), map.size());
        } catch (Exception ex) {
            log.warn("[Intercity] 跨城交通联网解析失败 reason={}", ex.getMessage());
        }
        return map;
    }

    private IntercityTransport estimateByDistance(String fromCity, String toCity) {
        double km = 400.0;
        if (amapMapContextService != null) {
            try {
                MapPoint p1 = amapMapContextService.geocode(fromCity).point();
                MapPoint p2 = amapMapContextService.geocode(toCity).point();
                if (p1 != null && p1.available() && p2 != null && p2.available()) {
                    km = haversineKm(p1.latitude(), p1.longitude(), p2.latitude(), p2.longitude());
                }
            } catch (Exception ignored) {
                // fallback 400km
            }
        }
        double railKm = km * 1.18;
        boolean preferFlight = km >= 1000.0;
        int trainMins = Math.max(30, (int) Math.round(railKm / 240.0 * 60.0));
        int trainCost = Math.max(40, (int) (Math.round((railKm * 0.46) / 10.0) * 10));
        int flightMins = Math.max(70, (int) Math.round(km / 700.0 * 60.0));
        int flightCost = Math.max(380, (int) (Math.round((km * 0.62 + 120) / 10.0) * 10));

        String mode = preferFlight ? "飞机" : "高铁";
        int chosenDuration = preferFlight ? flightMins : trainMins;
        int chosenCost = preferFlight ? flightCost : trainCost;
        String trainTip = String.format("高铁预计约 %s，二等座参考 ¥%d", formatDuration(trainMins), trainCost);
        String flightTip = km < 450
            ? "短途建议首选高铁"
            : String.format("直飞航程约 %s，经济舱参考 ¥%d", formatDuration(flightMins), flightCost);
        String summary = String.format("%s → %s（约 %.0fkm）：推荐%s，约 %s，参考 ¥%d",
            fromCity, toCity, km, mode, formatDuration(chosenDuration), chosenCost);
        return new IntercityTransport(
            fromCity, toCity, mode, chosenDuration, chosenCost, summary, "estimated", trainTip, flightTip
        );
    }

    static String formatDuration(int minutes) {
        int h = minutes / 60;
        int m = minutes % 60;
        if (h <= 0) return m + "分钟";
        if (m == 0) return h + "小时";
        return h + "小时" + m + "分";
    }

    private double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private IntercityTransport getCached(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() > entry.expiresAt) {
            cache.remove(key, entry);
            return null;
        }
        return entry.value;
    }

    private void putCached(String key, IntercityTransport val) {
        if (cache.size() >= 500) {
            cache.clear();
        }
        cache.put(key, new CacheEntry(val, System.currentTimeMillis() + CACHE_TTL_MS));
    }
}
