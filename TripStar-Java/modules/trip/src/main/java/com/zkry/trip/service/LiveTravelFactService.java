package com.zkry.trip.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.zkry.ai.service.AiTextService;
import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoi;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.service.PoiService;
import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 实时票价、票务形态、预约规则与闭馆日采集服务。
 *
 * <p>景点门票彻底脱离本地 MySQL 旧库与静态价格表，统一走「按出行月份的 Redis 缓存 →
 * 千问联网搜索（DashScope enable_search=true）实时核价 → 严格免费公共场所识别 →
 * 未知标记 unknown（票价以官方为准）」链路，绝不伪造估算价。
 */
@Service
public class LiveTravelFactService {

    private static final Logger log = LoggerFactory.getLogger(LiveTravelFactService.class);
    private static final Duration VERIFIED_TTL = Duration.ofDays(5);
    private static final Duration UNKNOWN_TTL = Duration.ofHours(6);
    private static final Duration TRANSIENT_MISS_TTL = Duration.ofMinutes(10);
    private static final Duration WEB_SEARCH_TIMEOUT = Duration.ofSeconds(20);
    private static final int BATCH_SIZE = 5;
    private static final String REDIS_TICKET_PREFIX = "tripstar:ticket:v2:";
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private static final Set<String> VALID_PRICE_TYPES = Set.of(
        "free", "free_reservation", "fixed", "seasonal", "partial_free", "unknown"
    );

    private static final List<String> CLEARLY_FREE_PUBLIC_KEYWORDS = List.of(
        "步行街", "步行街区", "古街", "老街", "街区", "历史文化", "文化街", "风情街",
        "历史街", "特色街", "胡同", "骑楼", "古巷", "水街", "牌坊街", "文创园", "艺术区",
        "画廊", "油画村", "艺术村", "文化馆", "纪念广场", "市民公园", "滨江公园", "湿地公园", "遗址公园",
        "广场", "大桥", "码头", "江滩", "海滨", "海滩", "滨海", "栈道",
        "外滩", "西湖", "南锣鼓巷", "宽窄巷子", "锦里", "夫子庙",
        "沙坡尾", "曾厝垵", "回民街", "不夜城", "中山路", "五柳巷", "小河直街", "大运河",
        "河坊街", "鼓楼"
    );

    private static final String SPOT_SYSTEM_PROMPT = """
        你是中国旅游实时票务核验助手，已开启联网搜索。
        请严格根据用户输入中给定的「出行月份」，联网核实每个景点该月份最新的官方成人基础门票价格（单位：人民币元，整数），以及票务形态、淡旺季/联票细则、官方预约/购票渠道、是否需提前实名预约、固定闭馆日和常规开放时间。
        price_type 只能取以下 6 个枚举值之一：
        - "free": 免费开放且通常无需预约（如西湖、外滩、开放历史街区）
        - "free_reservation": 免费开放但需实名预约（如国家博物馆、陕西历史博物馆）
        - "fixed": 固定成人票价（如兵马俑 ¥120）
        - "seasonal": 分淡旺季票价，ticket_price 填输入出行月份对应当季成人基础票价，price_note 写明淡旺季区间
        - "partial_free": 大门票免费但园中园/登塔/索道另收费（ticket_price 填 0，price_note 简述另收费项目）
        - "unknown": 无法核实可靠官方门票价格
        严格要求：
        1. 若某景点完全查不到可靠官方票价，ticket_price 必须填 null 且 price_type 填 "unknown"，严禁猜测或编造数字；
        2. price_note 不超过 28 字（无补充可填 ""）；official_channel 不超过 24 字（如“故宫博物院微信小程序”）；
        3. reservation_tip 不超过 18 字；closed_days 如“周一闭馆”（无闭馆填 ""）；open_hours 如“08:30-17:00”。
        只输出严格 JSON 数组，不要 markdown 代码块，不要任何解释文字：
        [
          {
            "name": "与输入完全一致的景点名称",
            "price_type": "seasonal",
            "ticket_price": 40,
            "price_note": "11-3月淡季¥40，旺季¥60",
            "official_channel": "故宫博物院微信小程序",
            "reservation_required": true,
            "reservation_tip": "提前7天20点放票预约",
            "closed_days": "周一闭馆",
            "open_hours": "08:30-16:30"
          }
        ]
        """;

    private static final String HOTEL_SYSTEM_PROMPT = """
        你是中国酒店参考房价核验助手，已开启联网搜索。
        请核实给定城市各酒店当前的常规大床房/标准间每晚参考房价（人民币元，整数）。
        只输出严格 JSON 数组，不要 markdown 代码块，不要任何解释文字：
        [{"name": "与输入完全一致的酒店名称", "nightly_price": 420}]
        查不到时 nightly_price 填 null。
        """;

    public record SpotFact(
        Integer ticketPrice,
        String priceSource,
        String priceType,
        String priceNote,
        String officialChannel,
        String verifiedAt,
        Boolean reservationRequired,
        String reservationTip,
        String closedDays,
        String openHours
    ) {
        /** 兼容旧 6 参数构造。 */
        public SpotFact(
            Integer ticketPrice,
            String priceSource,
            Boolean reservationRequired,
            String reservationTip,
            String closedDays,
            String openHours
        ) {
            this(
                ticketPrice,
                priceSource == null ? "" : priceSource,
                inferLegacyPriceType(ticketPrice, reservationRequired),
                "",
                "",
                "",
                reservationRequired,
                reservationTip == null ? "" : reservationTip,
                closedDays == null ? "" : closedDays,
                openHours == null ? "" : openHours
            );
        }

        public boolean hasPrice() {
            return ticketPrice != null && ticketPrice >= 0 && !"unknown".equals(priceType);
        }

        public boolean isUnknownPrice() {
            return !hasPrice();
        }

        public String safePriceType() {
            return priceType == null ? "" : priceType;
        }

        private static String inferLegacyPriceType(Integer price, Boolean reservationRequired) {
            if (price == null || price < 0) {
                return "unknown";
            }
            if (price == 0) {
                return Boolean.TRUE.equals(reservationRequired) ? "free_reservation" : "free";
            }
            return "fixed";
        }
    }

    public record HotelFact(
        Integer nightlyPrice,
        String priceSource
    ) {
        public boolean hasPrice() {
            return nightlyPrice != null && nightlyPrice >= 80;
        }
    }

    private record CacheEntry<T>(T value, long ttlMs) {
    }

    private static <T> Cache<String, CacheEntry<T>> buildDynamicTtlCache(int maxSize) {
        return Caffeine.newBuilder()
            .maximumSize(maxSize)
            .expireAfter(new Expiry<String, CacheEntry<T>>() {
                @Override
                public long expireAfterCreate(String key, CacheEntry<T> entry, long currentTime) {
                    return TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, entry.ttlMs()));
                }

                @Override
                public long expireAfterUpdate(String key, CacheEntry<T> entry, long currentTime, long currentDuration) {
                    return TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, entry.ttlMs()));
                }

                @Override
                public long expireAfterRead(String key, CacheEntry<T> entry, long currentTime, long currentDuration) {
                    return currentDuration;
                }
            })
            .recordStats()
            .build();
    }

    private final AiTextService aiTextService;
    private final PoiService poiService;
    private final RedisUtils redisUtils;
    private final TripstarMetrics tripstarMetrics;
    private final Cache<String, CacheEntry<SpotFact>> spotCache = buildDynamicTtlCache(4000);
    private final Cache<String, CacheEntry<HotelFact>> hotelCache = buildDynamicTtlCache(2000);
    private final ConcurrentHashMap<String, CompletableFuture<SpotFact>> inFlightSpots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<HotelFact>> inFlightHotels = new ConcurrentHashMap<>();

    public LiveTravelFactService(
        AiTextService aiTextService,
        PoiService poiService
    ) {
        this(aiTextService, poiService, null, (TripstarMetrics) null);
    }

    public LiveTravelFactService(
        AiTextService aiTextService,
        PoiService poiService,
        RedisUtils redisUtils
    ) {
        this(aiTextService, poiService, redisUtils, (TripstarMetrics) null);
    }

    @Autowired
    public LiveTravelFactService(
        @Autowired(required = false) AiTextService aiTextService,
        @Autowired(required = false) PoiService poiService,
        @Autowired(required = false) RedisUtils redisUtils,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider
    ) {
        this(
            aiTextService,
            poiService,
            redisUtils,
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable()
        );
    }

    public LiveTravelFactService(
        AiTextService aiTextService,
        PoiService poiService,
        RedisUtils redisUtils,
        TripstarMetrics tripstarMetrics
    ) {
        this.aiTextService = aiTextService;
        this.poiService = poiService;
        this.redisUtils = redisUtils;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.tripstarMetrics.registerCaffeineCache("live_spot_fact", this.spotCache);
        this.tripstarMetrics.registerCaffeineCache("live_hotel_fact", this.hotelCache);
    }

    public boolean isWebEnrichActive() {
        return aiTextService != null && aiTextService.isWebSearchEnabled();
    }

    /** 仅识别明确免费且开放的公共街区/广场/江滩等，不对收费率高的公园/博物馆猜 0 元或 60 元。 */
    public static boolean isClearlyFreePublicPlace(String name, String type) {
        String text = ((name == null ? "" : name) + " " + (type == null ? "" : type)).trim();
        if (text.isBlank()) {
            return false;
        }
        return CLEARLY_FREE_PUBLIC_KEYWORDS.stream().anyMatch(text::contains);
    }

    /**
     * 统一票价裁决入口：只认实时联网结果、高德实采参考价或明确免费公共场所，绝不伪造估算价。
     */
    public static SpotFact resolveAttractionPricing(String name, String type, SpotFact liveFact) {
        return resolveAttractionPricing(name, type, liveFact, null);
    }

    public static SpotFact resolveAttractionPricing(String name, String type, SpotFact liveFact, Double amapCost) {
        if (liveFact != null && liveFact.hasPrice()) {
            String normalizedType = normalizePriceType(
                liveFact.priceType(), liveFact.ticketPrice(), liveFact.reservationRequired());
            String source = liveFact.priceSource() == null || liveFact.priceSource().isBlank()
                ? "web_live" : liveFact.priceSource();
            return new SpotFact(
                liveFact.ticketPrice(),
                source,
                normalizedType,
                nullToEmpty(liveFact.priceNote()),
                nullToEmpty(liveFact.officialChannel()),
                nullToEmpty(liveFact.verifiedAt()),
                liveFact.reservationRequired(),
                nullToEmpty(liveFact.reservationTip()),
                nullToEmpty(liveFact.closedDays()),
                nullToEmpty(liveFact.openHours())
            );
        }
        if (amapCost != null && !amapCost.isNaN() && amapCost >= 0 && amapCost <= 1500) {
            int rounded = (int) Math.round(amapCost);
            boolean isFree = rounded == 0;
            return new SpotFact(
                rounded,
                "amap_cost",
                isFree ? "free" : "fixed",
                isFree ? "高德标注免费" : "高德参考票价",
                liveFact != null ? nullToEmpty(liveFact.officialChannel()) : "",
                liveFact != null ? nullToEmpty(liveFact.verifiedAt()) : "",
                liveFact != null ? liveFact.reservationRequired() : null,
                liveFact != null ? nullToEmpty(liveFact.reservationTip()) : "",
                liveFact != null ? nullToEmpty(liveFact.closedDays()) : "",
                liveFact != null ? nullToEmpty(liveFact.openHours()) : ""
            );
        }
        if (isClearlyFreePublicPlace(name, type)) {
            return new SpotFact(
                0,
                "free_rule",
                "free",
                "开放公共场所",
                liveFact != null ? nullToEmpty(liveFact.officialChannel()) : "",
                liveFact != null ? nullToEmpty(liveFact.verifiedAt()) : "",
                liveFact != null ? liveFact.reservationRequired() : null,
                liveFact != null ? nullToEmpty(liveFact.reservationTip()) : "",
                liveFact != null ? nullToEmpty(liveFact.closedDays()) : "",
                liveFact != null ? nullToEmpty(liveFact.openHours()) : ""
            );
        }
        return new SpotFact(
            null,
            "unknown",
            "unknown",
            "",
            liveFact != null ? nullToEmpty(liveFact.officialChannel()) : "",
            liveFact != null ? nullToEmpty(liveFact.verifiedAt()) : "",
            liveFact != null ? liveFact.reservationRequired() : null,
            liveFact != null ? nullToEmpty(liveFact.reservationTip()) : "",
            liveFact != null ? nullToEmpty(liveFact.closedDays()) : "",
            liveFact != null ? nullToEmpty(liveFact.openHours()) : ""
        );
    }

    /** 无阻塞查询已知票务事实（默认使用当前月份）。 */
    public Map<String, SpotFact> lookupKnownAttractions(String city, List<MapPoi> pois) {
        return lookupKnownAttractions(city, pois, LocalDate.now());
    }

    /**
     * 快速无阻塞查询（仅 L1 内存缓存 + L2 Redis 按月缓存，零联网延迟且彻底跳过本地 MySQL 旧票价）。
     */
    public Map<String, SpotFact> lookupKnownAttractions(String city, List<MapPoi> pois, LocalDate travelDate) {
        Map<String, SpotFact> result = new LinkedHashMap<>();
        if (city == null || city.isBlank() || pois == null || pois.isEmpty()) {
            return result;
        }
        String safeCity = city.trim();
        String monthKey = resolveMonthKey(travelDate);
        for (MapPoi poi : pois) {
            if (poi == null || poi.name() == null || poi.name().isBlank()) {
                continue;
            }
            String name = poi.name().trim();
            SpotFact cached = readSpotFromCaches(safeCity, monthKey, name);
            if (cached != null) {
                result.put(name, cached);
            }
        }
        return result;
    }

    /** 批量核验入选景点的实时门票、预约规则与闭馆日（默认使用当前月份）。 */
    public Map<String, SpotFact> enrichAttractions(String city, List<MapPoi> pois) {
        return enrichAttractions(city, pois, LocalDate.now());
    }

    /**
     * 按出行月份批量核验入选景点的实时官方门票、淡旺季说明、预约渠道与闭馆日：
     * L1 内存缓存 → L2 Redis 按月缓存 → L3 千问联网搜索分批并发核验。
     */
    public Map<String, SpotFact> enrichAttractions(String city, List<MapPoi> pois, LocalDate travelDate) {
        Map<String, SpotFact> result = new LinkedHashMap<>();
        if (city == null || city.isBlank() || pois == null || pois.isEmpty()) {
            return result;
        }
        String safeCity = city.trim();
        String monthKey = resolveMonthKey(travelDate);
        Map<String, MapPoi> pendingByName = new LinkedHashMap<>();

        for (MapPoi poi : pois) {
            if (poi == null || poi.name() == null || poi.name().isBlank()) {
                continue;
            }
            String name = poi.name().trim();
            if (result.containsKey(name) || pendingByName.containsKey(name)) {
                continue;
            }
            SpotFact cached = readSpotFromCaches(safeCity, monthKey, name);
            if (cached != null) {
                result.put(name, cached);
                continue;
            }
            pendingByName.put(name, poi);
        }

        if (!pendingByName.isEmpty() && isWebEnrichActive()) {
            // 按景点粒度执行 Singleflight：已由其他线程发起联网核价的景点直接复用其结果，避免热点过期瞬间重复调用 LLM。
            Map<String, MapPoi> ownedToFetch = new LinkedHashMap<>();
            Map<String, CompletableFuture<SpotFact>> ownedFutures = new LinkedHashMap<>();
            Map<String, CompletableFuture<SpotFact>> awaitingFutures = new LinkedHashMap<>();

            for (Map.Entry<String, MapPoi> entry : pendingByName.entrySet()) {
                String name = entry.getKey();
                String memKey = spotMemoryKey(safeCity, monthKey, name);
                CompletableFuture<SpotFact> created = new CompletableFuture<>();
                CompletableFuture<SpotFact> existing = inFlightSpots.putIfAbsent(memKey, created);
                if (existing != null) {
                    awaitingFutures.put(name, existing);
                } else {
                    ownedToFetch.put(name, entry.getValue());
                    ownedFutures.put(name, created);
                }
            }

            if (!ownedToFetch.isEmpty()) {
                try {
                    List<MapPoi> pendingList = new ArrayList<>(ownedToFetch.values());
                    Map<String, SpotFact> fetched = fetchSpotsInBatches(safeCity, monthKey, pendingList);
                    fetched.forEach((name, fact) -> {
                        result.put(name, fact);
                        writeSpotToCaches(safeCity, monthKey, name, fact);
                        CompletableFuture<SpotFact> f = ownedFutures.get(name);
                        if (f != null) {
                            f.complete(fact);
                        }
                    });
                    for (String requestedName : ownedToFetch.keySet()) {
                        if (!fetched.containsKey(requestedName)) {
                            SpotFact miss = new SpotFact(
                                null, "unknown", "unknown", "", "", LocalDate.now().toString(), null, "", "", "");
                            result.put(requestedName, miss);
                            // 未返回或超时导致的遗漏仅短时缓存在内存 10 分钟，不污染 6 小时 Redis 缓存
                            putCached(spotCache, spotMemoryKey(safeCity, monthKey, requestedName), miss, TRANSIENT_MISS_TTL.toMillis());
                            CompletableFuture<SpotFact> f = ownedFutures.get(requestedName);
                            if (f != null) {
                                f.complete(miss);
                            }
                        }
                    }
                } catch (Throwable ex) {
                    ownedFutures.values().forEach(f -> f.complete(null));
                    log.warn("[LiveFact] 批量联网核价异常 city={} reason={}", safeCity, ex.getMessage());
                } finally {
                    ownedFutures.forEach((name, f) -> {
                        if (!f.isDone()) {
                            f.complete(null);
                        }
                        inFlightSpots.remove(spotMemoryKey(safeCity, monthKey, name), f);
                    });
                }
            }

            awaitingFutures.forEach((name, future) -> {
                try {
                    SpotFact shared = future.get(WEB_SEARCH_TIMEOUT.toMillis() + 2000L, TimeUnit.MILLISECONDS);
                    if (shared != null) {
                        result.put(name, shared);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (Exception ex) {
                    log.debug("[LiveFact] 等待合并核价结果超时/跳过 city={} name={} reason={}", safeCity, name, ex.getMessage());
                }
            });
        }
        return result;
    }

    /** 单景点实时核价与预约查询（默认使用当前月份）。 */
    public Optional<SpotFact> enrichSingleSpot(String city, String spotName) {
        return enrichSingleSpot(city, spotName, LocalDate.now());
    }

    /** 单景点按出行月份实时核价与预约查询（供加/换景点与 ReAct 工具调用）。 */
    public Optional<SpotFact> enrichSingleSpot(String city, String spotName, LocalDate travelDate) {
        if (city == null || city.isBlank() || spotName == null || spotName.isBlank()) {
            return Optional.empty();
        }
        String safeName = spotName.trim();
        MapPoi probe = new MapPoi(safeName, "", null, "", "", "", "");
        Map<String, SpotFact> map = enrichAttractions(city.trim(), List.of(probe), travelDate);
        return Optional.ofNullable(map.get(safeName));
    }

    /**
     * 批量核验缺少高德真实房价的入选酒店参考每晚房价。
     */
    public Map<String, HotelFact> enrichHotels(String city, List<MapPoi> hotels) {
        Map<String, HotelFact> result = new LinkedHashMap<>();
        if (city == null || city.isBlank() || hotels == null || hotels.isEmpty()) {
            return result;
        }
        String safeCity = city.trim();
        List<MapPoi> pendingWeb = new ArrayList<>();

        for (MapPoi hotel : hotels) {
            if (hotel == null || hotel.name() == null || hotel.name().isBlank()) {
                continue;
            }
            String name = hotel.name().trim();
            Optional<HotelFact> local = lookupLocalHotel(safeCity, name);
            if (local.isPresent()) {
                result.put(name, local.get());
                continue;
            }
            if (hotel.hasRealCost() && hotel.cost() >= 80) {
                result.put(name, new HotelFact(hotel.safeCostInt(350), "amap"));
                continue;
            }
            HotelFact cached = getCached(hotelCache, hotelCacheKey(safeCity, name));
            if (cached != null) {
                result.put(name, cached);
                continue;
            }
            pendingWeb.add(hotel);
        }

        if (!pendingWeb.isEmpty() && isWebEnrichActive()) {
            List<MapPoi> ownedToFetch = new ArrayList<>();
            Map<String, CompletableFuture<HotelFact>> ownedFutures = new LinkedHashMap<>();
            Map<String, CompletableFuture<HotelFact>> awaitingFutures = new LinkedHashMap<>();
            for (MapPoi hotel : pendingWeb) {
                String name = hotel.name().trim();
                String key = hotelCacheKey(safeCity, name);
                CompletableFuture<HotelFact> created = new CompletableFuture<>();
                CompletableFuture<HotelFact> existing = inFlightHotels.putIfAbsent(key, created);
                if (existing != null) {
                    awaitingFutures.put(name, existing);
                } else {
                    ownedToFetch.add(hotel);
                    ownedFutures.put(name, created);
                }
            }
            if (!ownedToFetch.isEmpty()) {
                try {
                    // 按 4 家酒店分批联网核价，避免超出单次 limit(4) 后其余酒店 Future 永远落空。
                    for (int offset = 0; offset < ownedToFetch.size(); offset += 4) {
                        List<MapPoi> batch = ownedToFetch.subList(offset, Math.min(offset + 4, ownedToFetch.size()));
                        Map<String, HotelFact> fetched = fetchHotelsViaWebSearch(safeCity, batch);
                        fetched.forEach((name, fact) -> {
                            result.put(name, fact);
                            putCached(hotelCache, hotelCacheKey(safeCity, name), fact, VERIFIED_TTL.toMillis());
                            CompletableFuture<HotelFact> f = ownedFutures.get(name);
                            if (f != null) {
                                f.complete(fact);
                            }
                        });
                    }
                } finally {
                    ownedFutures.forEach((name, f) -> {
                        if (!f.isDone()) {
                            f.complete(null);
                        }
                        inFlightHotels.remove(hotelCacheKey(safeCity, name), f);
                    });
                }
            }
            awaitingFutures.forEach((name, future) -> {
                try {
                    HotelFact shared = future.get(16_000L, TimeUnit.MILLISECONDS);
                    if (shared != null) {
                        result.put(name, shared);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (Exception ex) {
                    log.debug("[LiveFact] 等待合并酒店核价结果跳过 city={} hotel={} reason={}", safeCity, name, ex.getMessage());
                }
            });
        }
        return result;
    }

    private Optional<HotelFact> lookupLocalHotel(String city, String name) {
        if (poiService == null) {
            return Optional.empty();
        }
        try {
            Optional<PoiDetailVO> localOpt = poiService.findByCityAndName(city, name);
            if (localOpt.isEmpty()) {
                return Optional.empty();
            }
            PoiDetailVO detail = localOpt.get();
            Integer skuPrice = detail.getSkus() == null ? null : detail.getSkus().stream()
                .filter(s -> s != null && (s.getStatus() == null || s.getStatus() == 1) && s.getPrice() != null)
                .map(s -> s.getPrice().intValue())
                .min(Integer::compareTo)
                .orElse(null);
            Integer price = skuPrice != null
                ? skuPrice
                : (detail.getRefPrice() != null && detail.getRefPrice().intValue() >= 80
                    ? detail.getRefPrice().intValue() : null);
            return price == null ? Optional.empty() : Optional.of(new HotelFact(price, "local_db"));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private Map<String, SpotFact> fetchSpotsInBatches(String city, String monthKey, List<MapPoi> pois) {
        if (pois.size() <= BATCH_SIZE) {
            return fetchSpotsViaWebSearch(city, monthKey, pois);
        }
        List<List<MapPoi>> partitions = new ArrayList<>();
        for (int i = 0; i < pois.size(); i += BATCH_SIZE) {
            partitions.add(pois.subList(i, Math.min(pois.size(), i + BATCH_SIZE)));
        }
        Map<String, SpotFact> combined = new LinkedHashMap<>();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("live-spot-batches")) {
            List<ParallelTaskRunner.TaskHandle<Map<String, SpotFact>>> handles = new ArrayList<>(partitions.size());
            for (int i = 0; i < partitions.size(); i++) {
                List<MapPoi> batch = partitions.get(i);
                handles.add(runner.submit(
                    "spot-batch-" + i,
                    WEB_SEARCH_TIMEOUT,
                    () -> fetchSpotsViaWebSearch(city, monthKey, batch),
                    Map.of()
                ));
            }
            for (var handle : handles) {
                Map<String, SpotFact> part = handle.await();
                if (part != null && !part.isEmpty()) {
                    combined.putAll(part);
                }
            }
        } catch (Exception ex) {
            log.warn("[LiveFact] 分批联网核价异常 city={} reason={}", city, ex.getMessage());
        }
        return combined;
    }

    private Map<String, SpotFact> fetchSpotsViaWebSearch(String city, String monthKey, List<MapPoi> pois) {
        long startedAt = System.currentTimeMillis();
        String outcome = "error";
        Map<String, SpotFact> parsed = new LinkedHashMap<>();
        try {
            List<String> names = pois.stream().map(MapPoi::name).distinct().limit(BATCH_SIZE).toList();
            List<String> queryNames = names.stream().map(LiveTravelFactService::normalizeSpotName).toList();
            String monthCn = formatMonthCn(monthKey);
            String userPrompt = "城市：" + city + "\n出行月份：" + monthCn + "\n需要核验的景点列表：\n- " + String.join("\n- ", queryNames);
            Optional<String> rawOpt = aiTextService.generateWithWebSearchFast(SPOT_SYSTEM_PROMPT, userPrompt, 0.1, WEB_SEARCH_TIMEOUT);
            if (rawOpt.isEmpty()) {
                outcome = "fallback";
                return parsed;
            }
            String today = LocalDate.now().toString();
            JsonNode array = extractJsonArray(rawOpt.get());
            if (array == null || !array.isArray()) {
                outcome = "fallback";
                return parsed;
            }
            for (JsonNode item : array) {
                String returnedName = item.path("name").asText("").trim();
                String matchedName = matchName(returnedName, names);
                if (matchedName == null) {
                    continue;
                }
                Integer price = parsePrice(item.path("ticket_price"), 0, 1200);
                Boolean reserveReq = item.has("reservation_required") && !item.path("reservation_required").isNull()
                    ? item.path("reservation_required").asBoolean()
                    : null;
                String rawType = item.path("price_type").asText("").trim().toLowerCase(Locale.ROOT);
                String priceType = normalizePriceType(rawType, price, reserveReq);
                if ("unknown".equals(priceType)) {
                    price = null;
                } else if (("free".equals(priceType) || "free_reservation".equals(priceType) || "partial_free".equals(priceType))
                    && price == null) {
                    price = 0;
                } else if (("fixed".equals(priceType) || "seasonal".equals(priceType)) && price == null) {
                    priceType = "unknown";
                }
                if ("free_reservation".equals(priceType)) {
                    reserveReq = Boolean.TRUE;
                }
                String priceNote = cleanShort(item.path("price_note").asText(""), 28);
                String officialChannel = cleanShort(item.path("official_channel").asText(""), 24);
                String reserveTip = cleanShort(item.path("reservation_tip").asText(""), 24);
                String closedDays = cleanShort(item.path("closed_days").asText(""), 16);
                String openHours = cleanShort(item.path("open_hours").asText(""), 32);
                boolean hasKnownPrice = price != null && !"unknown".equals(priceType);
                parsed.put(matchedName, new SpotFact(
                    price,
                    hasKnownPrice ? "web_live" : "unknown",
                    priceType,
                    priceNote,
                    officialChannel,
                    today,
                    reserveReq,
                    reserveTip,
                    closedDays,
                    openHours
                ));
            }
            outcome = parsed.isEmpty() ? "fallback" : "ok";
            log.info("[LiveFact] 景点联网核价完成 city={} month={} requested={} matched={}",
                city, monthKey, names.size(), parsed.size());
        } catch (Exception ex) {
            log.warn("[LiveFact] 景点联网核价解析失败 city={} month={} reason={}", city, monthKey, ex.getMessage());
        } finally {
            tripstarMetrics.recordToolCall("live_ticket", outcome, System.currentTimeMillis() - startedAt);
        }
        return parsed;
    }

    private Map<String, HotelFact> fetchHotelsViaWebSearch(String city, List<MapPoi> hotels) {
        long startedAt = System.currentTimeMillis();
        String outcome = "error";
        Map<String, HotelFact> parsed = new LinkedHashMap<>();
        try {
            List<String> names = hotels.stream().map(MapPoi::name).distinct().limit(4).toList();
            String userPrompt = "城市：" + city + "\n需要核验常规每晚参考房价的酒店：\n- " + String.join("\n- ", names);
            Optional<String> rawOpt = aiTextService.generateWithWebSearchFast(HOTEL_SYSTEM_PROMPT, userPrompt, 0.1, Duration.ofSeconds(14));
            if (rawOpt.isEmpty()) {
                outcome = "fallback";
                return parsed;
            }
            JsonNode array = extractJsonArray(rawOpt.get());
            if (array == null || !array.isArray()) {
                outcome = "fallback";
                return parsed;
            }
            for (JsonNode item : array) {
                String returnedName = item.path("name").asText("").trim();
                String matchedName = matchName(returnedName, names);
                if (matchedName == null) {
                    continue;
                }
                Integer price = parsePrice(item.path("nightly_price"), 80, 5000);
                if (price != null) {
                    parsed.put(matchedName, new HotelFact(price, "web_live"));
                }
            }
            outcome = parsed.isEmpty() ? "fallback" : "ok";
            log.info("[LiveFact] 酒店联网核价完成 city={} requested={} matched={}", city, names.size(), parsed.size());
        } catch (Exception ex) {
            log.warn("[LiveFact] 酒店联网核价解析失败 city={} reason={}", city, ex.getMessage());
        } finally {
            tripstarMetrics.recordToolCall("live_hotel", outcome, System.currentTimeMillis() - startedAt);
        }
        return parsed;
    }

    private SpotFact readSpotFromCaches(String city, String monthKey, String name) {
        String memKey = spotMemoryKey(city, monthKey, name);
        SpotFact mem = getCached(spotCache, memKey);
        if (mem != null) {
            return mem;
        }
        if (redisUtils == null) {
            tripstarMetrics.recordL2CacheRequest("live_ticket", "bypass");
            return null;
        }
        try {
            String raw = redisUtils.getString(spotRedisKey(city, monthKey, name));
            if (raw != null && !raw.isBlank()) {
                SpotFact restored = JsonUtils.parseObject(raw, SpotFact.class);
                if (restored != null) {
                    tripstarMetrics.recordL2CacheRequest("live_ticket", "hit");
                    long memTtl = restored.hasPrice() ? VERIFIED_TTL.toMillis() : UNKNOWN_TTL.toMillis();
                    putCached(spotCache, memKey, restored, memTtl);
                    return restored;
                }
            }
            tripstarMetrics.recordL2CacheRequest("live_ticket", "miss");
        } catch (Exception ex) {
            tripstarMetrics.recordL2CacheRequest("live_ticket", "bypass");
            log.debug("[LiveFact] Redis 读取票价缓存跳过 city={} name={} reason={}", city, name, ex.getMessage());
        }
        return null;
    }

    private void writeSpotToCaches(String city, String monthKey, String name, SpotFact fact) {
        if (fact == null) {
            return;
        }
        Duration ttl = fact.hasPrice() ? VERIFIED_TTL : UNKNOWN_TTL;
        putCached(spotCache, spotMemoryKey(city, monthKey, name), fact, ttl.toMillis());
        if (redisUtils == null) {
            return;
        }
        try {
            String json = JsonUtils.toJsonString(fact);
            if (json != null && !json.isBlank()) {
                redisUtils.setString(spotRedisKey(city, monthKey, name), json, RedisUtils.jitter(ttl, 0.10));
            }
        } catch (Exception ex) {
            log.debug("[LiveFact] Redis 写入票价缓存跳过 city={} name={} reason={}", city, name, ex.getMessage());
        }
    }

    static JsonNode extractJsonArray(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return JsonUtils.getObjectMapper().readTree(text.substring(start, end + 1));
        } catch (Exception ex) {
            return null;
        }
    }

    static String resolveMonthKey(LocalDate travelDate) {
        LocalDate safeDate = travelDate != null ? travelDate : LocalDate.now();
        return YearMonth.from(safeDate).format(MONTH_FMT);
    }

    static String spotRedisKey(String city, String monthKey, String name) {
        return REDIS_TICKET_PREFIX + city.trim() + ":" + monthKey + ":" + name.trim();
    }

    private static String normalizePriceType(String rawType, Integer price, Boolean reserveReq) {
        if (rawType != null && VALID_PRICE_TYPES.contains(rawType)) {
            if ("unknown".equals(rawType)) {
                return "unknown";
            }
            if (("free".equals(rawType) || "free_reservation".equals(rawType)) && price != null && price > 0) {
                return "fixed";
            }
            return rawType;
        }
        if (price == null || price < 0) {
            return "unknown";
        }
        if (price == 0) {
            return Boolean.TRUE.equals(reserveReq) ? "free_reservation" : "free";
        }
        return "fixed";
    }

    private static String formatMonthCn(String monthKey) {
        String[] parts = monthKey.split("-");
        if (parts.length == 2) {
            return parts[0] + "年" + parts[1] + "月";
        }
        return monthKey;
    }

    static String normalizeSpotName(String name) {
        if (name == null) {
            return "";
        }
        return name
            .replaceAll("[（(].*?[)）]", "")
            .replaceAll("-[一二三四五六七八九十0-9]+号?展厅$", "")
            .trim();
    }

    private String matchName(String candidate, List<String> targets) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        String normCand = normalizeSpotName(candidate);
        for (String t : targets) {
            if (t.equals(candidate) || (!normCand.isBlank() && normalizeSpotName(t).equals(normCand))) {
                return t;
            }
        }
        for (String t : targets) {
            String normTarget = normalizeSpotName(t);
            if (t.contains(candidate) || candidate.contains(t)
                || (!normCand.isBlank() && !normTarget.isBlank()
                    && (normTarget.contains(normCand) || normCand.contains(normTarget)))) {
                return t;
            }
        }
        return null;
    }

    private Integer parsePrice(JsonNode node, int min, int max) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        int val;
        if (node.isNumber()) {
            val = (int) Math.round(node.asDouble());
        } else {
            String digits = node.asText("").replaceAll("[^0-9.]", "");
            if (digits.isBlank()) {
                return null;
            }
            try {
                val = (int) Math.round(Double.parseDouble(digits));
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return (val >= min && val <= max) ? val : null;
    }

    private String cleanShort(String text, int maxLen) {
        if (text == null) return "";
        String cleaned = text.trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen);
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    private String spotMemoryKey(String city, String monthKey, String name) {
        return city + "|" + monthKey + "|" + name;
    }

    private String hotelCacheKey(String city, String name) {
        return city + "|" + name;
    }

    private <T> T getCached(Cache<String, CacheEntry<T>> cache, String key) {
        CacheEntry<T> entry = cache.getIfPresent(key);
        return entry == null ? null : entry.value();
    }

    private <T> void putCached(Cache<String, CacheEntry<T>> cache, String key, T value, long ttlMs) {
        cache.put(key, new CacheEntry<>(value, ttlMs));
    }
}
