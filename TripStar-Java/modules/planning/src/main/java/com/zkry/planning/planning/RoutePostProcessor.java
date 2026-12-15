package com.zkry.planning.planning;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
import com.zkry.planning.support.PlanningSignalSupport;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.trip.service.TripRouteEnricherService;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 路线收口（确定性 + 实时高德周边补全）：
 * 1. 同城多日景点重心选酒店（超出理想半径自动调高德周边搜）；
 * 2. 日内最近邻 + 2-opt 顺路排序 + 夜景压后；
 * 3. 餐随景走（午餐贴上午站点、晚餐贴当天末站，超出 2km 自动调高德周边搜并校验营业时间）；
 * 4. 周一闭馆与雨雪天室内跨天互换。
 *
 * <p>在校验与 AI 审核之前执行，确保后续校验与审核看到的都是真实就近的酒店与餐厅。
 */
@Component
public class RoutePostProcessor {

    private static final Logger log = LoggerFactory.getLogger(RoutePostProcessor.class);
    private static final int LUNCH_CHECK_MINUTE = 12 * 60;
    private static final int DINNER_CHECK_MINUTE = 18 * 60 + 30;
    private static final String AMAP_RESTAURANT_TYPE = "050000";
    private static final String AMAP_HOTEL_LUXURY_TYPE = "100102|100103";
    private static final String AMAP_HOTEL_COMFORT_TYPE = "100103|100104|100105";
    private static final String AMAP_HOTEL_BUDGET_TYPE = "100105";
    private static final String AMAP_HOTEL_TYPE = "100000";
    private static final List<String> HOTEL_BLACKLIST = List.of(
        "青旅", "青年旅舍", "青年公寓", "床位", "合租", "日租房", "洗浴", "足浴", "网咖", "棋牌", "钟点"
    );
    private static final List<String> MEAL_NON_MAIN_KEYWORDS = List.of(
        "咖啡", "奶茶", "饮品", "烘焙", "甜品", "便利店", "超市", "酒吧", "清吧", "KTV", "茶室",
        "公司", "电子", "科技", "写字楼", "工厂", "售楼", "医院", "学校", "银行", "物业", "停车场"
    );
    private static final List<String> LUXURY_MEAL_KEYWORDS = List.of(
        "全日餐厅", "自助餐", "行政酒廊", "香格里拉", "丽思卡尔顿", "瑞吉", "四季酒店", "柏悦", "瑰丽"
    );

    @Autowired(required = false)
    private AmapMapContextService amapMapContextService;

    @Autowired(required = false)
    private HolidayCalendarService holidayCalendarService;

    public RoutePostProcessor() {
    }

    public RoutePostProcessor(AmapMapContextService amapMapContextService) {
        this.amapMapContextService = amapMapContextService;
    }

    public PlannedRoute process(PlanningContext context, PlannedRoute route) {
        List<PlannedDay> validDays = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            if (day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()) {
                validDays.add(day);
            }
        }
        // 1. 按同城连续住宿段计算多日景点重心并选定最优酒店（必要时实时周边搜酒店）。
        Map<Integer, String> blockHotels = resolveBlockHotels(context, validDays);

        Set<String> usedMeals = new HashSet<>();
        Set<String> usedMealBrands = new HashSet<>();
        Set<String> usedBreakfasts = new HashSet<>();
        Set<String> usedBreakfastBrands = new HashSet<>();
        Map<String, Map<String, Integer>> usedMealCategoriesByCity = new HashMap<>();
        List<PlannedDay> result = new ArrayList<>();
        for (PlannedDay day : validDays) {
            String city = context.dayCities().get(day.dayIndex());
            String hotelId = blockHotels.getOrDefault(day.dayIndex(), day.hotelPoiId());
            MapPoi hotel = hotelId == null ? null : context.catalog().hotel(hotelId).orElse(null);
            if (hotel == null) {
                hotelId = bestHotelForPoints(context, city, stopPoints(context, day.safeStops()));
                hotel = hotelId == null ? null : context.catalog().hotel(hotelId).orElse(null);
            }
            List<PlannedStop> ordered = order(context, city, day.dayIndex(), day.safeStops(), hotel);
            Map<String, Integer> cityMealCategories = usedMealCategoriesByCity.computeIfAbsent(city, k -> new HashMap<>());
            List<String> meals = pickMeals(context, city, ordered, hotel, day.safeMealPoiIds(),
                usedMeals, usedMealBrands, cityMealCategories);
            String breakfastId = pickBreakfastNearHotel(
                context, city, day.dayIndex(), hotel, usedBreakfasts, usedBreakfastBrands);
            result.add(new PlannedDay(
                day.dayIndex(), ordered, meals, hotelId, day.theme(), day.safeNarrative(), breakfastId));
        }
        applyWeekdayClosureAndWeatherSwaps(context, result);
        spreadHighQueueReservationSpots(context, result);
        return new PlannedRoute(List.copyOf(result), route.strategyId(), route.safeTitle());
    }

    /** 为每个同城连续段计算市区景点重心并择优酒店；若现有候选均偏远则调高德重心周边搜。 */
    private Map<Integer, String> resolveBlockHotels(PlanningContext context, List<PlannedDay> days) {
        Map<Integer, String> resolved = new HashMap<>();
        int start = 0;
        while (start < days.size()) {
            String city = context.dayCities().get(days.get(start).dayIndex());
            int end = start;
            while (end < days.size() && context.dayCities().get(days.get(end).dayIndex()).equals(city)) {
                end++;
            }
            List<PlannedDay> block = days.subList(start, end);
            List<MapPoint> urbanPoints = new ArrayList<>();
            List<MapPoint> allPoints = new ArrayList<>();
            MapPoint cityCenter = context.catalog().center(city);
            for (PlannedDay day : block) {
                for (PlannedStop stop : day.safeStops()) {
                    MapPoint pt = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
                    if (pt != null && pt.available()) {
                        allPoints.add(pt);
                        if (cityCenter == null || !PlanningGeoPolicy.remote(context.drive(), cityCenter, pt)) {
                            urbanPoints.add(pt);
                        }
                    }
                }
            }
            List<MapPoint> anchorPoints = urbanPoints.isEmpty() ? allPoints : urbanPoints;
            MapPoint centroid = centroidOf(anchorPoints, cityCenter);

            String bestId = bestHotelForPoints(context, city, anchorPoints);
            double bestAvgKm = avgDistanceToPoints(context, bestId, anchorPoints);
            HotelBrandCatalog.Tier targetTier = targetHotelTier(context);
            MapPoi bestPoi = bestId == null ? null : context.catalog().hotel(bestId).orElse(null);
            boolean needChainEnrich = targetTier.isChainTier()
                && (bestPoi == null || HotelBrandCatalog.chainPriorityBucket(bestPoi, targetTier) >= 2);

            // 若现有酒店到多日景点平均距离偏远，或当前尚未命中目标/相邻档知名连锁，实时调高德在景点重心周边 3.5km 补搜连锁酒店。
            if (amapMapContextService != null
                && centroid != null
                && centroid.available()
                && !anchorPoints.isEmpty()
                && context.catalog().hotelIds(city).size() < 16
                && (bestId == null || bestAvgKm > PlanningGeoPolicy.hotelCentroidMaxKm() || needChainEnrich)) {
                enrichCentroidHotels(context, city, centroid, targetTier);
                String enrichedBest = bestHotelForPoints(context, city, anchorPoints);
                double enrichedAvgKm = avgDistanceToPoints(context, enrichedBest, anchorPoints);
                if (enrichedBest != null && !enrichedBest.equals(bestId)) {
                    log.info("[PlanV2][PostProcess] 重心周边连锁酒店替换 city={} oldAvgKm={} newAvgKm={} hotel={}",
                        city, String.format("%.1f", bestAvgKm), String.format("%.1f", enrichedAvgKm),
                        context.catalog().hotel(enrichedBest).map(MapPoi::name).orElse(enrichedBest));
                    bestId = enrichedBest;
                    bestAvgKm = enrichedAvgKm;
                }
            }

            // 若原指定酒店比最优重心酒店明显更远，或原酒店为非连锁而重心最优为匹配连锁，统一替换为最优连锁酒店。
            String currentHotel = mostFrequentHotel(context, block);
            String chosen = currentHotel;
            if (chosen == null) {
                chosen = bestId;
            } else if (bestId != null && !bestId.equals(chosen)) {
                double currentAvgKm = avgDistanceToPoints(context, chosen, anchorPoints);
                MapPoi currentPoi = context.catalog().hotel(chosen).orElse(null);
                MapPoi bestCandidatePoi = context.catalog().hotel(bestId).orElse(null);
                boolean upgradeToChain = targetTier.isChainTier()
                    && HotelBrandCatalog.chainPriorityBucket(currentPoi, targetTier)
                        > HotelBrandCatalog.chainPriorityBucket(bestCandidatePoi, targetTier)
                    && bestAvgKm <= PlanningGeoPolicy.hotelCentroidMaxKm() + 2.5;
                if (upgradeToChain || currentAvgKm - bestAvgKm > 2.0
                    || currentAvgKm > PlanningGeoPolicy.hotelCentroidMaxKm() + 2.0) {
                    log.info("[PlanV2][PostProcess] 酒店按重心与连锁优先纠偏 city={} from={}({}km) to={}({}km)",
                        city,
                        context.catalog().hotel(chosen).map(MapPoi::name).orElse(chosen),
                        String.format("%.1f", currentAvgKm),
                        context.catalog().hotel(bestId).map(MapPoi::name).orElse(bestId),
                        String.format("%.1f", bestAvgKm));
                    chosen = bestId;
                }
            }
            if (chosen != null) {
                for (PlannedDay day : block) {
                    resolved.put(day.dayIndex(), chosen);
                }
            }
            start = end;
        }
        return resolved;
    }

    private void enrichCentroidHotels(
        PlanningContext context,
        String city,
        MapPoint centroid,
        HotelBrandCatalog.Tier targetTier
    ) {
        String acc = context.requirements() == null ? "" : context.requirements().safeAccommodation();
        boolean allowHostel = acc.contains("青旅") || acc.contains("床位");
        String broadType = targetTier == HotelBrandCatalog.Tier.HOMESTAY ? AMAP_HOTEL_TYPE : "100100";
        try {
            // 1. 先查 1 次重心 3.5km 全量周边酒店（单次调用返回多品牌，覆盖全部 32 个连锁品牌且节省 QPS）。
            List<MapPoi> nearby = new ArrayList<>(
                amapMapContextService.searchPoisAround(city, centroid, 3500, broadType, "", 20));
            // 2. 若周边全量里未直接命中目标档连锁，再补查目标档核心单品牌关键词。
            if (targetTier.isChainTier()
                && nearby.stream().noneMatch(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier) == 0)) {
                for (String kw : HotelBrandCatalog.aroundSearchKeywords(targetTier)) {
                    List<MapPoi> hit = amapMapContextService.searchPoisAround(city, centroid, 3500, "100100", kw, 4);
                    nearby.addAll(hit);
                    if (nearby.stream().anyMatch(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier) == 0)) {
                        break;
                    }
                }
            }
            for (MapPoi poi : nearby) {
                if (poi == null || poi.name() == null || poi.name().isBlank()
                    || poi.location() == null || !poi.location().available()) {
                    continue;
                }
                if (!allowHostel && HOTEL_BLACKLIST.stream().anyMatch(bad -> poi.name().contains(bad))) {
                    continue;
                }
                if (avoided(context, poi) || hotelAlreadyInCatalog(context, city, poi)) {
                    continue;
                }
                context.catalog().addHotel(city, poi);
            }
        } catch (Exception ex) {
            log.debug("[PlanV2][PostProcess] 重心周边酒店检索失败，沿用已有候选 city={} reason={}", city, ex.getMessage());
        }
    }

    private HotelBrandCatalog.Tier targetHotelTier(PlanningContext context) {
        if (context == null || context.requirements() == null) {
            return HotelBrandCatalog.Tier.MID;
        }
        return HotelBrandCatalog.resolveEffectiveTier(
            context.requirements().safeAccommodation(),
            context.requirements().safeBudget(),
            context.totalDays()
        );
    }

    private boolean hotelAlreadyInCatalog(PlanningContext context, String city, MapPoi candidate) {
        String norm = brand(candidate.name());
        for (String id : context.catalog().hotelIds(city)) {
            MapPoi existing = context.catalog().hotel(id).orElse(null);
            if (existing == null) {
                continue;
            }
            if (!candidate.amapId().isBlank() && candidate.amapId().equals(existing.amapId())) {
                return true;
            }
            if (norm.equals(brand(existing.name())) && GeoUtils.km(existing.location(), candidate.location()) <= 0.1) {
                return true;
            }
        }
        return false;
    }

    private String mostFrequentHotel(PlanningContext context, List<PlannedDay> block) {
        Map<String, Integer> counts = new HashMap<>();
        for (PlannedDay day : block) {
            String h = day.hotelPoiId();
            if (h != null && context.catalog().hotel(h).isPresent()) {
                counts.merge(h, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
            .max(Map.Entry.comparingByValue())
            .map(Map.Entry::getKey)
            .orElse(null);
    }

    private MapPoint centroidOf(List<MapPoint> points, MapPoint fallback) {
        if (points == null || points.isEmpty()) {
            return fallback;
        }
        double lng = 0;
        double lat = 0;
        int count = 0;
        for (MapPoint pt : points) {
            if (pt != null && pt.available()) {
                lng += pt.longitude();
                lat += pt.latitude();
                count++;
            }
        }
        return count == 0 ? fallback : new MapPoint(lng / count, lat / count);
    }

    private double avgDistanceToPoints(PlanningContext context, String hotelId, List<MapPoint> points) {
        if (hotelId == null || points == null || points.isEmpty()) {
            return Double.MAX_VALUE;
        }
        MapPoi hotel = context.catalog().hotel(hotelId).orElse(null);
        if (hotel == null || hotel.location() == null || !hotel.location().available()) {
            return Double.MAX_VALUE;
        }
        double sum = 0;
        for (MapPoint pt : points) {
            sum += GeoUtils.km(hotel.location(), pt);
        }
        return sum / points.size();
    }

    private List<MapPoint> stopPoints(PlanningContext context, List<PlannedStop> stops) {
        List<MapPoint> pts = new ArrayList<>();
        for (PlannedStop stop : stops) {
            context.catalog().attraction(stop.poiId())
                .map(MapPoi::location)
                .filter(MapPoint::available)
                .ifPresent(pts::add);
        }
        return pts;
    }

    /**
     * 跨天智能纠偏：
     * 1. 全周闭馆保护：支持周一博物馆闭馆及实时核验出的周二~周日闭馆日（法定节假日自动豁免），自动与同城不冲突的天次互换；
     * 2. 雨雪天室内前置：若同城某天实时预报有雨雪（排除去年同期历史气候），自动把含更多室内展馆且不触发闭馆的天次换到雨天。
     */
    private void applyWeekdayClosureAndWeatherSwaps(PlanningContext context, List<PlannedDay> days) {
        if (days.size() <= 1 || context.requirements() == null) {
            return;
        }
        LocalDate start;
        try {
            start = LocalDate.parse(context.requirements().safeStartDate());
        } catch (Exception ex) {
            return;
        }

        // 1. 全周闭馆日跨天互换（覆盖周一闭馆 + 实时核验的周二~周日闭馆，法定假期不误换）
        for (int i = 0; i < days.size(); i++) {
            int dayIdxI = days.get(i).dayIndex();
            String cityI = context.dayCities().get(dayIdxI);
            if (!hasClosedStopOnDay(context, days.get(i), cityI, dayIdxI, start.plusDays(dayIdxI))) {
                continue;
            }
            for (int j = 0; j < days.size(); j++) {
                if (i == j) {
                    continue;
                }
                int dayIdxJ = days.get(j).dayIndex();
                String cityJ = context.dayCities().get(dayIdxJ);
                if (!cityI.equals(cityJ)) {
                    continue;
                }
                LocalDate dateI = start.plusDays(dayIdxI);
                LocalDate dateJ = start.plusDays(dayIdxJ);
                if (!hasClosedStopOnDay(context, days.get(j), cityI, dayIdxI, dateI)
                    && !hasClosedStopOnDay(context, days.get(i), cityJ, dayIdxJ, dateJ)) {
                    swapDayContents(days, i, j);
                    break;
                }
            }
        }

        // 2. 雨雪天优先安排室内场馆（同时保证互换后不引入闭馆冲突）
        for (int i = 0; i < days.size(); i++) {
            int dayIdxI = days.get(i).dayIndex();
            String cityI = context.dayCities().get(dayIdxI);
            LocalDate dateI = start.plusDays(dayIdxI);
            if (!isRainyDate(context, cityI, dateI.toString())) {
                continue;
            }
            int indoorI = countIndoorStops(context, days.get(i));
            for (int j = 0; j < days.size(); j++) {
                if (i == j) {
                    continue;
                }
                int dayIdxJ = days.get(j).dayIndex();
                String cityJ = context.dayCities().get(dayIdxJ);
                LocalDate dateJ = start.plusDays(dayIdxJ);
                if (!cityI.equals(cityJ) || isRainyDate(context, cityJ, dateJ.toString())) {
                    continue;
                }
                if (hasClosedStopOnDay(context, days.get(j), cityI, dayIdxI, dateI)
                    || hasClosedStopOnDay(context, days.get(i), cityJ, dayIdxJ, dateJ)) {
                    continue;
                }
                if (countIndoorStops(context, days.get(j)) > indoorI) {
                    swapDayContents(days, i, j);
                    break;
                }
            }
        }
    }

    /**
     * 强预约/高排队热门场馆防扎堆：
     * 1. 若同城某天塞入 ≥2 个强预约大馆（如故宫+国博、拙政园+苏博）而另一天为 0 个，在不大绕路（增量 ≤5km）且不引发闭馆的前提下跨天互换 1 站；
     * 2. 若同一天仍有 ≥2 个强预约大馆且 ≥3 站，避免把两个强预约大馆连续紧贴排在上午前两站。
     */
    private void spreadHighQueueReservationSpots(PlanningContext context, List<PlannedDay> days) {
        if (days.size() < 2) {
            return;
        }
        LocalDate start = context.dateOfDay(0);
        for (int i = 0; i < days.size(); i++) {
            PlannedDay dayI = days.get(i);
            String cityI = context.dayCities().get(dayI.dayIndex());
            List<Integer> hqIndices = highQueueIndices(context, cityI, dayI);
            if (hqIndices.size() < 2) {
                continue;
            }
            boolean swappedAcross = false;
            for (int j = 0; j < days.size() && !swappedAcross; j++) {
                if (i == j) {
                    continue;
                }
                PlannedDay dayJ = days.get(j);
                String cityJ = context.dayCities().get(dayJ.dayIndex());
                if (!cityI.equals(cityJ)) {
                    continue;
                }
                if (!highQueueIndices(context, cityJ, dayJ).isEmpty() || dayJ.safeStops().isEmpty()) {
                    continue;
                }
                // 尝试把 dayI 的第 2 个强预约景点与 dayJ 的 1 个普通景点互换
                int idxI = hqIndices.get(1);
                PlannedStop moveOut = dayI.safeStops().get(idxI);
                MapPoi outPoi = context.catalog().attraction(moveOut.poiId()).orElse(null);
                if (outPoi == null || (start != null && isClosedPoi(context, cityJ, dayJ.dayIndex(), start.plusDays(dayJ.dayIndex()), outPoi))) {
                    continue;
                }
                MapPoi hotelI = dayI.hotelPoiId() == null ? null : context.catalog().hotel(dayI.hotelPoiId()).orElse(null);
                MapPoi hotelJ = dayJ.hotelPoiId() == null ? null : context.catalog().hotel(dayJ.hotelPoiId()).orElse(null);
                double beforeKm = pathKm(context, dayI.safeStops(), hotelI) + pathKm(context, dayJ.safeStops(), hotelJ);

                for (int idxJ = 0; idxJ < dayJ.safeStops().size(); idxJ++) {
                    PlannedStop moveIn = dayJ.safeStops().get(idxJ);
                    MapPoi inPoi = context.catalog().attraction(moveIn.poiId()).orElse(null);
                    if (inPoi == null || (start != null && isClosedPoi(context, cityI, dayI.dayIndex(), start.plusDays(dayI.dayIndex()), inPoi))) {
                        continue;
                    }
                    List<PlannedStop> newI = new ArrayList<>(dayI.safeStops());
                    List<PlannedStop> newJ = new ArrayList<>(dayJ.safeStops());
                    newI.set(idxI, new PlannedStop(moveIn.poiId()));
                    newJ.set(idxJ, new PlannedStop(moveOut.poiId()));
                    double afterKm = pathKm(context, newI, hotelI) + pathKm(context, newJ, hotelJ);
                    if (afterKm <= beforeKm + 5.0) {
                        days.set(i, new PlannedDay(dayI.dayIndex(), List.copyOf(newI), dayI.safeMealPoiIds(),
                            dayI.hotelPoiId(), dayI.theme(), dayI.safeNarrative(), dayI.safeBreakfastPoiId()));
                        days.set(j, new PlannedDay(dayJ.dayIndex(), List.copyOf(newJ), dayJ.safeMealPoiIds(),
                            dayJ.hotelPoiId(), dayJ.theme(), dayJ.safeNarrative(), dayJ.safeBreakfastPoiId()));
                        swappedAcross = true;
                        log.info("[PlanV2][PostProcess] 强预约大馆跨天分散 city={} Day{}<->Day{} spot={}",
                            cityI, dayI.dayIndex() + 1, dayJ.dayIndex() + 1, outPoi.name());
                        break;
                    }
                }
            }
        }
    }

    private List<Integer> highQueueIndices(PlanningContext context, String city, PlannedDay day) {
        List<Integer> indices = new ArrayList<>();
        List<PlannedStop> stops = day.safeStops();
        for (int i = 0; i < stops.size(); i++) {
            MapPoi poi = context.catalog().attraction(stops.get(i).poiId()).orElse(null);
            if (poi != null && PlanningSignalSupport.isHighQueueReservationSpot(poi, context.spotFact(city, poi.name()))) {
                indices.add(i);
            }
        }
        return indices;
    }

    private void swapDayContents(List<PlannedDay> days, int i, int j) {
        PlannedDay a = days.get(i);
        PlannedDay b = days.get(j);
        days.set(i, new PlannedDay(a.dayIndex(), b.safeStops(), b.safeMealPoiIds(), a.hotelPoiId(), b.theme(), b.safeNarrative(), a.safeBreakfastPoiId()));
        days.set(j, new PlannedDay(b.dayIndex(), a.safeStops(), a.safeMealPoiIds(), b.hotelPoiId(), a.theme(), a.safeNarrative(), b.safeBreakfastPoiId()));
    }

    private boolean isStatutoryHoliday(PlanningContext context, int dayIndex, LocalDate date) {
        if (context.isStatutoryHoliday(dayIndex)) {
            return true;
        }
        return holidayCalendarService != null && date != null && holidayCalendarService.lookup(date).statutoryHoliday();
    }

    private boolean hasClosedStopOnDay(
        PlanningContext context,
        PlannedDay day,
        String city,
        int targetDayIndex,
        LocalDate targetDate
    ) {
        for (PlannedStop stop : day.safeStops()) {
            MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
            if (poi != null && isClosedPoi(context, city, targetDayIndex, targetDate, poi)) {
                return true;
            }
        }
        return false;
    }

    private boolean isClosedPoi(
        PlanningContext context,
        String city,
        int targetDayIndex,
        LocalDate targetDate,
        MapPoi poi
    ) {
        if (poi == null || targetDate == null) {
            return false;
        }
        var fact = context.spotFact(city, poi.name());
        String closedDays = fact != null && fact.closedDays() != null ? fact.closedDays() : "";
        if (isStatutoryHoliday(context, targetDayIndex, targetDate) && !closedDays.contains("节假日闭馆")) {
            return false;
        }
        if (HolidayCalendarService.matchesClosedDays(targetDate.getDayOfWeek(), closedDays)) {
            return true;
        }
        String hours = context.effectiveOpenHours(city, poi);
        if (HolidayCalendarService.matchesClosedDays(targetDate.getDayOfWeek(), hours)) {
            return true;
        }
        return targetDate.getDayOfWeek() == DayOfWeek.MONDAY
            && HolidayCalendarService.isLikelyMondayClosed(poi.name(), hours);
    }

    private int countIndoorStops(PlanningContext context, PlannedDay day) {
        return (int) day.safeStops().stream()
            .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
            .filter(p -> p != null && (PlanningSignalSupport.isIndoorFriendly(p)
                || TripRouteEnricherService.isIndoor(p.name(), p.type())))
            .count();
    }

    private boolean isRainyDate(PlanningContext context, String city, String isoDate) {
        if (context.mapContext() == null) {
            return false;
        }
        for (MapCityContext mc : context.mapContext().safeCities()) {
            if (mc != null && city.equals(mc.city())) {
                for (MapWeatherForecast f : mc.safeWeatherForecasts()) {
                    if (f != null && isoDate.equals(f.date())) {
                        // 去年同期历史气候仅作参考，不触发硬性跨天重排
                        if ("historical".equals(f.safeSource())) {
                            return false;
                        }
                        String w = (f.dayWeather() == null ? "" : f.dayWeather());
                        if (w.contains("雨") || w.contains("雪")) {
                            return true;
                        }
                        return f.precipProb() != null && f.precipProb() >= 60;
                    }
                }
            }
        }
        return false;
    }

    /** 最近邻 + 2-opt（含回酒店），减少折返。 */
    private List<PlannedStop> order(PlanningContext context, String city, int dayIndex, List<PlannedStop> stops, MapPoi hotel) {
        if (stops.size() <= 1) {
            return stops;
        }
        List<PlannedStop> remaining = new ArrayList<>(stops);
        List<PlannedStop> ordered = new ArrayList<>();
        MapPoint current = hotel == null ? null : hotel.location();
        while (!remaining.isEmpty()) {
            PlannedStop best = remaining.getFirst();
            double bestKm = Double.MAX_VALUE;
            for (PlannedStop stop : remaining) {
                MapPoint point = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
                double km = current == null || point == null ? 0 : GeoUtils.km(current, point);
                if (km < bestKm) {
                    bestKm = km;
                    best = stop;
                }
            }
            remaining.remove(best);
            ordered.add(best);
            current = context.catalog().attraction(best.poiId()).map(MapPoi::location).orElse(current);
        }
        // 2-opt：反转区段后总路程更短才接受。
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < ordered.size() - 1; i++) {
                for (int j = i + 1; j < ordered.size(); j++) {
                    double before = pathKm(context, ordered, hotel);
                    List<PlannedStop> candidate = new ArrayList<>(ordered);
                    Collections.reverse(candidate.subList(i, j + 1));
                    if (pathKm(context, candidate, hotel) + 0.01 < before) {
                        ordered = candidate;
                        changed = true;
                    }
                }
            }
        }
        // 夜景地标与晚间微醺业态（夜市/外滩/洪崖洞/酒吧/清吧/Livehouse等）自动压后到当天最后，避免上午逛夜市或白天去酒吧。
        List<PlannedStop> daySpots = new ArrayList<>();
        List<PlannedStop> nightSpots = new ArrayList<>();
        for (PlannedStop stop : ordered) {
            MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
            String name = poi == null ? "" : poi.name();
            boolean isNightlife = "nightlife".equals(PlanningContext.classifyActivityKind(poi));
            if (isNightlife || TripRouteEnricherService.isNightSpot(name)) {
                nightSpots.add(stop);
            } else {
                daySpots.add(stop);
            }
        }
        // 日间站点优化：1) 早闭馆站点（<=17:30 闭园，含季节性闭园）尽量前置；2) 若无夜游站且末站距酒店 >=6km 且显著远于首站，反转走「先远后近」方便傍晚就近返程。
        if (daySpots.size() >= 2) {
            applyEarlyCloseFirst(context, city, daySpots, hotel);
            if (nightSpots.isEmpty() && hotel != null && hotel.location() != null && hotel.location().available()) {
                applyFarToNearIfEveningFar(context, city, daySpots, hotel);
            }
        }
        daySpots.addAll(nightSpots);
        // 若日内景点顺序与原列表不同，清空原显式时间段，避免重排后时间倒挂触发时间轴冲突。
        boolean orderChanged = daySpots.size() == stops.size();
        if (orderChanged) {
            orderChanged = false;
            for (int i = 0; i < stops.size(); i++) {
                if (!stops.get(i).poiId().equals(daySpots.get(i).poiId())) {
                    orderChanged = true;
                    break;
                }
            }
        }
        if (orderChanged) {
            daySpots = new ArrayList<>(daySpots.stream().map(s -> new PlannedStop(s.poiId())).toList());
        }
        // 首站开园较晚（如 10:00~11:00）且未指定时间或早于开园时间时，自动对齐到开园入场（转场日不向前拉回）。
        if (!daySpots.isEmpty()) {
            PlannedStop first = daySpots.getFirst();
            MapPoi firstPoi = context.catalog().attraction(first.poiId()).orElse(null);
            int dayBaseStart = context.transferStartMinute(dayIndex);
            if (firstPoi != null) {
                String openText = context.effectiveOpenHours(city, firstPoi);
                Integer openStart = TimelineJudge.firstOpenStartMinute(openText);
                if (openStart != null && openStart > Math.max(9 * 60 + 30, dayBaseStart) && openStart <= 11 * 60
                    && (!first.hasTime() || first.startMinute() < openStart)) {
                    int duration = first.hasTime()
                        ? Math.max(60, first.endMinute() - first.startMinute())
                        : 120;
                    daySpots.set(0, new PlannedStop(first.poiId(), openStart, openStart + duration));
                }
            }
        }
        return List.copyOf(daySpots);
    }

    private double pathKm(PlanningContext context, List<PlannedStop> stops, MapPoi hotel) {
        double total = 0;
        MapPoint current = hotel == null ? null : hotel.location();
        for (PlannedStop stop : stops) {
            MapPoint point = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
            if (current != null && point != null) {
                total += GeoUtils.km(current, point);
            }
            current = point;
        }
        if (current != null && hotel != null) {
            total += GeoUtils.km(current, hotel.location());
        }
        return total;
    }

    /** 明确 <=17:30 闭馆的景点（博物馆/寺庙及冬季早闭园）在不引入 >3km 绕路的前提下提前到晚闭景点之前。 */
    private void applyEarlyCloseFirst(PlanningContext context, String city, List<PlannedStop> daySpots, MapPoi hotel) {
        List<PlannedStop> earlyClose = new ArrayList<>();
        List<PlannedStop> regular = new ArrayList<>();
        for (PlannedStop stop : daySpots) {
            if (isEarlyClose(context, city, stop)) {
                earlyClose.add(stop);
            } else {
                regular.add(stop);
            }
        }
        if (earlyClose.isEmpty() || regular.isEmpty()) {
            return;
        }
        List<PlannedStop> candidate = new ArrayList<>(daySpots.size());
        candidate.addAll(earlyClose);
        candidate.addAll(regular);
        if (pathKm(context, candidate, hotel) <= pathKm(context, daySpots, hotel) + 3.0) {
            daySpots.clear();
            daySpots.addAll(candidate);
        }
    }

    /**
     * 若日间末站距酒店 >=6km 且比首站远 >=2.5km，且反转后总回路不增加、也不破坏早闭先游原则，
     * 则改为「先远后近」，让傍晚和晚餐落在更靠近酒店的站点，缩短夜间疲惫返程。
     */
    private void applyFarToNearIfEveningFar(PlanningContext context, String city, List<PlannedStop> daySpots, MapPoi hotel) {
        MapPoint firstPt = context.catalog().attraction(daySpots.getFirst().poiId()).map(MapPoi::location).orElse(null);
        MapPoint lastPt = context.catalog().attraction(daySpots.getLast().poiId()).map(MapPoi::location).orElse(null);
        if (firstPt == null || lastPt == null || !firstPt.available() || !lastPt.available()) {
            return;
        }
        double firstKm = GeoUtils.km(hotel.location(), firstPt);
        double lastKm = GeoUtils.km(hotel.location(), lastPt);
        if (lastKm < 6.0 || lastKm - firstKm < 2.5) {
            return;
        }
        // 不把早闭馆景点翻到末尾，避免下午闭馆吃闭门羹。
        if (isEarlyClose(context, city, daySpots.getFirst()) && !isEarlyClose(context, city, daySpots.getLast())) {
            return;
        }
        List<PlannedStop> reversed = new ArrayList<>(daySpots);
        Collections.reverse(reversed);
        if (pathKm(context, reversed, hotel) <= pathKm(context, daySpots, hotel) + 0.5) {
            daySpots.clear();
            daySpots.addAll(reversed);
        }
    }

    private boolean isEarlyClose(PlanningContext context, String city, PlannedStop stop) {
        MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
        if (poi == null) {
            return false;
        }
        String openText = context.effectiveOpenHours(city, poi);
        if (openText == null || openText.isBlank()) {
            return false;
        }
        Integer closeMin = TimelineJudge.lastCloseMinute(openText);
        return closeMin != null && closeMin <= 17 * 60 + 30;
    }

    /** 保留 AI 给出的合法午晚餐，缺失时午餐贴第一站、晚餐贴酒店；同一天品牌不重复。 */
    /**
     * 餐随景走（在校验与 AI 审核之前完成）：
     * - 午餐锚定上午首站（<=2km），晚餐锚定当天末站（远郊非夜游日回锚酒店周边，避免晚间长途返程）；
     * - 同城跨天对相同小吃/主菜系品类软惩罚防重复（如避免连吃两顿水盆羊肉/泡馍）；
     * - 若现有候选目录在锚点 2km 内无合适餐厅，实时调高德周边 1.8km 搜正餐并写入候选目录。
     */
    private List<String> pickMeals(
        PlanningContext context,
        String city,
        List<PlannedStop> stops,
        MapPoi hotel,
        List<String> suggested,
        Set<String> usedMeals,
        Set<String> globalUsedBrands,
        Map<String, Integer> usedCategories
    ) {
        MapPoint cityCenter = context.catalog().center(city);
        MapPoint firstStop = stops.isEmpty()
            ? null
            : context.catalog().attraction(stops.getFirst().poiId()).map(MapPoi::location).orElse(null);
        MapPoi lastPoi = stops.isEmpty()
            ? null
            : context.catalog().attraction(stops.getLast().poiId()).orElse(null);
        // 若末站为晚间酒吧/清吧（餐后去喝酒），晚餐锚点优先贴倒数第二站或该酒吧周边，避免正餐逻辑与酒吧错位。
        MapPoi dinnerTargetPoi = lastPoi;
        if (stops.size() >= 2 && "nightlife".equals(PlanningContext.classifyActivityKind(lastPoi))) {
            MapPoi prevPoi = context.catalog().attraction(stops.get(stops.size() - 2).poiId()).orElse(null);
            if (prevPoi != null && prevPoi.location() != null && prevPoi.location().available()) {
                dinnerTargetPoi = prevPoi;
            }
        }
        MapPoint lastStop = dinnerTargetPoi == null ? null : dinnerTargetPoi.location();
        MapPoint hotelPt = hotel == null ? null : hotel.location();

        boolean farSuburbReturn = hotelPt != null && hotelPt.available()
            && lastStop != null && lastStop.available()
            && GeoUtils.km(hotelPt, lastStop) > 15.0
            && !TripRouteEnricherService.isNightSpot(dinnerTargetPoi.name());

        MapPoint lunchAnchor = firstStop != null ? firstStop : (hotelPt != null ? hotelPt : cityCenter);
        MapPoint dinnerAnchor = (stops.size() >= 2 && lastStop != null && !farSuburbReturn)
            ? lastStop
            : (hotelPt != null ? hotelPt : (lastStop != null ? lastStop : lunchAnchor));

        Set<String> dayBrands = new LinkedHashSet<>();
        List<String> result = new ArrayList<>();

        String suggestedLunch = suggested.size() >= 1 ? suggested.get(0) : null;
        String suggestedDinner = suggested.size() >= 2 ? suggested.get(1) : null;

        String lunch = resolveMealForSlot(
            context, city, lunchAnchor, suggestedLunch, LUNCH_CHECK_MINUTE,
            usedMeals, globalUsedBrands, dayBrands, usedCategories, null
        );
        if (lunch != null) {
            result.add(lunch);
        }
        String dinner = resolveMealForSlot(
            context, city, dinnerAnchor, suggestedDinner, DINNER_CHECK_MINUTE,
            usedMeals, globalUsedBrands, dayBrands, usedCategories, lunch
        );
        if (dinner != null) {
            result.add(dinner);
        }
        return result;
    }

    private static final List<String> BREAKFAST_KEYWORDS = List.of(
        "早餐", "早点", "早茶", "汤包", "小笼", "豆浆", "油条", "包子", "馄饨", "锅贴",
        "面馆", "米粉", "米线", "粥", "肠粉", "生煎", "煎饼", "烘焙", "面包", "茶餐厅",
        "肯德基", "麦当劳", "永和大王", "星巴克", "瑞幸", "咖啡"
    );

    private static final List<String> BREAKFAST_EXCLUDED_KEYWORDS = List.of(
        "酒吧", "清吧", "酒馆", "小酒馆", "LiveHouse", "夜宵", "宵夜", "烧烤", "烤肉",
        "串串", "火锅", "海鲜大排档", "大排档", "KTV", "会所", "足浴", "水疗", "剧本杀"
    );

    /**
     * 酒店旁就近选早餐（优先步行 500m 内，最远 1.2km/兜底 1.5km，跨天品牌不重样）；
     * 晚到跨城转场日（10:30 后抵城）自动跳过早餐。
     */
    private String pickBreakfastNearHotel(
        PlanningContext context,
        String city,
        int dayIndex,
        MapPoi hotel,
        Set<String> usedBreakfasts,
        Set<String> usedBreakfastBrands
    ) {
        if (hotel == null || hotel.location() == null || !hotel.location().available()) {
            return "";
        }
        // 晚到跨城转场日（10:30 后抵城）不在目的地另排早餐
        if (context.transferStartMinute(dayIndex) >= 10 * 60 + 30) {
            return "";
        }
        MapPoint hotelPt = hotel.location();
        if (amapMapContextService != null) {
            try {
                // 1) 紧贴酒店 600m 内单关键词精准召回（避免高德多词空格 AND 查询返回空）
                List<MapPoi> around = new ArrayList<>();
                around.addAll(amapMapContextService.searchPoisAround(
                    city, hotelPt, 600, AMAP_RESTAURANT_TYPE, "早餐", 6));
                around.addAll(amapMapContextService.searchPoisAround(
                    city, hotelPt, 600, AMAP_RESTAURANT_TYPE, "早茶", 4));
                if (around.size() < 3) {
                    around.addAll(amapMapContextService.searchPoisAround(
                        city, hotelPt, 800, AMAP_RESTAURANT_TYPE, "包子", 5));
                    around.addAll(amapMapContextService.searchPoisAround(
                        city, hotelPt, 800, AMAP_RESTAURANT_TYPE, "面馆", 5));
                }
                if (around.isEmpty()) {
                    around.addAll(amapMapContextService.searchPoisAround(
                        city, hotelPt, 1200, AMAP_RESTAURANT_TYPE, "小吃", 8));
                }
                for (MapPoi poi : around) {
                    if (poi == null || poi.name() == null || poi.name().isBlank()
                        || poi.location() == null || !poi.location().available()) {
                        continue;
                    }
                    if (!avoided(context, poi)
                        && !isNonRestaurantEntity(poi)
                        && !restaurantAlreadyInCatalog(context, city, poi)) {
                        context.catalog().addRestaurant(city, poi);
                    }
                }
            } catch (Exception ex) {
                log.debug("[PlanV2][PostProcess] 酒店旁早餐周边检索跳过 city={} reason={}", city, ex.getMessage());
            }
        }
        int breakfastCheckMin = resolveBreakfastCheckMinute(context, dayIndex);
        String bestId = selectBestBreakfastCandidate(
            context, city, hotelPt, breakfastCheckMin, 1.2, usedBreakfasts, usedBreakfastBrands);
        if (bestId == null) {
            bestId = selectBestBreakfastCandidate(
                context, city, hotelPt, breakfastCheckMin, 1.5, usedBreakfasts, usedBreakfastBrands);
        }
        if (bestId != null) {
            usedBreakfasts.add(bestId);
            context.catalog().restaurant(bestId).ifPresent(p -> usedBreakfastBrands.add(brand(p.name())));
            return bestId;
        }
        return "";
    }

    private int resolveBreakfastCheckMinute(PlanningContext context, int dayIndex) {
        int start = context == null ? 9 * 60 : context.transferStartMinute(dayIndex);
        // 若用户指定晚起（如 10:30 出发），早餐顺延至出发前约 45 分钟；默认 08:15
        return Math.max(7 * 60 + 30, Math.min(10 * 60, start - 45));
    }

    private String selectBestBreakfastCandidate(
        PlanningContext context,
        String city,
        MapPoint hotelPt,
        int checkMinute,
        double maxKm,
        Set<String> usedBreakfasts,
        Set<String> usedBreakfastBrands
    ) {
        String bestId = null;
        double bestScore = Double.MAX_VALUE;
        for (String id : context.catalog().restaurantIds(city)) {
            if (usedBreakfasts.contains(id)) {
                continue;
            }
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi == null || poi.location() == null || !poi.location().available()) {
                continue;
            }
            if (isNonRestaurantEntity(poi) || avoided(context, poi) || isBreakfastExcluded(poi)) {
                continue;
            }
            double km = GeoUtils.km(hotelPt, poi.location());
            if (km > maxKm) {
                continue;
            }
            String b = brand(poi.name());
            if (usedBreakfastBrands.contains(b)) {
                continue;
            }
            if (!isOpenAtMinute(poi, checkMinute)) {
                continue;
            }
            String text = (poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type());
            boolean looksBreakfast = BREAKFAST_KEYWORDS.stream().anyMatch(text::contains);
            double proximityBonus = km <= 0.4 ? -1.5 : (km <= 0.7 ? -0.8 : 0.0);
            double dietaryPenalty = violatesDietaryRestrictions(context, poi) ? 15.0 : 0.0;
            double score = km * 3.0 + proximityBonus + dietaryPenalty
                - (looksBreakfast ? 1.4 : 0.0)
                - parseRating(poi.rating()) * 0.2;
            if (score < bestScore) {
                bestScore = score;
                bestId = id;
            }
        }
        return bestId;
    }

    private boolean isBreakfastExcluded(MapPoi poi) {
        String text = ((poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type())).toLowerCase(java.util.Locale.ROOT);
        for (String kw : BREAKFAST_EXCLUDED_KEYWORDS) {
            if (text.contains(kw.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private String resolveMealForSlot(
        PlanningContext context,
        String city,
        MapPoint anchor,
        String suggestedId,
        int checkMinute,
        Set<String> usedMeals,
        Set<String> globalUsedBrands,
        Set<String> dayBrands,
        Map<String, Integer> usedCategories,
        String excludeId
    ) {
        double maxAnchorKm = PlanningGeoPolicy.mealAnchorMaxKm();
        List<String> candidates = context.catalog().restaurantIds(city);

        // 1. 仅在 AI 推荐餐厅距锚点足够近且未撞品牌、营业正常时保留；若同城品类已重复，先看近处是否有差异化品类。
        if (suggestedId != null && !suggestedId.equals(excludeId) && candidates.contains(suggestedId)) {
            MapPoi suggestedPoi = context.catalog().restaurant(suggestedId).orElse(null);
            if (suggestedPoi != null) {
                String b = brand(suggestedPoi.name());
                String cat = mealCategoryKey(suggestedPoi);
                double km = anchor == null ? 0 : GeoUtils.km(anchor, suggestedPoi.location());
                boolean openOk = isOpenAtMinute(suggestedPoi, checkMinute);
                boolean budgetOk = !isOverMealBudget(context, suggestedPoi);
                boolean withinRange = anchor == null || km <= maxAnchorKm + 0.5 || amapMapContextService == null;
                boolean categoryRepeated = !cat.isBlank() && usedCategories.getOrDefault(cat, 0) > 0;
                if (!usedMeals.contains(suggestedId) && !dayBrands.contains(b) && openOk && budgetOk && withinRange) {
                    if (!categoryRepeated) {
                        recordPickedMeal(suggestedId, suggestedPoi, usedMeals, globalUsedBrands, dayBrands, usedCategories);
                        return suggestedId;
                    }
                    String alt = pickNearbyRestaurant(
                        context, candidates, anchor, checkMinute, maxAnchorKm, true,
                        usedMeals, globalUsedBrands, dayBrands, usedCategories, excludeId);
                    if (alt != null) {
                        MapPoi altPoi = context.catalog().restaurant(alt).orElse(null);
                        if (altPoi != null && mealCategoryKey(altPoi).isBlank()
                            || (altPoi != null && usedCategories.getOrDefault(mealCategoryKey(altPoi), 0) == 0)) {
                            recordPickedMeal(alt, altPoi, usedMeals, globalUsedBrands, dayBrands, usedCategories);
                            return alt;
                        }
                    }
                    recordPickedMeal(suggestedId, suggestedPoi, usedMeals, globalUsedBrands, dayBrands, usedCategories);
                    return suggestedId;
                }
            }
        }

        // 2. 先在当前目录内找距锚点 <= 2.0km、预算匹配且营业正常的未使用餐厅。
        String localBest = pickNearbyRestaurant(
            context, candidates, anchor, checkMinute, maxAnchorKm, true,
            usedMeals, globalUsedBrands, dayBrands, usedCategories, excludeId);

        // 3. 若目录内 2km 范围没有预算匹配的合适餐厅，实时调高德周边 1.8km 搜索正餐并写入目录。
        if (localBest == null && amapMapContextService != null && anchor != null && anchor.available()) {
            enrichNearbyRestaurants(context, city, anchor);
            candidates = context.catalog().restaurantIds(city);
            localBest = pickNearbyRestaurant(
                context, candidates, anchor, checkMinute, maxAnchorKm + 0.5, true,
                usedMeals, globalUsedBrands, dayBrands, usedCategories, excludeId);
        }

        // 4. 兜底：先放宽预算（仍限 2.5km 内），再放宽距离（优先预算内），最后任意最近。
        if (localBest == null) {
            localBest = pickNearbyRestaurant(
                context, candidates, anchor, checkMinute, maxAnchorKm + 0.5, false,
                usedMeals, globalUsedBrands, dayBrands, usedCategories, excludeId);
        }
        if (localBest == null) {
            localBest = pickNearbyRestaurant(
                context, candidates, anchor, checkMinute, Double.MAX_VALUE, true,
                usedMeals, globalUsedBrands, dayBrands, usedCategories, excludeId);
        }
        if (localBest == null) {
            localBest = pickNearbyRestaurant(
                context, candidates, anchor, checkMinute, Double.MAX_VALUE, false,
                usedMeals, Set.of(), dayBrands, usedCategories, excludeId);
        }
        if (localBest == null) {
            localBest = pickFallbackRestaurant(context, candidates, anchor, excludeId);
        }
        if (localBest != null) {
            MapPoi pickedPoi = context.catalog().restaurant(localBest).orElse(null);
            recordPickedMeal(localBest, pickedPoi, usedMeals, globalUsedBrands, dayBrands, usedCategories);
        }
        return localBest;
    }

    private void recordPickedMeal(
        String id,
        MapPoi poi,
        Set<String> usedMeals,
        Set<String> globalUsedBrands,
        Set<String> dayBrands,
        Map<String, Integer> usedCategories
    ) {
        usedMeals.add(id);
        if (poi != null) {
            String b = brand(poi.name());
            globalUsedBrands.add(b);
            dayBrands.add(b);
            String cat = mealCategoryKey(poi);
            if (!cat.isBlank()) {
                usedCategories.merge(cat, 1, Integer::sum);
            }
        }
    }

    private String pickNearbyRestaurant(
        PlanningContext context,
        List<String> candidates,
        MapPoint anchor,
        int checkMinute,
        double maxKm,
        boolean strictBudget,
        Set<String> usedMeals,
        Set<String> globalUsedBrands,
        Set<String> dayBrands,
        Map<String, Integer> usedCategories,
        String excludeId
    ) {
        String best = null;
        double bestScore = Double.MAX_VALUE;
        for (String id : candidates) {
            if (usedMeals.contains(id) || id.equals(excludeId)) {
                continue;
            }
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi == null || isNonRestaurantEntity(poi)) {
                continue;
            }
            String b = brand(poi.name());
            if (dayBrands.contains(b) || globalUsedBrands.contains(b)) {
                continue;
            }
            if (!isOpenAtMinute(poi, checkMinute)) {
                continue;
            }
            if (strictBudget && isOverMealBudget(context, poi)) {
                continue;
            }
            double km = anchor == null ? 0 : GeoUtils.km(anchor, poi.location());
            if (km > maxKm) {
                continue;
            }
            double penalty = isNonMainMeal(poi) ? 1.5 : 0.0;
            if (PlanningSignalSupport.isFastFoodRestaurant(poi)) {
                penalty += 4.5;
            }
            if (isOverMealBudget(context, poi)) {
                penalty += 8.0;
            }
            if (violatesDietaryRestrictions(context, poi)) {
                penalty += 20.0;
            }
            String cat = mealCategoryKey(poi);
            if (!cat.isBlank()) {
                penalty += usedCategories.getOrDefault(cat, 0) * 1.8;
            }
            double ratingBonus = parseRating(poi.rating()) * 0.25;
            double score = km + penalty - ratingBonus;
            if (score < bestScore) {
                bestScore = score;
                best = id;
            }
        }
        return best;
    }

    private String pickFallbackRestaurant(
        PlanningContext context,
        List<String> candidates,
        MapPoint anchor,
        String excludeId
    ) {
        String best = null;
        double bestKm = Double.MAX_VALUE;
        for (String id : candidates) {
            if (id.equals(excludeId)) {
                continue;
            }
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi == null || isNonRestaurantEntity(poi)) {
                continue;
            }
            double km = anchor == null ? 0 : GeoUtils.km(anchor, poi.location());
            if (km < bestKm) {
                bestKm = km;
                best = id;
            }
        }
        return best;
    }

    private void enrichNearbyRestaurants(PlanningContext context, String city, MapPoint anchor) {
        try {
            List<MapPoi> nearby = amapMapContextService.searchPoisAround(
                city, anchor, 1800, AMAP_RESTAURANT_TYPE, "餐厅", 6);
            if (nearby.isEmpty()) {
                nearby = amapMapContextService.searchPoisAround(
                    city, anchor, 2500, AMAP_RESTAURANT_TYPE, "", 6);
            }
            int added = 0;
            for (MapPoi poi : nearby) {
                if (poi == null || poi.name() == null || poi.name().isBlank()
                    || poi.location() == null || !poi.location().available()) {
                    continue;
                }
                if (avoided(context, poi) || restaurantAlreadyInCatalog(context, city, poi)) {
                    continue;
                }
                context.catalog().addRestaurant(city, poi);
                added++;
            }
            if (added > 0) {
                log.info("[PlanV2][PostProcess] 片区周边餐厅补全 city={} anchor={},{} added={}",
                    city, String.format("%.4f", anchor.longitude()), String.format("%.4f", anchor.latitude()), added);
            }
        } catch (Exception ex) {
            log.debug("[PlanV2][PostProcess] 片区周边餐厅检索失败 city={} reason={}", city, ex.getMessage());
        }
    }

    private boolean restaurantAlreadyInCatalog(PlanningContext context, String city, MapPoi candidate) {
        String norm = brand(candidate.name());
        for (String id : context.catalog().restaurantIds(city)) {
            MapPoi existing = context.catalog().restaurant(id).orElse(null);
            if (existing == null) {
                continue;
            }
            if (!candidate.amapId().isBlank() && candidate.amapId().equals(existing.amapId())) {
                return true;
            }
            if (norm.equals(brand(existing.name())) && GeoUtils.km(existing.location(), candidate.location()) <= 0.1) {
                return true;
            }
        }
        return false;
    }

    private boolean isOpenAtMinute(MapPoi poi, int minute) {
        if (poi == null || !poi.openTimeAvailable()) {
            return true;
        }
        String openText = poi.openTimeWeek() != null && !poi.openTimeWeek().isBlank()
            ? poi.openTimeWeek()
            : poi.openTimeToday();
        return TimelineJudge.isOpenAt(openText, minute);
    }

    private boolean isNonMainMeal(MapPoi poi) {
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return MEAL_NON_MAIN_KEYWORDS.stream().anyMatch(text::contains);
    }

    private boolean isLuxuryMeal(MapPoi poi) {
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return LUXURY_MEAL_KEYWORDS.stream().anyMatch(text::contains);
    }

    private boolean isOverMealBudget(PlanningContext context, MapPoi poi) {
        double maxMealBudget = maxMealBudget(context);
        if (poi == null || maxMealBudget == Double.MAX_VALUE) {
            return false;
        }
        if (poi.hasRealCost() && poi.cost() > maxMealBudget) {
            return true;
        }
        return maxMealBudget < 180.0 && isLuxuryMeal(poi);
    }

    private double maxMealBudget(PlanningContext context) {
        if (context.requirements() == null) {
            return Double.MAX_VALUE;
        }
        Integer totalBudget = context.requirements().budget();
        int totalDays = Math.max(1, context.requirements().totalDays());
        return (totalBudget != null && totalBudget > 0 && totalBudget < 50000)
            ? Math.max(85.0, totalBudget * 0.28 / (totalDays * 2.0))
            : Double.MAX_VALUE;
    }

    private boolean avoided(PlanningContext context, MapPoi poi) {
        if (context.requirements() == null || context.requirements().safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return context.requirements().safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    /** 兼顾预算上限、4 档连锁优先与景点重心平均距离的最优酒店选择。 */
    private String bestHotelForPoints(PlanningContext context, String city, List<MapPoint> points) {
        List<String> hotels = context.catalog().hotelIds(city);
        if (hotels.isEmpty()) {
            return null;
        }
        double maxNightlyBudget = maxNightlyBudget(context);
        String acc = context.requirements() == null ? "" : context.requirements().safeAccommodation();
        HotelBrandCatalog.Tier targetTier = targetHotelTier(context);
        String best = null;
        boolean bestOverBudget = true;
        double bestEffectiveScore = Double.MAX_VALUE;
        double bestRating = -1;
        for (String id : hotels) {
            MapPoi hotel = context.catalog().hotel(id).orElse(null);
            if (hotel == null || hotel.location() == null || !hotel.location().available()) {
                continue;
            }
            int estimatedNight = HotelBrandCatalog.estimateNightlyPrice(
                city, hotel.name(), hotel.type(), hotel.cost(), acc);
            boolean overBudget = maxNightlyBudget < Double.MAX_VALUE && estimatedNight > maxNightlyBudget;
            double avgKm = points == null || points.isEmpty() ? 0 : avgDistanceToPoints(context, id, points);
            double rating = parseRating(hotel.rating());
            double effectiveScore = avgKm
                + HotelBrandCatalog.centroidDistancePenaltyKm(hotel, targetTier)
                - Math.max(0.0, rating - 4.2) * 0.4;
            boolean better = best == null
                || (bestOverBudget && !overBudget)
                || (bestOverBudget == overBudget && effectiveScore < bestEffectiveScore - 0.15)
                || (bestOverBudget == overBudget && Math.abs(effectiveScore - bestEffectiveScore) <= 0.15 && rating > bestRating);
            if (better) {
                best = id;
                bestOverBudget = overBudget;
                bestEffectiveScore = effectiveScore;
                bestRating = rating;
            }
        }
        return best == null ? hotels.getFirst() : best;
    }

    private double maxNightlyBudget(PlanningContext context) {
        if (context.requirements() == null) {
            return Double.MAX_VALUE;
        }
        Integer totalBudget = context.requirements().budget();
        int totalDays = Math.max(1, context.requirements().totalDays());
        return (totalBudget != null && totalBudget > 0 && totalBudget < 50000)
            ? Math.max(220.0, totalBudget * 0.45 / totalDays)
            : Double.MAX_VALUE;
    }

    private double parseRating(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    static String mealCategoryKey(MapPoi poi) {
        if (poi == null) {
            return "";
        }
        String text = (poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type());
        if (text.contains("水盆羊肉") || text.contains("泡馍")) {
            return "PAOMO_LAMB";
        }
        if (text.contains("火锅") || text.contains("串串") || text.contains("冒菜") || text.contains("涮肉")) {
            return "HOTPOT";
        }
        if (text.contains("烧烤") || text.contains("烤肉") || text.contains("烤串")) {
            return "BBQ";
        }
        if (text.contains("面馆") || text.contains("拉面") || text.contains("刀削面")
            || text.toLowerCase().contains("biangbiang") || text.contains("米粉") || text.contains("米线")) {
            return "NOODLES";
        }
        if (text.contains("烤鸭")) {
            return "ROAST_DUCK";
        }
        if (text.contains("海鲜")) {
            return "SEAFOOD";
        }
        if (text.contains("早茶") || text.contains("茶点") || text.contains("点心")) {
            return "DIM_SUM";
        }
        if (text.contains("包子") || text.contains("饺子") || text.contains("馄饨") || text.contains("抄手")) {
            return "DUMPLING";
        }
        if (text.contains("日料") || text.contains("寿司") || text.contains("刺身")) {
            return "JAPANESE";
        }
        if (text.contains("西餐") || text.contains("牛排") || text.contains("意面") || text.contains("披萨")) {
            return "WESTERN";
        }
        for (String cuisine : List.of("粤菜", "川菜", "湘菜", "陕菜", "本帮菜", "徽菜", "鲁菜", "江浙菜")) {
            if (text.contains(cuisine)) {
                return cuisine;
            }
        }
        return "";
    }

    /** 检测餐厅是否违背用户的饮食忌口约束（不吃辣 / 不吃海鲜 / 清真 / 素食等）。 */
    public static boolean violatesDietaryRestrictions(PlanningContext context, MapPoi poi) {
        if (context == null || context.requirements() == null || poi == null) {
            return false;
        }
        List<String> restrictions = context.requirements().safeConstraints().safeDietaryRestrictions();
        if (restrictions.isEmpty()) {
            return false;
        }
        String text = ((poi.name() == null ? "" : poi.name()) + " "
            + (poi.type() == null ? "" : poi.type()) + " "
            + (poi.tag() == null ? "" : poi.tag())).toLowerCase();
        for (String r : restrictions) {
            if (r == null || r.isBlank()) continue;
            if ((r.contains("不吃辣") || r.contains("不能吃辣") || r.contains("清淡"))
                && (text.contains("川菜") || text.contains("湘菜") || text.contains("麻辣")
                    || text.contains("重庆火锅") || text.contains("辣锅") || text.contains("串串香")
                    || text.contains("水煮鱼") || text.contains("毛血旺"))) {
                return true;
            }
            if ((r.contains("不吃海鲜") || r.contains("海鲜过敏"))
                && (text.contains("海鲜") || text.contains("生蚝") || text.contains("蟹")
                    || text.contains("龙虾") || text.contains("刺身") || text.contains("海鲜大排档"))) {
                return true;
            }
            if ((r.contains("不吃猪肉") || r.contains("清真"))
                && (text.contains("东坡肉") || text.contains("红烧肉") || text.contains("烤乳猪")
                    || text.contains("猪蹄") || text.contains("猪肚") || text.contains("肉夹馍")
                    || text.contains("杀猪菜"))) {
                return true;
            }
            if (r.contains("不吃牛羊肉")
                && (text.contains("羊肉") || text.contains("牛肉") || text.contains("泡馍") || text.contains("涮羊肉"))) {
                return true;
            }
            if (r.contains("素食")
                && (text.contains("烤肉") || text.contains("烧烤") || text.contains("烤鸭") || text.contains("牛排"))) {
                return true;
            }
        }
        return false;
    }

    public static boolean isNonRestaurantEntity(MapPoi poi) {
        if (poi == null || poi.name() == null) return true;
        String name = poi.name();
        for (String bad : List.of("公司", "写字楼", "工厂", "医院", "学校", "银行", "物业", "售楼", "停车场")) {
            if (name.contains(bad)) {
                return true;
            }
        }
        return false;
    }

    private String brand(String name) {
        return name == null ? "" : name.replaceAll("[（(].*?[)）]", "").trim();
    }
}
