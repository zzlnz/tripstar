package com.zkry.trip.service;

import com.zkry.common.core.exception.BizException;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.AiAdjustOp;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.RequirementHighlight;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanAdjustRequest;
import com.zkry.trip.dto.TripPlanResponse;
import com.zkry.trip.dto.TripQualityReview;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 确定性行程调整服务（零 AI 依赖即可完成增删改景点、换酒店、调换天次与预算重算）。
 */
@Service
public class TripPlanAdjustService {

    private static final Logger log = LoggerFactory.getLogger(TripPlanAdjustService.class);
    private static final String AMAP_HOTEL_TYPE = "100000";

    private final AmapMapContextService amapMapContextService;
    private final TripPlanValidator validator;
    private final TripTimelineRescheduler timelineRescheduler;

    @Autowired(required = false)
    private PoiService localPoiService;

    @Autowired(required = false)
    private TripRouteEnricherService routeEnricherService;

    @Autowired(required = false)
    private TripPlanQualityEvaluator qualityEvaluator;

    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @Autowired(required = false)
    private GeoCoordinateBackfillService coordinateBackfillService;

    public TripPlanAdjustService(
        AmapMapContextService amapMapContextService,
        TripPlanValidator validator,
        TripTimelineRescheduler timelineRescheduler
    ) {
        this.amapMapContextService = amapMapContextService;
        this.validator = validator;
        this.timelineRescheduler = timelineRescheduler;
    }

    public TripPlanResponse adjust(String planId, TripPlanAdjustRequest request) {
        if (request == null || request.plan() == null) {
            throw new BizException("调整请求缺少当前行程数据（plan）。");
        }
        TripPlan source = request.plan();
        List<DayPlan> days = new ArrayList<>(source.days() == null ? List.of() : source.days());
        if (days.isEmpty()) {
            throw new BizException("当前行程没有可调整的日程。");
        }

        String action = request.action() == null ? "recalculate" : request.action().trim().toLowerCase();
        // M4 隐式反馈快照：记录操作前对应槽位的原 POI，操作完成后异步回写活水知识库反馈分。
        FeedbackSnapshot feedbackBefore = captureFeedbackBefore(days, action, request);
        String message = switch (action) {
            case "remove_attraction" -> removeAttraction(days, request.day_index(), request.item_index());
            case "move_attraction" -> moveAttraction(days, request.day_index(), request.item_index(), request.target_day_index());
            case "swap_days" -> swapDays(days, request.day_index(), request.target_day_index());
            case "add_attraction" -> addAttraction(days, request.day_index(), request.keyword());
            case "add_poi" -> addPoi(days, request.day_index(), request.poi(), request.item_index());
            case "replace_hotel" -> replaceHotel(days, request.day_index(), request.keyword());
            case "replace_city_hotel" -> replaceCityHotel(days, request.day_index(), request.keyword());
            case "replace_attraction_poi" -> replaceAttractionPoi(days, request.day_index(), request.item_index(), request.poi());
            case "replace_meal_poi" -> replaceMealPoi(days, request.day_index(), request.item_index(), request.keyword(), request.poi());
            case "replace_hotel_poi" -> replaceHotelPoi(days, request.day_index(), request.keyword(), request.poi());
            case "optimize_day_route" -> optimizeDayRoute(days, request.day_index());
            case "reorder_day_attractions" -> reorderDayAttractions(days, request.day_index(), request.order_indices());
            case "swap_similar_poi" -> swapSimilarPoi(days, request.day_index(), request.item_index());
            case "update_plan", "recalculate" -> "已更新日程并重新计算预算";
            case "apply_ops" -> applyProvidedOps(days, request.ops());
            default -> throw new BizException("不支持的调整操作：" + action);
        };
        recordImplicitFeedbackAsync(feedbackBefore, days, action, request);

        String defaultTransport = days.getFirst().transportation();
        // 先补齐可能缺失的高德坐标，再重跑时间轴与真实路网衔接段（线路/耗时/距离/票价）。
        List<DayPlan> locatedDays = coordinateBackfillService == null
            ? days
            : coordinateBackfillService.backfillDays(days, source.city());
        TripTimelineRescheduler.Result timeline = timelineRescheduler.reschedule(locatedDays);
        List<DayPlan> enrichedDays = routeEnricherService == null
            ? timeline.days()
            : routeEnricherService.enrichDays(timeline.days(), source.safeTransportMode());
        Budget recalculated = validator.calculateBudget(enrichedDays, defaultTransport, source.safeIntercityTransports());
        List<RequirementHighlight> refreshedHighlights = TripRequirementHighlightSupport.refreshExisting(
            source.safeRequirementHighlights(), source.safeUserNotes(), enrichedDays);
        TripPlan updated = new TripPlan(
            source.city(),
            source.cities(),
            source.start_date(),
            source.end_date(),
            enrichedDays,
            source.weather_info(),
            source.overall_suggestions(),
            recalculated,
            source.safeTransportMode(),
            source.safeTitle(),
            source.safeSources(),
            source.safeIntercityTransports(),
            source.safeUserNotes(),
            refreshedHighlights
        );
        String finalMessage = timeline.warnings().isEmpty()
            ? message
            : message + "；时间轴提示：" + timeline.warnings().getFirst().message();
        TripPlanQualityEvaluator evaluator = qualityEvaluator != null ? qualityEvaluator : new TripPlanQualityEvaluator();
        TripQualityReview review = evaluator.evaluate(updated, request.budget(), inferAccommodation(enrichedDays));
        log.info("[TripAdjust] 行程调整完成 planId={} action={} totalBudget={} score={} timelineStops={} warnings={}",
            planId, action, recalculated.total(), review.score(), timeline.adjustedStops(), timeline.warnings().size());
        return TripPlanResponseFactory.fromPlan(planId, updated, finalMessage, timeline.warnings(), review);
    }

    private String removeAttraction(List<DayPlan> days, Integer dayIdx, Integer itemIdx) {
        DayPlan day = getDay(days, dayIdx);
        List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
        if (itemIdx == null || itemIdx < 0 || itemIdx >= list.size()) {
            throw new BizException("景点索引无效。");
        }
        Attraction removed = list.remove((int) itemIdx);
        days.set(dayIdx, withAttractions(day, list));
        return "已移除景点：" + removed.name();
    }

    private String moveAttraction(List<DayPlan> days, Integer fromDayIdx, Integer itemIdx, Integer toDayIdx) {
        DayPlan fromDay = getDay(days, fromDayIdx);
        DayPlan toDay = getDay(days, toDayIdx);
        if (fromDayIdx.equals(toDayIdx)) {
            return "景点已在目标当天";
        }
        List<Attraction> fromList = new ArrayList<>(fromDay.attractions() == null ? List.of() : fromDay.attractions());
        if (itemIdx == null || itemIdx < 0 || itemIdx >= fromList.size()) {
            throw new BizException("待移动的景点索引无效。");
        }
        Attraction moved = fromList.remove((int) itemIdx);
        List<Attraction> toList = new ArrayList<>(toDay.attractions() == null ? List.of() : toDay.attractions());
        toList.add(moved);
        days.set(fromDayIdx, withAttractions(fromDay, fromList));
        days.set(toDayIdx, withAttractions(toDay, toList));
        return "已将「" + moved.name() + "」移至第 " + (toDayIdx + 1) + " 天";
    }

    private String swapDays(List<DayPlan> days, Integer idxA, Integer idxB) {
        DayPlan a = getDay(days, idxA);
        DayPlan b = getDay(days, idxB);
        if (idxA.equals(idxB)) {
            return "两天相同，无需调换";
        }
        days.set(idxA, new DayPlan(
            a.date(), a.day_index(), b.city(), a.is_transfer_day(), a.transfer_info(),
            b.description(), b.transportation(), b.accommodation(), b.hotel(), b.attractions(), b.meals()
        ));
        days.set(idxB, new DayPlan(
            b.date(), b.day_index(), a.city(), b.is_transfer_day(), b.transfer_info(),
            a.description(), a.transportation(), a.accommodation(), a.hotel(), a.attractions(), a.meals()
        ));
        return "已互换第 " + (idxA + 1) + " 天与第 " + (idxB + 1) + " 天行程";
    }

    private String addAttraction(List<DayPlan> days, Integer dayIdx, String keyword) {
        DayPlan day = getDay(days, dayIdx);
        if (keyword == null || keyword.isBlank()) {
            throw new BizException("请输入要添加的景点名称或关键词。");
        }
        String city = day.city() == null || day.city().isBlank() ? "" : day.city();
        java.time.LocalDate travelDate = parseDayDate(day.date());
        if (localPoiService != null) {
            Optional<PoiDetailVO> localMatch = localPoiService.findByCityAndName(city, keyword.trim());
            if (localMatch.isPresent()) {
                PoiDetailVO local = localMatch.get();
                Location loc = local.getLongitude() != null && local.getLatitude() != null
                    ? new Location(local.getLongitude().doubleValue(), local.getLatitude().doubleValue())
                    : null;
                Attraction added = buildEnrichedAttraction(
                    city, travelDate, local.getName(),
                    local.getAddress() == null || local.getAddress().isBlank() ? city : local.getAddress(),
                    loc,
                    local.getSuggestedDuration() == null || local.getSuggestedDuration() <= 0 ? 120 : local.getSuggestedDuration(),
                    local.getDescription() == null || local.getDescription().isBlank() ? "精选景点" : local.getDescription(),
                    local.getIsIndoor() != null && local.getIsIndoor() == 1 ? "室内场馆" : "精选景点",
                    local.getRating() == null ? 4.6 : local.getRating().doubleValue(),
                    local.getImageUrl() == null ? "" : local.getImageUrl(),
                    local.getTags() == null ? "" : local.getTags(),
                    local.getOpenTime() == null ? "" : local.getOpenTime()
                );
                List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
                list.add(added);
                days.set(dayIdx, withAttractions(day, list));
                return "已添加景点：" + added.name();
            }
        }
        try {
            List<MapPoi> pois = amapMapContextService.searchPois(city, keyword.trim(), "", 5);
            if (pois.isEmpty()) {
                throw new BizException("未在高德地图找到与「" + keyword.trim() + "」匹配的景点。");
            }
            MapPoi poi = pois.getFirst();
            Attraction added = buildEnrichedAttraction(
                city, travelDate, poi.name(),
                poi.address() == null || poi.address().isBlank() ? city : poi.address(),
                toLocation(poi.location()),
                120,
                "手动新增景点（高德真实 POI）",
                simplifyCategory(poi.type(), "景点"),
                parseRating(poi.rating()),
                poi.photoUrl() == null ? "" : poi.photoUrl(),
                poi.type(),
                poi.openTimeToday() == null ? "" : poi.openTimeToday(),
                poi.cost()
            );
            List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
            list.add(added);
            days.set(dayIdx, withAttractions(day, list));
            return "已添加景点：" + added.name();
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException("高德搜索景点失败：" + ex.getMessage());
        }
    }

    /**
     * 按用户在候选列表中选中的高德 POI 直接加入行程。
     *
     * <p>与 {@link #addAttraction} 的区别：这里不再拿关键词二次搜索，用户选的就是最终结果，
     * 避免「搜到一个、加进去却是另一个」。
     *
     * <p>{@code insertIdx} 为插入位置（0 表示当天首站之前，list.size() 表示追加到末尾）；
     * 为空或越界时默认追加到当天末尾。插入后由统一管线重算坐标、时间轴与真实路网衔接段。
     */
    private String addPoi(List<DayPlan> days, Integer dayIdx, MapPoi poi, Integer insertIdx) {
        DayPlan day = getDay(days, dayIdx);
        if (poi == null || poi.name() == null || poi.name().isBlank()) {
            throw new BizException("请选择要添加的景点。");
        }
        if (poi.location() == null || !poi.location().available()) {
            throw new BizException("「" + poi.name() + "」缺少经纬度坐标，无法加入行程。");
        }
        String city = day.city() == null || day.city().isBlank() ? "" : day.city();
        List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
        boolean duplicated = list.stream().anyMatch(a -> poi.name().equals(a.name()));
        if (duplicated) {
            throw new BizException("「" + poi.name() + "」已在当天行程中。");
        }
        Attraction added = buildEnrichedAttraction(
            city,
            parseDayDate(day.date()),
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city : poi.address(),
            toLocation(poi.location()),
            120,
            "手动新增景点（高德真实 POI）",
            simplifyCategory(poi.type(), "景点"),
            parseRating(poi.rating()),
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            poi.type(),
            poi.openTimeToday() == null ? "" : poi.openTimeToday(),
            poi.cost()
        );
        int position = list.size();
        if (insertIdx != null && insertIdx >= 0 && insertIdx <= list.size()) {
            position = insertIdx;
        }
        if (position < list.size()) {
            // 被挤到后面的那站，其「上一站衔接段」已失效，先清空等待路网重算（保留用户已排时间）。
            Attraction pushed = list.get(position);
            list.set(position, pushed.withEnrichedRoute(
                pushed.visit_duration(), pushed.image_url(), pushed.start_time(), pushed.end_time(),
                null, pushed.open_time(), pushed.tips()));
        }
        list.add(position, added);
        days.set(dayIdx, withAttractions(day, list));
        return position == list.size() - 1
            ? "已添加景点：" + added.name()
            : "已添加景点：" + added.name() + "（插入为第 " + (position + 1) + " 站）";
    }

    private String replaceHotel(List<DayPlan> days, Integer dayIdx, String keyword) {
        DayPlan day = getDay(days, dayIdx);
        String city = day.city() == null || day.city().isBlank() ? "" : day.city();
        String acc = day.accommodation() == null ? "中端舒适" : day.accommodation();
        String currentName = day.hotel() == null ? "" : day.hotel().name();
        Hotel hotel = resolveReplacementHotel(city, acc, keyword, currentName);
        days.set(dayIdx, copyDayWithHotel(day, hotel));
        return "已更换酒店为：" + hotel.name();
    }

    /** 一次检索并同步替换同城全部入住日酒店，避免对多天重复检索与出现前后酒店不一致。 */
    private String replaceCityHotel(List<DayPlan> days, Integer dayIdx, String keyword) {
        DayPlan anchor = getDay(days, dayIdx == null ? 0 : dayIdx);
        String targetCity = anchor.city() == null ? "" : anchor.city().trim();
        String acc = anchor.accommodation() == null ? "中端舒适" : anchor.accommodation();
        String currentName = anchor.hotel() == null ? "" : anchor.hotel().name();
        Hotel hotel = resolveReplacementHotel(targetCity, acc, keyword, currentName);
        int updatedCount = 0;
        for (int i = 0; i < days.size(); i++) {
            DayPlan d = days.get(i);
            String dCity = d.city() == null ? "" : d.city().trim();
            if (targetCity.isBlank() || dCity.isBlank() || targetCity.equals(dCity)) {
                days.set(i, copyDayWithHotel(d, hotel));
                updatedCount++;
            }
        }
        return String.format("已将 %s %d 天入住酒店统一更换为：%s",
            targetCity.isBlank() ? "全程" : targetCity, updatedCount, hotel.name());
    }

    private String replaceAttractionPoi(List<DayPlan> days, Integer dayIdx, Integer itemIdx, MapPoi poi) {
        DayPlan day = getDay(days, dayIdx);
        if (poi == null || poi.name() == null || poi.name().isBlank()) {
            throw new BizException("请选择要替换的景点。");
        }
        List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
        int idx = itemIdx == null ? 0 : itemIdx;
        if (idx < 0 || idx >= list.size()) {
            throw new BizException("待替换的景点索引无效。");
        }
        Attraction old = list.get(idx);
        String city = day.city() == null ? "" : day.city();
        Attraction replacement = buildEnrichedAttraction(
            city,
            parseDayDate(day.date()),
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city : poi.address(),
            toLocation(poi.location()),
            old.visit_duration() == null || old.visit_duration() < 30 ? 120 : old.visit_duration(),
            "优选替换景点（高德实景）",
            simplifyCategory(poi.type(), "景点"),
            parseRating(poi.rating()),
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            poi.type(),
            poi.openTimeToday() == null ? "" : poi.openTimeToday(),
            poi.cost()
        );
        list.set(idx, replacement);
        days.set(dayIdx, withAttractions(day, list));
        return "已将「" + old.name() + "」替换为「" + replacement.name() + "」";
    }

    private String replaceMealPoi(
        List<DayPlan> days,
        Integer dayIdx,
        Integer itemIdx,
        String mealTypeHint,
        MapPoi poi
    ) {
        DayPlan day = getDay(days, dayIdx);
        if (poi == null || poi.name() == null || poi.name().isBlank()) {
            throw new BizException("请选择要替换的餐厅。");
        }
        List<Meal> meals = new ArrayList<>(day.meals() == null ? List.of() : day.meals());
        int targetIdx = -1;
        if (itemIdx != null && itemIdx >= 0 && itemIdx < meals.size()) {
            targetIdx = itemIdx;
        } else if (mealTypeHint != null && !mealTypeHint.isBlank()) {
            for (int i = 0; i < meals.size(); i++) {
                if (mealTypeHint.equalsIgnoreCase(meals.get(i).type())) {
                    targetIdx = i;
                    break;
                }
            }
        }
        String mealType = targetIdx >= 0
            ? meals.get(targetIdx).type()
            : (mealTypeHint == null || mealTypeHint.isBlank() ? "lunch" : mealTypeHint.trim().toLowerCase());
        int defaultCost = "breakfast".equals(mealType) ? 25 : ("lunch".equals(mealType) ? 70 : 90);
        int cost = poi.hasRealCost() && poi.cost() > 0 ? poi.safeCostInt(defaultCost) : defaultCost;
        String city = day.city() == null ? "" : day.city();
        // 换餐厅时继承用户已调整的用餐时间；没有自定义过则留空，由前端按餐别回退默认时间
        String inheritedTime = targetIdx >= 0 ? meals.get(targetIdx).safeStartTime() : "";
        Meal nextMeal = new Meal(
            mealType,
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city : poi.address(),
            toLocation(poi.location()),
            poi.tag() != null && !poi.tag().isBlank() ? "特色推荐：" + poi.tag() : "自选替换餐厅",
            cost,
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            inheritedTime
        );
        if (targetIdx >= 0) {
            String oldName = meals.get(targetIdx).name();
            meals.set(targetIdx, nextMeal);
            days.set(dayIdx, withMeals(day, meals));
            return "已将「" + oldName + "」替换为「" + nextMeal.name() + "」";
        }
        meals.add(nextMeal);
        days.set(dayIdx, withMeals(day, meals));
        return "已更新餐饮为「" + nextMeal.name() + "」";
    }

    private String replaceHotelPoi(List<DayPlan> days, Integer dayIdx, String scopeKeyword, MapPoi poi) {
        DayPlan day = getDay(days, dayIdx);
        if (poi == null || poi.name() == null || poi.name().isBlank()) {
            throw new BizException("请选择要替换的酒店。");
        }
        String city = day.city() == null ? "" : day.city().trim();
        String acc = day.accommodation() == null ? "中端舒适" : day.accommodation();
        var match = HotelBrandCatalog.matchBrand(poi.name());
        HotelBrandCatalog.Tier tier = match.map(HotelBrandCatalog.BrandMatch::tier)
            .orElse(HotelBrandCatalog.parseTier(acc));
        int nextCost = HotelBrandCatalog.estimateNightlyPrice(city, poi.name(), poi.type(), poi.cost(), tier.label());
        Hotel nextHotel = new Hotel(
            poi.name(),
            poi.address() == null || poi.address().isBlank() ? city : poi.address(),
            toLocation(poi.location()),
            "¥" + nextCost + "/晚（" + tier.label() + "参考）",
            poi.rating() == null || poi.rating().isBlank() ? "4.6" : poi.rating(),
            poi.distance() == null || poi.distance().isBlank() ? "交通便利" : poi.distance(),
            tier.label(),
            nextCost,
            poi.photoUrl() == null ? "" : poi.photoUrl(),
            match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""),
            tier.label()
        );
        boolean applyAllCityDays = "all_city_days".equalsIgnoreCase(scopeKeyword == null ? "" : scopeKeyword.trim());
        if (!applyAllCityDays) {
            days.set(dayIdx, copyDayWithHotel(day, nextHotel));
            return "已将第 " + (dayIdx + 1) + " 天酒店更换为「" + nextHotel.name() + "」";
        }
        int updated = 0;
        for (int i = 0; i < days.size(); i++) {
            DayPlan d = days.get(i);
            String dCity = d.city() == null ? "" : d.city().trim();
            if (city.isBlank() || dCity.isBlank() || city.equals(dCity)) {
                days.set(i, copyDayWithHotel(d, nextHotel));
                updated++;
            }
        }
        return String.format("已将 %s %d 天入住酒店更换为「%s」", city.isBlank() ? "全程" : city, updated, nextHotel.name());
    }

    private DayPlan withMeals(DayPlan day, List<Meal> meals) {
        return new DayPlan(
            day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
            day.description(), day.transportation(), day.accommodation(), day.hotel(),
            day.attractions(), List.copyOf(meals), day.alternatives(), day.holiday_info()
        );
    }

    private DayPlan copyDayWithHotel(DayPlan day, Hotel hotel) {
        return new DayPlan(
            day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
            day.description(), day.transportation(), day.accommodation(), hotel, day.attractions(), day.meals(),
            day.alternatives(), day.holiday_info()
        );
    }

    private Hotel resolveReplacementHotel(String city, String acc, String keyword, String currentName) {
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.parseTier(
            keyword != null && !keyword.isBlank() ? keyword : acc);
        String trimmedKw = keyword == null ? "" : keyword.trim();
        String query = trimmedKw.isBlank()
            ? city + " " + HotelBrandCatalog.citySearchKeywordBatches(targetTier).getFirst()
            : trimmedKw;
        if (localPoiService != null && !trimmedKw.isBlank()) {
            Optional<PoiDetailVO> localHotel = localPoiService.findByCityAndName(city, trimmedKw);
            if (localHotel.isPresent()) {
                PoiDetailVO local = localHotel.get();
                int nightCost = resolveLocalSkuPrice(local, local.getRefPrice());
                Location loc = local.getLongitude() != null && local.getLatitude() != null
                    ? new Location(local.getLongitude().doubleValue(), local.getLatitude().doubleValue())
                    : null;
                var match = HotelBrandCatalog.matchBrand(local.getName());
                String tierLabel = match.map(m -> m.tier().label()).orElse(targetTier.label());
                return new Hotel(
                    local.getName(),
                    local.getAddress() == null || local.getAddress().isBlank() ? city : local.getAddress(),
                    loc,
                    "¥" + nightCost + "/晚",
                    local.getRating() == null ? "4.6" : local.getRating().toPlainString(),
                    "市中心交通便利",
                    tierLabel,
                    nightCost,
                    local.getImageUrl() == null ? "" : local.getImageUrl(),
                    match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""),
                    tierLabel
                );
            }
        }
        try {
            // 指定具体酒店名时先放宽类型码为 100000，避免因星级子编码过窄漏掉目标酒店
            List<MapPoi> pois = !trimmedKw.isBlank()
                ? amapMapContextService.searchPois(city, query, AMAP_HOTEL_TYPE, 8)
                : amapMapContextService.searchPois(city, query, targetTier.amapTypes(), 8);
            if (pois.isEmpty()) {
                pois = amapMapContextService.searchPois(city, query, AMAP_HOTEL_TYPE, 8);
            }
            if (pois.isEmpty()) {
                throw new BizException("未在高德地图找到匹配酒店：" + query);
            }
            MapPoi picked = pois.stream()
                .filter(p -> trimmedKw.isBlank() ? !p.name().equals(currentName) : true)
                .sorted(java.util.Comparator.comparingInt(p -> HotelBrandCatalog.chainPriorityBucket(p, targetTier)))
                .findFirst()
                .orElse(pois.getFirst());
            var match = HotelBrandCatalog.matchBrand(picked.name());
            int nextCost = HotelBrandCatalog.estimateNightlyPrice(
                city, picked.name(), picked.type(), picked.cost(), acc);
            String tierLabel = match.map(m -> m.tier().label()).orElse(targetTier.label());
            return new Hotel(
                picked.name(),
                picked.address() == null || picked.address().isBlank() ? city : picked.address(),
                toLocation(picked.location()),
                "¥" + nextCost + "/晚（" + tierLabel + "参考）",
                picked.rating() == null || picked.rating().isBlank() ? "4.5" : picked.rating(),
                picked.distance() == null || picked.distance().isBlank() ? "交通便利" : picked.distance(),
                tierLabel,
                nextCost,
                picked.photoUrl() == null ? "" : picked.photoUrl(),
                match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""),
                tierLabel
            );
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException("高德搜索酒店失败：" + ex.getMessage());
        }
    }

    private DayPlan getDay(List<DayPlan> days, Integer idx) {
        if (idx == null || idx < 0 || idx >= days.size()) {
            throw new BizException("天次索引无效：" + idx);
        }
        return days.get(idx);
    }

    /** 批量确定性操作入口：直接应用确认过的 ops。 */
    private String applyProvidedOps(List<DayPlan> days, List<AiAdjustOp> ops) {
        if (ops == null || ops.isEmpty()) {
            throw new BizException("缺少要应用的调整操作。");
        }
        ApplyOutcome outcome = applyOps(days, ops);
        if (outcome.applied() == 0) {
            throw new BizException("这些调整都无效，行程未改动。");
        }
        String message = "已应用 " + outcome.applied() + " 处调整";
        if (outcome.skipped() > 0) {
            message += "，跳过 " + outcome.skipped() + " 处无效调整";
        }
        return message;
    }

    /**
     * 逐条执行 AI 操作：非法/越界的操作跳过并计数，避免模型幻觉中断整次调整。
     */
    private ApplyOutcome applyOps(List<DayPlan> days, List<AiAdjustOp> ops) {
        if (ops == null || ops.isEmpty()) {
            return new ApplyOutcome(0, 0);
        }
        int applied = 0;
        int skipped = 0;
        int limit = Math.min(ops.size(), 16);
        for (int i = 0; i < limit; i++) {
            AiAdjustOp op = ops.get(i);
            try {
                if (op == null || op.safeType().isBlank()) {
                    skipped++;
                    continue;
                }
                String result = switch (op.safeType()) {
                    case "remove_attraction" -> removeAttraction(days, op.day_index(), op.item_index());
                    case "move_attraction" -> moveAttraction(days, op.day_index(), op.item_index(), op.target_day_index());
                    case "swap_days" -> swapDays(days, op.day_index(), op.target_day_index());
                    case "add_attraction" -> addAttraction(days, op.day_index(), op.keyword());
                    case "replace_hotel" -> replaceHotel(days, op.day_index(), op.keyword());
                    case "replace_city_hotel" -> replaceCityHotel(days, op.day_index(), op.keyword());
                    case "optimize_day_route" -> optimizeDayRoute(days, op.day_index());
                    default -> throw new BizException("不支持的操作：" + op.safeType());
                };
                applied++;
                log.info("[TripAdjust] AI 操作执行成功 type={} result={}", op.safeType(), result);
            } catch (Exception ex) {
                skipped++;
                log.warn("[TripAdjust] 跳过无效 AI 操作 op={} reason={}", op, ex.getMessage());
            }
        }
        if (ops.size() > limit) {
            skipped += ops.size() - limit;
        }
        return new ApplyOutcome(applied, skipped);
    }

    private record ApplyOutcome(int applied, int skipped) {
    }

    private DayPlan withAttractions(DayPlan day, List<Attraction> attractions) {
        String desc = day.description();
        if (desc != null && (desc.startsWith("手动精选路线：") || desc.startsWith("顺路优化路线："))) {
            String prefix = desc.startsWith("手动精选路线：") ? "手动精选路线：" : "顺路优化路线：";
            desc = prefix + attractions.stream().map(Attraction::name).collect(java.util.stream.Collectors.joining(" → "));
        }
        return new DayPlan(
            day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
            desc, day.transportation(), day.accommodation(), day.hotel(),
            List.copyOf(attractions), day.meals(), day.alternatives(), day.holiday_info()
        );
    }

    private int resolveLocalSkuPrice(PoiDetailVO poi, BigDecimal fallback) {
        if (poi.getSkus() != null && !poi.getSkus().isEmpty()) {
            return poi.getSkus().stream()
                .filter(s -> s.getStatus() != null && s.getStatus() == 1 && s.getPrice() != null)
                .map(PoiSkuEntity::getPrice)
                .min(BigDecimal::compareTo)
                .map(BigDecimal::intValue)
                .orElse(fallback == null ? 0 : fallback.intValue());
        }
        return fallback == null ? 0 : fallback.intValue();
    }

    /** 圆周旅迹式「一键顺路优化」：以当天酒店为起点跑最近邻 + 2-opt，并把夜景地标排到最后。 */
    private String optimizeDayRoute(List<DayPlan> days, Integer dayIdx) {
        DayPlan day = getDay(days, dayIdx);
        List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
        if (list.size() <= 1) {
            return "当天景点不足 2 个，无需重排";
        }
        Location startLoc = day.hotel() != null ? day.hotel().location() : null;
        double beforeKm = routeDistanceKm(startLoc, list);

        List<Attraction> remaining = new ArrayList<>(list);
        List<Attraction> nightSpots = new ArrayList<>();
        remaining.removeIf(a -> {
            if (TripRouteEnricherService.isNightSpot(a.name())) {
                nightSpots.add(a);
                return true;
            }
            return false;
        });

        List<Attraction> ordered = new ArrayList<>();
        Location cursor = startLoc;
        while (!remaining.isEmpty()) {
            Attraction best = remaining.getFirst();
            double bestDist = Double.MAX_VALUE;
            for (Attraction a : remaining) {
                double d = distanceKm(cursor, a.location());
                if (d < bestDist) {
                    bestDist = d;
                    best = a;
                }
            }
            remaining.remove(best);
            ordered.add(best);
            if (best.location() != null) {
                cursor = best.location();
            }
        }
        // 2-opt 消除交叉折返
        boolean improved = true;
        while (improved && ordered.size() >= 3) {
            improved = false;
            for (int i = 0; i < ordered.size() - 1; i++) {
                for (int j = i + 1; j < ordered.size(); j++) {
                    double cur = routeDistanceKm(startLoc, ordered);
                    List<Attraction> cand = new ArrayList<>(ordered);
                    java.util.Collections.reverse(cand.subList(i, j + 1));
                    if (routeDistanceKm(startLoc, cand) + 0.05 < cur) {
                        ordered = cand;
                        improved = true;
                    }
                }
            }
        }
        ordered.addAll(nightSpots);
        // 清空旧起止时间，交由 TripRouteEnricherService 按新顺序重算真实时间轴
        List<Attraction> resetTimes = ordered.stream()
            .map(Attraction::withClearedTransit)
            .toList();
        days.set(dayIdx, withAttractions(day, resetTimes));
        double afterKm = routeDistanceKm(startLoc, resetTimes);
        double savedKm = Math.max(0, beforeKm - afterKm);
        return savedKm >= 0.2
            ? String.format("已顺路重排第 %d 天，预计减少折返 %.1f 公里并重算真实通勤时间", dayIdx + 1, savedKm)
            : String.format("已校验第 %d 天动线并重算站间真实通勤时间", dayIdx + 1);
    }

    /** 拖拽排序：按前端传来的新下标顺序重排当天景点并重算站间交通。 */
    private String reorderDayAttractions(List<DayPlan> days, Integer dayIdx, List<Integer> orderIndices) {
        DayPlan day = getDay(days, dayIdx);
        List<Attraction> orig = day.attractions() == null ? List.of() : day.attractions();
        if (orderIndices == null || orderIndices.size() != orig.size()) {
            throw new BizException("拖拽排序参数与当天景点数量不匹配");
        }
        List<Attraction> reordered = new ArrayList<>(orig.size());
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (Integer idx : orderIndices) {
            if (idx == null || idx < 0 || idx >= orig.size() || !seen.add(idx)) {
                throw new BizException("拖拽排序索引无效");
            }
            Attraction a = orig.get(idx);
            reordered.add(a.withClearedTransit());
        }
        days.set(dayIdx, withAttractions(day, reordered));
        return "已按拖拽顺序更新第 " + (dayIdx + 1) + " 天日程并重算真实站间通勤";
    }

    /** 同片区秒换景点：优先从周边 5km 内查找未去过的高评分真实景点替换当前站点。 */
    private String swapSimilarPoi(List<DayPlan> days, Integer dayIdx, Integer itemIdx) {
        DayPlan day = getDay(days, dayIdx);
        List<Attraction> list = new ArrayList<>(day.attractions() == null ? List.of() : day.attractions());
        if (itemIdx == null || itemIdx < 0 || itemIdx >= list.size()) {
            throw new BizException("请选择要替换的景点");
        }
        Attraction target = list.get(itemIdx);
        String city = day.city() == null ? "" : day.city();
        java.util.Set<String> usedNames = new java.util.HashSet<>();
        for (DayPlan d : days) {
            if (d.attractions() != null) {
                d.attractions().forEach(a -> usedNames.add(a.name()));
            }
        }
        Attraction replacement = null;
        java.time.LocalDate travelDate = parseDayDate(day.date());
        if (target.location() != null && target.location().longitude() != null && target.location().latitude() != null) {
            try {
                com.zkry.map.dto.MapPoint center = new com.zkry.map.dto.MapPoint(
                    target.location().longitude(), target.location().latitude());
                List<MapPoi> around = amapMapContextService.searchPoisAround(city, center, 5000, "110000", "", 10);
                for (MapPoi cand : around) {
                    if (cand != null && cand.name() != null && !usedNames.contains(cand.name())
                        && !cand.name().contains("-")
                        && !cand.name().contains(target.name())
                        && !target.name().contains(cand.name())) {
                        replacement = buildEnrichedAttraction(
                            city,
                            travelDate,
                            cand.name(),
                            cand.address() == null || cand.address().isBlank() ? city : cand.address(),
                            toLocation(cand.location()),
                            120,
                            "同片区 5km 内高德实景优选替换",
                            simplifyCategory(cand.type(), "景点"),
                            parseRating(cand.rating()),
                            cand.photoUrl() == null ? "" : cand.photoUrl(),
                            cand.type(),
                            cand.openTimeToday() == null ? "" : cand.openTimeToday(),
                            cand.cost()
                        );
                        break;
                    }
                }
            } catch (Exception ex) {
                log.warn("[TripAdjust] 周边替换高德检索失败 city={} reason={}", city, ex.getMessage());
            }
        }
        if (replacement == null && localPoiService != null) {
            var locals = localPoiService.listCityPois(city, PoiService.CAT_ATTRACTION, null, null, null, 12);
            for (var p : locals) {
                if (!usedNames.contains(p.getName())) {
                    Location loc = p.getLongitude() != null && p.getLatitude() != null
                        ? new Location(p.getLongitude().doubleValue(), p.getLatitude().doubleValue()) : null;
                    replacement = buildEnrichedAttraction(
                        city,
                        travelDate,
                        p.getName(),
                        p.getAddress() == null ? city : p.getAddress(),
                        loc,
                        p.getSuggestedDuration() == null ? 120 : p.getSuggestedDuration(),
                        p.getDescription() == null ? "同城精选替代景点" : p.getDescription(),
                        p.getIsIndoor() != null && p.getIsIndoor() == 1 ? "室内场馆" : "精选景点",
                        p.getRating() == null ? 4.6 : p.getRating().doubleValue(),
                        p.getImageUrl() == null ? "" : p.getImageUrl(),
                        p.getTags() == null ? "" : p.getTags(),
                        p.getOpenTime() == null ? "" : p.getOpenTime()
                    );
                    break;
                }
            }
        }
        if (replacement == null) {
            throw new BizException("周边 5 公里暂无更多未游览的替代景点");
        }
        list.set(itemIdx, replacement);
        days.set(dayIdx, withAttractions(day, list));
        return "已将「" + target.name() + "」替换为同片区景点「" + replacement.name() + "」";
    }

    private double routeDistanceKm(Location start, List<Attraction> list) {
        double sum = 0;
        Location cur = start;
        for (Attraction a : list) {
            if (cur != null && a.location() != null) {
                sum += distanceKm(cur, a.location());
            }
            if (a.location() != null) {
                cur = a.location();
            }
        }
        return sum;
    }

    private double distanceKm(Location a, Location b) {
        if (a == null || b == null || a.longitude() == null || a.latitude() == null
            || b.longitude() == null || b.latitude() == null) {
            return 0;
        }
        double lat1 = Math.toRadians(a.latitude());
        double lat2 = Math.toRadians(b.latitude());
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private Attraction buildEnrichedAttraction(
        String city,
        java.time.LocalDate travelDate,
        String name,
        String address,
        Location loc,
        int duration,
        String desc,
        String category,
        double rating,
        String imageUrl,
        String amapType,
        String fallbackOpenTime
    ) {
        return buildEnrichedAttraction(city, travelDate, name, address, loc, duration, desc, category,
            rating, imageUrl, amapType, fallbackOpenTime, null);
    }

    private Attraction buildEnrichedAttraction(
        String city,
        java.time.LocalDate travelDate,
        String name,
        String address,
        Location loc,
        int duration,
        String desc,
        String category,
        double rating,
        String imageUrl,
        String amapType,
        String fallbackOpenTime,
        Double amapCost
    ) {
        LiveTravelFactService.SpotFact liveFact = null;
        if (liveTravelFactService != null && city != null && !city.isBlank() && name != null && !name.isBlank()) {
            try {
                liveFact = liveTravelFactService.enrichSingleSpot(city, name, travelDate).orElse(null);
            } catch (Exception ex) {
                log.debug("[TripAdjust] 景点联网核价跳过 city={} name={} reason={}", city, name, ex.getMessage());
            }
        }
        LiveTravelFactService.SpotFact resolved = LiveTravelFactService.resolveAttractionPricing(
            name, amapType, liveFact, amapCost);
        String effectiveOpenTime = fallbackOpenTime != null && !fallbackOpenTime.isBlank()
            ? fallbackOpenTime
            : resolved.openHours();
        return new Attraction(
            name,
            address,
            loc,
            duration,
            desc,
            category,
            rating,
            imageUrl,
            resolved.ticketPrice(),
            "",
            "",
            null,
            effectiveOpenTime,
            "",
            resolved.priceSource(),
            resolved.reservationRequired(),
            resolved.reservationTip(),
            resolved.closedDays(),
            resolved.safePriceType(),
            resolved.priceNote(),
            resolved.officialChannel(),
            resolved.verifiedAt()
        );
    }

    private static java.time.LocalDate parseDayDate(String dateText) {
        if (dateText != null && !dateText.isBlank()) {
            try {
                return java.time.LocalDate.parse(dateText.trim());
            } catch (Exception ignored) {
                // fallback today
            }
        }
        return java.time.LocalDate.now();
    }

    private static String simplifyCategory(String rawType, String fallback) {
        if (rawType == null || rawType.isBlank()) {
            return fallback;
        }
        String[] parts = rawType.split(";");
        return parts.length > 0 && !parts[parts.length - 1].isBlank() ? parts[parts.length - 1] : fallback;
    }

    private static Double parseRating(String rating) {
        if (rating == null || rating.isBlank()) {
            return 4.5;
        }
        try {
            return Double.parseDouble(rating.trim());
        } catch (NumberFormatException ex) {
            return 4.5;
        }
    }

    private static Location toLocation(com.zkry.map.dto.MapPoint point) {
        if (point == null || !point.available()) {
            return null;
        }
        return new Location(point.longitude(), point.latitude());
    }

    private record FeedbackSnapshot(String city, String rejectedName) {}

    private FeedbackSnapshot captureFeedbackBefore(List<DayPlan> days, String action, TripPlanAdjustRequest req) {
        if (localPoiService == null || req == null || req.day_index() == null
            || req.day_index() < 0 || req.day_index() >= days.size()) {
            return null;
        }
        DayPlan day = days.get(req.day_index());
        if (day == null) return null;
        String city = day.city() == null ? "" : day.city();
        return switch (action) {
            case "remove_attraction", "swap_similar_poi", "replace_attraction_poi" -> {
                if (req.item_index() != null && day.attractions() != null
                    && req.item_index() >= 0 && req.item_index() < day.attractions().size()) {
                    Attraction a = day.attractions().get(req.item_index());
                    yield a != null && a.name() != null ? new FeedbackSnapshot(city, a.name()) : null;
                }
                yield null;
            }
            case "replace_meal_poi" -> {
                if (req.item_index() != null && day.meals() != null
                    && req.item_index() >= 0 && req.item_index() < day.meals().size()) {
                    Meal m = day.meals().get(req.item_index());
                    yield m != null && m.name() != null ? new FeedbackSnapshot(city, m.name()) : null;
                }
                yield null;
            }
            case "replace_hotel", "replace_city_hotel", "replace_hotel_poi" -> {
                Hotel h = day.hotel();
                yield h != null && h.name() != null ? new FeedbackSnapshot(city, h.name()) : null;
            }
            default -> null;
        };
    }

    private void recordImplicitFeedbackAsync(
        FeedbackSnapshot before,
        List<DayPlan> afterDays,
        String action,
        TripPlanAdjustRequest req
    ) {
        if (localPoiService == null) {
            return;
        }
        String acceptedCity = before != null ? before.city() : "";
        String acceptedName = req != null && req.poi() != null && req.poi().name() != null
            ? req.poi().name().trim()
            : "";
        if (acceptedName.isBlank() && before != null && req != null && req.day_index() != null
            && req.day_index() >= 0 && req.day_index() < afterDays.size()) {
            DayPlan afterDay = afterDays.get(req.day_index());
            if ("swap_similar_poi".equals(action) && req.item_index() != null
                && afterDay.attractions() != null && req.item_index() < afterDay.attractions().size()) {
                Attraction nextAttr = afterDay.attractions().get(req.item_index());
                if (nextAttr != null && nextAttr.name() != null) {
                    acceptedName = nextAttr.name();
                }
            }
        }
        if ((before == null || before.rejectedName().isBlank()) && acceptedName.isBlank()) {
            return;
        }
        final String rejectCity = before == null ? "" : before.city();
        final String rejectName = before == null ? "" : before.rejectedName();
        final String acceptCity = acceptedCity;
        final String acceptName = acceptedName;
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().submit(
            com.zkry.common.core.concurrency.TripstarContextPropagation.wrap(() -> {
                if (!rejectName.isBlank() && !rejectName.equals(acceptName)) {
                    try {
                        localPoiService.recordFeedback(rejectCity, rejectName, false);
                    } catch (Exception ignored) {
                        // ignore
                    }
                }
                if (!acceptName.isBlank()) {
                    try {
                        localPoiService.recordFeedback(acceptCity, acceptName, true);
                    } catch (Exception ignored) {
                        // ignore
                    }
                }
            })
        );
    }

    private static String inferAccommodation(List<DayPlan> days) {
        if (days == null) {
            return "";
        }
        for (DayPlan day : days) {
            if (day != null && day.accommodation() != null && !day.accommodation().isBlank()) {
                return day.accommodation();
            }
        }
        return "";
    }
}
