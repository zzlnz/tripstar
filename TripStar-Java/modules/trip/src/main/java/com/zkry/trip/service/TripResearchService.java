package com.zkry.trip.service;

import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.core.constant.TravelDataSource;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.map.service.WeatherAggregationService;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.TripRequest;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 确定性并发旅行资料研究服务。
 *
 * <p>高德地理编码、景点 POI、天气、酒店、餐饮全部由 Java 虚拟线程并发直调
 * {@link AmapMapContextService} 并融合本地 POI 库，零 LLM 消耗、毫秒~秒级完成且 100% 可控。
 */
@Service
public class TripResearchService {

    private static final Logger log = LoggerFactory.getLogger(TripResearchService.class);
    private static final String AMAP_SCENIC_TYPE = "110000";
    private static final String AMAP_HOTEL_TYPE = "100000";
    private static final String AMAP_HOTEL_LUXURY_TYPE = "100102|100103";
    private static final String AMAP_HOTEL_COMFORT_TYPE = "100103|100104|100105";
    private static final String AMAP_HOTEL_BUDGET_TYPE = "100105";
    private static final String AMAP_RESTAURANT_TYPE = "050000";
    private static final List<String> HOTEL_BLACKLIST_KEYWORDS = List.of(
        "青旅", "青年旅舍", "青年公寓", "舍友", "床位", "合租", "日租房", "洗浴", "足浴", "网咖", "棋牌", "钟点"
    );
    private static final Duration CITY_RESEARCH_TIMEOUT = Duration.ofSeconds(18);
    private static final Duration GEOCODE_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration AMAP_POI_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration SUB_QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration WEATHER_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration LOCAL_DB_TIMEOUT = Duration.ofSeconds(2);

    private final AmapMapContextService amapMapContextService;
    private final ExecutorService asyncWriteBackExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired(required = false)
    private PoiService localPoiService;

    @Autowired(required = false)
    private WeatherAggregationService weatherAggregationService;

    @Autowired(required = false)
    private PoiKnowledgeDiscoveryService knowledgeDiscoveryService;

    public TripResearchService(AmapMapContextService amapMapContextService) {
        this.amapMapContextService = amapMapContextService;
    }

    public ResearchContext research(String taskId, TripRequest request) {
        return research(taskId, request, List.of());
    }

    public ResearchContext research(String taskId, TripRequest request, List<String> mustSee) {
        long startedAt = System.currentTimeMillis();
        List<CityStay> cities = request.normalizedCities();
        if (cities.isEmpty()) {
            throw new BizException("请至少填写一个目的地城市。");
        }
        List<String> safeMustSee = mustSee == null ? List.of() : mustSee.stream()
            .filter(item -> item != null && !item.isBlank())
            .map(String::trim)
            .distinct()
            .limit(12)
            .toList();

        amapMapContextService.validateReady();
        log.info("[Research] 开始并发资料采集 taskId={} cities={} budget={} preferences={} mustSee={}",
            taskId,
            cities.stream().map(c -> c.city() + ":" + c.safeDays()).toList(),
            request.budgetLabel(),
            request.safePreferences(),
            safeMustSee);

        try (ParallelTaskRunner cityRunner = ParallelTaskRunner.open("research-" + taskId)) {
            List<ParallelTaskRunner.TaskHandle<MapCityContext>> cityHandles = cities.stream()
                .map(cityStay -> cityRunner.submit(
                    "city:" + cityStay.city(),
                    CITY_RESEARCH_TIMEOUT,
                    () -> collectCityFromAmap(cityStay.city(), cityStay.safeDays(), request, safeMustSee),
                    new MapCityContext(cityStay.city(), null, List.of(), List.of(), List.of(), List.of())
                ))
                .toList();

            List<MapCityContext> mapCities = cityHandles.stream()
                .map(ParallelTaskRunner.TaskHandle::await)
                .toList();

            boolean mapReady = !mapCities.isEmpty() && mapCities.stream().anyMatch(MapCityContext::hasAnyData);
            if (!mapReady) {
                throw new BizException("高德地图未返回有效城市 POI 数据，请检查目的地名称和高德 Key。");
            }

            MapPlanningContext mapContext = new MapPlanningContext(
                mapCities,
                true,
                TravelDataSource.AMAP,
                "已通过高德并发采集景点、天气、酒店和餐饮数据。"
            );

            String summary = buildSummary(mapCities, System.currentTimeMillis() - startedAt);
            log.info("[Research] 并发资料采集完成 taskId={} mapCities={} elapsedMs={} timing=[{}] summary={}",
                taskId, mapCities.size(), System.currentTimeMillis() - startedAt, cityRunner.summary(), summary);

            return new ResearchContext(mapContext, summary);
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "资料采集失败：" + ex.getMessage(), ex);
        }
    }

    @PreDestroy
    public void shutdown() {
        asyncWriteBackExecutor.shutdownNow();
    }

    private MapCityContext collectCityFromAmap(
        String city,
        int stayDays,
        TripRequest request,
        List<String> mustSee
    ) {
        int safeDays = Math.max(1, stayDays);
        int attractionCap = Math.min(48, Math.max(30, safeDays * 8));
        int restaurantCap = Math.min(32, Math.max(20, safeDays * 6));
        int hotelCap = Math.min(18, Math.max(14, safeDays * 3));
        List<String> vibes = request.safeConstraints().safeVibePreferences();

        // 地理编码与 3 路本地库读取并发，避免串行等待地理编码后再串行查库
        AmapMapContextService.GeocodeResult geocode;
        List<MapPoi> localAttractions;
        List<MapPoi> localHotels;
        List<MapPoi> localRestaurants;
        try (ParallelTaskRunner initRunner = ParallelTaskRunner.open("research-init-" + city)) {
            var geoHandle = initRunner.submit("geocode", GEOCODE_TIMEOUT, () -> {
                try {
                    return amapMapContextService.geocode(city);
                } catch (Exception ex) {
                    log.warn("[Research] 地理编码失败 city={} reason={}", city, ex.getMessage());
                    return new AmapMapContextService.GeocodeResult("", null);
                }
            }, new AmapMapContextService.GeocodeResult("", null));
            var localAttrHandle = initRunner.submit("local-attractions", LOCAL_DB_TIMEOUT,
                () -> loadLocalPois(city, PoiService.CAT_ATTRACTION, 16, vibes), List.<MapPoi>of());
            var localHotelHandle = initRunner.submit("local-hotels", LOCAL_DB_TIMEOUT,
                () -> loadLocalPois(city, PoiService.CAT_HOTEL, 8, vibes), List.<MapPoi>of());
            var localFoodHandle = initRunner.submit("local-restaurants", LOCAL_DB_TIMEOUT,
                () -> loadLocalPois(city, PoiService.CAT_RESTAURANT, 10, vibes), List.<MapPoi>of());

            geocode = geoHandle.await();
            localAttractions = localAttrHandle.await();
            localHotels = localHotelHandle.await();
            localRestaurants = localFoodHandle.await();
        }

        String adcode = geocode.adcode();
        MapPoint center = geocode.point();
        if ((center == null || !center.available()) && !localAttractions.isEmpty()) {
            center = localAttractions.stream()
                .map(MapPoi::location)
                .filter(p -> p != null && p.available())
                .findFirst()
                .orElse(center);
        }

        LocalDate tripStartDate = resolveTripStartDate(request);
        int tripTotalDays = Math.max(1, request.safeTravelDays());
        final MapPoint weatherCenter = center;

        List<MapPoi> mustSeeHits;
        List<MapPoi> scenicHits;
        List<MapPoi> scenicPage2Hits;
        List<MapPoi> museumHits;
        List<MapPoi> prefHits;
        List<MapWeatherForecast> weatherForecasts;
        List<MapPoi> amapHotels;
        List<MapPoi> restaurantHits;
        List<MapPoi> snackHits;
        List<MapPoi> notesRestaurantHits;
        List<MapPoi> customActivityHits;
        String cityTiming;
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("research-city-" + city)) {
            var mustSeeH = runner.submit("must-see", AMAP_POI_TIMEOUT,
                () -> searchMustSeeAttractions(city, mustSee), List.<MapPoi>of());
            var scenicH = runner.submit("scenic-p1", AMAP_POI_TIMEOUT,
                () -> safeSearchPois(city, city + " 热门景点 风景名胜", AMAP_SCENIC_TYPE, 18), List.<MapPoi>of());
            var scenicP2H = safeDays >= 3
                ? runner.submit("scenic-p2", AMAP_POI_TIMEOUT,
                    () -> safeSearchPois(city, city + " 热门景点 风景名胜", AMAP_SCENIC_TYPE, 15, 2), List.<MapPoi>of())
                : null;
            var museumH = runner.submit("museum", AMAP_POI_TIMEOUT,
                () -> safeSearchPois(city, city + " 博物馆 美术馆 纪念馆", "140100", 8), List.<MapPoi>of());
            var prefH = runner.submit("pref-attractions", AMAP_POI_TIMEOUT,
                () -> searchPreferenceAttractions(city, request.safePreferences()), List.<MapPoi>of());
            var weatherH = runner.submit("weather", WEATHER_TIMEOUT,
                () -> safeWeather(city, adcode, weatherCenter, tripStartDate, tripTotalDays), List.<MapWeatherForecast>of());
            var hotelH = runner.submit("hotels", AMAP_POI_TIMEOUT,
                () -> searchQualityHotels(city, request, hotelCap), List.<MapPoi>of());
            var foodH = runner.submit("restaurants", AMAP_POI_TIMEOUT,
                () -> safeSearchPois(city, city + " 特色美食 餐厅", AMAP_RESTAURANT_TYPE, 18), List.<MapPoi>of());
            var snackH = safeDays >= 3
                ? runner.submit("snacks", AMAP_POI_TIMEOUT,
                    () -> safeSearchPois(city, city + " 老字号 特色小吃", AMAP_RESTAURANT_TYPE, 12), List.<MapPoi>of())
                : null;
            var notesFoodH = runner.submit("note-restaurants", AMAP_POI_TIMEOUT,
                () -> searchNoteRestaurants(city, request.free_text_input()), List.<MapPoi>of());
            var customH = runner.submit("custom-activities", Duration.ofSeconds(10),
                () -> searchCustomActivityPois(city, request.safeConstraints()), List.<MapPoi>of());

            mustSeeHits = mustSeeH.await();
            scenicHits = scenicH.await();
            scenicPage2Hits = scenicP2H == null ? List.of() : scenicP2H.await();
            museumHits = museumH.await();
            prefHits = prefH.await();
            weatherForecasts = weatherH.await();
            amapHotels = hotelH.await();
            restaurantHits = foodH.await();
            snackHits = snackH == null ? List.of() : snackH.await();
            notesRestaurantHits = notesFoodH.await();
            customActivityHits = customH.await();
            cityTiming = runner.summary();
        }
        log.debug("[Research] 城市并发明细 city={} timing=[{}]", city, cityTiming);

        List<MapPoi> scenicCombined = mergeDistinctPois(scenicHits, scenicPage2Hits, attractionCap);
        List<MapPoi> culturalAndPref = mergeDistinctPois(prefHits, museumHits, attractionCap);
        List<MapPoi> amapAttractions = mergeDistinctPois(culturalAndPref, scenicCombined, attractionCap);
        if (amapAttractions.isEmpty()) {
            amapAttractions = safeSearchPois(city, city + " 景点", "", 12);
        }
        List<MapPoi> baseAttractions = mergeDistinctPois(localAttractions, amapAttractions, attractionCap);
        List<MapPoi> priorityAttractions = mergeDistinctPois(customActivityHits, mustSeeHits, attractionCap);
        List<MapPoi> attractions = mergeDistinctPois(priorityAttractions, baseAttractions, attractionCap);

        if (amapHotels.isEmpty()) {
            amapHotels = safeSearchPois(city, city + " 酒店", AMAP_HOTEL_TYPE, 10);
        }
        List<MapPoi> hotels = mergeDistinctPois(localHotels, amapHotels, hotelCap);

        List<MapPoi> amapFood = mergeDistinctPois(restaurantHits, snackHits, restaurantCap);
        List<MapPoi> baseFood = mergeDistinctPois(localRestaurants, amapFood, restaurantCap);
        List<MapPoi> restaurants = mergeDistinctPois(notesRestaurantHits, baseFood, restaurantCap);

        return new MapCityContext(city, center, attractions, hotels, restaurants, weatherForecasts);
    }

    /** 针对用户补充要求中的具体美食词（如「鸭血粉丝汤」「杭帮菜」）定向检索餐饮候选；酒吧/清吧走自定义业态通道避免误当正餐。 */
    private List<MapPoi> searchNoteRestaurants(String city, String notes) {
        if (notes == null || notes.isBlank()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> foodQueries = new java.util.LinkedHashSet<>();
        String[] parts = notes.split("[,，。；;、\\n\\r!！?？]+");
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("(?:吃|喝|品尝|打卡|去)([^，。；;、\\s]{2,14})");
        for (String part : parts) {
            if (part.contains("酒吧") || part.contains("清吧") || part.contains("喝酒") || part.contains("酒馆") || part.contains("微醺")) {
                continue;
            }
            java.util.regex.Matcher m = p.matcher(part.trim());
            while (m.find() && foodQueries.size() < 3) {
                String kw = m.group(1).replaceAll("^(的|一碗|一份|一点|南京的|北京的|上海的|杭州的)", "").trim();
                if (kw.length() >= 2 && (part.contains("吃")
                    || kw.contains("汤") || kw.contains("面") || kw.contains("粉") || kw.contains("锅")
                    || kw.contains("菜") || kw.contains("小吃") || kw.contains("火锅") || kw.contains("烤"))) {
                    foodQueries.add(kw);
                }
            }
        }
        if (foodQueries.isEmpty()) {
            return List.of();
        }
        Map<String, MapPoi> dedup = new java.util.LinkedHashMap<>();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("note-food-" + city)) {
            List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = foodQueries.stream()
                .map(kw -> runner.submit("food:" + kw, SUB_QUERY_TIMEOUT,
                    () -> safeSearchPois(city, kw, AMAP_RESTAURANT_TYPE, 4), List.<MapPoi>of()))
                .toList();
            for (var h : handles) {
                addDistinct(dedup, h.await(), dedup.size() + 3);
            }
        }
        return List.copyOf(dedup.values());
    }

    /**
     * 针对结构化自定义业态（酒吧/清吧/咖啡/SPA/市集等）按高德精准分类码并发检索。
     * 结果优先排入景点活动候选池，使非传统景点业态也能进入独立时间槽位而非被误判成正餐或酒店。
     */
    private List<MapPoi> searchCustomActivityPois(
        String city,
        com.zkry.trip.dto.UserConstraints constraints
    ) {
        if (constraints == null || constraints.safeCustomActivities().isEmpty()) {
            return List.of();
        }
        Map<String, MapPoi> dedup = new LinkedHashMap<>();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("custom-act-" + city)) {
            List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = new ArrayList<>();
            for (com.zkry.trip.dto.CustomActivityIntent intent : constraints.safeCustomActivities()) {
                if (intent == null) {
                    continue;
                }
                List<String> kws = intent.safeSearchKeywords().isEmpty()
                    ? List.of(intent.safeKeyword())
                    : intent.safeSearchKeywords().stream().limit(2).toList();
                String amapTypes = intent.safeAmapTypes();
                if (knowledgeDiscoveryService != null) {
                    handles.add(runner.submit("discover:" + intent.safeKind(), Duration.ofSeconds(8), () -> {
                        String mainCat = "food_special".equals(intent.safeKind())
                            ? PoiService.CAT_RESTAURANT
                            : PoiService.CAT_ATTRACTION;
                        return knowledgeDiscoveryService.discoverAndVerify(
                            city,
                            mainCat,
                            intent.safeKind(),
                            String.join(" ", kws),
                            amapTypes,
                            constraints.safeVibePreferences(),
                            5
                        );
                    }, List.of()));
                }
                for (String kw : kws) {
                    if (kw == null || kw.isBlank()) {
                        continue;
                    }
                    handles.add(runner.submit("amap-act:" + kw, SUB_QUERY_TIMEOUT, () -> {
                        List<MapPoi> hits = safeSearchPois(city, city + " " + kw, amapTypes, 6);
                        if (hits.isEmpty() && !amapTypes.isBlank()) {
                            hits = safeSearchPois(city, kw, "", 5);
                        }
                        if ("nightlife".equals(intent.safeKind())) {
                            hits = hits.stream()
                                .filter(p -> p != null && p.name() != null
                                    && !(p.name().contains("酒店") && !p.name().contains("酒馆") && !p.name().contains("酒吧") && !p.name().contains("清吧")))
                                .toList();
                        }
                        return hits;
                    }, List.of()));
                }
            }
            for (var h : handles) {
                addDistinct(dedup, h.await(), dedup.size() + 4);
            }
        }
        List<MapPoi> results = List.copyOf(dedup.values());
        asyncIngestAmapPois(city, PoiService.CAT_ATTRACTION, "", results);
        return results;
    }

    /** 针对用户填写的必去景点做并发定向检索（每条必去独立超时隔离，避免单条拖垮整组）。 */
    private List<MapPoi> searchMustSeeAttractions(String city, List<String> mustSee) {
        if (mustSee == null || mustSee.isEmpty()) {
            return List.of();
        }
        Map<String, MapPoi> dedup = new LinkedHashMap<>();
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("must-see-" + city)) {
            List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = mustSee.stream()
                .map(item -> runner.submit("must:" + item, SUB_QUERY_TIMEOUT,
                    () -> safeSearchPois(city, item, "", 3), List.<MapPoi>of()))
                .toList();
            for (var handle : handles) {
                addDistinct(dedup, handle.await(), dedup.size() + 2);
            }
        }
        List<MapPoi> results = List.copyOf(dedup.values());
        asyncIngestAmapPois(city, PoiService.CAT_ATTRACTION, "", results);
        return results;
    }

    /**
     * 需求 9：将高德实时检索到的用户必去/自定义业态真实 POI 异步沉淀至本地活水知识库 t_poi，
     * 避免出现「行程里推荐了银勺咖啡，但探索与 POI 库里搜不到」的割裂感。
     */
    private void asyncIngestAmapPois(String city, String defaultCategory, String subCategoryHint, List<MapPoi> pois) {
        if (localPoiService == null || city == null || city.isBlank() || pois == null || pois.isEmpty()) {
            return;
        }
        List<MapPoi> snapshot = pois.stream()
            .filter(p -> p != null && p.name() != null && !p.name().isBlank()
                && p.location() != null && p.location().available())
            .limit(12)
            .toList();
        if (snapshot.isEmpty()) {
            return;
        }
        String safeCity = city.trim();
        asyncWriteBackExecutor.submit(TripstarContextPropagation.wrap(() -> {
            for (MapPoi p : snapshot) {
                try {
                    String openTime = p.openTimeToday() != null && !p.openTimeToday().isBlank()
                        ? p.openTimeToday()
                        : (p.openTimeWeek() == null ? "" : p.openTimeWeek());
                    String subCat = (subCategoryHint != null && !subCategoryHint.isBlank())
                        ? subCategoryHint
                        : inferSubCategoryFromPoi(p);
                    java.math.BigDecimal rating = null;
                    if (p.rating() != null && !p.rating().isBlank()) {
                        try {
                            rating = new java.math.BigDecimal(p.rating().trim());
                        } catch (NumberFormatException ignored) {
                            // ignore
                        }
                    }
                    localPoiService.upsertKnowledgePoi(new com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert(
                        p.amapId(),
                        safeCity,
                        p.name(),
                        defaultCategory,
                        subCat,
                        p.address(),
                        java.math.BigDecimal.valueOf(p.location().longitude()),
                        java.math.BigDecimal.valueOf(p.location().latitude()),
                        rating,
                        openTime,
                        isIndoorSubCategory(subCat) ? 1 : null,
                        defaultDurationForSub(subCat),
                        p.hasRealCost() ? java.math.BigDecimal.valueOf(p.cost()) : null,
                        p.tag() != null && !p.tag().isBlank() ? p.tag() : p.type(),
                        p.photoUrl(),
                        p.type() == null ? "" : p.type(),
                        "",
                        "",
                        "",
                        "",
                        "",
                        java.math.BigDecimal.valueOf(68.0),
                        "amap"
                    ));
                } catch (Exception ex) {
                    log.debug("[Research][WriteBack] 异步沉淀 POI 跳过 name={} reason={}", p.name(), ex.getMessage());
                }
            }
        }));
    }

    private static String inferSubCategoryFromPoi(MapPoi p) {
        String text = ((p.name() == null ? "" : p.name()) + " "
            + (p.type() == null ? "" : p.type()) + " "
            + (p.tag() == null ? "" : p.tag())).toLowerCase();
        if (text.contains("酒吧") || text.contains("清吧") || text.contains("酒馆") || text.contains("livehouse") || text.contains("精酿")) {
            return "nightlife";
        }
        if (text.contains("咖啡") || text.contains("茶馆") || text.contains("茶室") || text.contains("下午茶") || text.contains("甜品")) {
            return "cafe";
        }
        if (text.contains("购物中心") || text.contains("商场") || text.contains("百货") || text.contains("万象")
            || text.contains("壹方城") || text.contains("卓悦汇") || text.contains("kkone") || text.contains("kk one")
            || text.contains("海岸城") || text.contains("大悦城") || text.contains("银泰") || text.contains("来福士")
            || text.contains("奥特莱斯") || text.contains("广场")) {
            return "shopping";
        }
        if (text.contains("博物馆") || text.contains("博物院") || text.contains("美术馆") || text.contains("纪念馆")) {
            return "museum";
        }
        if (text.contains("spa") || text.contains("温泉") || text.contains("按摩") || text.contains("旅拍") || text.contains("剧场")) {
            return "experience";
        }
        return "scenic";
    }

    private static boolean isIndoorSubCategory(String sub) {
        return "nightlife".equals(sub) || "cafe".equals(sub) || "shopping".equals(sub)
            || "museum".equals(sub) || "experience".equals(sub);
    }

    private static Integer defaultDurationForSub(String sub) {
        return switch (sub == null ? "" : sub) {
            case "nightlife" -> 105;
            case "cafe" -> 60;
            case "shopping" -> 120;
            case "experience" -> 120;
            default -> 90;
        };
    }

    private List<MapPoi> loadLocalPois(String city, String category, int limit, List<String> vibeHints) {
        if (knowledgeDiscoveryService != null) {
            List<MapPoi> knowledgeHits = knowledgeDiscoveryService.queryLocalKnowledgeAsMapPois(
                city, category, "", vibeHints, limit);
            if (!knowledgeHits.isEmpty()) {
                return knowledgeHits;
            }
        }
        if (localPoiService == null) {
            return List.of();
        }
        try {
            List<PoiSummaryVO> rows = localPoiService.listCityPois(city, category, null, null, null, limit);
            List<MapPoi> converted = new ArrayList<>(rows.size());
            for (PoiSummaryVO row : rows) {
                if (row.getLongitude() == null || row.getLatitude() == null) {
                    continue;
                }
                String typeLabel = PoiService.CAT_HOTEL.equals(category)
                    ? "住宿服务;宾馆酒店"
                    : (PoiService.CAT_RESTAURANT.equals(category) ? "餐饮服务;特色餐厅" : "风景名胜;精选景点");
                Double realCost = row.getMinPrice() != null
                    ? row.getMinPrice().doubleValue()
                    : (row.getRefPrice() != null ? row.getRefPrice().doubleValue() : null);
                converted.add(new MapPoi(
                    row.getName(),
                    row.getAddress() == null ? "" : row.getAddress(),
                    new MapPoint(row.getLongitude().doubleValue(), row.getLatitude().doubleValue()),
                    typeLabel,
                    row.getRating() == null ? "4.6" : row.getRating().toPlainString(),
                    "",
                    row.getImageUrl() == null ? "" : row.getImageUrl(),
                    row.getOpenTime() == null ? "" : row.getOpenTime(),
                    row.getOpenTime() == null ? "" : row.getOpenTime(),
                    row.getOpenTime() != null && !row.getOpenTime().isBlank(),
                    row.getAmapPoiId() == null ? "" : row.getAmapPoiId(),
                    realCost,
                    "",
                    row.getTags() == null ? "" : row.getTags()
                ));
            }
            return converted;
        } catch (Exception ex) {
            log.warn("[Research] 读取本地 POI 融合失败，忽略继续高德采集 city={} category={} reason={}",
                city, category, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 按偏好并发拆分检索（每条偏好单独用简洁关键词 + 对应高德分类码），
     * 避免把多条偏好拼成长串且写死 110000 导致博物馆（140100）等偏好点搜不到。
     */
    private List<MapPoi> searchPreferenceAttractions(String city, List<String> preferences) {
        if (preferences == null || preferences.isEmpty()) {
            return List.of();
        }
        List<String[]> queries = new ArrayList<>();
        for (String raw : preferences) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            if (queries.size() >= 3) {
                break;
            }
            queries.add(mapPreferenceToQuery(raw.trim()));
        }
        if (queries.isEmpty()) {
            return List.of();
        }
        List<List<MapPoi>> buckets;
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("pref-attr-" + city)) {
            List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = queries.stream()
                .map(q -> runner.submit("pref:" + q[0], SUB_QUERY_TIMEOUT,
                    () -> safeSearchPois(city, city + " " + q[0], q[1], 6), List.<MapPoi>of()))
                .toList();
            buckets = handles.stream().map(ParallelTaskRunner.TaskHandle::await).toList();
        }
        // 轮询交错合并，确保多个偏好（如自然风光 + 历史文化）均衡进入候选池。
        Map<String, MapPoi> merged = new LinkedHashMap<>();
        int maxLen = buckets.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < maxLen && merged.size() < 12; i++) {
            for (List<MapPoi> bucket : buckets) {
                if (i < bucket.size() && merged.size() < 12) {
                    MapPoi poi = bucket.get(i);
                    if (poi != null && poi.name() != null && !poi.name().isBlank()) {
                        merged.putIfAbsent(poi.name().trim(), poi);
                    }
                }
            }
        }
        return List.copyOf(merged.values());
    }

    /** 返回 [简洁关键词, 高德分类码]。 */
    private String[] mapPreferenceToQuery(String p) {
        if (p.contains("历史") || p.contains("文化") || p.contains("古迹") || p.contains("博物")) {
            return new String[] {"博物馆", "140100|110200"};
        }
        if (p.contains("自然") || p.contains("风景") || p.contains("风光") || p.contains("公园")) {
            return new String[] {"公园", "110100|110200"};
        }
        if (p.contains("亲子") || p.contains("游乐") || p.contains("带娃")) {
            return new String[] {"乐园", "110100|140100"};
        }
        if (p.contains("艺术") || p.contains("拍照") || p.contains("文艺")) {
            return new String[] {"美术馆", "140100|110000"};
        }
        if (p.contains("购物") || p.contains("商圈") || p.contains("美食") || p.contains("夜市")) {
            return new String[] {"步行街", "060000|110000"};
        }
        return new String[] {p, "110000|140100"};
    }

    private List<MapPoi> searchQualityHotels(String city, TripRequest request, int hotelCap) {
        String acc = request.safeAccommodation();
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(
            acc, request.safeBudget(), request.safeTravelDays());

        List<MapPoi> collected = new ArrayList<>();
        Map<String, MapPoi> dedup = new LinkedHashMap<>();
        String broadType = targetTier == HotelBrandCatalog.Tier.HOMESTAY ? AMAP_HOTEL_TYPE : "100100";
        List<String> batches = HotelBrandCatalog.citySearchKeywordBatches(targetTier);
        try (ParallelTaskRunner runner = ParallelTaskRunner.open("hotel-brands-" + city)) {
            List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = batches.stream()
                .map(brandKw -> runner.submit("brand:" + brandKw, SUB_QUERY_TIMEOUT,
                    () -> filterValidHotels(safeSearchPois(city, city + " " + brandKw, broadType, 5), acc),
                    List.<MapPoi>of()))
                .toList();
            for (var h : handles) {
                for (MapPoi poi : h.await()) {
                    dedup.putIfAbsent(hotelDedupKey(poi), poi);
                }
            }
        }
        collected.addAll(dedup.values());

        // 若当前档位命中的知名连锁偏少（例如小城市缺少奢华/中高端品牌），并发向相邻档连锁补召回。
        long matchedChains = collected.stream()
            .filter(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier) == 0)
            .count();
        if (targetTier.isChainTier() && matchedChains < 3) {
            HotelBrandCatalog.Tier fallbackTier = targetTier.adjacentFallback();
            List<String> fallbackKws = HotelBrandCatalog.citySearchKeywordBatches(fallbackTier).stream().limit(2).toList();
            try (ParallelTaskRunner runner = ParallelTaskRunner.open("hotel-fallback-" + city)) {
                List<ParallelTaskRunner.TaskHandle<List<MapPoi>>> handles = fallbackKws.stream()
                    .map(fallbackKw -> runner.submit("fallback:" + fallbackKw, SUB_QUERY_TIMEOUT,
                        () -> filterValidHotels(safeSearchPois(city, city + " " + fallbackKw, "100100", 5), acc),
                        List.<MapPoi>of()))
                    .toList();
                for (var h : handles) {
                    for (MapPoi poi : h.await()) {
                        if (dedup.putIfAbsent(hotelDedupKey(poi), poi) == null) {
                            collected.add(poi);
                        }
                    }
                }
            }
        }

        if (collected.isEmpty()) {
            collected.addAll(filterValidHotels(
                safeSearchPois(city, city + " 酒店", AMAP_HOTEL_COMFORT_TYPE, 10), acc));
        }
        collected.sort(java.util.Comparator
            .comparingInt((MapPoi p) -> HotelBrandCatalog.chainPriorityBucket(p, targetTier))
            .thenComparingDouble(p -> -parseRating(p.rating())));
        return collected.stream().limit(Math.max(12, hotelCap)).toList();
    }

    private String hotelDedupKey(MapPoi poi) {
        if (poi.amapId() != null && !poi.amapId().isBlank()) {
            return "id:" + poi.amapId();
        }
        return "name:" + (poi.name() == null ? "" : poi.name().trim());
    }

    private double parseRating(String rating) {
        if (rating == null || rating.isBlank()) {
            return 4.2;
        }
        try {
            return Double.parseDouble(rating.trim());
        } catch (NumberFormatException ex) {
            return 4.2;
        }
    }

    private List<MapPoi> filterValidHotels(List<MapPoi> pois, String accommodation) {
        if (pois == null || pois.isEmpty()) {
            return List.of();
        }
        boolean allowHostel = accommodation != null && (accommodation.contains("青旅") || accommodation.contains("床位"));
        return pois.stream()
            .filter(p -> p != null && p.name() != null && !p.name().isBlank())
            .filter(p -> allowHostel || HOTEL_BLACKLIST_KEYWORDS.stream().noneMatch(bad -> p.name().contains(bad)))
            .toList();
    }

    private List<MapPoi> safeSearchPois(String city, String keywords, String types, int limit) {
        return safeSearchPois(city, keywords, types, limit, 1);
    }

    private List<MapPoi> safeSearchPois(String city, String keywords, String types, int limit, int pageNum) {
        try {
            return amapMapContextService.searchPois(city, keywords, types, limit, pageNum);
        } catch (Exception ex) {
            log.warn("[Research] 高德 POI 查询失败 city={} keywords={} types={} page={} reason={}",
                city, keywords, types, pageNum, ex.getMessage());
            return List.of();
        }
    }

    private LocalDate resolveTripStartDate(TripRequest request) {
        if (request != null && request.start_date() != null && !request.start_date().isBlank()) {
            try {
                return LocalDate.parse(request.start_date().trim());
            } catch (Exception ignored) {
                // fallback tomorrow
            }
        }
        return LocalDate.now().plusDays(1);
    }

    private List<MapWeatherForecast> safeWeather(
        String city,
        String adcode,
        MapPoint center,
        LocalDate startDate,
        int days
    ) {
        try {
            if (weatherAggregationService != null) {
                return weatherAggregationService.forecastForTrip(city, adcode, center, startDate, days);
            }
            return amapMapContextService.weatherForecasts(city, adcode);
        } catch (Exception ex) {
            log.warn("[Research] 多源天气查询失败 city={} reason={}", city, ex.getMessage());
            return List.of();
        }
    }

    private List<MapPoi> mergeDistinctPois(List<MapPoi> primary, List<MapPoi> secondary, int limit) {
        Map<String, MapPoi> dedup = new LinkedHashMap<>();
        addDistinct(dedup, primary, limit);
        addDistinct(dedup, secondary, limit);
        return List.copyOf(dedup.values());
    }

    private void addDistinct(Map<String, MapPoi> target, List<MapPoi> source, int limit) {
        if (source == null) {
            return;
        }
        for (MapPoi poi : source) {
            if (target.size() >= limit) {
                break;
            }
            if (poi == null || poi.name() == null || poi.name().isBlank()) {
                continue;
            }
            String key = poi.name().replaceAll("\\s+", "").toLowerCase();
            target.putIfAbsent(key, poi);
        }
    }

    private String buildSummary(List<MapCityContext> cities, long elapsedMs) {
        int attractions = cities.stream().mapToInt(c -> c.safeAttractions().size()).sum();
        int hotels = cities.stream().mapToInt(c -> c.safeHotels().size()).sum();
        int restaurants = cities.stream().mapToInt(c -> c.safeRestaurants().size()).sum();
        return String.format("已采集 %d 个城市（景点 %d、酒店 %d、餐饮 %d，纯高德实时数据），耗时 %dms。",
            cities.size(), attractions, hotels, restaurants, elapsedMs);
    }

    public record ResearchContext(
        MapPlanningContext mapContext,
        String summary
    ) {
        public ResearchContext(MapPlanningContext mapContext) {
            this(mapContext, "");
        }
    }
}
