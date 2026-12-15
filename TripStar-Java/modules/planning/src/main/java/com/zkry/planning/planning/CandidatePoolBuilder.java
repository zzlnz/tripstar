package com.zkry.planning.planning;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningSignalSupport;
import com.zkry.planning.support.PreferenceMatcher;
import com.zkry.planning.support.SeasonalPoiFilter;
import com.zkry.trip.dto.CityStay;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 候选池提纯：评分、类型、距离、同名/连锁去重，决定 AI 选点的上限。
 *
 * <p>用户点名的必去景点即使评分偏低也会保留，避免「想去的地方被过滤」。
 */
@Component
public class CandidatePoolBuilder {

    private static final Logger log = LoggerFactory.getLogger(CandidatePoolBuilder.class);
    private static final List<String> TYPE_BLACKLIST = List.of(
        "公司", "园区", "售楼", "采摘", "写字楼", "工厂", "学校", "医院", "停车场", "加油站", "银行", "政府"
    );

    public CandidateCatalog build(MapPlanningContext context, TripRequirements requirements) {
        CandidateCatalog catalog = new CandidateCatalog();
        if (context == null) {
            return catalog;
        }
        Map<String, Integer> cityRainyDays = computeCityRainyDays(context, requirements);
        for (MapCityContext city : context.safeCities()) {
            String name = city.city();
            MapPoint center = city.center();
            // 地理编码失败时高德会返回全国范围的 POI，直接跳过整座城市，避免跨城酒店混进行程。
            if (center == null || !center.available()) {
                log.warn("[PlanV2][Catalog] 城市缺少中心坐标，跳过该城市 city={}", name);
                continue;
            }
            catalog.center(name, center);
            int rainyDays = cityRainyDays.getOrDefault(name, 0);
            int cityDays = resolveCityDays(requirements, name);
            buildAttractions(catalog, name, center, city.safeAttractions(), requirements, rainyDays, cityDays);
            buildHotels(catalog, name, center, city.safeHotels(), requirements);
            buildRestaurants(catalog, name, center, city.safeRestaurants(), requirements, cityDays);
        }
        log.info("[PlanV2][Catalog] 候选就绪 cities={} attractions={}",
            context.safeCities().size(), catalog.attractionCount());
        return catalog;
    }

    private int resolveCityDays(TripRequirements requirements, String city) {
        if (requirements == null || city == null) {
            return 2;
        }
        return requirements.safeCities().stream()
            .filter(s -> s != null && city.equals(s.city()))
            .mapToInt(CityStay::safeDays)
            .sum();
    }

    private void buildAttractions(
        CandidateCatalog catalog,
        String city,
        MapPoint center,
        List<MapPoi> source,
        TripRequirements requirements,
        int rainyDays,
        int cityDays
    ) {
        Set<String> mustSee = new LinkedHashSet<>(requirements.safeMustSee());
        var constraints = requirements.safeConstraints();
        double maxKm = requirements.usesCar() ? 60 : 22;
        double fallbackMaxKm = requirements.usesCar() ? 60 : 45;
        double ratingFloor = 3.8;
        List<MapPoi> filtered = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (MapPoi poi : source) {
            if (poi == null || poi.name() == null || poi.name().isBlank()
                || poi.location() == null || !poi.location().available()) {
                continue;
            }
            // 用户明确避开的地点优先排除，即使同时出现在必去里也以避开为准。
            if (avoided(poi, requirements)) {
                continue;
            }
            boolean must = mustSee.stream().anyMatch(item -> poi.name().contains(item) || item.contains(poi.name()));
            boolean matchesCustomActivity = matchesCustomActivityIntent(poi, constraints);
            if (!must && !matchesCustomActivity) {
                if (blacklisted(poi)) {
                    continue;
                }
                double rating = rating(poi);
                double distance = center == null ? 0 : GeoUtils.km(center, poi.location());
                if (distance > maxKm) {
                    continue;
                }
                if (rating > 0 && rating < ratingFloor) {
                    continue;
                }
            }
            if (!names.add(stripBranch(poi.name()))) {
                continue;
            }
            filtered.add(poi);
        }
        // 候选不足时放宽评分下限并扩大搜索半径补足到 12 个，保证 3~4 天行程有足够选择。
        if (filtered.size() < 12) {
            for (MapPoi poi : source) {
                if (filtered.size() >= 12) {
                    break;
                }
                if (poi == null || poi.name() == null
                    || poi.location() == null || !poi.location().available()
                    || blacklisted(poi) || avoided(poi, requirements)) {
                    continue;
                }
                if (center != null && GeoUtils.km(center, poi.location()) > fallbackMaxKm) {
                    continue;
                }
                if (names.add(stripBranch(poi.name()))) {
                    filtered.add(poi);
                }
            }
        }
        // 父子景区只保留一个，避免「西湖」与「西湖-太子湾」或「灵隐寺」与「灵隐飞来峰」同时进入候选清单。
        int beforeMerge = filtered.size();
        filtered = new ArrayList<>(PoiParentChildMerger.merge(filtered, mustSee));
        if (filtered.size() < beforeMerge) {
            log.info("[PlanV2][Catalog] 父子景区合并 city={} before={} after={}",
                city, beforeMerge, filtered.size());
        }
        int travelMonth = SeasonalPoiFilter.parseMonth(requirements.safeStartDate());
        List<String> preferences = requirements.safePreferences();
        boolean shoppingWanted = preferences.stream()
            .anyMatch(p -> p != null && (p.contains("购物") || p.contains("逛街") || p.contains("商场")))
            || constraints.safeCustomActivities().stream()
                .anyMatch(a -> a != null && "shopping".equals(a.safeKind()));
        if (!shoppingWanted) {
            long nonCommercialCount = filtered.stream()
                .filter(poi -> !PlanningSignalSupport.isGenericCommercialStreet(poi))
                .count();
            if (nonCommercialCount >= 8) {
                filtered.removeIf(poi -> !isMustSee(poi, mustSee)
                    && PlanningSignalSupport.isGenericCommercialStreet(poi));
            }
        }
        filtered.sort(Comparator
            .comparing((MapPoi poi) -> !isMustSee(poi, mustSee) && !matchesCustomActivityIntent(poi, constraints))
            .thenComparingDouble(poi -> -attractionRankScore(poi, center, requirements, travelMonth, mustSee, rainyDays))
            .thenComparingDouble(poi -> center == null ? 0 : GeoUtils.km(center, poi.location())));

        // 多样性限流（MMR 预筛）：按行程天数动态扩容（20~34 个名额），避免多日游景点不足；雨天城市预留室内场馆席位。
        int poolLimit = Math.min(34, Math.max(20, cityDays * 5 + 6));
        int reservedIndoor = rainyDays > 0 ? Math.min(6, rainyDays * 2) : 0;
        List<MapPoi> selected = selectDiversePool(filtered, mustSee, constraints, poolLimit, reservedIndoor);
        selected.forEach(poi -> catalog.addAttraction(city, poi));
    }

    private Map<String, Integer> computeCityRainyDays(MapPlanningContext context, TripRequirements requirements) {
        Map<String, Integer> result = new HashMap<>();
        if (context == null || requirements == null) {
            return result;
        }
        LocalDate cursor;
        try {
            cursor = LocalDate.parse(requirements.safeStartDate());
        } catch (Exception ex) {
            return result;
        }
        Map<String, List<com.zkry.map.dto.MapWeatherForecast>> weatherByCity = new HashMap<>();
        for (MapCityContext cityCtx : context.safeCities()) {
            if (cityCtx.city() != null) {
                weatherByCity.put(cityCtx.city(), cityCtx.safeWeatherForecasts());
            }
        }
        for (CityStay stay : requirements.safeCities()) {
            if (stay == null || stay.city() == null || stay.city().isBlank()) {
                continue;
            }
            int days = Math.max(1, stay.safeDays());
            int rainy = PlanningSignalSupport.countRainyDays(
                weatherByCity.getOrDefault(stay.city(), List.of()), cursor, days);
            result.merge(stay.city(), rainy, Integer::sum);
            cursor = cursor.plusDays(days);
        }
        return result;
    }

    private boolean isMustSee(MapPoi poi, Set<String> mustSee) {
        return mustSee.stream().anyMatch(item -> poi.name().contains(item) || item.contains(poi.name()));
    }

    private double attractionRankScore(
        MapPoi poi,
        MapPoint center,
        TripRequirements requirements,
        int travelMonth,
        Set<String> mustSee,
        int rainyDays
    ) {
        List<String> preferences = requirements.safePreferences();
        var constraints = requirements.safeConstraints();
        double score = rating(poi) > 0 ? rating(poi) : 4.2;
        if (center != null) {
            score -= GeoUtils.km(center, poi.location()) * 0.03;
        }
        if (preferences != null && !preferences.isEmpty() && PreferenceMatcher.matchesAny(poi, preferences)) {
            score += 0.55;
        }
        if (rainyDays > 0 && PlanningSignalSupport.isIndoorFriendly(poi)) {
            score += rainyDays >= 2 ? 0.55 : 0.35;
        }
        // M3 场景化精排：融合活水知识库口碑热度、氛围/人群匹配度、隐式采纳率与新鲜度
        score += knowledgeSceneBonus(poi, requirements);
        if (matchesCustomActivityIntent(poi, constraints)) {
            score += 1.6;
        }
        if (!isMustSee(poi, mustSee) && !matchesCustomActivityIntent(poi, constraints)) {
            score -= SeasonalPoiFilter.penalty(poi, travelMonth);
            if (PlanningSignalSupport.isGenericCommercialStreet(poi)) {
                score -= 0.9;
            }
            String name = poi.name() == null ? "" : poi.name();
            if (name.endsWith("旅游度假区") || name.endsWith("风景名胜区")) {
                score -= 0.35;
            }
        }
        return score;
    }

    /** 场景化精排加分：热度(popularity) + 氛围标签匹配(vibe) + 同行人画像匹配(audience) + 隐式反馈采纳率 + 保鲜加权。 */
    public static double knowledgeSceneBonus(MapPoi poi, TripRequirements requirements) {
        if (poi == null || poi.knowledge() == null) {
            return 0.0;
        }
        MapPoi.KnowledgeMeta meta = poi.safeKnowledge();
        double bonus = 0.0;
        // 1. 口碑热度：50 为基准，最高 +0.65，低热度最低 -0.4
        bonus += Math.max(-0.4, Math.min(0.65, (meta.safePopularity() - 50.0) / 75.0));

        // 2. 氛围/风格匹配
        String vibeHaystack = (meta.safeVibeTags() + " " + meta.safeHighlights()).toLowerCase();
        if (requirements != null && !vibeHaystack.isBlank()) {
            int vibeHits = 0;
            for (String pref : requirements.safeConstraints().safeVibePreferences()) {
                if (pref != null && !pref.isBlank() && vibeHaystack.contains(pref.toLowerCase())) {
                    vibeHits++;
                }
            }
            bonus += Math.min(0.8, vibeHits * 0.35);
        }

        // 3. 同行人画像匹配
        String audience = meta.safeAudienceTags();
        if (requirements != null && !audience.isBlank()) {
            var comp = requirements.safeCompanions();
            if (comp.hasChild() && (audience.contains("亲子") || audience.contains("儿童") || audience.contains("家庭"))) {
                bonus += 0.45;
            }
            if (comp.hasElderly() && (audience.contains("长辈") || audience.contains("老人") || audience.contains("轻松"))) {
                bonus += 0.45;
            }
            String cType = comp.safeType();
            if (!cType.isBlank() && audience.contains(cType)) {
                bonus += 0.35;
            }
        }

        // 4. 隐式反馈采纳率（拉普拉斯平滑）
        int accept = meta.safeAccept();
        int reject = meta.safeReject();
        if (accept + reject > 0) {
            double ratio = (accept + 1.0) / (accept + reject + 2.0);
            bonus += (ratio - 0.5) * 0.9;
        }

        // 5. 活水库近期核验新鲜度
        if (meta.verifiedAt() != null && meta.verifiedAt().isAfter(java.time.LocalDateTime.now().minusDays(30))) {
            bonus += 0.15;
        }
        return bonus;
    }

    private boolean matchesCustomActivityIntent(MapPoi poi, com.zkry.trip.dto.UserConstraints constraints) {
        if (poi == null || constraints == null || constraints.safeCustomActivities().isEmpty()) {
            return false;
        }
        String poiKind = PlanningContext.classifyActivityKind(poi);
        String name = poi.name() == null ? "" : poi.name();
        String subCat = poi.safeKnowledge().safeSubCategory();
        for (var act : constraints.safeCustomActivities()) {
            if (act == null) continue;
            if (act.safeKind().equals(poiKind) || act.safeKind().equals(subCat)) {
                return true;
            }
            if (!act.safeKeyword().isBlank() && name.contains(act.safeKeyword())) {
                return true;
            }
        }
        return false;
    }

    private List<MapPoi> selectDiversePool(
        List<MapPoi> ranked,
        Set<String> mustSee,
        com.zkry.trip.dto.UserConstraints constraints,
        int limit,
        int reservedIndoor
    ) {
        if (ranked.size() <= limit) {
            return ranked;
        }
        int perBucketSoftCap = Math.max(6, (int) Math.ceil(limit * 0.45));
        int commercialStreetCap = 2;
        List<MapPoi> picked = new ArrayList<>(limit);
        List<MapPoi> deferred = new ArrayList<>();
        Map<String, Integer> bucketCounts = new HashMap<>();
        int indoorPicked = 0;
        int commercialStreetCount = 0;

        // 雨天城市先确保高评分室内场馆拿到保底席位，避免纯户外公园挤占导致连雨天无室内可排。
        if (reservedIndoor > 0) {
            for (MapPoi poi : ranked) {
                if (indoorPicked >= reservedIndoor || picked.size() >= limit) {
                    break;
                }
                if (PlanningSignalSupport.isIndoorFriendly(poi)) {
                    picked.add(poi);
                    indoorPicked++;
                    bucketCounts.merge(SeasonalPoiFilter.categoryBucket(poi), 1, Integer::sum);
                }
            }
        }

        for (MapPoi poi : ranked) {
            if (picked.size() >= limit) {
                break;
            }
            if (picked.contains(poi)) {
                continue;
            }
            boolean must = isMustSee(poi, mustSee) || matchesCustomActivityIntent(poi, constraints);
            if (!must && PlanningSignalSupport.isGenericCommercialStreet(poi)) {
                if (commercialStreetCount >= commercialStreetCap) {
                    deferred.add(poi);
                    continue;
                }
            }
            String bucket = SeasonalPoiFilter.categoryBucket(poi);
            int count = bucketCounts.getOrDefault(bucket, 0);
            if (must || count < perBucketSoftCap) {
                picked.add(poi);
                bucketCounts.put(bucket, count + 1);
                if (!must && PlanningSignalSupport.isGenericCommercialStreet(poi)) {
                    commercialStreetCount++;
                }
            } else {
                deferred.add(poi);
            }
        }
        for (MapPoi poi : deferred) {
            if (picked.size() >= limit) {
                break;
            }
            if (!isMustSee(poi, mustSee) && PlanningSignalSupport.isGenericCommercialStreet(poi)
                && commercialStreetCount >= commercialStreetCap) {
                continue;
            }
            picked.add(poi);
            if (!isMustSee(poi, mustSee) && PlanningSignalSupport.isGenericCommercialStreet(poi)) {
                commercialStreetCount++;
            }
        }
        return picked;
    }

    private void buildHotels(
        CandidateCatalog catalog,
        String city,
        MapPoint center,
        List<MapPoi> source,
        TripRequirements requirements
    ) {
        double maxKm = requirements.usesCar() ? 80 : 60;
        Integer totalBudget = requirements == null ? null : requirements.budget();
        int totalDays = requirements == null ? 1 : Math.max(1, requirements.totalDays());
        String acc = requirements == null ? "" : requirements.safeAccommodation();
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(acc, totalBudget, totalDays);
        // 预算硬约束：总预算有效时，单晚酒店优先控制在总预算 45% / 天数以内，避免低预算塞进奢华酒店。
        double maxNightlyBudget = (totalBudget != null && totalBudget > 0 && totalBudget < 50000)
            ? Math.max(220.0, totalBudget * 0.45 / totalDays)
            : Double.MAX_VALUE;

        Set<String> names = new LinkedHashSet<>();
        source.stream()
            .filter(poi -> poi != null && poi.name() != null
                && poi.location() != null && poi.location().available())
            .filter(poi -> !avoided(poi, requirements))
            .filter(poi -> GeoUtils.km(center, poi.location()) <= maxKm)
            .filter(poi -> !crossTypeDuplicate(catalog, city, poi))
            .filter(poi -> names.add(stripBranch(poi.name())))
            .sorted(Comparator
                .comparing((MapPoi poi) -> HotelBrandCatalog.estimateNightlyPrice(
                    city, poi.name(), poi.type(), poi.cost(), acc) > maxNightlyBudget)
                .thenComparingInt(poi -> HotelBrandCatalog.chainPriorityBucket(poi, targetTier))
                .thenComparingDouble(poi -> -rating(poi))
                .thenComparingDouble(poi -> center == null ? 0 : GeoUtils.km(center, poi.location())))
            .limit(16)
            .forEach(poi -> catalog.addHotel(city, poi));
    }

    private void buildRestaurants(
        CandidateCatalog catalog,
        String city,
        MapPoint center,
        List<MapPoi> source,
        TripRequirements requirements,
        int cityDays
    ) {
        Set<String> brands = new LinkedHashSet<>();
        List<MapPoi> filtered = new ArrayList<>();
        for (MapPoi poi : source) {
            if (poi == null || poi.name() == null || poi.name().isBlank()
                || poi.location() == null || !poi.location().available()) {
                continue;
            }
            if (avoided(poi, requirements) || blacklisted(poi)) {
                continue;
            }
            // 餐饮同样按距城市中心 60km 过滤，避免跨城餐厅进入候选。
            if (GeoUtils.km(center, poi.location()) > 60) {
                continue;
            }
            // 跨类型重复：同名同坐标的景点/酒店已经收录时，不再把餐饮重复计入候选。
            if (crossTypeDuplicate(catalog, city, poi)) {
                continue;
            }
            String brand = stripBranch(poi.name());
            if (!brands.add(brand)) {
                continue;
            }
            filtered.add(poi);
        }
        int restaurantLimit = Math.min(26, Math.max(16, cityDays * 5));
        filtered.sort(Comparator
            .comparing((MapPoi poi) -> PlanningSignalSupport.isFastFoodRestaurant(poi))
            .thenComparingDouble(poi -> -rating(poi))
            .thenComparingDouble(poi -> center == null ? 0 : GeoUtils.km(center, poi.location())));
        filtered.stream().limit(restaurantLimit).forEach(poi -> catalog.addRestaurant(city, poi));
    }

    /** 跨类型重复：同名（去分店）且 30 米内，视为同一实体，后加入的类别不再重复收录。 */
    private boolean crossTypeDuplicate(CandidateCatalog catalog, String city, MapPoi poi) {
        if (poi == null || poi.name() == null || poi.location() == null || !poi.location().available()) {
            return false;
        }
        String name = stripBranch(poi.name());
        return catalog.attractionIds(city).stream()
            .flatMap(id -> catalog.attraction(id).stream())
            .anyMatch(attraction -> attraction.name() != null
                && attraction.location() != null
                && attraction.location().available()
                && stripBranch(attraction.name()).equals(name)
                && GeoUtils.km(attraction.location(), poi.location()) <= 0.03);
    }

    private boolean blacklisted(MapPoi poi) {
        if (PlanningSignalSupport.isNonTouristStreet(poi)) {
            return true;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return TYPE_BLACKLIST.stream().anyMatch(text::contains);
    }

    /** 用户明确避开的名称/类型：景点、酒店、餐厅都统一排除。 */
    private boolean avoided(MapPoi poi, TripRequirements requirements) {
        if (requirements == null || requirements.safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return requirements.safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    private double rating(MapPoi poi) {
        if (poi.rating() == null || poi.rating().isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(poi.rating().trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private String stripBranch(String name) {
        return name.replaceAll("[（(].*?[)）]", "").trim();
    }
}
