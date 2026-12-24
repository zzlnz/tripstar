package com.zkry.planning.planning;

import com.zkry.common.core.concurrency.ParallelTaskRunner;
import com.zkry.map.dto.MapPoi;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.map.service.WeatherAggregationService;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.support.GeoUtils;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.RequirementHighlight;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanSource;
import com.zkry.trip.dto.TripRequest;
import com.zkry.trip.service.GeoCoordinateBackfillService;
import com.zkry.trip.service.IntercityTransportService;
import com.zkry.trip.service.LiveTravelFactService;
import com.zkry.trip.service.TripPlanValidator;
import com.zkry.trip.service.TripRequirementHighlightSupport;
import com.zkry.trip.service.TripRouteEnricherService;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 组装：把「候选 ID 路线」变成前端可渲染的 TripPlan。
 *
 * <p>坐标、门票、预算、天气全部由 Java 计算，模型不参与任何数字。
 */
@Component
public class PlanAssembler {

    private static final int VISIT_MINUTES = 120;

    private final TripPlanValidator validator;
    private final TicketPriceCatalog ticketPrices;

    @Autowired(required = false)
    private TripRouteEnricherService routeEnricherService;

    @Autowired(required = false)
    private AmapMapContextService amapMapContextService;

    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @Autowired(required = false)
    private IntercityTransportService intercityTransportService;

    @Autowired(required = false)
    private HolidayCalendarService holidayCalendarService;

    @Autowired(required = false)
    private WeatherAggregationService weatherAggregationService;

    @Autowired(required = false)
    private GeoCoordinateBackfillService coordinateBackfillService;

    @Autowired(required = false)
    private com.zkry.poi.service.PoiService poiService;

    public PlanAssembler(TripPlanValidator validator, TicketPriceCatalog ticketPrices) {
        this.validator = validator;
        this.ticketPrices = ticketPrices;
    }

    public TripPlan assemble(
        PlanningContext context,
        PlannedRoute route,
        QualityReview review,
        List<PlanDefect> defects
    ) {
        TripRequirements requirements = context.requirements();
        LocalDate start = LocalDate.parse(requirements.safeStartDate());
        List<DayPlan> days = new ArrayList<>();
        List<PlannedDay> plannedDays = route.safeDays().stream()
            .sorted(Comparator.comparingInt(PlannedDay::dayIndex))
            .toList();
        Set<String> usedAttractionIds = new HashSet<>();
        Set<String> usedMealNames = new HashSet<>();
        plannedDays.forEach(day -> day.safeStops().forEach(stop -> usedAttractionIds.add(stop.poiId())));

        // 并发批量执行实时核价（入选景点门票/预约/闭馆、入选酒店参考房价、跨城高铁/航班）
        EnrichmentBundle enrichedBundle = enrichSelectedFacts(context, plannedDays, start);
        Map<String, IntercityTransport> intercityByPair = new LinkedHashMap<>();
        for (IntercityTransport leg : enrichedBundle.intercityTransports()) {
            intercityByPair.put(leg.from_city() + "->" + leg.to_city(), leg);
        }

        String previousCity = "";
        for (PlannedDay day : plannedDays) {
            String city = context.dayCities().get(day.dayIndex());
            LocalDate dayDate = start.plusDays(day.dayIndex());
            boolean transfer = !previousCity.isBlank() && !previousCity.equals(city);
            IntercityTransport transferLeg = transfer ? intercityByPair.get(previousCity + "->" + city) : null;
            String transferInfo = !transfer ? ""
                : (transferLeg != null && transferLeg.summary() != null && !transferLeg.summary().isBlank()
                    ? transferLeg.summary()
                    : "从 " + previousCity + " 前往 " + city + "（建议高铁/城际交通）");
            String holidayInfo = formatHolidayInfo(dayDate);

            Map<String, LiveTravelFactService.SpotFact> citySpotFacts =
                enrichedBundle.spotFactsByCity().getOrDefault(city, Map.of());
            Map<String, LiveTravelFactService.HotelFact> cityHotelFacts =
                enrichedBundle.hotelFactsByCity().getOrDefault(city, Map.of());

            List<Attraction> attractions = new ArrayList<>();
            List<PlannedStop> stops = day.safeStops();
            int dayBaseStart = context.transferStartMinute(day.dayIndex());
            for (int index = 0; index < stops.size(); index++) {
                PlannedStop stop = stops.get(index);
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi != null) {
                    int startMinute = stop.hasTime() ? stop.startMinute() : defaultStartMinute(index, dayBaseStart);
                    int visitMinutes = stop.hasTime()
                        ? Math.max(30, stop.endMinute() - stop.startMinute())
                        : VISIT_MINUTES;
                    int endMinute = stop.hasTime() ? stop.endMinute() : startMinute + visitMinutes;
                    attractions.add(toAttraction(city, poi, day.theme(), visitMinutes,
                        formatTime(startMinute), formatTime(endMinute), citySpotFacts.get(poi.name())));
                }
            }
            Hotel hotel = toHotel(context, city, day, cityHotelFacts);
            List<Meal> meals = new ArrayList<>();
            boolean hasBreakfast = false;
            if (!day.safeBreakfastPoiId().isBlank()) {
                MapPoi bPoi = context.catalog().restaurant(day.safeBreakfastPoiId()).orElse(null);
                if (bPoi != null) {
                    meals.add(toBreakfastMeal(bPoi, hotel));
                    hasBreakfast = true;
                }
            }
            List<String> mealIds = day.safeMealPoiIds();
            if (!hasBreakfast && hotel != null && context.transferStartMinute(day.dayIndex()) < 10 * 60 + 30) {
                Meal fallbackBreakfast = buildFallbackBreakfastNearHotel(context, city, hotel, mealIds);
                if (fallbackBreakfast != null) {
                    meals.add(fallbackBreakfast);
                }
            }
            for (int i = 0; i < mealIds.size(); i++) {
                MapPoi poi = context.catalog().restaurant(mealIds.get(i)).orElse(null);
                if (poi != null) {
                    meals.add(toMeal(i == 0 ? "lunch" : "dinner", poi));
                }
            }
            // 兜底重锚：若仍有午/晚餐距当天动线超过 2km，实时调高德周边 1.8km 找不重复的高分正餐。
            reanchorFarMeals(city, attractions, hotel, meals, usedMealNames);
            meals.forEach(m -> {
                if (m.name() != null && !m.name().isBlank()) {
                    usedMealNames.add(m.name());
                }
            });
            String hotelReturnTime = resolveHotelReturnTime(context, day, attractions, meals);
            days.add(new DayPlan(
                dayDate.toString(),
                day.dayIndex(),
                city,
                transfer,
                transferInfo,
                description(city, day),
                requirements.safeTransportation(),
                requirements.safeAccommodation(),
                hotel,
                List.copyOf(attractions),
                List.copyOf(meals),
                alternatives(context, city, day, usedAttractionIds),
                holidayInfo,
                hotelReturnTime
            ));
            previousCity = city;
        }

        List<DayPlan> locatedDays = coordinateBackfillService == null
            ? List.copyOf(days)
            : coordinateBackfillService.backfillDays(days, requirements.primaryCity());
        List<DayPlan> finalDays = routeEnricherService == null
            ? locatedDays
            : routeEnricherService.enrichDays(locatedDays, requirements.safeTransportMode());
        TripRequest request = toRequest(requirements, start);
        Budget budget = enrichedBundle.intercityTransports().isEmpty()
            ? validator.calculateBudget(finalDays, requirements.safeTransportation())
            : validator.calculateBudget(finalDays, requirements.safeTransportation(), enrichedBundle.intercityTransports());
        List<String> cities = requirements.safeCities().stream().map(city -> city.city()).distinct().toList();
        String title = route.safeTitle().isBlank()
            ? fallbackTitle(cities, finalDays.size())
            : route.safeTitle();
        List<com.zkry.trip.dto.WeatherInfo> weatherInfos = validator.buildExactWeatherInfos(request, context.mapContext());
        List<RequirementHighlight> highlights = buildRequirementHighlights(requirements, finalDays);
        // 需求 9：将最终入选行程的所有真实景点/自定义业态/餐厅/酒店异步回写本地活水库 t_poi，确保探索与 POI 100% 可检索
        asyncPersistSelectedPois(finalDays);
        TripPlan plan = new TripPlan(
            requirements.primaryCity(),
            cities,
            start.toString(),
            start.plusDays(Math.max(1, finalDays.size()) - 1L).toString(),
            finalDays,
            weatherInfos,
            suggestions(review, defects),
            budget,
            requirements.safeTransportMode(),
            title,
            sources(context, weatherInfos, enrichedBundle),
            enrichedBundle.intercityTransports(),
            requirements.safeNotes(),
            highlights
        );
        return plan;
    }

    private record EnrichmentBundle(
        Map<String, Map<String, LiveTravelFactService.SpotFact>> spotFactsByCity,
        Map<String, Map<String, LiveTravelFactService.HotelFact>> hotelFactsByCity,
        List<IntercityTransport> intercityTransports
    ) {
        static EnrichmentBundle empty() {
            return new EnrichmentBundle(Map.of(), Map.of(), List.of());
        }
    }

    private EnrichmentBundle enrichSelectedFacts(
        PlanningContext context,
        List<PlannedDay> plannedDays,
        LocalDate tripStart
    ) {
        if (liveTravelFactService == null && intercityTransportService == null
            && context.intercityTransports().isEmpty() && context.spotFacts().isEmpty()) {
            return EnrichmentBundle.empty();
        }
        Map<String, List<MapPoi>> spotsByCity = new LinkedHashMap<>();
        Map<String, List<MapPoi>> hotelsByCity = new LinkedHashMap<>();
        List<IntercityTransportService.CityPair> cityPairs = new ArrayList<>();
        String prevCity = "";
        for (PlannedDay day : plannedDays) {
            String city = context.dayCities().get(day.dayIndex());
            if (!prevCity.isBlank() && !prevCity.equals(city)) {
                cityPairs.add(new IntercityTransportService.CityPair(prevCity, city));
            }
            prevCity = city;
            for (PlannedStop stop : day.safeStops()) {
                context.catalog().attraction(stop.poiId()).ifPresent(poi ->
                    spotsByCity.computeIfAbsent(city, k -> new ArrayList<>()).add(poi));
            }
            if (day.hotelPoiId() != null) {
                context.catalog().hotel(day.hotelPoiId()).ifPresent(hotel ->
                    hotelsByCity.computeIfAbsent(city, k -> new ArrayList<>()).add(hotel));
            }
        }

        try (ParallelTaskRunner runner = ParallelTaskRunner.open("assemble-enrich")) {
            var spotsHandle = runner.submit("assemble-spots", Duration.ofSeconds(14), () -> {
                if (liveTravelFactService == null) {
                    return context.spotFacts();
                }
                Map<String, Map<String, LiveTravelFactService.SpotFact>> res = new LinkedHashMap<>();
                try (ParallelTaskRunner cityRunner = ParallelTaskRunner.open("assemble-spots-cities")) {
                    Map<String, ParallelTaskRunner.TaskHandle<Map<String, LiveTravelFactService.SpotFact>>> handles = new LinkedHashMap<>();
                    spotsByCity.forEach((city, pois) -> handles.put(
                        city,
                        cityRunner.submit("spots:" + city, Duration.ofSeconds(12),
                            () -> liveTravelFactService.enrichAttractions(city, pois, tripStart),
                            context.spotFacts().getOrDefault(city, Map.of()))
                    ));
                    handles.forEach((city, h) -> res.put(city, h.await()));
                }
                return res;
            }, context.spotFacts());

            var hotelsHandle = runner.submit("assemble-hotels", Duration.ofSeconds(10), () -> {
                if (liveTravelFactService == null) {
                    return Map.<String, Map<String, LiveTravelFactService.HotelFact>>of();
                }
                Map<String, Map<String, LiveTravelFactService.HotelFact>> res = new LinkedHashMap<>();
                try (ParallelTaskRunner cityRunner = ParallelTaskRunner.open("assemble-hotels-cities")) {
                    Map<String, ParallelTaskRunner.TaskHandle<Map<String, LiveTravelFactService.HotelFact>>> handles = new LinkedHashMap<>();
                    hotelsByCity.forEach((city, hotels) -> handles.put(
                        city,
                        cityRunner.submit("hotels:" + city, Duration.ofSeconds(8),
                            () -> liveTravelFactService.enrichHotels(city, hotels),
                            Map.of())
                    ));
                    handles.forEach((city, h) -> res.put(city, h.await()));
                }
                return res;
            }, Map.<String, Map<String, LiveTravelFactService.HotelFact>>of());

            var intercityHandle = runner.submit("assemble-intercity", Duration.ofSeconds(8), () -> {
                if (cityPairs.isEmpty()) {
                    return List.<IntercityTransport>of();
                }
                // 优先复用 PlanningContext 已前置采集的跨城交通，避免重复查询。
                List<IntercityTransport> prefetched = new ArrayList<>();
                List<IntercityTransportService.CityPair> missing = new ArrayList<>();
                for (IntercityTransportService.CityPair pair : cityPairs) {
                    IntercityTransport existing = context.transferLeg(pair.fromCity(), pair.toCity());
                    if (existing != null) {
                        prefetched.add(existing);
                    } else {
                        missing.add(pair);
                    }
                }
                if (missing.isEmpty() || intercityTransportService == null) {
                    return List.copyOf(prefetched);
                }
                prefetched.addAll(intercityTransportService.lookupAll(missing));
                return List.copyOf(prefetched);
            }, List.<IntercityTransport>of());

            return new EnrichmentBundle(spotsHandle.await(), hotelsHandle.await(), intercityHandle.await());
        } catch (Exception ex) {
            return EnrichmentBundle.empty();
        }
    }

    private String formatHolidayInfo(LocalDate date) {
        if (holidayCalendarService == null || date == null) {
            return "";
        }
        HolidayCalendarService.HolidayInfo info = holidayCalendarService.lookup(date);
        if (info.statutoryHoliday() && info.crowdWarning() != null && !info.crowdWarning().isBlank()) {
            return info.label() + " · " + info.crowdWarning();
        }
        return info.label();
    }

    private void reanchorFarMeals(
        String city,
        List<Attraction> attractions,
        Hotel hotel,
        List<Meal> meals,
        Set<String> usedMealNames
    ) {
        if (amapMapContextService == null || meals.isEmpty() || attractions.isEmpty()) {
            return;
        }
        Attraction firstAttr = attractions.getFirst();
        Attraction lastAttr = attractions.getLast();
        MapPoint lunchAnchor = toMapPoint(firstAttr.location());
        MapPoint lastPt = toMapPoint(lastAttr.location());
        MapPoint hotelPt = hotel != null && hotel.location() != null ? toMapPoint(hotel.location()) : null;
        boolean farSuburbReturn = hotelPt != null && lastPt != null
            && GeoUtils.km(hotelPt, lastPt) > 15.0
            && !TripRouteEnricherService.isNightSpot(lastAttr.name());
        MapPoint dinnerAnchor = (attractions.size() >= 2 && !farSuburbReturn && lastPt != null)
            ? lastPt
            : (hotelPt != null ? hotelPt : lastPt);

        for (int i = 0; i < meals.size(); i++) {
            Meal m = meals.get(i);
            if ("breakfast".equals(m.type())) {
                continue;
            }
            MapPoint anchor = "lunch".equals(m.type()) ? lunchAnchor : dinnerAnchor;
            MapPoint mealPt = toMapPoint(m.location());
            if (anchor == null || (mealPt != null && GeoUtils.km(anchor, mealPt) <= 2.0)) {
                continue;
            }
            try {
                List<MapPoi> nearby = amapMapContextService.searchPoisAround(city, anchor, 1800, "050000", "美食 餐厅", 6);
                MapPoi best = nearby.stream()
                    .filter(p -> p != null && p.name() != null && !usedMealNames.contains(p.name()))
                    .findFirst()
                    .orElse(nearby.isEmpty() ? null : nearby.getFirst());
                if (best != null) {
                    int cost = best.hasRealCost() && best.cost() > 0
                        ? best.safeCostInt("lunch".equals(m.type()) ? 70 : 90)
                        : ("lunch".equals(m.type()) ? 70 : 90);
                    meals.set(i, new Meal(
                        m.type(),
                        best.name(),
                        best.address() == null ? city : best.address(),
                        toLocation(best),
                        "已按当天动线 1.8km 周边实时锚定（少绕路）",
                        cost,
                        best.photoUrl() == null ? "" : best.photoUrl(),
                        m.safeStartTime()
                    ));
                    usedMealNames.add(best.name());
                }
            } catch (Exception ignored) {
                // 失败保留原推荐餐厅
            }
        }
    }

    private MapPoint toMapPoint(Location loc) {
        if (loc == null || loc.longitude() == null || loc.latitude() == null) {
            return null;
        }
        return new MapPoint(loc.longitude(), loc.latitude());
    }

    /** AI 没给标题时的兜底：「城市 · N 天」。 */
    private String fallbackTitle(List<String> cities, int dayCount) {
        String cityPart = cities == null || cities.isEmpty() ? "行程" : String.join(" · ", cities);
        return cityPart + " · " + Math.max(1, dayCount) + " 天";
    }

    private List<TripPlanSource> sources(
        PlanningContext context,
        List<com.zkry.trip.dto.WeatherInfo> weatherInfos,
        EnrichmentBundle enriched
    ) {
        List<TripPlanSource> sources = new ArrayList<>();
        boolean realData = context.mapContext() != null && context.mapContext().realData();
        sources.add(new TripPlanSource(
            "amap",
            "高德地图 POI",
            realData ? "景点、酒店、餐饮与市内路网来自高德实时检索" : "未取得实时数据，使用内置候选"
        ));
        Set<String> weatherSources = new HashSet<>();
        if (weatherInfos != null) {
            weatherInfos.forEach(w -> {
                if (w != null && w.source() != null && !w.source().isBlank() && !"uncovered".equals(w.source())) {
                    weatherSources.add(w.source());
                }
            });
        }
        if (weatherSources.contains("qweather")) {
            sources.add(new TripPlanSource("qweather", "和风天气", "采用和风多日精准预报"));
        }
        if (weatherSources.contains("open-meteo") || weatherSources.contains("historical")) {
            sources.add(new TripPlanSource(
                "open-meteo",
                "Open-Meteo 气象",
                weatherSources.contains("historical")
                    ? "提供 16 天逐日预报（含降水概率）及远期历史同期气候参考"
                    : "提供 16 天逐日预报与降水概率"
            ));
        }
        boolean hasLiveFact = enriched != null && (
            enriched.spotFactsByCity().values().stream().anyMatch(m -> !m.isEmpty())
                || enriched.hotelFactsByCity().values().stream().anyMatch(m -> !m.isEmpty())
                || !enriched.intercityTransports().isEmpty()
        );
        if (hasLiveFact) {
            sources.add(new TripPlanSource(
                "live-enrich",
                "实时票价与预约核验",
                "按出行月份联网核验门票、淡旺季细则、预约与闭馆日（Redis 缓存）"
            ));
        }
        sources.add(new TripPlanSource(
            "ai",
            "AI 编排",
            "景点顺序、主题与说明由模型生成，程序负责事实数据与五维质量校验"
        ));
        return sources;
    }

    private String description(String city, PlannedDay day) {
        if (!day.safeNarrative().isBlank()) {
            return day.safeNarrative();
        }
        return day.safeTheme().isBlank() ? city + "市区游览" : day.safeTheme();
    }

    /** 备选点：同城、未在本行程使用、非避开，距当天首站/酒店 15km 内，最多 2 个。 */
    private List<Attraction> alternatives(
        PlanningContext context,
        String city,
        PlannedDay day,
        Set<String> usedAttractionIds
    ) {
        MapPoint anchor = dayAnchor(context, city, day);
        List<MapPoi> candidates = new ArrayList<>();
        for (String id : context.catalog().attractionIds(city)) {
            if (usedAttractionIds.contains(id)) {
                continue;
            }
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (poi == null || avoided(context, poi)) {
                continue;
            }
            if (anchor != null && GeoUtils.km(anchor, poi.location()) > 15) {
                continue;
            }
            candidates.add(poi);
        }
        candidates.sort(Comparator
            .comparingDouble((MapPoi poi) -> anchor == null ? 0 : GeoUtils.km(anchor, poi.location()))
            .thenComparingDouble(poi -> -ratingValue(poi)));
        return candidates.stream()
            .limit(2)
            .map(poi -> toAttraction(
                city,
                poi,
                "",
                com.zkry.planning.validation.TimelineJudge.estimateVisitMinutes(poi),
                "",
                "",
                null))
            .toList();
    }

    private MapPoint dayAnchor(PlanningContext context, String city, PlannedDay day) {
        if (!day.safeStops().isEmpty()) {
            MapPoint first = context.catalog().attraction(day.safeStops().getFirst().poiId())
                .map(MapPoi::location).orElse(null);
            if (first != null) {
                return first;
            }
        }
        if (day.hotelPoiId() != null) {
            MapPoint hotel = context.catalog().hotel(day.hotelPoiId()).map(MapPoi::location).orElse(null);
            if (hotel != null) {
                return hotel;
            }
        }
        return context.catalog().center(city);
    }

    private boolean avoided(PlanningContext context, MapPoi poi) {
        if (context.requirements().safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return context.requirements().safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    /** 没有 AI 时间时的默认作息：普通日 09:30 / 14:00 / 16:30 / 19:00；跨城转场日按实际到站时间顺延。 */
    private int defaultStartMinute(int index, int dayBaseStart) {
        if (dayBaseStart <= 9 * 60) {
            int[] starts = {9 * 60 + 30, 14 * 60, 16 * 60 + 30, 19 * 60};
            return starts[Math.min(index, starts.length - 1)];
        }
        // 转场日首站从到站后起步，后续每站间隔 2.5 小时（2h 游览 + 30min 交通），不超过 19:30。
        int first = Math.max(10 * 60, dayBaseStart);
        int candidate = first + index * 150;
        if (index == 1 && first < 12 * 60 && candidate < 14 * 60) {
            candidate = 14 * 60;
        }
        return Math.min(19 * 60 + 30, candidate);
    }

    private String formatTime(int minute) {
        int safe = Math.max(0, Math.min(23 * 60 + 59, minute));
        return String.format("%02d:%02d", safe / 60, safe % 60);
    }

    private Attraction toAttraction(
        String city,
        MapPoi poi,
        String theme,
        int visitMinutes,
        String startTime,
        String endTime,
        LiveTravelFactService.SpotFact liveFact
    ) {
        LiveTravelFactService.SpotFact resolved = LiveTravelFactService.resolveAttractionPricing(
            poi.name(), poi.type(), liveFact, poi.cost());
        Integer finalPrice = resolved.ticketPrice();
        String priceSource = resolved.priceSource();
        String priceType = resolved.safePriceType();
        String priceNote = resolved.priceNote();
        String officialChannel = resolved.officialChannel();
        String verifiedAt = resolved.verifiedAt();

        String rating = poi.rating() == null || poi.rating().isBlank() ? "4.5" : poi.rating();
        StringBuilder desc = new StringBuilder();
        if (theme != null && !theme.isBlank()) {
            desc.append("当天主题「").append(theme).append("」。");
        }
        desc.append("高德评分 ").append(rating).append("，建议游览约 ").append(formatDurationHours(visitMinutes)).append("。");
        String activityKind = PlanningContext.classifyActivityKind(poi);
        String slotLabel = PlanningContext.slotLabelFor(poi, activityKind);
        boolean nonTicketVenue = "cafe".equals(activityKind) || "nightlife".equals(activityKind)
            || "shopping".equals(activityKind);
        if (resolved.isUnknownPrice()) {
            desc.append(nonTicketVenue ? "消费以店内为准。" : "门票以官方/现场为准。");
        } else if (finalPrice != null && finalPrice == 0) {
            if ("partial_free".equals(priceType)) {
                desc.append("大门票免费");
                if (!priceNote.isBlank()) {
                    desc.append("（").append(priceNote).append("）");
                }
                desc.append('。');
            } else if ("free_reservation".equals(priceType)) {
                desc.append("免费开放（需预约）。");
            } else {
                desc.append("免费开放。");
            }
        } else {
            String costLabel = nonTicketVenue
                ? "参考人均 ¥"
                : ("amap_cost".equals(priceSource) ? "高德参考门票 ¥" : "联网核验门票 ¥");
            desc.append(costLabel).append(finalPrice);
            if (!priceNote.isBlank()) {
                desc.append("（").append(priceNote).append("）");
            }
            desc.append('。');
        }
        String openTime = poi.openTimeToday() != null && !poi.openTimeToday().isBlank()
            ? poi.openTimeToday()
            : (poi.openTimeWeek() != null && !poi.openTimeWeek().isBlank()
                ? poi.openTimeWeek()
                : (!resolved.openHours().isBlank() ? resolved.openHours() : ""));
        Boolean reserveReq = resolved.reservationRequired();
        String reserveTip = resolved.reservationTip();
        String closedDays = resolved.closedDays();
        if (closedDays.isBlank() && HolidayCalendarService.isLikelyMondayClosed(poi.name(), openTime)) {
            closedDays = "周一闭馆";
        }
        return new Attraction(
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city : poi.address(),
            toLocation(poi),
            visitMinutes,
            desc.toString(),
            category(poi),
            ratingValue(poi),
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            finalPrice,
            startTime == null ? "" : startTime,
            endTime == null ? "" : endTime,
            null,
            openTime,
            "",
            priceSource,
            reserveReq,
            reserveTip,
            closedDays,
            priceType,
            priceNote,
            officialChannel,
            verifiedAt,
            activityKind,
            slotLabel
        );
    }

    /** 异步将最终入选行程的真实景点/咖啡/清吧/商场、餐厅、酒店写入本地活水库 t_poi，保证「探索与 POI」即时可搜。 */
    private void asyncPersistSelectedPois(List<DayPlan> finalDays) {
        if (poiService == null || finalDays == null || finalDays.isEmpty()) {
            return;
        }
        List<DayPlan> snapshot = List.copyOf(finalDays);
        Executors.newVirtualThreadPerTaskExecutor().submit(TripstarContextPropagation.wrap(() -> {
            for (DayPlan day : snapshot) {
                if (day == null || day.city() == null || day.city().isBlank()) continue;
                String city = day.city().trim();
                if (day.attractions() != null) {
                    for (Attraction a : day.attractions()) {
                        if (a == null || a.name() == null || a.name().isBlank() || a.location() == null) continue;
                        if (a.location().longitude() == null || a.location().latitude() == null) continue;
                        try {
                            String subCat = "sightseeing".equals(a.safeActivityKind()) ? "scenic" : a.safeActivityKind();
                            boolean verifiedPrice = a.ticket_price() != null
                                && a.ticket_price() >= 0
                                && !"unknown".equalsIgnoreCase(a.price_type())
                                && !"unknown".equalsIgnoreCase(a.price_source());
                            poiService.upsertKnowledgePoi(new com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert(
                                null, city, a.name(), com.zkry.poi.service.PoiService.CAT_ATTRACTION, subCat,
                                a.address(),
                                java.math.BigDecimal.valueOf(a.location().longitude()),
                                java.math.BigDecimal.valueOf(a.location().latitude()),
                                a.rating() == null ? java.math.BigDecimal.valueOf(4.6) : java.math.BigDecimal.valueOf(a.rating()),
                                a.open_time(),
                                ("cafe".equals(subCat) || "nightlife".equals(subCat) || "shopping".equals(subCat) || "experience".equals(subCat)) ? 1 : null,
                                a.visit_duration(),
                                verifiedPrice ? java.math.BigDecimal.valueOf(a.ticket_price()) : null,
                                a.category(), a.image_url(), a.description(),
                                "", "", "", "", "",
                                java.math.BigDecimal.valueOf(70.0), "amap"
                            ));
                        } catch (Exception ignored) {
                            // ignore single writeback error
                        }
                    }
                }
                if (day.meals() != null) {
                    for (Meal m : day.meals()) {
                        if (m == null || m.name() == null || m.name().isBlank() || m.location() == null) continue;
                        if (m.location().longitude() == null || m.location().latitude() == null) continue;
                        try {
                            poiService.upsertKnowledgePoi(new com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert(
                                null, city, m.name(), com.zkry.poi.service.PoiService.CAT_RESTAURANT, "local_food",
                                m.address(),
                                java.math.BigDecimal.valueOf(m.location().longitude()),
                                java.math.BigDecimal.valueOf(m.location().latitude()),
                                java.math.BigDecimal.valueOf(4.5), "10:30-21:30", 1, 60,
                                m.estimated_cost() != null && m.estimated_cost() > 0 ? java.math.BigDecimal.valueOf(m.estimated_cost()) : null,
                                "美食", m.image_url(), m.description(),
                                "", "", "", "", "",
                                java.math.BigDecimal.valueOf(66.0), "amap"
                            ));
                        } catch (Exception ignored) {
                            // ignore
                        }
                    }
                }
                if (day.hotel() != null && day.hotel().name() != null && !day.hotel().name().isBlank()
                    && day.hotel().location() != null && day.hotel().location().longitude() != null
                    && day.hotel().location().latitude() != null) {
                    try {
                        Hotel h = day.hotel();
                        poiService.upsertKnowledgePoi(new com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert(
                            null, city, h.name(), com.zkry.poi.service.PoiService.CAT_HOTEL, "hotel_chain",
                            h.address(),
                            java.math.BigDecimal.valueOf(h.location().longitude()),
                            java.math.BigDecimal.valueOf(h.location().latitude()),
                            java.math.BigDecimal.valueOf(4.6), "00:00-24:00", 1, 0,
                            h.estimated_cost() != null && h.estimated_cost() > 0 ? java.math.BigDecimal.valueOf(h.estimated_cost()) : null,
                            h.chain_brand() != null && !h.chain_brand().isBlank() ? h.chain_brand() : "住宿",
                            h.image_url(), h.type(),
                            "", "", "", "", "",
                            java.math.BigDecimal.valueOf(68.0), "amap"
                        ));
                    } catch (Exception ignored) {
                        // ignore
                    }
                }
            }
        }));
    }

    /** 计算当天预计回酒店时间：按末站结束 + 返程估算，兼顾晚餐与用户期望最晚回酒店时间。 */
    private String resolveHotelReturnTime(
        PlanningContext context,
        PlannedDay day,
        List<Attraction> attractions,
        List<Meal> meals
    ) {
        int returnMin = com.zkry.planning.validation.TimelineJudge.computeHotelReturnMinute(context, day, null);
        // 与实际装配出的末站 end_time 对齐，确保绝不会早于末站结束时间
        int lastEnd = -1;
        if (attractions != null) {
            for (int i = attractions.size() - 1; i >= 0; i--) {
                Integer endMin = com.zkry.trip.dto.UserConstraints.parseMinuteOfDay(
                    attractions.get(i).end_time(), true);
                if (endMin != null) {
                    lastEnd = endMin;
                    break;
                }
            }
        }
        if (lastEnd > 0) {
            returnMin = Math.max(returnMin, lastEnd + 20);
        }
        boolean hasDinner = meals != null && meals.stream().anyMatch(m -> m != null && "dinner".equalsIgnoreCase(m.type()));
        if (hasDinner && returnMin < 19 * 60 + 45) {
            returnMin = 20 * 60;
        }
        Integer userEnd = context == null ? null : context.preferredDayEndMinute();
        if (userEnd != null && returnMin > userEnd + 20 && lastEnd > 0 && lastEnd <= userEnd) {
            returnMin = userEnd;
        }
        int rounded = ((returnMin + 4) / 5) * 5;
        return com.zkry.trip.dto.UserConstraints.formatMinuteOfDay(rounded);
    }

    private Meal toMeal(String type, MapPoi poi) {
        int defaultCost = "lunch".equals(type) ? 70 : 90;
        int realCost = poi.hasRealCost() && poi.cost() > 0 ? poi.safeCostInt(defaultCost) : defaultCost;
        return new Meal(
            type,
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? "" : poi.address(),
            toLocation(poi),
            poi.tag() != null && !poi.tag().isBlank() ? "特色推荐：" + poi.tag() : "按当天动线就近推荐",
            realCost,
            poi.photoUrl() == null ? "" : poi.photoUrl()
        );
    }

    private Meal toBreakfastMeal(MapPoi poi, Hotel hotel) {
        Integer cost = poi.hasRealCost() && poi.cost() > 0 && poi.cost() <= 120 ? poi.safeCostInt(25) : null;
        StringBuilder desc = new StringBuilder();
        if (hotel != null && hotel.location() != null && hotel.location().longitude() != null
            && poi.location() != null && poi.location().available()) {
            double km = GeoUtils.km(
                new MapPoint(hotel.location().longitude(), hotel.location().latitude()),
                poi.location());
            int meters = Math.max(50, (int) Math.round(km * 1000));
            int walkMin = Math.max(1, (int) Math.round(meters / 75.0));
            desc.append("距酒店约 ").append(meters).append("m（步行约 ").append(walkMin).append(" 分钟）");
        } else {
            desc.append("酒店周边就近早餐推荐");
        }
        if (poi.tag() != null && !poi.tag().isBlank()) {
            desc.append(" · ").append(poi.tag());
        }
        if (hotel != null && hotel.chain_brand() != null && !hotel.chain_brand().isBlank()) {
            desc.append("（亦可选择酒店含早/自助早餐）");
        }
        return new Meal(
            "breakfast",
            poi.name(),
            poi.address() == null ? "" : poi.address(),
            toLocation(poi),
            desc.toString(),
            cost,
            poi.photoUrl() == null ? "" : poi.photoUrl()
        );
    }

    /** 兜底早餐：若 postProcessor 未选到高德早餐铺，优先从酒店 1.2km 内目录找一家，否则提示酒店含早/楼下早点。 */
    private Meal buildFallbackBreakfastNearHotel(
        PlanningContext context,
        String city,
        Hotel hotel,
        List<String> mainMealIds
    ) {
        if (hotel == null) {
            return null;
        }
        MapPoint hotelPt = hotel.location() != null && hotel.location().longitude() != null && hotel.location().latitude() != null
            ? new MapPoint(hotel.location().longitude(), hotel.location().latitude())
            : null;
        if (hotelPt != null && hotelPt.available()) {
            Set<String> mainSet = mainMealIds == null ? Set.of() : Set.copyOf(mainMealIds);
            MapPoi closest = null;
            double closestKm = Double.MAX_VALUE;
            for (String id : context.catalog().restaurantIds(city)) {
                if (mainSet.contains(id)) {
                    continue;
                }
                MapPoi poi = context.catalog().restaurant(id).orElse(null);
                if (poi == null || poi.location() == null || !poi.location().available()
                    || RoutePostProcessor.isNonRestaurantEntity(poi)) {
                    continue;
                }
                double km = GeoUtils.km(hotelPt, poi.location());
                if (km <= 1.2 && km < closestKm) {
                    closestKm = km;
                    closest = poi;
                }
            }
            if (closest != null) {
                return toBreakfastMeal(closest, hotel);
            }
        }
        String hotelName = hotel.name() == null || hotel.name().isBlank() ? "入住酒店" : hotel.name();
        return new Meal(
            "breakfast",
            hotelName + " 早餐 / 周边早点",
            hotel.address() == null ? "" : hotel.address(),
            hotel.location(),
            "距酒店约 50m（步行约 1 分钟）· 建议享用酒店含早/自助早餐，或步行至酒店周边早餐铺",
            null,
            ""
        );
    }

    static List<RequirementHighlight> buildRequirementHighlights(
        TripRequirements requirements,
        List<DayPlan> days
    ) {
        if (requirements == null) {
            return List.of();
        }
        return TripRequirementHighlightSupport.buildHighlights(
            requirements.safeMustSee(), requirements.safeNotes(), days);
    }

    private Hotel toHotel(
        PlanningContext context,
        String city,
        PlannedDay day,
        Map<String, LiveTravelFactService.HotelFact> hotelFacts
    ) {
        MapPoi poi = day.hotelPoiId() == null
            ? null
            : context.catalog().hotel(day.hotelPoiId()).orElse(null);
        String acc = context.requirements().safeAccommodation();
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(
            acc, context.requirements().safeBudget(), context.totalDays());
        int rangeMid = targetTier.midPrice();
        if (poi == null) {
            return new Hotel(
                city + targetTier.label() + "酒店",
                city + "市中心",
                null,
                targetTier.priceRangeLabel(),
                "4.5",
                "交通便利",
                targetTier.label(),
                rangeMid,
                "",
                "",
                targetTier.label()
            );
        }
        LiveTravelFactService.HotelFact fact = hotelFacts == null ? null : hotelFacts.get(poi.name());
        var brandMatch = HotelBrandCatalog.matchBrand(poi.name());
        String chainBrand = brandMatch.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse("");
        String hotelTier = brandMatch.map(m -> m.tier().label()).orElse(targetTier.label());

        int nightCost;
        String priceLabel;
        if (fact != null && "local_db".equals(fact.priceSource()) && fact.hasPrice()) {
            nightCost = fact.nightlyPrice();
            priceLabel = "¥" + nightCost + "/晚（本站库存实价）";
        } else if (poi.hasRealCost() && poi.cost() >= 80) {
            nightCost = poi.safeCostInt(rangeMid);
            priceLabel = "¥" + nightCost + "/晚（高德参考价）";
        } else if (fact != null && fact.hasPrice()) {
            nightCost = fact.nightlyPrice();
            priceLabel = "¥" + nightCost + "/晚（联网参考价）";
        } else {
            nightCost = ticketPrices.estimateHotelNightlyPrice(city, poi.name(), poi.type(), rangeMid);
            priceLabel = "¥" + nightCost + "/晚（" + (chainBrand.isBlank() ? "同档参考" : hotelTier + "参考") + "）";
        }
        return new Hotel(
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city + "市中心" : poi.address(),
            toLocation(poi),
            priceLabel,
            poi.rating() == null || poi.rating().isBlank() ? "4.5" : poi.rating(),
            poi.distance() == null || poi.distance().isBlank() ? "交通便利" : poi.distance(),
            hotelTier,
            nightCost,
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            chainBrand,
            hotelTier
        );
    }

    private int[] hotelRange(String accommodation) {
        if (accommodation.contains("经济")) {
            return new int[] {200, 350};
        }
        if (accommodation.contains("豪华")) {
            return new int[] {800, 1500};
        }
        if (accommodation.contains("民宿")) {
            return new int[] {250, 500};
        }
        return new int[] {350, 600};
    }

    private TripRequest toRequest(TripRequirements requirements, LocalDate start) {
        int totalDays = Math.max(1, requirements.totalDays());
        return new TripRequest(
            requirements.primaryCity(),
            requirements.safeCities(),
            start.toString(),
            start.plusDays(totalDays - 1L).toString(),
            totalDays,
            requirements.safeBudget(),
            true,
            requirements.safeTransportation(),
            requirements.safeAccommodation(),
            requirements.safePreferences(),
            requirements.safeNotes(),
            "zh",
            requirements.safeTransportMode()
        );
    }

    private String suggestions(QualityReview review, List<PlanDefect> defects) {
        if (review == null) {
            return "已按需求生成初版行程，出行前请确认景点开放时间与天气。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("AI 审核 ").append(review.score()).append(" 分");
        if (review.summary() != null && !review.summary().isBlank()) {
            sb.append("：").append(review.summary());
        }
        int unresolved = defects == null ? 0 : (int) defects.stream().filter(PlanDefect::blocking).count();
        if (unresolved > 0) {
            sb.append("；仍有 ").append(unresolved).append(" 项风险待确认。");
        }
        return sb.toString();
    }

    private String category(MapPoi poi) {
        String type = poi.type() == null ? "" : poi.type();
        String[] parts = type.split(";");
        return parts.length == 0 || parts[parts.length - 1].isBlank() ? "景点" : parts[parts.length - 1];
    }

    private Double ratingValue(MapPoi poi) {
        if (poi.rating() == null || poi.rating().isBlank()) {
            return 4.5;
        }
        try {
            return Double.parseDouble(poi.rating().trim());
        } catch (NumberFormatException ex) {
            return 4.5;
        }
    }

    private String formatDurationHours(int minutes) {
        if (minutes % 60 == 0) {
            return (minutes / 60) + " 小时";
        }
        return String.format(java.util.Locale.ROOT, "%.1f 小时", minutes / 60.0);
    }

    private Location toLocation(MapPoi poi) {
        if (poi == null || poi.location() == null || !poi.location().available()) {
            return null;
        }
        return new Location(poi.location().longitude(), poi.location().latitude());
    }
}
