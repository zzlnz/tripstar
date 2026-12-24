package com.zkry.trip.service;

import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.ai.service.AiAgentService;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapDirectionService;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.map.service.WeatherAggregationService;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.AiAdjustOp;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.ReactAdjustDtos.ReactAdjustRequest;
import com.zkry.trip.dto.ReactAdjustDtos.ReactAdjustResponse;
import com.zkry.trip.dto.ReactAdjustDtos.ReactAgentOutput;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanAdjustRequest;
import com.zkry.trip.dto.TripPlanDefect;
import com.zkry.trip.dto.TripPlanResponse;
import com.zkry.trip.dto.TripQualityReview;
import com.zkry.trip.dto.WeatherInfo;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * ReAct + Function Calling 动态重规划服务。
 *
 * <p>用于结果页的动态变更决策（如遇雨改室内+核验余票、超预算换实惠酒店、校核真实通勤耗时）：
 * 1. 优先调用 Spring AI Alibaba {@code ReactAgent}，由模型自主推理并多轮调用 {@link ReactDynamicTools}；
 * 2. 若模型不可用或返回无法解析，无缝降级为确定性工具链调用（仍真实调用天气、本地票价库与高德路网工具），
 *    保证答辩与生产环境均不出错且轨迹完整可见。
 */
@Service
public class ReactDynamicAdjustService {

    private static final Logger log = LoggerFactory.getLogger(ReactDynamicAdjustService.class);
    private static final Duration REACT_FAST_TIMEOUT = Duration.ofSeconds(32);
    private static final int MAX_SANITIZED_OPS = 16;
    private static final Set<String> ALLOWED_OPS = Set.of(
        "remove_attraction", "add_attraction", "replace_hotel", "replace_city_hotel",
        "move_attraction", "swap_days", "optimize_day_route"
    );
    private static final List<String> PURE_OUTDOOR_HINTS = List.of(
        "公园", "植物园", "森林", "湿地", "山", "湖", "海滩", "颐和园", "长城", "西湖", "游乐园", "动物园"
    );

    private static final String REACT_SYSTEM_INSTRUCTION = """
        你是 TripStar 旅行动态规划专家（ReAct Agent）。
        用户已经有一份既定行程，现在提出了突发变更或优化诉求（例如：天气降雨改室内景点、换更近景点或更实惠的酒店、校核路网通勤）。

        【执行纪律】
        1. 严禁凭记忆猜测门票/房价/真实酒店与景点名！只需针对诉求按需调用 1~3 个最相关工具（避免重复调用已给出的天气，工具总调用次数上限 6 次）：
           - 若要更换住宿位置/压缩住宿预算/换知名连锁，优先调用 search_nearby_hotels(city, 核心景点名, maxPrice) 查真实周边连锁酒店；
           - 若要改室内/换景点，先查 query_local_poi_tickets，本地无合适候选时再调 search_amap_poi；
           - 若涉及本地避坑、错峰时段、雨天室内替代或亲子长辈经验，可调 search_local_tips(city, query) 获取本地攻略参考；
           - 仅在必须核验特定两站耗时才调 estimate_route_duration。
        2. 替换同城所有入住天的酒店时，优先输出一条 type="replace_city_hotel"（比逐天发 7 条 replace_hotel 更简洁可靠）；同一天删多个景点时，item_index 请按从大到小顺序给出。
        3. 最终只输出一个严格的 JSON 对象（不要用 markdown 代码块包裹，不要输出多余闲聊），结构如下：
        {
          "summary": "一句话总结调整方案与核心收益",
          "reasoning": "简明扼要说明你根据天气/余票/路网/预算推理出的依据",
          "estimatedBudgetAfter": 1680,
          "ops": [
            { "type": "remove_attraction", "day_index": 1, "item_index": 0, "target_day_index": null, "keyword": null },
            { "type": "add_attraction", "day_index": 1, "item_index": null, "target_day_index": null, "keyword": "中国国家博物馆" },
            { "type": "replace_city_hotel", "day_index": 0, "item_index": null, "target_day_index": null, "keyword": "全季酒店(北京前门大街店)" },
            { "type": "optimize_day_route", "day_index": 0, "item_index": null, "target_day_index": null, "keyword": null }
          ]
        }
        注意：day_index 与 item_index 均从 0 开始计数；type 只允许 remove_attraction / add_attraction / replace_hotel / replace_city_hotel / move_attraction / swap_days / optimize_day_route。
        """ + "\n" + PromptSecurityGuard.DATA_ISOLATION_POLICY;

    private final AiAgentService aiAgentService;
    private final AmapMapContextService amapMapContextService;
    private final AmapDirectionService amapDirectionService;
    private final PoiService poiService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WeatherAggregationService weatherAggregationService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @Autowired(required = false)
    private IntercityTransportService intercityTransportService;

    @Autowired(required = false)
    private TripPlanQualityEvaluator qualityEvaluator;

    @Autowired(required = false)
    private TripPlanAdjustService tripPlanAdjustService;

    @Autowired(required = false)
    private com.zkry.trip.knowledge.TravelKnowledgeRetriever travelKnowledgeRetriever;

    @Autowired(required = false)
    private com.zkry.common.core.observability.TripstarMetrics tripstarMetrics;

    public ReactDynamicAdjustService(
        AiAgentService aiAgentService,
        AmapMapContextService amapMapContextService,
        AmapDirectionService amapDirectionService,
        PoiService poiService
    ) {
        this.aiAgentService = aiAgentService;
        this.amapMapContextService = amapMapContextService;
        this.amapDirectionService = amapDirectionService;
        this.poiService = poiService;
    }

    public ReactAdjustResponse execute(ReactAdjustRequest request) {
        if (request == null || request.plan() == null || request.plan().days() == null || request.plan().days().isEmpty()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请提供当前行程数据");
        }
        if (request.instruction() == null || request.instruction().isBlank()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请输入动态调整诉求");
        }

        long startedAt = System.currentTimeMillis();
        TripPlan plan = request.plan();
        int budgetBefore = plan.budget() != null && plan.budget().total() != null ? plan.budget().total() : 0;
        String instruction = PromptSecurityGuard.assertSafeUserInput(
            "react_adjust",
            request.instruction().trim(),
            500
        );
        TripPlanQualityEvaluator evaluator = qualityEvaluator != null ? qualityEvaluator : new TripPlanQualityEvaluator();
        String accommodationHint = inferAccommodation(plan);
        TripQualityReview beforeReview = evaluator.evaluate(plan, request.targetBudget(), accommodationHint);

        ReactDynamicTools tools = new ReactDynamicTools(
            amapMapContextService,
            amapDirectionService,
            poiService,
            weatherAggregationService,
            liveTravelFactService,
            intercityTransportService,
            travelKnowledgeRetriever,
            tripstarMetrics
        );
        String userPrompt = buildUserPrompt(plan, instruction, request.targetBudget(), beforeReview);

        if (aiAgentService.isAvailable()) {
            try {
                Optional<String> rawOpt = aiAgentService.callFast(
                    "trip-react-replan",
                    REACT_SYSTEM_INSTRUCTION,
                    userPrompt,
                    (request.planId() == null ? "plan" : request.planId()) + "-react-" + startedAt,
                    REACT_FAST_TIMEOUT,
                    tools
                );
                if (rawOpt.isPresent()) {
                    Optional<ReactAgentOutput> parsed = parseAgentJson(rawOpt.get());
                    if (parsed.isPresent()) {
                        ReactAgentOutput out = parsed.get();
                        List<AiAdjustOp> safeOps = sanitizeOps(out.ops(), plan);
                        int fallbackAfter = out.estimatedBudgetAfter() != null && out.estimatedBudgetAfter() > 0
                            ? out.estimatedBudgetAfter()
                            : budgetBefore;
                        PreviewOutcome preview = previewAfterOps(
                            request.planId(), plan, safeOps, request.targetBudget(), accommodationHint,
                            beforeReview, fallbackAfter, evaluator);
                        return new ReactAdjustResponse(
                            true,
                            nonBlank(out.summary(), "ReAct Agent 已完成多工具核验与动态规划"),
                            nonBlank(out.reasoning(), ""),
                            tools.snapshotSteps(),
                            safeOps,
                            budgetBefore,
                            preview.estimatedBudgetAfter(),
                            System.currentTimeMillis() - startedAt,
                            beforeReview,
                            preview.afterReview(),
                            preview.afterReview().score() - beforeReview.score()
                        );
                    }
                }
            } catch (Exception ex) {
                log.warn("[ReAct-Adjust] ReactAgent 执行失败，降级为确定性工具链 reason={}", ex.getMessage());
            }
        }

        return runDeterministicFallback(
            request.planId(), plan, instruction, request.targetBudget(), accommodationHint,
            budgetBefore, beforeReview, tools, evaluator, startedAt
        );
    }

    /**
     * 确定性工具链兜底：即使大模型超时或离线，仍真实调用高德天气、本地 MySQL 票价余量与高德路网耗时工具产出可执行调整，
     * 并实时预演五维评分变化。
     */
    private ReactAdjustResponse runDeterministicFallback(
        String planId,
        TripPlan plan,
        String instruction,
        Integer targetBudget,
        String accommodationHint,
        int budgetBefore,
        TripQualityReview beforeReview,
        ReactDynamicTools tools,
        TripPlanQualityEvaluator evaluator,
        long startedAt
    ) {
        String city = plan.city();
        List<DayPlan> days = plan.days();
        int targetDayIndex = inferTargetDayIndex(instruction, days.size());
        DayPlan targetDay = days.get(targetDayIndex);
        String dayCity = targetDay.city() == null || targetDay.city().isBlank() ? city : targetDay.city();

        boolean rainIntent = instruction.contains("雨") || instruction.contains("室内") || instruction.contains("天气");
        boolean budgetIntent = instruction.contains("预算") || instruction.contains("便宜") || instruction.contains("省钱")
            || instruction.contains("实惠") || instruction.contains("压低") || instruction.contains("太贵")
            || instruction.contains("超支") || instruction.contains("降档");
        boolean chainIntent = instruction.contains("连锁");
        boolean hotelLocationIntent = instruction.contains("选址") || instruction.contains("住宿")
            || instruction.contains("距离") || instruction.contains("离景点") || instruction.contains("太远")
            || (instruction.contains("酒店") && !budgetIntent && !chainIntent);
        boolean closedIntent = instruction.contains("闭馆") || instruction.contains("周一");
        boolean routeIntent = instruction.contains("顺路") || instruction.contains("绕路") || instruction.contains("折返")
            || instruction.contains("合理性") || instruction.contains("动线") || instruction.contains("通勤");
        boolean generalReviewIntent = instruction.contains("五维") || instruction.contains("体检") || instruction.contains("提分");

        if (generalReviewIntent) {
            closedIntent = closedIntent || hasDefect(beforeReview, "CLOSED_DAY_CONFLICT");
            rainIntent = rainIntent || hasDefect(beforeReview, "RAINY_OUTDOOR_RISK");
            budgetIntent = budgetIntent || hasDefect(beforeReview, "BUDGET_OVER");
            hotelLocationIntent = hotelLocationIntent || hasDefect(beforeReview, "HOTEL_TOO_FAR");
            routeIntent = routeIntent || hasDefect(beforeReview, "ROUTE_DETOUR", "LONG_INTER_STOP");
            chainIntent = chainIntent || hasDefect(beforeReview, "NON_CHAIN_HOTEL");
        }

        List<AiAdjustOp> ops = new ArrayList<>();
        StringBuilder reasoning = new StringBuilder();
        int estimatedAfter = budgetBefore;

        if (closedIntent) {
            Optional<TripPlanDefect> closedDefect = findDefect(beforeReview, "CLOSED_DAY_CONFLICT");
            int conflictDayIdx = closedDefect.map(TripPlanDefect::dayIndex)
                .filter(idx -> idx >= 0 && idx < days.size())
                .orElse(targetDayIndex);
            DayPlan conflictDay = days.get(conflictDayIdx);
            String conflictCity = conflictDay.city() == null || conflictDay.city().isBlank() ? city : conflictDay.city();
            String closedSpot = closedDefect.map(TripPlanDefect::target).orElse("");
            int swapTargetDay = findNonClosedSwapDay(days, conflictDayIdx, closedSpot);
            if (swapTargetDay >= 0) {
                tools.queryWeatherForecast(conflictCity);
                ops.add(new AiAdjustOp("swap_days", conflictDayIdx, null, swapTargetDay, null));
                reasoning.append(String.format("检测到第 %d 天（%s）存在「%s」闭馆冲突，建议与第 %d 天（%s）整天对调避开闭馆日。",
                    conflictDayIdx + 1, conflictDay.date(), closedSpot.isBlank() ? "博物馆" : closedSpot,
                    swapTargetDay + 1, days.get(swapTargetDay).date()));
            } else if (conflictDay.attractions() != null && !conflictDay.attractions().isEmpty()) {
                String parkInfo = tools.queryLocalPoiTickets(conflictCity, PoiService.CAT_ATTRACTION, false, null);
                int replaceIdx = findSpotIndexByName(conflictDay.attractions(), closedSpot);
                List<PoiSummaryVO> outdoorPois = poiService.listCityPois(conflictCity, PoiService.CAT_ATTRACTION, false, null, null, 8);
                Set<String> existing = collectVisitedNames(days);
                Optional<PoiSummaryVO> replacement = outdoorPois.stream()
                    .filter(p -> !existing.contains(p.getName()))
                    .findFirst();
                if (replacement.isPresent()) {
                    Attraction oldAttr = conflictDay.attractions().get(replaceIdx);
                    PoiSummaryVO picked = replacement.get();
                    ops.add(new AiAdjustOp("remove_attraction", conflictDayIdx, replaceIdx, null, null));
                    ops.add(new AiAdjustOp("add_attraction", conflictDayIdx, null, null, picked.getName()));
                    int oldPrice = oldAttr.ticket_price() == null ? 0 : oldAttr.ticket_price();
                    int newPrice = picked.getMinPrice() == null ? 0 : picked.getMinPrice().intValue();
                    estimatedAfter = Math.max(0, estimatedAfter - oldPrice + newPrice);
                    reasoning.append("检测到闭馆日冲突，推荐替换为正常开放的「").append(picked.getName()).append("」。");
                } else {
                    reasoning.append("已核验闭馆日，可用开放备选：").append(parkInfo);
                }
            }
        }

        if (rainIntent || (!budgetIntent && !hotelLocationIntent && !closedIntent && !routeIntent && !chainIntent)) {
            int rainDayIdx = findDefect(beforeReview, "RAINY_OUTDOOR_RISK")
                .map(TripPlanDefect::dayIndex)
                .filter(idx -> idx >= 0 && idx < days.size())
                .orElse(targetDayIndex);
            DayPlan rainDay = days.get(rainDayIdx);
            String rainCity = rainDay.city() == null || rainDay.city().isBlank() ? dayCity : rainDay.city();

            String weatherInfo = tools.queryWeatherForecast(rainCity);
            String indoorInfo = tools.queryLocalPoiTickets(rainCity, PoiService.CAT_ATTRACTION, true, null);
            reasoning.append("1) 核验天气：").append(weatherInfo).append(" ");

            Set<String> existingNames = collectVisitedNames(days);
            List<PoiSummaryVO> indoorPois = poiService == null
                ? List.of()
                : poiService.listCityPois(rainCity, PoiService.CAT_ATTRACTION, true, null, null, 8);
            Optional<PoiSummaryVO> candidate = indoorPois.stream()
                .filter(p -> !existingNames.contains(p.getName()))
                .filter(p -> p.getTotalAvailableStock() == null || p.getTotalAvailableStock() > 0 || p.getSkuCount() == 0)
                .findFirst();

            if (candidate.isPresent() && rainDay.attractions() != null && !rainDay.attractions().isEmpty()) {
                int replaceIdx = findFirstPureOutdoorIndex(rainDay.attractions());
                Attraction oldAttr = rainDay.attractions().get(replaceIdx);
                PoiSummaryVO picked = candidate.get();
                if (rainDay.hotel() != null && rainDay.hotel().name() != null) {
                    String legInfo = tools.estimateRouteDuration(rainCity, rainDay.hotel().name(), picked.getName(), plan.safeTransportMode());
                    reasoning.append("2) 核验路网耗时：").append(legInfo).append(" ");
                }
                ops.add(new AiAdjustOp("remove_attraction", rainDayIdx, replaceIdx, null, null));
                ops.add(new AiAdjustOp("add_attraction", rainDayIdx, null, null, picked.getName()));

                int oldPrice = oldAttr.ticket_price() == null ? 0 : oldAttr.ticket_price();
                int newPrice = picked.getMinPrice() == null ? 0 : picked.getMinPrice().intValue();
                estimatedAfter = Math.max(0, estimatedAfter - oldPrice + newPrice);
                reasoning.append("3) 结合本地库存余票，推荐将第 ").append(rainDayIdx + 1).append(" 天的「")
                    .append(oldAttr.name()).append("」替换为室内场馆「").append(picked.getName()).append("」。");
            } else if (amapMapContextService != null && rainDay.attractions() != null && !rainDay.attractions().isEmpty()) {
                String amapSummary = tools.searchAmapPoi(rainCity, "室内博物馆 美术馆");
                try {
                    List<MapPoi> amapIndoors = amapMapContextService.searchPois(rainCity, rainCity + " 博物馆 美术馆", "140100", 6);
                    Optional<MapPoi> pickedAmap = amapIndoors.stream()
                        .filter(p -> p != null && p.name() != null && !existingNames.contains(p.name()))
                        .findFirst();
                    if (pickedAmap.isPresent()) {
                        int replaceIdx = findFirstPureOutdoorIndex(rainDay.attractions());
                        Attraction oldAttr = rainDay.attractions().get(replaceIdx);
                        ops.add(new AiAdjustOp("remove_attraction", rainDayIdx, replaceIdx, null, null));
                        ops.add(new AiAdjustOp("add_attraction", rainDayIdx, null, null, pickedAmap.get().name()));
                        reasoning.append("2) 高德检索室内场馆，推荐将第 ").append(rainDayIdx + 1).append(" 天的「")
                            .append(oldAttr.name()).append("」替换为「").append(pickedAmap.get().name()).append("」。");
                    } else {
                        reasoning.append("室内场馆核验：").append(amapSummary);
                    }
                } catch (Exception ex) {
                    reasoning.append("本地室内候选：").append(indoorInfo);
                }
            } else {
                reasoning.append("本地室内候选：").append(indoorInfo);
            }
        }

        if (budgetIntent || chainIntent || hotelLocationIntent) {
            int hotelDayIdx = findDefect(beforeReview, "HOTEL_TOO_FAR")
                .or(() -> findDefect(beforeReview, "NON_CHAIN_HOTEL"))
                .map(TripPlanDefect::dayIndex)
                .filter(idx -> idx >= 0 && idx < days.size())
                .orElse(targetDayIndex);
            DayPlan hotelDay = days.get(hotelDayIdx);
            String hotelCity = hotelDay.city() == null || hotelDay.city().isBlank() ? dayCity : hotelDay.city();
            boolean requireChainOnly = chainIntent || hotelLocationIntent;
            Integer maxPrice = budgetIntent ? 380 : null;
            String hotelsInfo = tools.queryLocalPoiTickets(hotelCity, PoiService.CAT_HOTEL, null, maxPrice == null ? 600 : 350);
            List<PoiSummaryVO> candidateHotels = poiService == null
                ? List.of()
                : poiService.listCityPois(
                    hotelCity, PoiService.CAT_HOTEL, null, maxPrice == null ? null : BigDecimal.valueOf(maxPrice), null, 8);
            Optional<PoiSummaryVO> pickedHotel = candidateHotels.stream()
                .filter(h -> h.getTotalAvailableStock() == null || h.getTotalAvailableStock() > 0)
                .filter(h -> !requireChainOnly || HotelBrandCatalog.matchBrand(h.getName()).isPresent())
                .min(Comparator.comparing(h -> h.getMinPrice() == null ? BigDecimal.valueOf(9999) : h.getMinPrice()));

            if (pickedHotel.isPresent()) {
                PoiSummaryVO hotel = pickedHotel.get();
                int newNight = hotel.getMinPrice() == null ? 260 : hotel.getMinPrice().intValue();
                int saved = 0;
                for (int i = 0; i < days.size(); i++) {
                    DayPlan d = days.get(i);
                    String dc = d.city() == null || d.city().isBlank() ? hotelCity : d.city();
                    if (!hotelCity.equals(dc)) {
                        continue;
                    }
                    int oldNight = d.hotel() != null && d.hotel().estimated_cost() != null ? d.hotel().estimated_cost() : 420;
                    if (d.hotel() == null || !hotel.getName().equals(d.hotel().name())) {
                        saved += Math.max(0, oldNight - newNight);
                    }
                }
                ops.add(new AiAdjustOp("replace_city_hotel", hotelDayIdx, null, null, hotel.getName()));
                estimatedAfter = Math.max(0, estimatedAfter - saved);
                reasoning.append("查得本地高性价比有房酒店「").append(hotel.getName()).append("」（¥")
                    .append(newNight).append("/晚），统一替换同城酒店后预计节省约 ¥").append(saved).append("。");
            } else {
                String anchorSpot = hotelDay.attractions() != null && !hotelDay.attractions().isEmpty()
                    ? hotelDay.attractions().getFirst().name()
                    : hotelCity;
                tools.searchNearbyHotels(hotelCity, anchorSpot, maxPrice);
                MapPoi amapPicked = pickNearbyAmapHotel(hotelCity, days, maxPrice, requireChainOnly);
                if (amapPicked != null) {
                    int estNight = HotelBrandCatalog.estimateNightlyPrice(hotelCity, amapPicked.name(), amapPicked.type(), amapPicked.cost(), accommodationHint);
                    ops.add(new AiAdjustOp("replace_city_hotel", hotelDayIdx, null, null, amapPicked.name()));
                    reasoning.append("已在核心景点 3.5km 商圈内匹配高德真实连锁酒店「")
                        .append(amapPicked.name()).append("」（约 ¥").append(estNight)
                        .append("/晚），统一替换同城酒店大幅缩短早晚通勤。");
                } else {
                    reasoning.append("本地酒店检索：").append(hotelsInfo);
                }
            }
        }

        if (routeIntent) {
            int routeDayIdx = findDefect(beforeReview, "LONG_INTER_STOP")
                .or(() -> findDefect(beforeReview, "ROUTE_DETOUR"))
                .map(TripPlanDefect::dayIndex)
                .filter(idx -> idx >= 0 && idx < days.size())
                .orElse(0);
            DayPlan routeDay = days.get(routeDayIdx);
            if (routeDay.attractions() != null && routeDay.attractions().size() >= 2) {
                List<Attraction> attrs = routeDay.attractions();
                tools.estimateRouteDuration(
                    routeDay.city() == null ? dayCity : routeDay.city(),
                    attrs.get(0).name(),
                    attrs.get(1).name(),
                    plan.safeTransportMode()
                );
                ops.add(new AiAdjustOp("optimize_day_route", routeDayIdx, null, null, null));
                reasoning.append(String.format("已对第 %d 天动线进行 2-opt 顺路重排，压缩站间折返通勤距离。", routeDayIdx + 1));
            }
        }

        List<AiAdjustOp> safeOps = sanitizeOps(ops, plan);
        PreviewOutcome preview = previewAfterOps(
            planId, plan, safeOps, targetBudget, accommodationHint, beforeReview, estimatedAfter, evaluator);

        String summary = safeOps.isEmpty()
            ? "已完成天气、本地库存与路网核验，当前行程已较合理"
            : String.format("已生成 %d 项可执行调整，采纳后评分预计 %d → %d（%s%d 分）",
                safeOps.size(), beforeReview.score(), preview.afterReview().score(),
                preview.afterReview().score() >= beforeReview.score() ? "+" : "",
                preview.afterReview().score() - beforeReview.score());

        return new ReactAdjustResponse(
            false,
            summary,
            reasoning.toString().trim(),
            tools.snapshotSteps(),
            safeOps,
            budgetBefore,
            preview.estimatedBudgetAfter(),
            System.currentTimeMillis() - startedAt,
            beforeReview,
            preview.afterReview(),
            preview.afterReview().score() - beforeReview.score()
        );
    }

    private PreviewOutcome previewAfterOps(
        String planId,
        TripPlan plan,
        List<AiAdjustOp> ops,
        Integer targetBudget,
        String accommodationHint,
        TripQualityReview beforeReview,
        int fallbackBudgetAfter,
        TripPlanQualityEvaluator evaluator
    ) {
        if (ops == null || ops.isEmpty()) {
            return new PreviewOutcome(beforeReview, fallbackBudgetAfter);
        }
        // 预览阶段走纯内存轻量模拟（零外部路网与联网请求），把 ReAct 端到端耗时压低到模型推理本身。
        TripPlan simulated = simulateOpsLightweight(plan, ops);
        TripQualityReview afterReview = evaluator.evaluate(simulated, targetBudget, accommodationHint);
        int actualBudget = simulated.budget() != null && simulated.budget().total() != null && simulated.budget().total() > 0
            ? simulated.budget().total()
            : fallbackBudgetAfter;
        return new PreviewOutcome(afterReview, actualBudget);
    }

    private TripPlan simulateOpsLightweight(TripPlan plan, List<AiAdjustOp> ops) {
        List<DayPlan> days = new ArrayList<>();
        for (DayPlan d : plan.days()) {
            days.add(new DayPlan(
                d.date(), d.day_index(), d.city(), d.is_transfer_day(), d.transfer_info(),
                d.description(), d.transportation(), d.accommodation(), d.hotel(),
                new ArrayList<>(d.attractions() == null ? List.of() : d.attractions()),
                d.meals() == null ? List.of() : d.meals(),
                d.safeAlternatives(), d.safeHolidayInfo()
            ));
        }

        for (AiAdjustOp op : ops) {
            if (op == null || op.day_index() == null || op.day_index() < 0 || op.day_index() >= days.size()) {
                continue;
            }
            int dIdx = op.day_index();
            DayPlan day = days.get(dIdx);
            String dayCity = day.city() == null || day.city().isBlank() ? plan.city() : day.city();
            switch (op.safeType()) {
                case "remove_attraction" -> {
                    List<Attraction> attrs = new ArrayList<>(day.attractions());
                    if (op.item_index() != null && op.item_index() >= 0 && op.item_index() < attrs.size()) {
                        attrs.remove((int) op.item_index());
                        days.set(dIdx, copyDayWithAttractions(day, attrs));
                    }
                }
                case "add_attraction" -> {
                    if (op.keyword() != null && !op.keyword().isBlank()) {
                        Attraction added = buildPreviewAttraction(dayCity, op.keyword().trim(), parsePreviewDate(day.date()));
                        List<Attraction> attrs = new ArrayList<>(day.attractions());
                        attrs.add(added);
                        days.set(dIdx, copyDayWithAttractions(day, attrs));
                    }
                }
                case "move_attraction" -> {
                    Integer toIdx = op.target_day_index();
                    Integer itemIdx = op.item_index();
                    if (toIdx != null && toIdx >= 0 && toIdx < days.size() && itemIdx != null
                        && itemIdx >= 0 && itemIdx < day.attractions().size()) {
                        List<Attraction> from = new ArrayList<>(day.attractions());
                        Attraction moved = from.remove((int) itemIdx);
                        days.set(dIdx, copyDayWithAttractions(day, from));
                        DayPlan dest = days.get(toIdx);
                        List<Attraction> to = new ArrayList<>(dest.attractions());
                        to.add(moved);
                        days.set(toIdx, copyDayWithAttractions(dest, to));
                    }
                }
                case "swap_days" -> {
                    Integer targetIdx = op.target_day_index();
                    if (targetIdx != null && targetIdx >= 0 && targetIdx < days.size() && targetIdx != dIdx) {
                        DayPlan a = days.get(dIdx);
                        DayPlan b = days.get(targetIdx);
                        days.set(dIdx, new DayPlan(
                            a.date(), a.day_index(), b.city(), a.is_transfer_day(), a.transfer_info(),
                            b.description(), b.transportation(), b.accommodation(), b.hotel(),
                            b.attractions(), b.meals(), b.safeAlternatives(), a.safeHolidayInfo()
                        ));
                        days.set(targetIdx, new DayPlan(
                            b.date(), b.day_index(), a.city(), b.is_transfer_day(), b.transfer_info(),
                            a.description(), a.transportation(), a.accommodation(), a.hotel(),
                            a.attractions(), a.meals(), a.safeAlternatives(), b.safeHolidayInfo()
                        ));
                    }
                }
                case "replace_hotel" -> {
                    if (op.keyword() != null && !op.keyword().isBlank()) {
                        Hotel nextHotel = buildPreviewHotel(dayCity, op.keyword().trim(), day.hotel());
                        days.set(dIdx, new DayPlan(
                            day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
                            day.description(), day.transportation(), day.accommodation(), nextHotel,
                            day.attractions(), day.meals(), day.safeAlternatives(), day.safeHolidayInfo()
                        ));
                    }
                }
                case "replace_city_hotel" -> {
                    if (op.keyword() != null && !op.keyword().isBlank()) {
                        Hotel nextHotel = buildPreviewHotel(dayCity, op.keyword().trim(), day.hotel());
                        for (int i = 0; i < days.size(); i++) {
                            DayPlan candidate = days.get(i);
                            String cCity = candidate.city() == null || candidate.city().isBlank() ? plan.city() : candidate.city();
                            if (dayCity == null || dayCity.isBlank() || dayCity.equals(cCity)) {
                                days.set(i, new DayPlan(
                                    candidate.date(), candidate.day_index(), candidate.city(), candidate.is_transfer_day(), candidate.transfer_info(),
                                    candidate.description(), candidate.transportation(), candidate.accommodation(), nextHotel,
                                    candidate.attractions(), candidate.meals(), candidate.safeAlternatives(), candidate.safeHolidayInfo()
                                ));
                            }
                        }
                    }
                }
                case "optimize_day_route" -> {
                    List<Attraction> attrs = new ArrayList<>(day.attractions());
                    if (attrs.size() >= 2) {
                        Location start = day.hotel() != null ? day.hotel().location() : null;
                        List<Attraction> sorted = new ArrayList<>();
                        Location cursor = start;
                        while (!attrs.isEmpty()) {
                            Attraction nearest = attrs.getFirst();
                            double bestKm = Double.MAX_VALUE;
                            for (Attraction cand : attrs) {
                                double km = distanceKm(cursor, cand.location());
                                if (km < bestKm) {
                                    bestKm = km;
                                    nearest = cand;
                                }
                            }
                            attrs.remove(nearest);
                            sorted.add(nearest);
                            if (nearest.location() != null) {
                                cursor = nearest.location();
                            }
                        }
                        days.set(dIdx, copyDayWithAttractions(day, sorted));
                    }
                }
                default -> {
                }
            }
        }

        int totalTickets = 0;
        int unverifiedTicketCount = 0;
        int totalHotels = 0;
        int totalMeals = 0;
        int totalTrans = plan.budget() != null && plan.budget().total_transportation() != null
            ? plan.budget().total_transportation()
            : days.size() * 40;
        for (DayPlan d : days) {
            if (d.attractions() != null) {
                for (Attraction a : d.attractions()) {
                    if (a == null) {
                        continue;
                    }
                    if (a.ticket_price() == null || "unknown".equals(a.price_type())) {
                        unverifiedTicketCount++;
                    } else if (a.ticket_price() > 0) {
                        totalTickets += a.ticket_price();
                    }
                }
            }
            if (d.hotel() != null && d.hotel().estimated_cost() != null) {
                totalHotels += d.hotel().estimated_cost();
            }
            if (d.meals() != null) {
                for (var m : d.meals()) {
                    totalMeals += m != null && m.estimated_cost() != null ? m.estimated_cost() : 0;
                }
            }
        }
        Budget newBudget = new Budget(totalTickets, totalHotels, totalMeals, totalTrans, 0,
            totalTickets + totalHotels + totalMeals + totalTrans, unverifiedTicketCount);
        return new TripPlan(
            plan.city(), plan.cities(), plan.start_date(), plan.end_date(),
            days, plan.weather_info(), plan.overall_suggestions(), newBudget,
            plan.safeTransportMode(), plan.safeTitle(), plan.safeSources()
        );
    }

    private Attraction buildPreviewAttraction(String city, String keyword, java.time.LocalDate travelDate) {
        String resolvedName = keyword;
        String address = city;
        Location loc = null;
        int duration = 120;
        String desc = "";
        String category = "精选景点";
        double rating = 4.6;
        String imageUrl = "";
        String tags = "";
        String openTime = "";
        if (poiService != null) {
            var localOpt = poiService.findByCityAndName(city, keyword);
            if (localOpt.isPresent()) {
                var local = localOpt.get();
                resolvedName = local.getName();
                address = local.getAddress() == null ? city : local.getAddress();
                loc = local.getLongitude() != null && local.getLatitude() != null
                    ? new Location(local.getLongitude().doubleValue(), local.getLatitude().doubleValue()) : null;
                duration = local.getSuggestedDuration() == null ? 120 : local.getSuggestedDuration();
                desc = local.getDescription() == null ? "优选景点" : local.getDescription();
                category = local.getIsIndoor() != null && local.getIsIndoor() == 1 ? "室内场馆" : "精选景点";
                rating = local.getRating() == null ? 4.6 : local.getRating().doubleValue();
                imageUrl = local.getImageUrl() == null ? "" : local.getImageUrl();
                tags = local.getTags() == null ? "" : local.getTags();
                openTime = local.getOpenTime() == null ? "" : local.getOpenTime();
            }
        }
        LiveTravelFactService.SpotFact known = null;
        if (liveTravelFactService != null) {
            var probe = new com.zkry.map.dto.MapPoi(resolvedName, address, null, tags, "", "", openTime);
            known = liveTravelFactService.lookupKnownAttractions(city, List.of(probe), travelDate).get(resolvedName);
        }
        LiveTravelFactService.SpotFact resolved = LiveTravelFactService.resolveAttractionPricing(resolvedName, tags, known);
        return new Attraction(
            resolvedName, address, loc, duration, desc, category, rating, imageUrl,
            resolved.ticketPrice(), "", "", null,
            !openTime.isBlank() ? openTime : resolved.openHours(), "",
            resolved.priceSource(), resolved.reservationRequired(), resolved.reservationTip(), resolved.closedDays(),
            resolved.safePriceType(), resolved.priceNote(), resolved.officialChannel(), resolved.verifiedAt()
        );
    }

    private java.time.LocalDate parsePreviewDate(String dateText) {
        if (dateText != null && !dateText.isBlank()) {
            try {
                return java.time.LocalDate.parse(dateText.trim());
            } catch (Exception ignored) {
                // fallback today
            }
        }
        return java.time.LocalDate.now();
    }

    private Hotel buildPreviewHotel(String city, String keyword, Hotel existing) {
        if (poiService != null) {
            var localOpt = poiService.findByCityAndName(city, keyword);
            if (localOpt.isPresent()) {
                var local = localOpt.get();
                int cost = local.getRefPrice() == null ? 260 : local.getRefPrice().intValue();
                if (local.getSkus() != null && !local.getSkus().isEmpty()) {
                    cost = local.getSkus().stream()
                        .filter(s -> s.getPrice() != null)
                        .map(s -> s.getPrice().intValue())
                        .min(Integer::compareTo)
                        .orElse(cost);
                }
                Location loc = local.getLongitude() != null && local.getLatitude() != null
                    ? new Location(local.getLongitude().doubleValue(), local.getLatitude().doubleValue())
                    : (existing != null ? existing.location() : null);
                var match = HotelBrandCatalog.matchBrand(local.getName());
                String tierLabel = match.map(m -> m.tier().label()).orElse("中端舒适");
                return new Hotel(
                    local.getName(),
                    local.getAddress() == null ? city : local.getAddress(),
                    loc,
                    "¥" + cost + "/晚",
                    "4.7",
                    "市中心",
                    tierLabel,
                    cost,
                    local.getImageUrl() == null ? "" : local.getImageUrl(),
                    match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""),
                    tierLabel
                );
            }
        }
        var match = HotelBrandCatalog.matchBrand(keyword);
        int est = match.map(m -> m.tier().midPrice()).orElse(280);
        String tierLabel = match.map(m -> m.tier().label()).orElse("中端舒适");
        return new Hotel(
            keyword, city, existing != null ? existing.location() : null,
            "¥" + est + "/晚", "4.6", "交通便利", tierLabel, est, "",
            match.map(HotelBrandCatalog.BrandMatch::canonicalBrand).orElse(""), tierLabel
        );
    }

    private DayPlan copyDayWithAttractions(DayPlan day, List<Attraction> attrs) {
        return new DayPlan(
            day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
            day.description(), day.transportation(), day.accommodation(), day.hotel(),
            List.copyOf(attrs), day.meals(), day.safeAlternatives(), day.safeHolidayInfo()
        );
    }

    private record PreviewOutcome(TripQualityReview afterReview, int estimatedBudgetAfter) {
    }

    private String buildUserPrompt(TripPlan plan, String instruction, Integer targetBudget, TripQualityReview beforeReview) {
        StringBuilder sb = new StringBuilder();
        sb.append("【当前行程】\n")
            .append(summarizePlan(plan));
        if (plan.weather_info() != null && !plan.weather_info().isEmpty()) {
            sb.append("【已知天气摘要（无需重复查天气）】\n");
            int weatherLimit = Math.min(7, Math.max(plan.days() == null ? 5 : plan.days().size(), 4));
            int addedWeather = 0;
            for (WeatherInfo w : plan.weather_info()) {
                if (w == null) continue;
                if (addedWeather++ >= weatherLimit) break;
                sb.append("- ").append(w.date()).append(" ").append(w.city() == null ? "" : w.city())
                    .append("：").append(w.day_weather()).append(" ")
                    .append(w.night_temp()).append("~").append(w.day_temp()).append("°C");
                if (w.precip_prob() != null) {
                    sb.append("（降水").append(w.precip_prob()).append("%）");
                }
                sb.append("\n");
            }
        }
        sb.append("\n【当前五维质量评估】\n")
            .append("综合 ").append(beforeReview.score()).append(" 分，各维度：")
            .append(beforeReview.dimensions()).append("\n");
        if (beforeReview.issues() != null && !beforeReview.issues().isEmpty()) {
            sb.append("已识别问题（Top 6）：\n");
            int issueCount = 0;
            for (TripPlanDefect d : beforeReview.issues()) {
                if (d == null) continue;
                if (issueCount++ >= 6) break;
                String detail = d.detail() != null && d.detail().length() > 80 ? d.detail().substring(0, 80) + "…" : d.detail();
                String advice = d.advice() != null && d.advice().length() > 50 ? d.advice().substring(0, 50) + "…" : d.advice();
                sb.append("- [").append(d.severity()).append("] Day ").append(d.dayIndex() + 1)
                    .append(" ").append(d.target()).append("：").append(detail)
                    .append("（建议：").append(advice).append("）\n");
            }
        }
        sb.append("\n【目标预算】\n")
            .append(targetBudget != null && targetBudget > 0 ? targetBudget + " 元" : "未指定")
            .append("\n【用户动态变更诉求】\n")
            .append(PromptSecurityGuard.wrapUntrustedUserInput("react_instruction", instruction))
            .append("\n请先调用工具核验天气、本地 POI 门票/房型库存和路网通勤时间，再输出最终 JSON 调整方案。");
        return sb.toString();
    }

    private String summarizePlan(TripPlan plan) {
        if (plan == null) {
            return "（空行程）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("城市：").append(plan.city() == null ? "未知" : plan.city())
            .append("，日期：").append(plan.start_date()).append(" ~ ").append(plan.end_date());
        if (plan.budget() != null) {
            sb.append("，当前总预算：¥").append(plan.budget().total());
        }
        sb.append("\n");
        List<DayPlan> days = plan.days() == null ? List.of() : plan.days();
        for (int i = 0; i < days.size(); i++) {
            DayPlan day = days.get(i);
            sb.append("Day ").append(i + 1).append("（day_index=").append(i)
                .append("，").append(day.city() == null ? plan.city() : day.city()).append("，")
                .append(day.date() == null ? "" : day.date()).append("）：");
            if (day.hotel() != null) {
                sb.append("酒店=").append(day.hotel().name()).append("(¥").append(day.hotel().estimated_cost()).append(")；");
            }
            List<Attraction> attrs = day.attractions() == null ? List.of() : day.attractions();
            sb.append("景点=[");
            for (int j = 0; j < attrs.size(); j++) {
                Attraction a = attrs.get(j);
                if (j > 0) sb.append(", ");
                sb.append(j).append(":").append(a.name()).append("(¥").append(a.ticket_price()).append(")");
            }
            sb.append("]\n");
        }
        return sb.toString();
    }

    Optional<ReactAgentOutput> parseAgentJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String cleaned = raw.trim();
        int firstBrace = cleaned.indexOf('{');
        int lastBrace = cleaned.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            cleaned = cleaned.substring(firstBrace, lastBrace + 1);
        }
        try {
            ReactAgentOutput parsed = JsonUtils.parseObject(cleaned, ReactAgentOutput.class);
            return Optional.ofNullable(parsed);
        } catch (Exception ex) {
            log.warn("[ReAct-Adjust] JSON 解析失败 rawLength={} reason={}", raw.length(), ex.getMessage());
            return Optional.empty();
        }
    }

    List<AiAdjustOp> sanitizeOps(List<AiAdjustOp> rawOps, TripPlan plan) {
        if (rawOps == null || rawOps.isEmpty()) {
            return List.of();
        }
        int maxDays = plan.days() == null ? 0 : plan.days().size();
        List<AiAdjustOp> filtered = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (AiAdjustOp op : rawOps) {
            if (op == null || !ALLOWED_OPS.contains(op.safeType())) {
                continue;
            }
            if (op.day_index() == null || op.day_index() < 0 || op.day_index() >= maxDays) {
                continue;
            }
            String key = op.safeType() + "|" + op.day_index() + "|" + op.item_index() + "|"
                + op.target_day_index() + "|" + (op.keyword() == null ? "" : op.keyword().trim());
            if (dedup.add(key)) {
                filtered.add(op);
            }
        }
        // 同一天内多个 remove_attraction 必须按 item_index 从大到小排且早于同天 add_attraction，防止数组左移索引漂移。
        List<AiAdjustOp> removals = new ArrayList<>();
        List<AiAdjustOp> others = new ArrayList<>();
        for (AiAdjustOp op : filtered) {
            if ("remove_attraction".equals(op.safeType()) && op.item_index() != null) {
                removals.add(op);
            } else {
                others.add(op);
            }
        }
        removals.sort(Comparator
            .comparingInt((AiAdjustOp op) -> op.day_index())
            .thenComparing((AiAdjustOp op) -> op.item_index(), Comparator.reverseOrder()));
        List<AiAdjustOp> ordered = new ArrayList<>(removals.size() + others.size());
        ordered.addAll(removals);
        ordered.addAll(others);
        return ordered.size() <= MAX_SANITIZED_OPS
            ? List.copyOf(ordered)
            : List.copyOf(ordered.subList(0, MAX_SANITIZED_OPS));
    }

    private MapPoi pickNearbyAmapHotel(String city, List<DayPlan> days, Integer maxPrice, boolean requireChain) {
        if (amapMapContextService == null || city == null || city.isBlank()) {
            return null;
        }
        double lngSum = 0;
        double latSum = 0;
        int count = 0;
        String currentHotel = "";
        for (DayPlan d : days) {
            if (d == null) continue;
            if (d.hotel() != null && d.hotel().name() != null && currentHotel.isBlank()) {
                currentHotel = d.hotel().name();
            }
            if (d.attractions() != null) {
                for (Attraction a : d.attractions()) {
                    if (a != null && a.location() != null && a.location().longitude() != null && a.location().latitude() != null) {
                        lngSum += a.location().longitude();
                        latSum += a.location().latitude();
                        count++;
                    }
                }
            }
        }
        try {
            List<MapPoi> candidates;
            if (count > 0) {
                MapPoint centroid = new MapPoint(lngSum / count, latSum / count);
                candidates = amapMapContextService.searchPoisAround(city, centroid, 3500, "100100", "", 15);
            } else {
                candidates = amapMapContextService.searchPois(city, city + " 全季 亚朵 维也纳", "100100", 10);
            }
            String excludeName = currentHotel;
            return candidates.stream()
                .filter(p -> p != null && p.name() != null && !p.name().isBlank() && !p.name().equals(excludeName))
                .filter(p -> !requireChain || HotelBrandCatalog.matchBrand(p.name()).isPresent())
                .filter(p -> maxPrice == null || maxPrice <= 0
                    || HotelBrandCatalog.estimateNightlyPrice(city, p.name(), p.type(), p.cost(), "") <= maxPrice)
                .min(Comparator.comparingInt(p -> HotelBrandCatalog.chainPriorityBucket(p, HotelBrandCatalog.Tier.MID)))
                .orElse(null);
        } catch (Exception ex) {
            log.debug("[ReAct-Adjust] 高德周边酒店兜底检索失败 city={} reason={}", city, ex.getMessage());
            return null;
        }
    }

    private int inferTargetDayIndex(String instruction, int totalDays) {
        if (totalDays <= 1) {
            return 0;
        }
        if (instruction.contains("第3天") || instruction.contains("第 3 天") || instruction.contains("第三天")) {
            return Math.min(2, totalDays - 1);
        }
        if (instruction.contains("第2天") || instruction.contains("第 2 天") || instruction.contains("第二天")) {
            return Math.min(1, totalDays - 1);
        }
        if (instruction.contains("第1天") || instruction.contains("第 1 天") || instruction.contains("第一天")) {
            return 0;
        }
        return Math.min(1, totalDays - 1);
    }

    private String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private String inferAccommodation(TripPlan plan) {
        if (plan == null || plan.days() == null) {
            return "";
        }
        for (DayPlan day : plan.days()) {
            if (day != null && day.accommodation() != null && !day.accommodation().isBlank()) {
                return day.accommodation();
            }
        }
        return "";
    }

    private boolean hasDefect(TripQualityReview review, String... codes) {
        if (review == null || review.issues() == null) {
            return false;
        }
        for (TripPlanDefect d : review.issues()) {
            if (d == null) {
                continue;
            }
            for (String code : codes) {
                if (code.equalsIgnoreCase(d.code())) {
                    return true;
                }
            }
        }
        return false;
    }

    private Optional<TripPlanDefect> findDefect(TripQualityReview review, String code) {
        if (review == null || review.issues() == null) {
            return Optional.empty();
        }
        return review.issues().stream()
            .filter(d -> d != null && code.equalsIgnoreCase(d.code()))
            .findFirst();
    }

    private Set<String> collectVisitedNames(List<DayPlan> days) {
        Set<String> names = new HashSet<>();
        for (DayPlan d : days) {
            if (d != null && d.attractions() != null) {
                d.attractions().forEach(a -> {
                    if (a != null && a.name() != null) {
                        names.add(a.name());
                    }
                });
            }
        }
        return names;
    }

    private int findFirstPureOutdoorIndex(List<Attraction> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < attrs.size(); i++) {
            Attraction a = attrs.get(i);
            if (a != null && a.name() != null) {
                String text = a.name() + " " + nonBlank(a.category(), "");
                if (!text.contains("博物馆") && !text.contains("博物院") && !text.contains("美术馆")
                    && PURE_OUTDOOR_HINTS.stream().anyMatch(text::contains)) {
                    return i;
                }
            }
        }
        return 0;
    }

    private int findSpotIndexByName(List<Attraction> attrs, String targetName) {
        if (attrs == null || attrs.isEmpty() || targetName == null || targetName.isBlank()) {
            return 0;
        }
        for (int i = 0; i < attrs.size(); i++) {
            Attraction a = attrs.get(i);
            if (a != null && a.name() != null && (a.name().contains(targetName) || targetName.contains(a.name()))) {
                return i;
            }
        }
        return 0;
    }

    private int findNonClosedSwapDay(List<DayPlan> days, int conflictIdx, String closedSpot) {
        for (int i = 0; i < days.size(); i++) {
            if (i == conflictIdx) {
                continue;
            }
            DayPlan candidate = days.get(i);
            if (candidate.date() == null || candidate.date().isBlank()) {
                continue;
            }
            try {
                java.time.LocalDate d = java.time.LocalDate.parse(candidate.date().trim());
                if (d.getDayOfWeek() != java.time.DayOfWeek.MONDAY
                    && (closedSpot.isBlank() || candidate.attractions().stream().noneMatch(a -> a.name().contains(closedSpot)))) {
                    return i;
                }
            } catch (Exception ignored) {
            }
        }
        return -1;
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
}
