package com.zkry.trip.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.domain.TripDayItemEntity;
import com.zkry.trip.domain.TripPlanEntity;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.SavedTripDtos.ManualTripCreateRequest;
import com.zkry.trip.dto.SavedTripDtos.ManualTripDayInput;
import com.zkry.trip.dto.SavedTripDtos.SavedTripDetailVO;
import com.zkry.trip.dto.SavedTripDtos.SavedTripSummaryVO;
import com.zkry.trip.dto.SavedTripDtos.TripPlanSaveRequest;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanSource;
import com.zkry.trip.dto.TripTransportMode;
import com.zkry.trip.dto.WeatherInfo;
import com.zkry.trip.mapper.TripDayItemMapper;
import com.zkry.trip.mapper.TripPlanMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 行程持久化与纯 SSM 手动建行程服务（零 AI 依赖）。
 */
@Service
public class TripPlanPersistenceService {

    private static final Logger log = LoggerFactory.getLogger(TripPlanPersistenceService.class);

    private final TripPlanMapper tripPlanMapper;
    private final TripDayItemMapper tripDayItemMapper;
    private final PoiService poiService;
    private final AmapMapContextService amapMapContextService;
    private final TripTimelineRescheduler timelineRescheduler;
    private final TripPlanValidator validator;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TripRouteEnricherService routeEnricherService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TripPlanQualityEvaluator qualityEvaluator;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GeoCoordinateBackfillService coordinateBackfillService;

    public TripPlanPersistenceService(
        TripPlanMapper tripPlanMapper,
        TripDayItemMapper tripDayItemMapper,
        PoiService poiService,
        AmapMapContextService amapMapContextService,
        TripTimelineRescheduler timelineRescheduler,
        TripPlanValidator validator
    ) {
        this.tripPlanMapper = tripPlanMapper;
        this.tripDayItemMapper = tripDayItemMapper;
        this.poiService = poiService;
        this.amapMapContextService = amapMapContextService;
        this.timelineRescheduler = timelineRescheduler;
        this.validator = validator;
    }

    public PageResult<SavedTripSummaryVO> listUserTrips(Long userId, int pageNum, int pageSize) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 50);
        Page<TripPlanEntity> page = tripPlanMapper.selectPage(
            new Page<>(safePage, safeSize),
            new LambdaQueryWrapper<TripPlanEntity>()
                .eq(TripPlanEntity::getUserId, userId)
                .orderByDesc(TripPlanEntity::getUpdateTime)
                .orderByDesc(TripPlanEntity::getId)
        );
        List<SavedTripSummaryVO> records = page.getRecords().stream()
            .map(this::toSummary)
            .toList();
        return PageResult.of(records, page.getTotal(), safePage, safeSize);
    }

    public SavedTripDetailVO getUserTripDetail(Long userId, String idOrUid, boolean isAdmin) {
        TripPlanEntity entity = findByIdOrUid(idOrUid)
            .orElseThrow(() -> new BizException(CommonErrorCode.NOT_FOUND, "行程不存在"));
        if (!isAdmin && !entity.getUserId().equals(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权访问他人的行程");
        }
        return toDetail(entity);
    }

    public Optional<TripPlanEntity> findByIdOrUid(String idOrUid) {
        if (idOrUid == null || idOrUid.isBlank()) {
            return Optional.empty();
        }
        String trimmed = idOrUid.trim();
        try {
            long numericId = Long.parseLong(trimmed);
            TripPlanEntity byId = tripPlanMapper.selectById(numericId);
            if (byId != null) {
                return Optional.of(byId);
            }
        } catch (NumberFormatException ignored) {
            // fallback to plan_uid
        }
        TripPlanEntity byUid = tripPlanMapper.selectOne(new LambdaQueryWrapper<TripPlanEntity>()
            .eq(TripPlanEntity::getPlanUid, trimmed)
            .last("LIMIT 1"));
        return Optional.ofNullable(byUid);
    }

    /**
     * 纯 SSM 手动建行程：编排零大模型依赖，直接基于高德实时天气与景点按月联网核价生成完整行程并落库。
     */
    @Transactional(rollbackFor = Exception.class)
    public SavedTripDetailVO createManualTrip(Long userId, ManualTripCreateRequest request) {
        if (request == null || isBlank(request.getCity())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请选择目的地城市");
        }
        if (request.getDays() == null || request.getDays().isEmpty()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请至少配置 1 天日程");
        }
        String primaryCity = request.getCity().trim();
        LocalDate startDate = parseDateOrTomorrow(request.getStartDate());
        String transportation = isBlank(request.getTransportation()) ? "公共交通" : request.getTransportation().trim();
        String accommodation = isBlank(request.getAccommodation()) ? "自选酒店" : request.getAccommodation().trim();

        Map<Long, PoiDetailVO> attrPoiById = new LinkedHashMap<>();
        Map<String, List<com.zkry.map.dto.MapPoi>> attrProbesByCity = new LinkedHashMap<>();
        for (ManualTripDayInput input : request.getDays()) {
            String dayCity = input != null && !isBlank(input.getCity()) ? input.getCity().trim() : primaryCity;
            if (input != null && input.getAttractionIds() != null) {
                for (Long poiId : input.getAttractionIds()) {
                    if (poiId == null || attrPoiById.containsKey(poiId)) {
                        continue;
                    }
                    PoiDetailVO poi = poiService.getPoiDetail(poiId);
                    attrPoiById.put(poiId, poi);
                    attrProbesByCity.computeIfAbsent(dayCity, k -> new ArrayList<>())
                        .add(new com.zkry.map.dto.MapPoi(
                            poi.getName(), safeText(poi.getAddress()), null,
                            safeText(poi.getTags()), "", "", safeText(poi.getOpenTime())));
                }
            }
        }
        Map<String, Map<String, LiveTravelFactService.SpotFact>> liveFactsByCity = new LinkedHashMap<>();
        if (liveTravelFactService != null && !attrProbesByCity.isEmpty()) {
            attrProbesByCity.forEach((cityKey, probes) -> {
                try {
                    liveFactsByCity.put(cityKey, liveTravelFactService.enrichAttractions(cityKey, probes, startDate));
                } catch (Exception ex) {
                    log.warn("[ManualTrip] 景点联网核价跳过 city={} reason={}", cityKey, ex.getMessage());
                }
            });
        }

        List<DayPlan> rawDays = new ArrayList<>();
        Set<String> citiesSet = new LinkedHashSet<>();
        citiesSet.add(primaryCity);

        for (int i = 0; i < request.getDays().size(); i++) {
            ManualTripDayInput input = request.getDays().get(i);
            String dayCity = input != null && !isBlank(input.getCity()) ? input.getCity().trim() : primaryCity;
            citiesSet.add(dayCity);
            LocalDate date = startDate.plusDays(i);
            Map<String, LiveTravelFactService.SpotFact> cityFacts = liveFactsByCity.getOrDefault(dayCity, Map.of());

            List<Attraction> attractions = new ArrayList<>();
            if (input != null && input.getAttractionIds() != null) {
                for (Long poiId : input.getAttractionIds()) {
                    PoiDetailVO poi = attrPoiById.getOrDefault(poiId, poiService.getPoiDetail(poiId));
                    LiveTravelFactService.SpotFact resolved = LiveTravelFactService.resolveAttractionPricing(
                        poi.getName(), safeText(poi.getTags()), cityFacts.get(poi.getName()));
                    String openTime = !isBlank(poi.getOpenTime()) ? poi.getOpenTime() : resolved.openHours();
                    attractions.add(new Attraction(
                        poi.getName(),
                        safeText(poi.getAddress()),
                        toLocation(poi),
                        poi.getSuggestedDuration() == null || poi.getSuggestedDuration() <= 0 ? 120 : poi.getSuggestedDuration(),
                        safeText(poi.getDescription()),
                        poi.getIsIndoor() != null && poi.getIsIndoor() == 1 ? "室内场馆" : "精选景点",
                        poi.getRating() == null ? 4.5 : poi.getRating().doubleValue(),
                        safeText(poi.getImageUrl()),
                        resolved.ticketPrice(),
                        "",
                        "",
                        null,
                        openTime,
                        "",
                        resolved.priceSource(),
                        resolved.reservationRequired(),
                        resolved.reservationTip(),
                        resolved.closedDays(),
                        resolved.safePriceType(),
                        resolved.priceNote(),
                        resolved.officialChannel(),
                        resolved.verifiedAt()
                    ));
                }
            }

            Hotel hotel = null;
            if (input != null && input.getHotelId() != null) {
                PoiDetailVO hotelPoi = poiService.getPoiDetail(input.getHotelId());
                int nightCost = resolveMinSkuPrice(hotelPoi, hotelPoi.getRefPrice());
                var match = HotelBrandCatalog.matchBrand(hotelPoi.getName());
                String tierLabel = match.map(m -> m.tier().label())
                    .orElse(HotelBrandCatalog.parseTier(accommodation).label());
                hotel = new Hotel(
                    hotelPoi.getName(),
                    safeText(hotelPoi.getAddress()),
                    toLocation(hotelPoi),
                    "¥" + nightCost + "/晚",
                    hotelPoi.getRating() == null ? "4.6" : hotelPoi.getRating().toPlainString(),
                    "市中心交通便利",
                    tierLabel,
                    nightCost,
                    safeText(hotelPoi.getImageUrl()),
                    match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""),
                    tierLabel
                );
            }

            List<Meal> meals = new ArrayList<>();
            if (input != null && input.getRestaurantIds() != null && !input.getRestaurantIds().isEmpty()) {
                for (int rIdx = 0; rIdx < Math.min(2, input.getRestaurantIds().size()); rIdx++) {
                    PoiDetailVO rest = poiService.getPoiDetail(input.getRestaurantIds().get(rIdx));
                    int cost = rest.getRefPrice() == null ? 80 : rest.getRefPrice().intValue();
                    meals.add(new Meal(
                        rIdx == 0 ? "lunch" : "dinner",
                        rest.getName(),
                        safeText(rest.getAddress()),
                        toLocation(rest),
                        safeText(rest.getDescription()),
                        cost,
                        safeText(rest.getImageUrl())
                    ));
                }
            } else {
                meals.add(new Meal("lunch", dayCity + "当地特色午餐", dayCity, null, "按游览路线就近用餐", 70, ""));
                meals.add(new Meal("dinner", dayCity + "风味晚餐", dayCity, null, "晚间自由品尝当地美食", 90, ""));
            }

            String desc = attractions.isEmpty()
                ? dayCity + "自由休闲日"
                : "手动精选路线：" + String.join(" → ", attractions.stream().map(Attraction::name).toList());
            rawDays.add(new DayPlan(
                date.toString(),
                i,
                dayCity,
                false,
                "",
                desc,
                transportation,
                accommodation,
                hotel,
                attractions,
                meals
            ));
        }

        // 零 AI 时间轴排班 + 无定位坐标补齐 + 高德真实站间交通衔接 + 精确预算汇总
        List<DayPlan> locatedDays = coordinateBackfillService == null
            ? rawDays
            : coordinateBackfillService.backfillDays(rawDays, primaryCity);
        TripTimelineRescheduler.Result timeline = timelineRescheduler.reschedule(locatedDays);
        String transportMode = TripTransportMode.normalize(null, transportation);
        List<DayPlan> enrichedDays = routeEnricherService == null
            ? timeline.days()
            : routeEnricherService.enrichDays(timeline.days(), transportMode);
        Budget budget = validator.calculateBudget(enrichedDays, transportation);
        List<WeatherInfo> weatherInfos = fetchLiveWeather(primaryCity, startDate, enrichedDays.size());

        String title = isBlank(request.getTitle())
            ? primaryCity + " " + enrichedDays.size() + " 日手动精选行程"
            : request.getTitle().trim();
        TripPlan plan = new TripPlan(
            primaryCity,
            new ArrayList<>(citiesSet),
            startDate.toString(),
            startDate.plusDays(Math.max(0, enrichedDays.size() - 1)).toString(),
            enrichedDays,
            weatherInfos,
            "本行程景点门票已按出发月份联网核验，并自动计算站间真实通勤线路、高德实时天气与预算；支持拖拽微调、顺路重排或一键预订。",
            budget,
            transportMode,
            title,
            List.of(
                new TripPlanSource("live-enrich", "实时票价与预约核验", "景点门票按出发月份联网核验并写入 Redis 缓存，未知票价标为以官方为准"),
                new TripPlanSource("database", "本地 MySQL POI 库", "提供景点地理信息与酒店/套餐库存事务"),
                new TripPlanSource("amap", "高德地图 API", "实时天气预报、站间真实路网耗时与导航绘制")
            )
        );

        TripPlanQualityEvaluator evaluator = qualityEvaluator != null ? qualityEvaluator : new TripPlanQualityEvaluator();
        Integer targetBudgetInt = request.getTargetBudget() == null ? null : request.getTargetBudget().intValue();
        TripPlanSaveRequest saveReq = new TripPlanSaveRequest();
        saveReq.setTitle(title);
        saveReq.setTargetBudget(request.getTargetBudget());
        saveReq.setSourceMode("MANUAL");
        saveReq.setStrategyUsed("manual-ssm");
        saveReq.setPlan(plan);
        saveReq.setReview(evaluator.evaluate(plan, targetBudgetInt, accommodation));
        return saveOrUpdatePlan(userId, saveReq);
    }

    /**
     * 统一落库/更新行程（同时支持手动行程与 AI 生成行程），并同步写入 t_trip_day_item 关系明细表。
     */
    @Transactional(rollbackFor = Exception.class)
    public SavedTripDetailVO saveOrUpdatePlan(Long userId, TripPlanSaveRequest request) {
        if (request == null || request.getPlan() == null) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "缺少待保存的行程数据");
        }
        TripPlan plan = request.getPlan();
        String planUid = isBlank(request.getPlanUid())
            ? "trip-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            : request.getPlanUid().trim();

        TripPlanEntity entity = tripPlanMapper.selectOne(new LambdaQueryWrapper<TripPlanEntity>()
            .eq(TripPlanEntity::getPlanUid, planUid)
            .last("LIMIT 1"));

        boolean isUpdate = entity != null && entity.getUserId().equals(userId);
        if (entity != null && !entity.getUserId().equals(userId)) {
            // 如果 planUid 属于他人，为当前用户生成独立副本
            planUid = "trip-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            entity = null;
        }
        if (entity == null) {
            entity = new TripPlanEntity();
            entity.setPlanUid(planUid);
            entity.setUserId(userId);
        }

        List<DayPlan> days = plan.days() == null ? List.of() : plan.days();
        String city = !isBlank(plan.city()) ? plan.city().trim()
            : (!days.isEmpty() && !isBlank(days.getFirst().city()) ? days.getFirst().city() : "未知城市");
        String title = !isBlank(request.getTitle())
            ? request.getTitle().trim()
            : (!isBlank(plan.title()) ? plan.title().trim() : city + " · " + Math.max(1, days.size()) + " 天行程");

        LocalDate startDate = parseDateOrTomorrow(plan.start_date());
        LocalDate endDate = parseDateOrDefault(plan.end_date(), startDate.plusDays(Math.max(0, days.size() - 1)));
        BigDecimal estimatedCost = plan.budget() != null && plan.budget().total() != null
            ? BigDecimal.valueOf(plan.budget().total())
            : BigDecimal.ZERO;

        entity.setTitle(title);
        entity.setCity(city);
        entity.setCitiesJson(JsonUtils.toJsonString(plan.cities() == null ? List.of(city) : plan.cities()));
        entity.setStartDate(startDate);
        entity.setEndDate(endDate);
        entity.setTotalDays(Math.max(1, days.size()));
        entity.setTargetBudget(request.getTargetBudget());
        entity.setEstimatedCost(estimatedCost);
        entity.setSourceMode(isBlank(request.getSourceMode()) ? "AI_FREE" : request.getSourceMode().trim().toUpperCase());
        entity.setStrategyUsed(safeText(request.getStrategyUsed()));
        entity.setReviewScore(extractReviewScore(request.getReview()));
        entity.setPlanJson(JsonUtils.toJsonString(plan));
        entity.setReviewJson(request.getReview() == null ? null : JsonUtils.toJsonString(request.getReview()));

        if (isUpdate) {
            tripPlanMapper.updateById(entity);
        } else {
            tripPlanMapper.insert(entity);
        }

        syncDayItems(entity.getId(), city, days);
        // M4 隐式正向反馈闭环：用户保存/收藏行程后，异步对行程内 POI 累加 feedback_accept 并微调热度分。
        if (!isUpdate && poiService != null && !days.isEmpty()) {
            List<DayPlan> snapshot = List.copyOf(days);
            String fallbackCity = city;
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().submit(
                com.zkry.common.core.concurrency.TripstarContextPropagation.wrap(() -> {
                    for (DayPlan d : snapshot) {
                        if (d == null) continue;
                        String dayCity = !isBlank(d.city()) ? d.city() : fallbackCity;
                        if (d.attractions() != null) {
                            for (Attraction a : d.attractions()) {
                                if (a != null && !isBlank(a.name())) {
                                    try { poiService.recordFeedback(dayCity, a.name(), true); } catch (Exception ignored) {}
                                }
                            }
                        }
                        if (d.meals() != null) {
                            for (Meal m : d.meals()) {
                                if (m != null && !isBlank(m.name())) {
                                    try { poiService.recordFeedback(dayCity, m.name(), true); } catch (Exception ignored) {}
                                }
                            }
                        }
                        if (d.hotel() != null && !isBlank(d.hotel().name())) {
                            try { poiService.recordFeedback(dayCity, d.hotel().name(), true); } catch (Exception ignored) {}
                        }
                    }
                })
            );
        }
        log.info("[TripPersist] 行程已持久化 id={} planUid={} userId={} mode={} days={} cost={}",
            entity.getId(), entity.getPlanUid(), userId, entity.getSourceMode(), entity.getTotalDays(), entity.getEstimatedCost());
        return toDetail(entity);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteUserTrip(Long userId, Long id, boolean isAdmin) {
        TripPlanEntity entity = tripPlanMapper.selectById(id);
        if (entity == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "行程不存在");
        }
        if (!isAdmin && !entity.getUserId().equals(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权删除他人的行程");
        }
        tripPlanMapper.deleteById(id);
        tripDayItemMapper.delete(new LambdaQueryWrapper<TripDayItemEntity>().eq(TripDayItemEntity::getTripPlanId, id));
    }

    private void syncDayItems(Long tripPlanId, String defaultCity, List<DayPlan> days) {
        tripDayItemMapper.delete(new LambdaQueryWrapper<TripDayItemEntity>()
            .eq(TripDayItemEntity::getTripPlanId, tripPlanId));
        for (int dayIdx = 0; dayIdx < days.size(); dayIdx++) {
            DayPlan day = days.get(dayIdx);
            if (day == null) {
                continue;
            }
            String dayCity = isBlank(day.city()) ? defaultCity : day.city();
            int sort = 0;

            if (day.attractions() != null) {
                for (Attraction attr : day.attractions()) {
                    if (attr == null || isBlank(attr.name())) {
                        continue;
                    }
                    Optional<PoiDetailVO> matched = poiService.findByCityAndName(dayCity, attr.name());
                    TripDayItemEntity item = new TripDayItemEntity();
                    item.setTripPlanId(tripPlanId);
                    item.setDayIndex(dayIdx);
                    item.setItemType("ATTRACTION");
                    item.setPoiId(matched.map(PoiDetailVO::getId).orElse(null));
                    item.setSkuId(matched.flatMap(this::firstActiveSkuId).orElse(null));
                    item.setItemName(attr.name().trim());
                    item.setStartTime(safeText(attr.start_time()));
                    item.setEndTime(safeText(attr.end_time()));
                    item.setEstimatedCost(attr.ticket_price() == null ? BigDecimal.ZERO : BigDecimal.valueOf(attr.ticket_price()));
                    item.setSortOrder(sort++);
                    tripDayItemMapper.insert(item);
                }
            }

            if (day.hotel() != null && !isBlank(day.hotel().name())) {
                Optional<PoiDetailVO> matched = poiService.findByCityAndName(dayCity, day.hotel().name());
                TripDayItemEntity item = new TripDayItemEntity();
                item.setTripPlanId(tripPlanId);
                item.setDayIndex(dayIdx);
                item.setItemType("HOTEL");
                item.setPoiId(matched.map(PoiDetailVO::getId).orElse(null));
                item.setSkuId(matched.flatMap(this::firstActiveSkuId).orElse(null));
                item.setItemName(day.hotel().name().trim());
                item.setStartTime("21:00");
                item.setEndTime("23:59");
                item.setEstimatedCost(day.hotel().estimated_cost() == null ? BigDecimal.ZERO : BigDecimal.valueOf(day.hotel().estimated_cost()));
                item.setSortOrder(sort++);
                tripDayItemMapper.insert(item);
            }
        }
    }

    private List<WeatherInfo> fetchLiveWeather(String city, LocalDate startDate, int totalDays) {
        Map<String, MapWeatherForecast> byDate = new LinkedHashMap<>();
        try {
            AmapMapContextService.GeocodeResult geo = amapMapContextService.geocode(city);
            List<MapWeatherForecast> forecasts = amapMapContextService.weatherForecasts(city, geo.adcode());
            for (MapWeatherForecast f : forecasts) {
                if (f != null && !isBlank(f.date())) {
                    byDate.put(f.date().trim(), f);
                }
            }
        } catch (Exception ex) {
            log.warn("[ManualTrip] 高德天气拉取失败，将标注未覆盖 city={} reason={}", city, ex.getMessage());
        }

        List<WeatherInfo> result = new ArrayList<>(totalDays);
        for (int i = 0; i < totalDays; i++) {
            String date = startDate.plusDays(i).toString();
            MapWeatherForecast matched = byDate.get(date);
            if (matched != null) {
                result.add(new WeatherInfo(
                    date, city,
                    safeText(matched.dayWeather(), "晴"),
                    safeText(matched.nightWeather(), "多云"),
                    matched.dayTemp(),
                    matched.nightTemp(),
                    safeText(matched.windDirection()),
                    safeText(matched.windPower())
                ));
            } else {
                result.add(new WeatherInfo(
                    date, city,
                    TripPlanValidator.WEATHER_UNCOVERED,
                    TripPlanValidator.WEATHER_UNCOVERED,
                    null, null, "", ""
                ));
            }
        }
        return result;
    }

    private SavedTripSummaryVO toSummary(TripPlanEntity entity) {
        SavedTripSummaryVO vo = new SavedTripSummaryVO();
        copySummaryFields(entity, vo);
        return vo;
    }

    private SavedTripDetailVO toDetail(TripPlanEntity entity) {
        SavedTripDetailVO vo = new SavedTripDetailVO();
        copySummaryFields(entity, vo);
        vo.setPlan(JsonUtils.parseObject(entity.getPlanJson(), TripPlan.class));
        if (!isBlank(entity.getReviewJson())) {
            vo.setReview(JsonUtils.parseMap(entity.getReviewJson()));
        }
        return vo;
    }

    private void copySummaryFields(TripPlanEntity entity, SavedTripSummaryVO vo) {
        vo.setId(entity.getId());
        vo.setPlanUid(entity.getPlanUid());
        vo.setTitle(entity.getTitle());
        vo.setCity(entity.getCity());
        vo.setStartDate(entity.getStartDate());
        vo.setEndDate(entity.getEndDate());
        vo.setTotalDays(entity.getTotalDays());
        vo.setTargetBudget(entity.getTargetBudget());
        vo.setEstimatedCost(entity.getEstimatedCost());
        vo.setSourceMode(entity.getSourceMode());
        vo.setStrategyUsed(entity.getStrategyUsed());
        vo.setReviewScore(entity.getReviewScore());
        vo.setCreateTime(entity.getCreateTime());
        vo.setUpdateTime(entity.getUpdateTime());
    }

    private Optional<Long> firstActiveSkuId(PoiDetailVO poi) {
        if (poi.getSkus() == null) {
            return Optional.empty();
        }
        return poi.getSkus().stream()
            .filter(s -> s.getStatus() != null && s.getStatus() == 1)
            .map(PoiSkuEntity::getId)
            .findFirst();
    }

    private int resolveMinSkuPrice(PoiDetailVO poi, BigDecimal fallback) {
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

    private Location toLocation(PoiDetailVO poi) {
        if (poi.getLongitude() == null || poi.getLatitude() == null) {
            return null;
        }
        return new Location(poi.getLongitude().doubleValue(), poi.getLatitude().doubleValue());
    }

    private Integer extractReviewScore(Object review) {
        if (review instanceof Map<?, ?> map && map.get("score") instanceof Number num) {
            return num.intValue();
        }
        return null;
    }

    private LocalDate parseDateOrTomorrow(String value) {
        return parseDateOrDefault(value, LocalDate.now().plusDays(1));
    }

    private LocalDate parseDateOrDefault(String value, LocalDate fallback) {
        if (isBlank(value)) {
            return fallback;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException ex) {
            return fallback;
        }
    }

    private String safeText(String value) {
        return value == null ? "" : value.trim();
    }

    private String safeText(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim();
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
