package com.zkry.trip.service;

import com.zkry.common.core.exception.BizException;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.AlternativeDtos.AlternativeOption;
import com.zkry.trip.dto.AlternativeDtos.AlternativeRequest;
import com.zkry.trip.dto.AlternativeDtos.AlternativeResponse;
import com.zkry.trip.dto.AlternativeDtos.DirectionOption;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 景点 / 餐饮（早午晚） / 住宿多方向智能替换推荐服务。
 *
 * <p>围绕用户更换动机提供差异化推荐方向（顺路、换风格/口味、室内防雨、省钱降档、品质升级、步行超近等），
 * 输出带坐标、评分、距动线距离、价差与推荐理由的真实 POI 列表供前端挑选。
 */
@Service
public class TripAlternativeService {

    private static final Logger log = LoggerFactory.getLogger(TripAlternativeService.class);
    private static final int MAX_OPTIONS = 6;
    private static final List<String> FAST_FOOD_KEYWORDS = List.of(
        "肯德基", "KFC", "麦当劳", "汉堡王", "必胜客", "德克士", "华莱士", "塔斯汀", "萨莉亚", "星巴克", "瑞幸"
    );
    private static final List<String> NON_MEAL_BEVERAGE_KEYWORDS = List.of(
        "蜜雪冰城", "霸王茶姬", "茶百道", "喜茶", "奈雪", "一点点", "古茗", "沪上阿姨", "库迪", "幸运咖",
        "茶颜悦色", "CoCo都可", "甜啦啦", "书亦烧仙草", "零食很忙", "好想来", "好利来", "烘焙坊", "蛋糕店"
    );
    private static final double SUPER_NEAR_WALK_KM = 1.2;
    private static final double SUPER_NEAR_SOFT_KM = 2.5;
    private static final List<String> HOTEL_BLACKLIST = List.of(
        "青旅", "青年旅舍", "青年公寓", "床位", "合租", "日租房", "洗浴", "足浴", "网咖", "棋牌", "钟点"
    );

    private static final List<DirectionOption> ATTRACTION_DIRECTIONS = List.of(
        new DirectionOption("same_area", "同片区顺路", "沿当天动线 4km 内不绕路替换"),
        new DirectionOption("different_type", "换种风格", "避开同类景区，体验不同玩法"),
        new DirectionOption("indoor", "改室内防雨", "优先博物馆/美术馆等室内场馆"),
        new DirectionOption("free_budget", "免费 / 省钱", "精选免费开放或低门票景点"),
        new DirectionOption("high_rating", "高分口碑", "同城 4.6 分以上热门精选")
    );

    private static final List<DirectionOption> MEAL_DIRECTIONS = List.of(
        new DirectionOption("nearby_local", "地道特色", "优先当地口碑正餐与老字号"),
        new DirectionOption("different_cuisine", "换个口味", "更换为不同菜系或风味"),
        new DirectionOption("budget", "更实惠", "人均消费更低的高性价比餐厅"),
        new DirectionOption("upgrade", "品质升级", "环境与评分更佳的特色大餐"),
        new DirectionOption("super_near", "步行超近", "1.2km 内就近用餐少走路")
    );

    private static final List<DirectionOption> HOTEL_DIRECTIONS = List.of(
        new DirectionOption("closer_to_spots", "离景点更近", "围绕每日核心景点重心选址"),
        new DirectionOption("cheaper", "更便宜省钱", "下调一档连锁品牌节省住宿预算"),
        new DirectionOption("upgrade", "升档更舒适", "升级更高星级/品质连锁酒店"),
        new DirectionOption("different_brand", "同档换品牌", "保持预算档位换口碑连锁品牌"),
        new DirectionOption("homestay", "特色民宿", "精选高评分精品民宿或客栈")
    );

    private final AmapMapContextService amapMapContextService;

    @Autowired(required = false)
    private PoiService poiService;

    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    public TripAlternativeService(AmapMapContextService amapMapContextService) {
        this.amapMapContextService = amapMapContextService;
    }

    public AlternativeResponse suggest(AlternativeRequest request) {
        if (request == null || request.plan() == null || request.plan().days() == null || request.plan().days().isEmpty()) {
            throw new BizException("缺少当前行程数据，无法生成替换推荐。");
        }
        TripPlan plan = request.plan();
        int dayIdx = request.day_index() == null ? 0 : Math.max(0, Math.min(plan.days().size() - 1, request.day_index()));
        DayPlan day = plan.days().get(dayIdx);
        String city = (day.city() == null || day.city().isBlank()) ? plan.city() : day.city();
        String targetType = normalizeTargetType(request.target_type());

        return switch (targetType) {
            case "meal" -> suggestMeals(plan, day, city, request);
            case "hotel" -> suggestHotels(plan, day, city, request);
            default -> suggestAttractions(plan, day, city, request);
        };
    }

    private AlternativeResponse suggestAttractions(TripPlan plan, DayPlan day, String city, AlternativeRequest request) {
        String direction = nonBlank(request.direction(), "same_area");
        List<Attraction> attrs = day.attractions() == null ? List.of() : day.attractions();
        int itemIdx = request.item_index() != null && request.item_index() >= 0 && request.item_index() < attrs.size()
            ? request.item_index() : 0;
        Attraction current = attrs.isEmpty() ? null : attrs.get(itemIdx);
        String currentName = current == null ? "" : current.name();
        Integer currentPrice = current == null ? null : current.ticket_price();
        MapPoint anchor = attractionAnchor(city, day, attrs, itemIdx);

        Set<String> excluded = collectAllAttractionNames(plan);
        if (request.exclude_names() != null) {
            excluded.addAll(request.exclude_names());
        }

        List<MapPoi> pool = new ArrayList<>();
        try {
            switch (direction) {
                case "indoor" -> {
                    pool.addAll(loadLocalPois(city, PoiService.CAT_ATTRACTION, true, 8));
                    pool.addAll(safeSearch(city, city + " 博物馆 美术馆 科技馆", "140100", 12));
                }
                case "different_type" -> {
                    String currentCat = current == null ? "" : (nonBlank(current.category(), "") + currentName);
                    String query;
                    String types;
                    if (currentCat.contains("博物") || currentCat.contains("美术") || currentCat.contains("展")) {
                        query = city + " 公园 古镇 风景名胜";
                        types = "110100|110200";
                    } else if (currentCat.contains("公园") || currentCat.contains("湖") || currentCat.contains("山")) {
                        query = city + " 博物馆 文化街区 历史古迹";
                        types = "140100|110200";
                    } else {
                        query = city + " 艺术馆 城市公园 特色街区";
                        types = "140100|110100|110000";
                    }
                    pool.addAll(safeSearch(city, query, types, 14));
                }
                case "free_budget" -> {
                    pool.addAll(safeSearch(city, city + " 免费公园 历史街区 广场", "110100|110000", 14));
                }
                case "high_rating" -> {
                    pool.addAll(safeSearch(city, city + " 必去景点 地标", "110000|140100", 15));
                }
                default -> {
                    if (anchor != null && anchor.available()) {
                        pool.addAll(safeSearchAround(city, anchor, 4500, "110000|140100", "", 15));
                    }
                    if (pool.size() < 6) {
                        pool.addAll(safeSearch(city, city + " 热门景点", "110000|140100", 10));
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[Alternatives] 景点候选检索失败 city={} dir={} reason={}", city, direction, ex.getMessage());
        }

        LocalDate travelDate = parseDate(day.date());
        Map<String, MapPoi> dedup = dedupByName(pool, excluded, currentName);
        List<MapPoi> candidates = new ArrayList<>(dedup.values());
        candidates.removeIf(p -> p.location() == null || !p.location().available());
        if ("indoor".equals(direction)) {
            candidates.sort(Comparator.comparing((MapPoi p) -> !looksIndoor(p)).thenComparingDouble(p -> -rating(p)));
        } else if ("free_budget".equals(direction)) {
            candidates.sort(Comparator.comparing((MapPoi p) -> !looksFree(p))
                .thenComparingDouble(p -> p.hasRealCost() ? p.cost() : 999.0)
                .thenComparingDouble(p -> -rating(p)));
        } else if ("high_rating".equals(direction)) {
            candidates.sort(Comparator.comparingDouble((MapPoi p) -> -rating(p))
                .thenComparingDouble(p -> distKm(anchor, p.location())));
        } else {
            candidates.sort(Comparator.comparingDouble((MapPoi p) -> distKm(anchor, p.location()))
                .thenComparingDouble(p -> -rating(p)));
        }

        List<AlternativeOption> options = new ArrayList<>();
        for (MapPoi p : candidates) {
            if (options.size() >= MAX_OPTIONS) break;
            LiveTravelFactService.SpotFact fact = null;
            if (liveTravelFactService != null) {
                fact = liveTravelFactService.lookupKnownAttractions(city, List.of(p), travelDate).get(p.name());
            }
            LiveTravelFactService.SpotFact resolved = LiveTravelFactService.resolveAttractionPricing(
                p.name(), p.type(), fact, p.cost());
            Integer price = resolved.ticketPrice();
            Integer delta = (price != null && currentPrice != null) ? price - currentPrice : null;
            double km = distKm(anchor, p.location());
            String distText = formatDist(km);
            String reason = buildAttractionReason(direction, p, km, distText, resolved);
            options.add(new AlternativeOption(
                p.name(),
                nonBlank(p.address(), city),
                toLocation(p.location()),
                simplifyCategory(p.type(), "景点"),
                nonBlank(p.rating(), "4.5"),
                price,
                delta,
                roundKm(km),
                distText,
                reason,
                nonBlank(p.photoUrl(), ""),
                nonBlank(p.openTimeToday(), ""),
                "",
                "",
                p
            ));
        }

        return new AlternativeResponse("attraction", direction, currentName, ATTRACTION_DIRECTIONS, options);
    }

    private AlternativeResponse suggestMeals(TripPlan plan, DayPlan day, String city, AlternativeRequest request) {
        String direction = nonBlank(request.direction(), "nearby_local");
        List<Meal> meals = day.meals() == null ? List.of() : day.meals();
        int itemIdx = request.item_index() != null && request.item_index() >= 0 && request.item_index() < meals.size()
            ? request.item_index() : -1;
        Meal current = itemIdx >= 0 ? meals.get(itemIdx) : null;
        String mealType = nonBlank(request.meal_type(), current == null ? "lunch" : current.type());
        String currentName = current == null ? "" : current.name();
        Integer currentCost = current == null ? ("breakfast".equals(mealType) ? 25 : 80) : current.estimated_cost();
        MapPoint anchor = mealAnchor(city, day, mealType, current);

        Set<String> excluded = collectAllMealNames(plan);
        if (request.exclude_names() != null) {
            excluded.addAll(request.exclude_names());
        }

        String kw = switch (mealType) {
            case "breakfast" -> switch (direction) {
                case "different_cuisine" -> "早茶 港式 点心 烘焙";
                case "budget" -> "豆浆 油条 包子 面馆";
                case "upgrade" -> "精品早茶 酒店早餐 Brunch";
                default -> "早餐 早茶 汤包 面馆 小吃";
            };
            default -> switch (direction) {
                case "different_cuisine" -> pickDifferentCuisineKeywords(currentName, current == null ? "" : current.description());
                case "budget" -> "平价小吃 面馆 快餐老店";
                case "upgrade" -> "高分本帮 特色私房菜 酒楼";
                default -> "地道菜 老字号 特色餐厅";
            };
        };

        List<MapPoi> pool = new ArrayList<>();
        if ("super_near".equals(direction)) {
            // 「步行超近」必须用纯分类周边搜索（不带过窄关键词），按 800m -> 1500m -> 2500m 渐进扩径，避免跌回全城搜索把 3~5km 餐厅误标步行即达
            if (anchor != null && anchor.available()) {
                if ("breakfast".equals(mealType)) {
                    pool.addAll(safeSearchAround(city, anchor, 900, "050000", "早餐 早茶 包子 面馆", 10));
                }
                pool.addAll(safeSearchAround(city, anchor, 900, "050000", "", 20));
                if (countValidMealCandidates(pool, excluded, currentName, mealType, direction, anchor, SUPER_NEAR_WALK_KM) < 4) {
                    pool.addAll(safeSearchAround(city, anchor, 1500, "050000", "", 20));
                }
                if (countValidMealCandidates(pool, excluded, currentName, mealType, direction, anchor, SUPER_NEAR_WALK_KM) < 2) {
                    pool.addAll(safeSearchAround(city, anchor, 2500, "050000", "", 16));
                }
            }
            if (pool.isEmpty()) {
                pool.addAll(safeSearch(city, city + " " + kw, "050000", 12));
            }
        } else {
            int radius = "breakfast".equals(mealType) ? 1400 : 2500;
            if (anchor != null && anchor.available()) {
                pool.addAll(safeSearchAround(city, anchor, radius, "050000", kw, 16));
            }
            if (pool.size() < 6) {
                pool.addAll(safeSearch(city, city + " " + kw, "050000", 12));
            }
        }

        Map<String, MapPoi> dedup = dedupByName(pool, excluded, currentName);
        List<MapPoi> candidates = new ArrayList<>(dedup.values());
        candidates.removeIf(p -> !isEligibleMealCandidate(p, mealType, direction));

        if ("super_near".equals(direction) && anchor != null && anchor.available()) {
            List<MapPoi> withinWalk = candidates.stream()
                .filter(p -> distKm(anchor, p.location()) <= SUPER_NEAR_WALK_KM)
                .toList();
            if (withinWalk.size() >= 2) {
                candidates = new ArrayList<>(withinWalk);
            } else {
                List<MapPoi> withinSoft = candidates.stream()
                    .filter(p -> distKm(anchor, p.location()) <= SUPER_NEAR_SOFT_KM)
                    .toList();
                if (!withinSoft.isEmpty()) {
                    candidates = new ArrayList<>(withinSoft);
                }
            }
        }

        int defaultCost = "breakfast".equals(mealType) ? 25 : ("lunch".equals(mealType) ? 70 : 90);
        if ("budget".equals(direction)) {
            candidates.sort(Comparator.comparingInt((MapPoi p) -> estimateMealCost(p, defaultCost))
                .thenComparingDouble(p -> distKm(anchor, p.location())));
        } else if ("upgrade".equals(direction)) {
            candidates.sort(Comparator.comparingDouble((MapPoi p) -> -rating(p))
                .thenComparingInt(p -> -estimateMealCost(p, defaultCost)));
        } else if ("super_near".equals(direction)) {
            candidates.sort(Comparator.comparingDouble((MapPoi p) -> distKm(anchor, p.location()))
                .thenComparingDouble(p -> -rating(p)));
        } else {
            candidates.sort(Comparator.comparingDouble((MapPoi p) -> distKm(anchor, p.location()) * 0.4 - rating(p) * 0.6));
        }

        List<AlternativeOption> options = new ArrayList<>();
        for (MapPoi p : candidates) {
            if (options.size() >= MAX_OPTIONS) break;
            int cost = estimateMealCost(p, defaultCost);
            Integer delta = currentCost == null ? null : cost - currentCost;
            double km = distKm(anchor, p.location());
            String distText = formatDist(km);
            options.add(new AlternativeOption(
                p.name(),
                nonBlank(p.address(), city),
                toLocation(p.location()),
                simplifyCategory(p.type(), "餐厅"),
                nonBlank(p.rating(), "4.5"),
                cost,
                delta,
                roundKm(km),
                distText,
                buildMealReason(direction, p, km, distText, cost),
                nonBlank(p.photoUrl(), ""),
                nonBlank(p.openTimeToday(), ""),
                "",
                "",
                p
            ));
        }

        return new AlternativeResponse("meal", direction, currentName, MEAL_DIRECTIONS, options);
    }

    private AlternativeResponse suggestHotels(TripPlan plan, DayPlan day, String city, AlternativeRequest request) {
        String direction = nonBlank(request.direction(), "closer_to_spots");
        Hotel current = day.hotel();
        String currentName = current == null ? "" : current.name();
        Integer currentPrice = current == null ? 360 : current.estimated_cost();
        String currentAcc = nonBlank(day.accommodation(), "中端舒适");
        HotelBrandCatalog.Tier baseTier = HotelBrandCatalog.parseTier(
            current != null && !nonBlank(current.hotel_tier(), "").isBlank() ? current.hotel_tier() : currentAcc);
        HotelBrandCatalog.Tier targetTier = switch (direction) {
            case "cheaper" -> stepDownTier(baseTier);
            case "upgrade" -> stepUpTier(baseTier);
            case "homestay" -> HotelBrandCatalog.Tier.HOMESTAY;
            default -> baseTier;
        };
        MapPoint centroid = cityAttractionsCentroid(city, plan);

        Set<String> excluded = new HashSet<>();
        if (!currentName.isBlank()) excluded.add(currentName);
        if (request.exclude_names() != null) excluded.addAll(request.exclude_names());

        List<MapPoi> pool = new ArrayList<>();
        if (centroid != null && centroid.available() && !"homestay".equals(direction)) {
            pool.addAll(safeSearchAround(city, centroid, 4000, "100100", "", 18));
        }
        String broadType = targetTier == HotelBrandCatalog.Tier.HOMESTAY ? "100000" : "100100";
        for (String brandKw : HotelBrandCatalog.citySearchKeywordBatches(targetTier).stream().limit(2).toList()) {
            pool.addAll(safeSearch(city, city + " " + brandKw, broadType, 6));
        }

        Map<String, MapPoi> dedup = dedupByName(pool, excluded, currentName);
        List<MapPoi> candidates = new ArrayList<>(dedup.values());
        candidates.removeIf(p -> p.location() == null || !p.location().available());
        candidates.removeIf(p -> HOTEL_BLACKLIST.stream().anyMatch(bad -> p.name().contains(bad)));

        if ("cheaper".equals(direction)) {
            candidates.sort(Comparator
                .comparingInt((MapPoi p) -> HotelBrandCatalog.estimateNightlyPrice(city, p.name(), p.type(), p.cost(), targetTier.label()))
                .thenComparingDouble(p -> distKm(centroid, p.location())));
        } else if ("upgrade".equals(direction)) {
            candidates.sort(Comparator
                .comparingInt((MapPoi p) -> HotelBrandCatalog.chainPriorityBucket(p, targetTier))
                .thenComparingInt(p -> -HotelBrandCatalog.estimateNightlyPrice(city, p.name(), p.type(), p.cost(), targetTier.label()))
                .thenComparingDouble(p -> -rating(p)));
        } else if ("different_brand".equals(direction)) {
            String curBrand = current == null ? "" : nonBlank(current.chain_brand(), "");
            candidates.sort(Comparator
                .comparing((MapPoi p) -> !curBrand.isBlank() && p.name().contains(curBrand))
                .thenComparingInt(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier))
                .thenComparingDouble(p -> distKm(centroid, p.location())));
        } else {
            candidates.sort(Comparator
                .comparingDouble((MapPoi p) -> distKm(centroid, p.location()))
                .thenComparingInt(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier)));
        }

        List<AlternativeOption> options = new ArrayList<>();
        for (MapPoi p : candidates) {
            if (options.size() >= MAX_OPTIONS) break;
            var brandMatch = HotelBrandCatalog.matchBrand(p.name());
            String chainBrand = brandMatch.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse("");
            String hotelTier = brandMatch.map(m -> m.tier().label()).orElse(targetTier.label());
            int estPrice = HotelBrandCatalog.estimateNightlyPrice(city, p.name(), p.type(), p.cost(), hotelTier);
            Integer delta = currentPrice == null ? null : estPrice - currentPrice;
            double km = distKm(centroid, p.location());
            String distText = centroid == null ? "交通便利" : String.format(Locale.ROOT, "距景点重心 %.1fkm", km);
            options.add(new AlternativeOption(
                p.name(),
                nonBlank(p.address(), city),
                toLocation(p.location()),
                hotelTier,
                nonBlank(p.rating(), "4.6"),
                estPrice,
                delta,
                roundKm(km),
                distText,
                buildHotelReason(direction, chainBrand, hotelTier, distText, delta),
                nonBlank(p.photoUrl(), ""),
                "",
                chainBrand,
                hotelTier,
                p
            ));
        }

        return new AlternativeResponse("hotel", direction, currentName, HOTEL_DIRECTIONS, options);
    }

    private HotelBrandCatalog.Tier stepDownTier(HotelBrandCatalog.Tier tier) {
        return switch (tier) {
            case LUXURY -> HotelBrandCatalog.Tier.UPPER_MID;
            case UPPER_MID -> HotelBrandCatalog.Tier.MID;
            default -> HotelBrandCatalog.Tier.BUDGET;
        };
    }

    private HotelBrandCatalog.Tier stepUpTier(HotelBrandCatalog.Tier tier) {
        return switch (tier) {
            case BUDGET, HOMESTAY -> HotelBrandCatalog.Tier.MID;
            case MID -> HotelBrandCatalog.Tier.UPPER_MID;
            default -> HotelBrandCatalog.Tier.LUXURY;
        };
    }

    private MapPoint attractionAnchor(String city, DayPlan day, List<Attraction> attrs, int idx) {
        if (idx > 0 && attrs.get(idx - 1) != null && GeoCoordinateBackfillService.isValid(attrs.get(idx - 1).location())) {
            var loc = attrs.get(idx - 1).location();
            return new MapPoint(loc.longitude(), loc.latitude());
        }
        if (idx >= 0 && idx < attrs.size() && attrs.get(idx) != null && GeoCoordinateBackfillService.isValid(attrs.get(idx).location())) {
            var loc = attrs.get(idx).location();
            return new MapPoint(loc.longitude(), loc.latitude());
        }
        if (day.hotel() != null && GeoCoordinateBackfillService.isValid(day.hotel().location())) {
            return new MapPoint(day.hotel().location().longitude(), day.hotel().location().latitude());
        }
        return geocodeSafe(city);
    }

    private MapPoint mealAnchor(String city, DayPlan day, String mealType, Meal current) {
        if ("breakfast".equals(mealType)) {
            if (day.hotel() != null && GeoCoordinateBackfillService.isValid(day.hotel().location())) {
                return new MapPoint(day.hotel().location().longitude(), day.hotel().location().latitude());
            }
            if (current != null && GeoCoordinateBackfillService.isValid(current.location())) {
                return new MapPoint(current.location().longitude(), current.location().latitude());
            }
        }
        List<Attraction> attrs = day.attractions() == null ? List.of() : day.attractions();
        if (!attrs.isEmpty()) {
            if ("lunch".equals(mealType)) {
                // 优先取上午最后一站（12:00 前刚逛完的景点），确保午餐真正衔接在动线上
                Attraction lastMorning = findLastAttractionBefore(attrs, 12 * 60);
                Attraction target = lastMorning != null ? lastMorning : attrs.getFirst();
                if (target != null && GeoCoordinateBackfillService.isValid(target.location())) {
                    return new MapPoint(target.location().longitude(), target.location().latitude());
                }
            } else if ("dinner".equals(mealType) || "snack".equals(mealType)) {
                // 优先取下午最后一站（18:00 前刚逛完的景点），无时间字段时回退当日最后一个景点
                Attraction lastAfternoon = findLastAttractionBefore(attrs, 18 * 60);
                Attraction target = lastAfternoon != null ? lastAfternoon : attrs.getLast();
                if (target != null && GeoCoordinateBackfillService.isValid(target.location())) {
                    return new MapPoint(target.location().longitude(), target.location().latitude());
                }
            }
            for (Attraction a : attrs) {
                if (a != null && GeoCoordinateBackfillService.isValid(a.location())) {
                    return new MapPoint(a.location().longitude(), a.location().latitude());
                }
            }
        }
        if (current != null && GeoCoordinateBackfillService.isValid(current.location())) {
            return new MapPoint(current.location().longitude(), current.location().latitude());
        }
        if (day.hotel() != null && GeoCoordinateBackfillService.isValid(day.hotel().location())) {
            return new MapPoint(day.hotel().location().longitude(), day.hotel().location().latitude());
        }
        return geocodeSafe(city);
    }

    private Attraction findLastAttractionBefore(List<Attraction> attrs, int cutoffMinutes) {
        Attraction candidate = null;
        for (Attraction a : attrs) {
            if (a == null || !GeoCoordinateBackfillService.isValid(a.location())) continue;
            int mins = parseStartMinutes(a.start_time());
            if (mins >= 0 && mins < cutoffMinutes) {
                candidate = a;
            }
        }
        return candidate;
    }

    private int parseStartMinutes(String raw) {
        if (raw == null || raw.isBlank()) return -1;
        String[] parts = raw.trim().split(":");
        if (parts.length < 2) return -1;
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim().substring(0, Math.min(2, parts[1].trim().length())));
            return (h >= 0 && h <= 23 && m >= 0 && m <= 59) ? h * 60 + m : -1;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private MapPoint cityAttractionsCentroid(String city, TripPlan plan) {
        double lng = 0;
        double lat = 0;
        int n = 0;
        for (DayPlan d : plan.days()) {
            String dCity = nonBlank(d.city(), plan.city());
            if (!city.equals(dCity) || d.attractions() == null) continue;
            for (Attraction a : d.attractions()) {
                if (a != null && GeoCoordinateBackfillService.isValid(a.location())) {
                    lng += a.location().longitude();
                    lat += a.location().latitude();
                    n++;
                }
            }
        }
        return n > 0 ? new MapPoint(lng / n, lat / n) : geocodeSafe(city);
    }

    private MapPoint geocodeSafe(String city) {
        if (amapMapContextService == null || city == null || city.isBlank()) {
            return null;
        }
        try {
            return amapMapContextService.geocode(city).point();
        } catch (Exception ex) {
            return null;
        }
    }

    private List<MapPoi> loadLocalPois(String city, String category, Boolean indoorOnly, int limit) {
        if (poiService == null) {
            return List.of();
        }
        try {
            List<PoiSummaryVO> rows = poiService.listCityPois(city, category, indoorOnly, null, null, limit);
            List<MapPoi> out = new ArrayList<>();
            for (PoiSummaryVO r : rows) {
                if (r.getLongitude() == null || r.getLatitude() == null) continue;
                Double price = r.getMinPrice() != null ? r.getMinPrice().doubleValue()
                    : (r.getRefPrice() != null ? r.getRefPrice().doubleValue() : null);
                out.add(new MapPoi(
                    r.getName(),
                    nonBlank(r.getAddress(), city),
                    new MapPoint(r.getLongitude().doubleValue(), r.getLatitude().doubleValue()),
                    nonBlank(r.getTags(), "精选景点"),
                    r.getRating() == null ? "4.6" : r.getRating().toPlainString(),
                    "",
                    nonBlank(r.getImageUrl(), ""),
                    nonBlank(r.getOpenTime(), ""),
                    nonBlank(r.getOpenTime(), ""),
                    r.getOpenTime() != null && !r.getOpenTime().isBlank(),
                    nonBlank(r.getAmapPoiId(), ""),
                    price,
                    "",
                    nonBlank(r.getTags(), "")
                ));
            }
            return out;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<MapPoi> safeSearch(String city, String kw, String types, int limit) {
        if (amapMapContextService == null) return List.of();
        try {
            return amapMapContextService.searchPois(city, kw, types, limit);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<MapPoi> safeSearchAround(String city, MapPoint center, int radius, String types, String kw, int limit) {
        if (amapMapContextService == null || center == null || !center.available()) return List.of();
        try {
            return amapMapContextService.searchPoisAround(city, center, radius, types, kw, limit);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private Map<String, MapPoi> dedupByName(List<MapPoi> pool, Set<String> excluded, String currentName) {
        Map<String, MapPoi> dedup = new LinkedHashMap<>();
        for (MapPoi p : pool) {
            if (p == null || p.name() == null || p.name().isBlank()) continue;
            String name = p.name().trim();
            if (name.equals(currentName) || excluded.contains(name)) continue;
            String key = name.replaceAll("[（(].*?[)）]", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            dedup.putIfAbsent(key, p);
        }
        return dedup;
    }

    private Set<String> collectAllAttractionNames(TripPlan plan) {
        Set<String> set = new HashSet<>();
        for (DayPlan d : plan.days()) {
            if (d.attractions() != null) {
                d.attractions().forEach(a -> {
                    if (a != null && a.name() != null) set.add(a.name());
                });
            }
        }
        return set;
    }

    private Set<String> collectAllMealNames(TripPlan plan) {
        Set<String> set = new HashSet<>();
        for (DayPlan d : plan.days()) {
            if (d.meals() != null) {
                d.meals().forEach(m -> {
                    if (m != null && m.name() != null) set.add(m.name());
                });
            }
        }
        return set;
    }

    private String pickDifferentCuisineKeywords(String name, String desc) {
        String text = (name == null ? "" : name) + " " + (desc == null ? "" : desc);
        if (text.contains("火锅") || text.contains("川") || text.contains("湘")) {
            return "本帮菜 粤菜 海鲜 小笼";
        }
        if (text.contains("面") || text.contains("粉") || text.contains("小吃")) {
            return "当地特色菜 火锅 烧烤";
        }
        return "火锅 特色小吃 私房菜 面馆";
    }

    private int estimateMealCost(MapPoi p, int fallback) {
        return p.hasRealCost() && p.cost() > 0 && p.cost() <= 1000 ? p.safeCostInt(fallback) : fallback;
    }

    private long countValidMealCandidates(
        List<MapPoi> pool,
        Set<String> excluded,
        String currentName,
        String mealType,
        String direction,
        MapPoint anchor,
        double maxKm
    ) {
        return dedupByName(pool, excluded, currentName).values().stream()
            .filter(p -> isEligibleMealCandidate(p, mealType, direction))
            .filter(p -> distKm(anchor, p.location()) <= maxKm)
            .count();
    }

    private boolean isEligibleMealCandidate(MapPoi p, String mealType, String direction) {
        if (p == null || p.location() == null || !p.location().available()) {
            return false;
        }
        String t = p.type() == null ? "" : p.type();
        if (t.contains("住宿服务") && !t.contains("餐饮")) {
            return false;
        }
        if (!"budget".equals(direction) && isFastFood(p)) {
            return false;
        }
        if (!"snack".equals(mealType) && isNonMealBeverageOrDessert(p)) {
            return false;
        }
        return true;
    }

    private static boolean isFastFood(MapPoi p) {
        String name = p.name() == null ? "" : p.name();
        return FAST_FOOD_KEYWORDS.stream().anyMatch(name::contains);
    }

    private static boolean isNonMealBeverageOrDessert(MapPoi p) {
        String name = p.name() == null ? "" : p.name();
        String type = p.type() == null ? "" : p.type();
        if (type.contains("冷饮") || type.contains("咖啡厅") || type.contains("茶艺馆") || type.contains("甜品")) {
            return true;
        }
        return NON_MEAL_BEVERAGE_KEYWORDS.stream().anyMatch(name::contains);
    }

    private boolean looksIndoor(MapPoi p) {
        String t = (p.name() == null ? "" : p.name()) + " " + (p.type() == null ? "" : p.type());
        return t.contains("博物") || t.contains("美术") || t.contains("科技") || t.contains("纪念") || t.contains("展览") || t.contains("画廊");
    }

    private boolean looksFree(MapPoi p) {
        return (p.hasRealCost() && p.cost() == 0) || LiveTravelFactService.isClearlyFreePublicPlace(p.name(), p.type());
    }

    private String buildAttractionReason(String dir, MapPoi p, double km, String distText, LiveTravelFactService.SpotFact fact) {
        return switch (dir) {
            case "indoor" -> "全室内场馆，不受雨雪/暴晒影响 · " + distText;
            case "different_type" -> "更换游玩类型（" + simplifyCategory(p.type(), "特色体验") + "），丰富行程节奏";
            case "free_budget" -> (fact.ticketPrice() != null && fact.ticketPrice() == 0 ? "免门票开放" : "低票价优选") + " · " + distText;
            case "high_rating" -> "高德高分口碑（" + nonBlank(p.rating(), "4.6") + "分）热门之选";
            default -> km <= 4.5
                ? "同片区顺路衔接（" + distText + "），不增加跨区折返"
                : "同城备选景点（" + distText + "），建议预留交通时间";
        };
    }

    private String buildMealReason(String dir, MapPoi p, double km, String distText, int cost) {
        return switch (dir) {
            case "different_cuisine" -> "更换餐饮口味（" + simplifyCategory(p.type(), "风味餐厅") + "）· 人均约 ¥" + cost;
            case "budget" -> "人均约 ¥" + cost + "，经济实惠口碑好";
            case "upgrade" -> "评分 " + nonBlank(p.rating(), "4.6") + "，环境与菜品品质升级";
            case "super_near" -> buildSuperNearMealReason(km, cost);
            default -> "本地人气推荐（" + distText + "）· 人均约 ¥" + cost;
        };
    }

    private String buildSuperNearMealReason(double km, int cost) {
        if (km >= 90) {
            return "顺路推荐 · 人均约 ¥" + cost;
        }
        int walkMins = Math.max(1, (int) Math.round((km * 1000.0) / 75.0));
        if (km <= 0.8) {
            return "步行约 " + walkMins + " 分钟即达，就近开吃少走路 · 人均约 ¥" + cost;
        }
        if (km <= SUPER_NEAR_WALK_KM) {
            return "步行约 " + walkMins + " 分钟可达，顺路少折腾 · 人均约 ¥" + cost;
        }
        if (km <= SUPER_NEAR_SOFT_KM) {
            int rideMins = Math.max(4, (int) Math.round(km * 4.5));
            return "周边较近正餐（骑行/打车约 " + rideMins + " 分钟），景区近处暂无更近堂食";
        }
        return String.format(Locale.ROOT, "距动线 %.1fkm（该点位周边餐厅较少，建议打车或公交前往）", km);
    }

    private String buildHotelReason(String dir, String brand, String tier, String distText, Integer delta) {
        String brandText = brand.isBlank() ? tier : (brand + "（" + tier + "）");
        if ("cheaper".equals(dir) && delta != null && delta < 0) {
            return brandText + " · 每晚预计省 ¥" + (-delta);
        }
        if ("upgrade".equals(dir)) {
            return brandText + " · 住宿体验升级";
        }
        if ("homestay".equals(dir)) {
            return "精品特色民宿体验 · " + distText;
        }
        return brandText + " · " + distText;
    }

    private String normalizeTargetType(String raw) {
        String v = raw == null ? "attraction" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("meal") || "breakfast".equals(v) || "lunch".equals(v) || "dinner".equals(v)) return "meal";
        if (v.startsWith("hotel")) return "hotel";
        return "attraction";
    }

    private double distKm(MapPoint a, MapPoint b) {
        if (a == null || b == null || !a.available() || !b.available()) return 99.0;
        double lat1 = Math.toRadians(a.latitude());
        double lat2 = Math.toRadians(b.latitude());
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private double roundKm(double km) {
        return km >= 90 ? 0.0 : Math.round(km * 10.0) / 10.0;
    }

    private String formatDist(double km) {
        if (km >= 90) return "同城顺路";
        if (km < 1.0) {
            int meters = Math.max(50, (int) Math.round(km * 1000));
            return String.format("距动线 %dm（步行约 %d 分钟）", meters, Math.max(1, Math.round(meters / 75f)));
        }
        return String.format(Locale.ROOT, "距动线 %.1fkm", km);
    }

    private double rating(MapPoi p) {
        if (p == null || p.rating() == null || p.rating().isBlank()) return 4.3;
        try {
            return Double.parseDouble(p.rating().trim());
        } catch (NumberFormatException ex) {
            return 4.3;
        }
    }

    private String simplifyCategory(String rawType, String fallback) {
        if (rawType == null || rawType.isBlank()) return fallback;
        String[] parts = rawType.split(";");
        return parts.length > 0 && !parts[parts.length - 1].isBlank() ? parts[parts.length - 1] : fallback;
    }

    private Location toLocation(MapPoint pt) {
        return pt != null && pt.available() ? new Location(pt.longitude(), pt.latitude()) : null;
    }

    private LocalDate parseDate(String raw) {
        try {
            return raw == null || raw.isBlank() ? LocalDate.now() : LocalDate.parse(raw.trim());
        } catch (Exception ex) {
            return LocalDate.now();
        }
    }

    private String nonBlank(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }
}
