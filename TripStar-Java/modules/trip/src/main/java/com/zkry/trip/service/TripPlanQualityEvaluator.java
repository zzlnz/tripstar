package com.zkry.trip.service;

import com.zkry.map.service.HolidayCalendarService;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanDefect;
import com.zkry.trip.dto.TripQualityReview;
import com.zkry.trip.dto.TripTransportMode;
import com.zkry.trip.dto.WeatherInfo;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 面向成品 {@link TripPlan} 的确定性五维质量评估器（可行性/合理性/时间匹配/预算匹配/适配性）。
 *
 * <p>位于 {@code trip} 模块，供 ReAct 动态重规划、结果页确定性微调、攻略文本提取与纯 SSM 手动排程共用，
 * 确保任意入口的行程调整都能实时重新核算五维分数与前后涨分对比。
 */
@Service
public class TripPlanQualityEvaluator {

    private static final List<String> INDOOR_KEYWORDS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "海洋馆", "水族馆", "规划馆",
        "艺术馆", "艺术中心", "展览馆", "自然馆", "大剧院", "音乐厅", "书店", "图书馆",
        "室内", "体验馆", "陈列馆", "非遗馆", "档案馆"
    );

    private static final List<String> PURE_OUTDOOR_KEYWORDS = List.of(
        "公园", "植物园", "森林", "湿地", "山", "湖", "瀑布", "峡谷", "海滩", "海滨",
        "沙滩", "海岛", "草原", "沙漠", "漂流", "栈道", "风景名胜", "风景区", "动物园",
        "游乐园", "水世界", "西湖", "长城", "颐和园"
    );

    private static final List<String> INSTITUTION_ANCHORS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "图书馆", "艺术馆", "海洋馆", "规划馆", "天文馆"
    );

    private static final Pattern BRANCH_SUFFIX_PATTERN = Pattern.compile(
        "(?:[东南西北中]|新|老|旧|主|总|分|历史民俗|[^\\s]{1,4}(?:路|街|区|岛|湖|山|江))?(?:分馆|馆区|主馆|新馆|老馆|旧馆|东馆|西馆|南馆|北馆|院区|分院|馆)$");

    private final HolidayCalendarService holidayCalendarService;

    public TripPlanQualityEvaluator() {
        this(new HolidayCalendarService());
    }

    @Autowired
    public TripPlanQualityEvaluator(HolidayCalendarService holidayCalendarService) {
        this.holidayCalendarService = holidayCalendarService == null ? new HolidayCalendarService() : holidayCalendarService;
    }

    public TripQualityReview evaluate(TripPlan plan, Integer targetBudget) {
        return evaluate(plan, targetBudget, null);
    }

    public TripQualityReview evaluate(TripPlan plan, Integer targetBudget, String accommodationHint) {
        if (plan == null || plan.days() == null || plan.days().isEmpty()) {
            Map<String, Integer> emptyDims = new LinkedHashMap<>();
            emptyDims.put("feasibility", 0);
            emptyDims.put("reasonableness", 0);
            emptyDims.put("time_fit", 0);
            emptyDims.put("budget_fit", 0);
            emptyDims.put("adaptation", 0);
            return new TripQualityReview(
                0,
                emptyDims,
                List.of(new TripPlanDefect("EMPTY_PLAN", "high", -1, "全程", "行程为空，暂无可评估的日程安排", "", "", "请先添加至少 1 天景点行程")),
                "warn",
                "当前暂无日程数据，请先添加景点。",
                List.of(),
                "deterministic"
            );
        }

        List<DayPlan> days = plan.days();
        boolean drive = TripTransportMode.DRIVE.equals(
            TripTransportMode.normalize(plan.safeTransportMode(), days.getFirst().transportation()));
        double longInterStopLimit = drive ? 35.0 : 18.0;
        double extremeInterStopLimit = drive ? 55.0 : 28.0;
        double legWarnKm = drive ? 25.0 : 12.0;
        double legBadKm = drive ? 42.0 : 20.0;
        double hotelWarnKm = drive ? 9.0 : 5.5;
        double hotelBadKm = drive ? 15.0 : 9.0;

        List<TripPlanDefect> issues = new ArrayList<>();
        Set<String> riskNotes = new LinkedHashSet<>();

        int feasibility = 98;
        int timeFit = 96;
        int adaptation = 94;

        double maxInterStopKm = 0;
        double maxLegKm = 0;
        long totalCommuteMin = 0;
        int countedDays = 0;
        double mealKmSum = 0;
        int mealKmCount = 0;
        double hotelKmSum = 0;
        int hotelKmCount = 0;
        List<Double> dailyLoads = new ArrayList<>();
        Map<String, Integer> seenSpots = new LinkedHashMap<>();

        int hotelDays = 0;
        int chainHitDays = 0;
        int exactTierDays = 0;
        String effectiveAcc = nonBlank(accommodationHint, inferAccommodation(days));
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(effectiveAcc, targetBudget, days.size());

        for (int i = 0; i < days.size(); i++) {
            DayPlan day = days.get(i);
            int dayIdx = day.day_index() != null ? day.day_index() : i;
            String dayCity = nonBlank(day.city(), plan.city());
            LocalDate dayDate = parseDate(day.date());
            List<Attraction> attrs = day.attractions() == null ? List.of() : day.attractions();

            if (attrs.isEmpty()) {
                feasibility -= 22;
                timeFit -= 18;
                issues.add(new TripPlanDefect(
                    "EMPTY_DAY", "high", dayIdx, "第 " + (dayIdx + 1) + " 天",
                    "当天未安排任何景点",
                    "行程缺少具体游览站点",
                    "当天日程空白",
                    "建议从推荐列表中补充 2-3 个顺路景点"
                ));
                continue;
            }

            Hotel hotel = day.hotel();
            Location hotelLoc = hotel == null ? null : hotel.location();
            if (hotel != null && !nonBlank(hotel.name(), "").isBlank()) {
                hotelDays++;
                if (targetTier.isChainTier()) {
                    var brandOpt = HotelBrandCatalog.matchBrand(hotel.name());
                    if (brandOpt.isPresent()) {
                        int dist = HotelBrandCatalog.tierDistance(brandOpt.get().tier(), targetTier);
                        if (dist <= 1) {
                            chainHitDays++;
                        }
                        if (dist == 0) {
                            exactTierDays++;
                        }
                    }
                }
            }

            int dayCommute = 0;
            int dayVisit = 0;
            Location prevAttrLoc = null;
            Location cursor = hotelLoc;
            int prevEndMin = -1;
            double dayMaxInterKm = 0;
            boolean dayTimeConflict = false;
            boolean hasIndoor = false;
            List<Attraction> pureOutdoorSpots = new ArrayList<>();

            for (Attraction attr : attrs) {
                if (attr == null) {
                    continue;
                }
                String name = nonBlank(attr.name(), "景点");
                if (isIndoor(attr)) {
                    hasIndoor = true;
                } else if (isPureOutdoor(attr)) {
                    pureOutdoorSpots.add(attr);
                }

                // 1) 闭馆日核验
                if (dayDate != null && isClosedOnDay(dayDate, name, attr.open_time(), attr.closed_days())) {
                    feasibility -= 22;
                    timeFit -= 12;
                    String dow = HolidayCalendarService.dayOfWeekCn(dayDate.getDayOfWeek());
                    issues.add(new TripPlanDefect(
                        "CLOSED_DAY_CONFLICT", "high", dayIdx, name,
                        String.format("%s（%s）大概率逢%s闭馆或休园", day.date(), dow, dow),
                        "场馆闭馆日与当前日程冲突",
                        "到场可能无法入园游览",
                        "建议将该场馆调至非闭馆日，或替换为当日开放的室内/户外景点"
                    ));
                    riskNotes.add(name + " 存在" + dow + "闭馆风险，行前请确认官方开放公告");
                }

                // 2) 同名或同馆分馆去重检查
                String spotKey = normalizeInstitutionKey(name);
                if (!spotKey.isBlank()) {
                    Integer prevDay = seenSpots.putIfAbsent(spotKey, dayIdx);
                    if (prevDay != null) {
                        feasibility -= 10;
                        issues.add(new TripPlanDefect(
                            "DUPLICATE_SPOT", "medium", dayIdx, name,
                            String.format("「%s」与第 %d 天景点重复或同属一个场馆的不同分馆", name, prevDay + 1),
                            "同一场馆/景点在行程中重复出现",
                            "重复打卡占用游览时间",
                            "建议替换为同城尚未游览的高评分特色景点"
                        ));
                    }
                }

                // 3) 游览时长与时间冲突
                int visitMin = attr.visit_duration() != null && attr.visit_duration() > 0 ? attr.visit_duration() : 90;
                dayVisit += visitMin;
                int startMin = parseClockMinutes(attr.start_time());
                int endMin = parseClockMinutes(attr.end_time());
                if (startMin >= 0 && prevEndMin >= 0 && startMin < prevEndMin && !dayTimeConflict) {
                    dayTimeConflict = true;
                    timeFit -= 10;
                    issues.add(new TripPlanDefect(
                        "TIME_CONFLICT", "medium", dayIdx, name,
                        String.format("「%s」开始时间 %s 早于前一站结束时间", name, attr.start_time()),
                        "站间时间衔接倒挂",
                        "实际行程时间可能来不及",
                        "建议执行顺路重排，让系统按真实路网耗时重算时间轴"
                    ));
                }
                if (endMin > 0) {
                    prevEndMin = endMin;
                    if (endMin > 21 * 60 + 30 && !isNightFriendly(name) && !dayTimeConflict) {
                        dayTimeConflict = true;
                        timeFit -= 8;
                        issues.add(new TripPlanDefect(
                            "TIME_CONFLICT", "medium", dayIdx, name,
                            String.format("「%s」预计结束时间过晚（%s），可能超出正常开放时段", name, attr.end_time()),
                            "单日景点过多或节奏偏满",
                            "晚间可能吃闭门羹",
                            "建议精简 1 个景点或将顺序调至上午"
                        ));
                    }
                }

                // 4) 距离与通勤统计
                Location pt = attr.location();
                if (pt != null && hasCoords(pt)) {
                    if (cursor != null && hasCoords(cursor)) {
                        double legKm = distanceKm(cursor, pt);
                        maxLegKm = Math.max(maxLegKm, legKm);
                        int legMin = attr.transit_from_prev() != null && attr.transit_from_prev().duration_minutes() > 0
                            ? Math.max(5, attr.transit_from_prev().duration_minutes())
                            : estimateCommuteMinutes(legKm, drive);
                        dayCommute += legMin;
                    }
                    if (prevAttrLoc != null && hasCoords(prevAttrLoc)) {
                        double interKm = distanceKm(prevAttrLoc, pt);
                        maxInterStopKm = Math.max(maxInterStopKm, interKm);
                        dayMaxInterKm = Math.max(dayMaxInterKm, interKm);
                    }
                    if (hotelLoc != null && hasCoords(hotelLoc)) {
                        hotelKmSum += distanceKm(hotelLoc, pt);
                        hotelKmCount++;
                    }
                    cursor = pt;
                    prevAttrLoc = pt;
                } else if (attr.transit_from_prev() != null && attr.transit_from_prev().duration_minutes() > 0) {
                    dayCommute += Math.max(5, attr.transit_from_prev().duration_minutes());
                }
            }

            if (hotelLoc != null && hasCoords(hotelLoc) && cursor != null && hasCoords(cursor)) {
                double backKm = distanceKm(cursor, hotelLoc);
                maxLegKm = Math.max(maxLegKm, backKm);
                dayCommute += estimateCommuteMinutes(backKm, drive);
            }
            if (dayMaxInterKm > longInterStopLimit) {
                issues.add(new TripPlanDefect(
                    "LONG_INTER_STOP", dayMaxInterKm > extremeInterStopLimit ? "high" : "medium", dayIdx,
                    "第 " + (dayIdx + 1) + " 天动线",
                    String.format("当天景点间跨度达 %.1f 公里，存在跨区绕路耗时", dayMaxInterKm),
                    "相邻景点距离过远",
                    "通勤时间占比过高",
                    "建议点击「顺路优化」重排顺序或替换为同片区景点"
                ));
            }

            // 5) 单日负载与节假日风险
            boolean isHoliday = dayDate != null && holidayCalendarService.lookup(dayDate).statutoryHoliday();
            boolean isTransfer = Boolean.TRUE.equals(day.is_transfer_day());
            int totalLoadMin = dayVisit + dayCommute;
            dailyLoads.add((double) totalLoadMin);
            countedDays++;
            totalCommuteMin += dayCommute;

            if (attrs.size() >= 5 || totalLoadMin > 620 || ((isHoliday || isTransfer) && attrs.size() >= 4)) {
                timeFit -= 12;
                issues.add(new TripPlanDefect(
                    "DAY_OVERRUN", "medium", dayIdx, "第 " + (dayIdx + 1) + " 天",
                    String.format("第 %d 天共安排 %d 个景点（预计总负荷约 %.1f 小时），节奏偏赶",
                        dayIdx + 1, attrs.size(), totalLoadMin / 60.0),
                    isHoliday ? "法定假期客流高峰且景点偏多" : (isTransfer ? "跨城中转日景点偏多" : "单日游览与通勤负荷偏重"),
                    "游玩体验容易疲惫或赶场",
                    "建议精简 1 个景点或将部分景点移至较宽松的天次"
                ));
            } else if (attrs.size() == 4) {
                timeFit -= 4;
            }
            if (isHoliday && attrs.size() >= 4) {
                adaptation -= 6;
                riskNotes.add("第 " + (dayIdx + 1) + " 天逢法定假期，核心场馆建议提前预约并错峰入园");
            }

            // 6) 餐饮位置合理性
            List<Meal> meals = day.meals() == null ? List.of() : day.meals();
            Location firstLoc = firstLocation(attrs);
            Location lastLoc = lastLocation(attrs);
            for (int mIdx = 0; mIdx < meals.size(); mIdx++) {
                Meal meal = meals.get(mIdx);
                if (meal == null || meal.location() == null || !hasCoords(meal.location())) {
                    continue;
                }
                double km = Double.MAX_VALUE;
                if (mIdx == 0 && firstLoc != null) {
                    km = distanceKm(firstLoc, meal.location());
                } else {
                    if (lastLoc != null) {
                        km = Math.min(km, distanceKm(lastLoc, meal.location()));
                    }
                    if (hotelLoc != null && hasCoords(hotelLoc)) {
                        km = Math.min(km, distanceKm(hotelLoc, meal.location()));
                    }
                }
                if (km < Double.MAX_VALUE) {
                    mealKmSum += km;
                    mealKmCount++;
                }
            }

            // 7) 实时天气降雨适配
            WeatherInfo weather = findWeatherForDay(plan.weather_info(), day.date(), dayCity, i);
            if (isRainyWeather(weather)) {
                if (!hasIndoor && !pureOutdoorSpots.isEmpty()) {
                    boolean heavy = isHeavyRainWeather(weather);
                    adaptation -= heavy ? 16 : 12;
                    Attraction firstOutdoor = pureOutdoorSpots.getFirst();
                    issues.add(new TripPlanDefect(
                        "RAINY_OUTDOOR_RISK", heavy ? "high" : "medium", dayIdx, firstOutdoor.name(),
                        String.format("%s 预报「%s」，当天主要安排纯户外景点「%s」且无室内场馆备选",
                            nonBlank(day.date(), "当天"), nonBlank(weather.day_weather(), "降雨"), firstOutdoor.name()),
                        "降雨天气下纯户外游览体验与舒适度明显下降",
                        "可能因天气原因被迫临时改变行程",
                        String.format("建议将第 %d 天的「%s」替换为当地室内博物馆或美术馆", dayIdx + 1, firstOutdoor.name())
                    ));
                    riskNotes.add(String.format("第 %d 天（%s）存在降水预报，建议优先备选室内场馆",
                        dayIdx + 1, nonBlank(weather.day_weather(), "雨天")));
                } else if (hasIndoor) {
                    adaptation += 2;
                }
            }
        }

        // 综合计算 feasibility 跨站长距离惩罚
        if (maxInterStopKm > extremeInterStopLimit) {
            feasibility -= 16;
        } else if (maxInterStopKm > longInterStopLimit) {
            feasibility -= 8;
        }

        double avgCommute = countedDays == 0 ? 0 : (double) totalCommuteMin / countedDays;
        double avgMealKm = mealKmCount == 0 ? 0 : mealKmSum / mealKmCount;
        double avgHotelKm = hotelKmCount == 0 ? 0 : hotelKmSum / hotelKmCount;
        int reasonableness = computeReasonableness(avgCommute, maxLegKm, avgMealKm, avgHotelKm, dailyLoads,
            legWarnKm, legBadKm, hotelWarnKm, hotelBadKm, issues);

        int actualTotal = resolveTotalCost(plan);
        int budgetFit = computeBudgetFit(actualTotal, targetBudget, issues);

        // 连锁酒店可靠度评估
        if (targetTier.isChainTier() && hotelDays > 0) {
            if (exactTierDays == hotelDays) {
                adaptation += 3;
            } else if (chainHitDays == 0) {
                adaptation -= 6;
                String brandHints = String.join("、", HotelBrandCatalog.aroundSearchKeywords(targetTier));
                issues.add(new TripPlanDefect(
                    "NON_CHAIN_HOTEL", "low", 0, "住宿酒店",
                    "当前酒店未识别为常见知名连锁品牌，服务与品控稳定性参考有限",
                    "非连锁单体酒店口碑波动相对较大",
                    "入住品质与退改保障不如主流连锁稳定",
                    "建议替换为同档次知名连锁酒店（如" + (brandHints.isBlank() ? "全季、亚朵、汉庭" : brandHints) + "）"
                ));
            }
        }

        feasibility = clamp(feasibility);
        reasonableness = clamp(reasonableness);
        timeFit = clamp(timeFit);
        budgetFit = clamp(budgetFit);
        adaptation = clamp(adaptation);

        Map<String, Integer> dimensions = new LinkedHashMap<>();
        dimensions.put("feasibility", feasibility);
        dimensions.put("reasonableness", reasonableness);
        dimensions.put("time_fit", timeFit);
        dimensions.put("budget_fit", budgetFit);
        dimensions.put("adaptation", adaptation);

        int score = clamp((int) Math.round(
            feasibility * 0.25 + reasonableness * 0.25 + timeFit * 0.20 + budgetFit * 0.15 + adaptation * 0.15));
        boolean hasHigh = issues.stream().anyMatch(TripPlanDefect::blocking);
        String verdict = (!hasHigh && score >= 80) ? "pass" : "warn";
        String summary = buildSummary(score, actualTotal, targetBudget, issues, verdict);

        return new TripQualityReview(
            score,
            dimensions,
            issues,
            verdict,
            summary,
            new ArrayList<>(riskNotes),
            "deterministic"
        );
    }

    private int computeReasonableness(
        double avgCommute,
        double maxLegKm,
        double avgMealKm,
        double avgHotelKm,
        List<Double> dailyLoads,
        double legWarn,
        double legBad,
        double hotelWarn,
        double hotelBad,
        List<TripPlanDefect> issues
    ) {
        int score = 98;
        if (avgCommute > 65) {
            score -= (int) Math.min(36, Math.round((avgCommute - 65) * 0.28));
        }
        if (maxLegKm > legBad) {
            score -= 14;
        } else if (maxLegKm > legWarn) {
            score -= 7;
        }
        if (maxLegKm > legWarn && issues.stream().noneMatch(d -> "LONG_INTER_STOP".equals(d.code()))) {
            issues.add(new TripPlanDefect(
                "ROUTE_DETOUR", "medium", 0, "每日动线",
                String.format("单段通勤距离最远约 %.1f 公里，存在跨片区折返", maxLegKm),
                "景点或酒店分布跨越不同城区",
                "路途耗时较多",
                "建议对路线执行「顺路优化」减少折返"
            ));
        }
        if (avgMealKm > 3.5) {
            score -= 18;
        } else if (avgMealKm > 2.2) {
            score -= 10;
        } else if (avgMealKm > 1.5) {
            score -= 4;
        }
        if (avgHotelKm > hotelBad) {
            score -= 14;
        } else if (avgHotelKm > hotelWarn) {
            score -= 6;
        }
        if (avgHotelKm > hotelWarn) {
            issues.add(new TripPlanDefect(
                "HOTEL_FAR_FROM_CORE", "medium", 0, "住宿选址",
                String.format("酒店到每日核心景点的平均直线距离约 %.1f 公里，早晚通勤略远", avgHotelKm),
                "酒店位置偏离核心游览片区",
                "每天往返酒店多耗时约 25-40 分钟",
                "建议更换为核心景区周边的知名连锁酒店"
            ));
        }
        if (dailyLoads.size() >= 2) {
            double avg = dailyLoads.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = dailyLoads.stream().mapToDouble(v -> (v - avg) * (v - avg)).average().orElse(0);
            if (Math.sqrt(var) > 120) {
                score -= 6;
            }
        }
        return score;
    }

    private int computeBudgetFit(int total, Integer targetBudget, List<TripPlanDefect> issues) {
        if (targetBudget == null || targetBudget <= 0 || total <= 0) {
            return 90;
        }
        double ratio = (double) total / targetBudget;
        if (ratio <= 1.0) {
            return ratio < 0.35 ? 86 : 96;
        }
        String severity = ratio > 1.25 ? "high" : "medium";
        int overAmount = Math.max(0, total - targetBudget);
        if (ratio > 1.08) {
            issues.add(new TripPlanDefect(
                "BUDGET_OVER", severity, -1, "全程预算",
                String.format("当前预估总费用 ¥%d，超出目标预算 ¥%d 约 ¥%d（%.0f%%）",
                    total, targetBudget, overAmount, (ratio - 1.0) * 100),
                "住宿或门票组合超出设定预算上限",
                "旅行实际支出超标风险较高",
                "建议更换性价比更高的经济/中端连锁酒店，或调整高票价景点"
            ));
        }
        if (ratio <= 1.08) {
            return 88;
        }
        if (ratio <= 1.18) {
            return 76;
        }
        if (ratio <= 1.30) {
            return 62;
        }
        if (ratio <= 1.50) {
            return 45;
        }
        return clamp((int) Math.round(45 - (ratio - 1.50) * 40));
    }

    private int resolveTotalCost(TripPlan plan) {
        Budget budget = plan.budget();
        if (budget != null && budget.total() != null && budget.total() > 0) {
            return budget.total();
        }
        int sum = 0;
        for (DayPlan d : plan.days()) {
            if (d.attractions() != null) {
                for (Attraction a : d.attractions()) {
                    sum += a != null && a.ticket_price() != null ? a.ticket_price() : 0;
                }
            }
            if (d.hotel() != null && d.hotel().estimated_cost() != null) {
                sum += d.hotel().estimated_cost();
            }
            if (d.meals() != null) {
                for (Meal m : d.meals()) {
                    sum += m != null && m.estimated_cost() != null ? m.estimated_cost() : 0;
                }
            }
        }
        return sum;
    }

    private boolean isClosedOnDay(LocalDate date, String name, String openTime, String closedDays) {
        String closedSignal = (closedDays == null || closedDays.isBlank()) ? openTime : closedDays;
        return holidayCalendarService.isClosedOn(date, name, openTime, closedSignal);
    }

    private boolean isIndoor(Attraction attr) {
        String text = nonBlank(attr.name(), "") + " " + nonBlank(attr.category(), "") + " " + nonBlank(attr.description(), "");
        return INDOOR_KEYWORDS.stream().anyMatch(text::contains);
    }

    private boolean isPureOutdoor(Attraction attr) {
        if (isIndoor(attr)) {
            return false;
        }
        String text = nonBlank(attr.name(), "") + " " + nonBlank(attr.category(), "");
        return PURE_OUTDOOR_KEYWORDS.stream().anyMatch(text::contains);
    }

    private WeatherInfo findWeatherForDay(List<WeatherInfo> list, String date, String city, int idx) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        if (date != null && !date.isBlank()) {
            for (WeatherInfo w : list) {
                if (w != null && date.equals(w.date()) && (city == null || city.isBlank() || w.city() == null || city.equals(w.city()))) {
                    return w;
                }
            }
            for (WeatherInfo w : list) {
                if (w != null && date.equals(w.date())) {
                    return w;
                }
            }
        }
        return idx >= 0 && idx < list.size() ? list.get(idx) : null;
    }

    private boolean isRainyWeather(WeatherInfo weather) {
        if (weather == null || "climate_baseline".equalsIgnoreCase(weather.source()) || "historical".equalsIgnoreCase(weather.source())) {
            return false;
        }
        if (weather.precip_prob() != null && weather.precip_prob() >= 60) {
            return true;
        }
        String desc = nonBlank(weather.day_weather(), "");
        return desc.contains("雨") || desc.contains("雪") || desc.contains("雷");
    }

    private boolean isHeavyRainWeather(WeatherInfo weather) {
        if (weather == null) {
            return false;
        }
        if (weather.precip_prob() != null && weather.precip_prob() >= 75) {
            return true;
        }
        String desc = nonBlank(weather.day_weather(), "");
        return desc.contains("中雨") || desc.contains("大雨") || desc.contains("暴雨") || desc.contains("雷阵雨") || desc.contains("雪");
    }

    private String normalizeInstitutionKey(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "";
        }
        String cleaned = rawName.replaceAll("[（(].*?[)）]", "")
            .replaceAll("[\\s\\-－—_·•,，.。:：;；/、'\"“”‘’]", "")
            .trim();
        for (String anchor : INSTITUTION_ANCHORS) {
            int idx = cleaned.indexOf(anchor);
            if (idx >= 2) {
                return cleaned.substring(0, idx + anchor.length());
            }
        }
        String stripped = BRANCH_SUFFIX_PATTERN.matcher(cleaned).replaceFirst("");
        if (!stripped.isBlank() && !stripped.equals(cleaned) && stripped.length() >= 4
            && INSTITUTION_ANCHORS.stream().anyMatch(cleaned::contains)) {
            return stripped;
        }
        return cleaned;
    }

    private String inferAccommodation(List<DayPlan> days) {
        for (DayPlan day : days) {
            if (day.accommodation() != null && !day.accommodation().isBlank()) {
                return day.accommodation();
            }
        }
        return "";
    }

    private String buildSummary(
        int score,
        int actualTotal,
        Integer targetBudget,
        List<TripPlanDefect> issues,
        String verdict
    ) {
        if (issues.isEmpty()) {
            return String.format("综合 %d 分，闭馆日/天气/动线与连锁住宿校验全部通过，可直接出行。", score);
        }
        long high = issues.stream().filter(TripPlanDefect::blocking).count();
        String budgetPart = targetBudget != null && targetBudget > 0 && actualTotal > 0
            ? String.format("预算占比 %.0f%%", actualTotal * 100.0 / targetBudget)
            : "路线结构完整";
        if ("pass".equals(verdict)) {
            return String.format("综合 %d 分（%s），发现 %d 项可微调细节，点击可由 ReAct 一键优化提分。",
                score, budgetPart, issues.size());
        }
        return String.format("综合 %d 分（高危 %d 项 · 共 %d 项建议），建议交给 ReAct 动态规划修复闭馆/天气或预算风险。",
            score, high, issues.size());
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static int parseClockMinutes(String hhmm) {
        if (hhmm == null || hhmm.isBlank()) {
            return -1;
        }
        String[] parts = hhmm.trim().split(":");
        if (parts.length != 2) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static boolean isNightFriendly(String name) {
        return name != null && (name.contains("不夜城") || name.contains("夜市") || name.contains("外滩")
            || name.contains("古街") || name.contains("街区") || name.contains("夜景") || name.contains("夜游"));
    }

    private static Location firstLocation(List<Attraction> attrs) {
        for (Attraction a : attrs) {
            if (a != null && a.location() != null && hasCoords(a.location())) {
                return a.location();
            }
        }
        return null;
    }

    private static Location lastLocation(List<Attraction> attrs) {
        for (int i = attrs.size() - 1; i >= 0; i--) {
            Attraction a = attrs.get(i);
            if (a != null && a.location() != null && hasCoords(a.location())) {
                return a.location();
            }
        }
        return null;
    }

    private static boolean hasCoords(Location loc) {
        return loc != null && loc.longitude() != null && loc.latitude() != null
            && Math.abs(loc.longitude()) > 0.01 && Math.abs(loc.latitude()) > 0.01;
    }

    private static double distanceKm(Location a, Location b) {
        double lat1 = Math.toRadians(a.latitude());
        double lat2 = Math.toRadians(b.latitude());
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private static int estimateCommuteMinutes(double km, boolean drive) {
        double speedKmh = drive ? 34.0 : 21.0;
        return Math.max(8, (int) Math.round((km / speedKmh) * 60) + (drive ? 4 : 8));
    }

    private static String nonBlank(String val, String fallback) {
        return val == null || val.isBlank() ? (fallback == null ? "" : fallback) : val.trim();
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }
}
