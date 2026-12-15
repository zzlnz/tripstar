package com.zkry.planning.validation;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.RouteTimeService;
import com.zkry.trip.service.TripRouteEnricherService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 时间轴判官：按「路程 + 游览 + 缓冲」仿真一天，检查开放时间、用餐窗口与收尾时间。
 *
 * <p>开放时间只在高德明确返回且可解析时判定；未知一律不报，避免误伤。
 */
public final class TimelineJudge {

    static final int DAY_START_MINUTE = 9 * 60;
    static final int STOP_BUFFER_MINUTES = 10;
    static final int HOLIDAY_QUEUE_BUFFER_MINUTES = 20;
    static final int LUNCH_MINUTES = 45;
    static final int DINNER_MINUTES = 60;
    static final int LUNCH_START = 11 * 60 + 30;
    static final int LUNCH_END = 13 * 60 + 30;
    static final int DINNER_START = 17 * 60 + 30;
    static final int DINNER_END = 19 * 60 + 30;
    static final int DAY_END_LIMIT = 20 * 60;
    static final int NIGHT_DAY_END_LIMIT = 21 * 60 + 30;
    private static final List<String> NIGHT_FRIENDLY_KEYWORDS = List.of(
        "夜景", "夜市", "灯光", "夜游", "游船", "海上世界", "外滩", "不夜城",
        "步行街", "酒吧街", "摩天轮", "海滨栈道", "古城", "古镇", "老街",
        "欢乐港湾", "太古里", "洪崖洞", "秦淮",
        "酒吧", "清吧", "小酒馆", "酒馆", "Livehouse", "livehouse", "精酿", "鸡尾酒", "威士忌", "爵士吧"
    );

    private static final List<String> SUPER_SCENIC_KEYWORDS = List.of(
        "故宫", "兵马俑", "秦始皇帝陵", "国家博物馆", "陕西历史博物馆", "大明宫",
        "颐和园", "圆明园", "长城", "华清宫", "拙政园", "九寨沟", "张家界", "黄山", "泰山"
    );
    private static final List<String> THEME_PARK_KEYWORDS = List.of(
        "迪士尼", "环球影城", "长隆", "欢乐谷", "方特", "海洋王国"
    );
    private static final List<String> LIGHT_LANDMARK_KEYWORDS = List.of(
        "钟楼", "鼓楼", "广场", "城门", "牌坊", "纪念碑"
    );
    private static final List<String> MEDIUM_SCENIC_KEYWORDS = List.of(
        "大雁塔", "小雁塔", "书院门", "骡马市", "回民街", "不夜城", "步行街",
        "老街", "古街", "夜市", "外滩", "洪崖洞", "碑林", "塔", "楼", "阁"
    );

    private static final Pattern OPEN_RANGE = Pattern.compile(
        "(\\d{1,2}):(\\d{2})\\s*[-~—至]\\s*(\\d{1,2}):(\\d{2})");
    private static final Pattern NIGHT_EVENT_START = Pattern.compile(
        "(?:演出|灯光|亮灯|夜景)[^\\d]{0,6}(\\d{1,2}):(\\d{2})\\s*[-~—至]");

    private TimelineJudge() {
    }

    public static List<PlanDefect> check(PlanningContext context, PlannedRoute route) {
        return check(context, route, null);
    }

    public static List<PlanDefect> check(
        PlanningContext context,
        PlannedRoute route,
        RouteTimeService routeTimes
    ) {
        List<PlanDefect> defects = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            if (day.safeStops().isEmpty()) {
                continue;
            }
            simulateDay(context, day, defects, routeTimes, false);
        }
        return List.copyOf(defects);
    }

    /**
     * 按与时间轴判官完全一致的仿真逻辑，为每日站点回填真实起止时间（含路网耗时、开园对齐、午晚餐与夜游压后）。
     */
    public static PlannedRoute schedule(
        PlanningContext context,
        PlannedRoute route,
        RouteTimeService routeTimes
    ) {
        if (context == null || route == null || route.safeDays().isEmpty()) {
            return route;
        }
        List<PlannedDay> scheduledDays = new ArrayList<>();
        for (PlannedDay day : route.safeDays()) {
            if (day.safeStops().isEmpty()) {
                scheduledDays.add(day);
                continue;
            }
            List<PlannedStop> timedStops = simulateDay(context, day, new ArrayList<>(), routeTimes, true);
            scheduledDays.add(new PlannedDay(
                day.dayIndex(),
                timedStops,
                day.safeMealPoiIds(),
                day.hotelPoiId(),
                day.safeTheme(),
                day.safeNarrative(),
                day.safeBreakfastPoiId()
            ));
        }
        return new PlannedRoute(List.copyOf(scheduledDays), route.strategyId(), route.safeTitle());
    }

    /**
     * 按与时间轴判官完全一致的仿真逻辑，计算当天预计回到酒店的分钟数（可用于填充 DayPlan.hotel_return_time）。
     */
    public static int computeHotelReturnMinute(
        PlanningContext context,
        PlannedDay day,
        RouteTimeService routeTimes
    ) {
        if (context == null || day == null || day.safeStops().isEmpty()) {
            Integer prefEnd = context == null ? null : context.preferredDayEndMinute();
            return prefEnd != null ? prefEnd : 21 * 60;
        }
        DaySimulation sim = simulateDayWithState(context, day, new ArrayList<>(), routeTimes, false);
        int raw = sim.currentMinute;
        Integer prefEnd = context.preferredDayEndMinute();
        // 若用户有明确晚间回酒店预期且末站是晚间体验/酒吧，按实际活动结束+返程对齐（不超过次日凌晨 03:00）
        if (prefEnd != null && context.requirements() != null && context.requirements().safeConstraints().hasLateNightIntent()) {
            boolean hasNightlife = day.safeStops().stream()
                .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
                .anyMatch(poi -> "nightlife".equals(PlanningContext.classifyActivityKind(poi)));
            if (hasNightlife && raw < prefEnd - 45) {
                raw = Math.min(prefEnd, raw + 30);
            }
        }
        return raw;
    }

    private static List<PlannedStop> simulateDay(
        PlanningContext context,
        PlannedDay day,
        List<PlanDefect> defects,
        RouteTimeService routeTimes,
        boolean forceSchedule
    ) {
        return simulateDayWithState(context, day, defects, routeTimes, forceSchedule).scheduledStops;
    }

    private static DaySimulation simulateDayWithState(
        PlanningContext context,
        PlannedDay day,
        List<PlanDefect> defects,
        RouteTimeService routeTimes,
        boolean forceSchedule
    ) {
        int dayNo = day.dayIndex() + 1;
        MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
        String city = day.dayIndex() < context.dayCities().size() ? context.dayCities().get(day.dayIndex()) : "";
        MapPoint startLocation = hotel != null && hotel.location() != null
            ? hotel.location()
            : context.catalog().center(city);

        List<String> mealIds = day.safeMealPoiIds();
        int dayStart = context.transferStartMinute(day.dayIndex());
        boolean statutoryHoliday = context.isStatutoryHoliday(day.dayIndex());
        int stopBuffer = statutoryHoliday ? STOP_BUFFER_MINUTES + HOLIDAY_QUEUE_BUFFER_MINUTES : STOP_BUFFER_MINUTES;
        DaySimulation simulation = new DaySimulation(dayStart, startLocation);
        // 跨城转场下午 14:00 后才抵达时，默认在高铁/途中已用餐，不误报午餐超时。
        boolean lunchPlaced = mealIds.isEmpty() || dayStart >= 14 * 60;
        boolean dinnerPlaced = mealIds.size() < 2;

        // 跨城转场恰逢中午（11:30–13:59）抵达时，先安排午餐再游览下午景点。
        if (!lunchPlaced && dayStart >= LUNCH_START) {
            lunchPlaced = true;
            placeMeal(context, day, dayNo, mealIds.getFirst(), true, simulation, defects, Math.max(LUNCH_END, dayStart + 60));
        }

        List<PlannedStop> stops = day.safeStops();
        List<PlannedStop> scheduledStops = new ArrayList<>(stops.size());
        for (int i = 0; i < stops.size(); i++) {
            PlannedStop stop = stops.get(i);
            MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
            if (poi == null) {
                scheduledStops.add(stop);
                continue;
            }
            boolean isLastStop = i == stops.size() - 1;
            String effectiveOpen = context.effectiveOpenHours(city, poi);
            boolean isNightlifeStop = "nightlife".equals(PlanningContext.classifyActivityKind(poi));
            Integer nightStart = (isLastStop || isNightlifeStop)
                ? recommendedNightStartMinute(poi, effectiveOpen, isNightlifeStop)
                : null;
            boolean useExplicit = !forceSchedule && stop.hasTime();

            // 若末站为夜游地标/演出街区/酒吧清吧（或排班在 18:00 后入场），且晚餐尚未安排，则在入场前先安排晚餐（17:30-19:30 窗口内）。
            int plannedStart = useExplicit ? stop.startMinute() : (nightStart != null ? nightStart : 0);
            if ((isLastStop || isNightlifeStop) && !dinnerPlaced && lunchPlaced
                && (nightStart != null || (useExplicit && plannedStart >= 18 * 60))) {
                dinnerPlaced = true;
                placeMeal(context, day, dayNo, mealIds.get(1), false, simulation, defects, DINNER_END);
            }

            int travel = travelMinutes(context, routeTimes, simulation, city,
                simulation.location, poi.location(), true);
            simulation.travelMinutes += travel;
            int explicitStart = useExplicit ? stop.startMinute() : 0;
            int arrival = useExplicit
                ? Math.max(explicitStart, simulation.currentMinute + travel)
                : simulation.currentMinute + travel;
            // 若景点尚未到早间开园时间（例如 10:00 开园而 09:18 即可到达），自动顺延到开园入场而非判为闭馆冲突。
            if (!useExplicit && effectiveOpen != null && !effectiveOpen.isBlank()) {
                Integer earliestOpen = firstOpenStartMinute(effectiveOpen);
                if (earliestOpen != null && arrival < earliestOpen && earliestOpen <= 11 * 60) {
                    arrival = earliestOpen;
                }
            }
            // 夜游地标/演出街区作为末站且未指定早间时间时，顺延到夜游亮灯/开演时刻入场。
            if (!useExplicit && nightStart != null && arrival < nightStart) {
                arrival = nightStart;
            }
            int visit = useExplicit
                ? Math.max(30, stop.endMinute() - stop.startMinute())
                : estimateVisitMinutes(poi, context);
            int leave = arrival + visit;
            // 若是晚间酒吧且用户显式要求较晚回酒店（如 23:00），延长微醺停留时长到更贴合用户作息（最多 150 分钟）
            if (!useExplicit && isNightlifeStop && context.preferredDayEndMinute() != null) {
                int targetLeave = context.preferredDayEndMinute() - 25;
                if (targetLeave > leave && targetLeave - arrival <= 150) {
                    leave = targetLeave;
                    visit = leave - arrival;
                }
            }
            scheduledStops.add(new PlannedStop(stop.poiId(), arrival, leave));

            simulation.visitMinutes += visit;
            simulation.location = poi.location();
            simulation.currentMinute = leave + stopBuffer;

            if (context.isVerifiedClosedOnDay(day.dayIndex(), city, poi)) {
                LocalDate date = context.dateOfDay(day.dayIndex());
                String dow = date == null ? "" : HolidayCalendarService.dayOfWeekCn(date.getDayOfWeek());
                var fact = context.spotFact(city, poi.name());
                String closedNote = fact != null && fact.closedDays() != null && !fact.closedDays().isBlank()
                    ? fact.closedDays()
                    : (dow + "闭馆");
                defects.add(new PlanDefect(
                    "OPEN_TIME_CONFLICT",
                    "high",
                    day.dayIndex(),
                    poi.name(),
                    "Day " + dayNo + "（" + dow + "）安排了「" + poi.name() + "」，命中闭馆规则：" + closedNote,
                    "当天撞上该景点固定闭馆日",
                    "到场会吃闭门羹，无法入园",
                    "把该景点调换到同城非闭馆日"
                ));
            } else if (effectiveOpen != null && !effectiveOpen.isBlank() && !openAt(effectiveOpen, arrival)) {
                defects.add(new PlanDefect(
                    "OPEN_TIME_CONFLICT",
                    "high",
                    day.dayIndex(),
                    poi.name(),
                    "Day " + dayNo + " " + formatTime(arrival) + " 到达「" + poi.name()
                        + "」，开放时间 " + effectiveOpen.trim(),
                    "到达时间不在核验的开放时段内",
                    "当天该站可能闭馆或已停止入场",
                    "调整到开放时段内，或把该景点换到其他天"
                ));
            }

            if (!lunchPlaced) {
                lunchPlaced = true;
                placeMeal(context, day, dayNo, mealIds.getFirst(), true, simulation, defects, LUNCH_END);
                // 午餐后继续按当前时间推进晚餐判定。
            }
            if (!dinnerPlaced && simulation.currentMinute >= DINNER_START) {
                dinnerPlaced = true;
                placeMeal(context, day, dayNo, mealIds.get(1), false, simulation, defects, DINNER_END);
            }
        }

        if (!lunchPlaced) {
            placeMeal(context, day, dayNo, mealIds.getFirst(), true, simulation, defects, LUNCH_END);
        }
        if (!dinnerPlaced) {
            placeMeal(context, day, dayNo, mealIds.get(1), false, simulation, defects, DINNER_END);
        }

        int homeTravel = travelMinutes(context, routeTimes, simulation, city,
            simulation.location, startLocation, true);
        simulation.travelMinutes += homeTravel;
        simulation.currentMinute += homeTravel;
        int endLimit = dayEndLimit(context, day);
        if (simulation.currentMinute > endLimit) {
            defects.add(new PlanDefect(
                "DAY_OVERRUN",
                "medium",
                day.dayIndex(),
                "",
                "Day " + dayNo + " 预计 " + formatTime(simulation.currentMinute) + " 回到酒店，晚于 " + formatTime(endLimit),
                "景点、用餐与通勤累计超过一天可用时间",
                "当天行程过满，体力与用餐都会被压缩",
                "减少一个景点或把远距离站点挪到其他天"
            ));
        }

        int threshold = loadThreshold(context);
        int load = simulation.visitMinutes + simulation.travelMinutes;
        if (load > threshold) {
            defects.add(new PlanDefect(
                "WALKING_LOAD_HIGH",
                "medium",
                day.dayIndex(),
                "",
                "Day " + dayNo + " 游览与通勤约 " + load + " 分钟，超过 " + threshold + " 分钟建议",
                "当天游览时长与跨点通勤叠加过高",
                "同行人可能体力透支，后续行程容易延误",
                "减少一个景点或缩短跨点距离"
            ));
        }
        simulation.scheduledStops = List.copyOf(scheduledStops);
        return simulation;
    }

    /**
     * 站点与回酒店优先查真实路网（自驾/公交）；每天最多 5 段，餐食段仍用估算。
     */
    private static int travelMinutes(
        PlanningContext context,
        RouteTimeService routeTimes,
        DaySimulation simulation,
        String city,
        MapPoint from,
        MapPoint to,
        boolean allowReal
    ) {
        if (routeTimes != null && allowReal && simulation.realLegs < 5) {
            simulation.realLegs++;
            return routeTimes.minutes(context.drive() ? "drive" : "transit", from, to, city);
        }
        return GeoUtils.minutes(from, to, context.drive());
    }

    /** 午餐放在上午站点之后；若已过窗口则记录 MEAL_WINDOW_MISS。 */
    private static void placeMeal(
        PlanningContext context,
        PlannedDay day,
        int dayNo,
        String mealId,
        boolean lunch,
        DaySimulation simulation,
        List<PlanDefect> defects,
        int windowEnd
    ) {
        if (mealId == null || mealId.isBlank()) {
            return;
        }
        MapPoi meal = context.catalog().restaurant(mealId).orElse(null);
        int travel = meal == null ? 0 : GeoUtils.minutes(simulation.location, meal.location(), context.drive());
        simulation.travelMinutes += travel;
        int earliest = lunch ? LUNCH_START : DINNER_START;
        int mealStart = Math.max(simulation.currentMinute + travel, earliest);
        if (mealStart > windowEnd) {
            String label = lunch ? "午餐" : "晚餐";
            String window = lunch ? "11:30-13:30" : "17:30-19:30";
            defects.add(new PlanDefect(
                "MEAL_WINDOW_MISS",
                "medium",
                day.dayIndex(),
                meal == null ? label : meal.name(),
                "Day " + dayNo + " " + label + "安排到 " + formatTime(mealStart) + "，超出 " + window,
                "当天景点或通勤占用了正常用餐时段",
                "到店时可能过了饭点，同行人容易饿肚子",
                "压缩上午行程或把用餐点提前到景点之间"
            ));
        }
        // 餐厅营业时间只在高德明确返回时判定，未知不误报。
        if (meal != null && meal.openTimeAvailable()) {
            String openText = meal.openTimeWeek() != null && !meal.openTimeWeek().isBlank()
                ? meal.openTimeWeek()
                : meal.openTimeToday();
            if (!openAt(openText, mealStart)) {
                defects.add(new PlanDefect(
                    "MEAL_CLOSED",
                    "medium",
                    day.dayIndex(),
                    meal.name(),
                    "Day " + dayNo + " " + (lunch ? "午餐" : "晚餐") + "安排到 "
                        + formatTime(mealStart) + "，餐厅营业时间 " + openText.trim(),
                    "到店时间不在高德返回的营业时段内",
                    "可能遇到餐厅休息或打烊，影响用餐",
                    "换一家同片区餐厅，或提前用餐时间"
                ));
            }
        }
        simulation.currentMinute = mealStart + (lunch ? LUNCH_MINUTES : DINNER_MINUTES);
        if (meal != null && meal.location() != null && meal.location().available()) {
            simulation.location = meal.location();
        }
    }

    /** 供排程收口复用：判断餐厅或景点在指定分钟是否营业（未知一律视为可用）。 */
    public static boolean isOpenAt(String text, int minute) {
        return openAt(text, minute);
    }

    /** 解析开放时段里最早的开园时间（分钟），例如 "10:00-22:00" -> 600；无法解析返回 null。 */
    public static Integer firstOpenStartMinute(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String normalized = text.replace('：', ':').replace('–', '-').replace('－', '-');
        Matcher matcher = OPEN_RANGE.matcher(normalized);
        Integer earliest = null;
        while (matcher.find()) {
            int start = Integer.parseInt(matcher.group(1)) * 60 + Integer.parseInt(matcher.group(2));
            if (start >= 0 && start < 24 * 60 && (earliest == null || start < earliest)) {
                earliest = start;
            }
        }
        return earliest;
    }

    /** 解析开放时段里最晚的闭园时间（分钟），例如 "08:30-16:30" -> 990；无法解析返回 null。 */
    public static Integer lastCloseMinute(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String normalized = text.replace('：', ':').replace('–', '-').replace('－', '-');
        Matcher matcher = OPEN_RANGE.matcher(normalized);
        Integer latest = null;
        while (matcher.find()) {
            int start = minute(matcher.group(1), matcher.group(2));
            int end = minute(matcher.group(3), matcher.group(4));
            if (end <= start) {
                end += 24 * 60;
            }
            if (latest == null || end > latest) {
                latest = end;
            }
        }
        return latest;
    }

    /** 未知或无法解析的开放时间一律视为可用；含全天开放/24小时标记（含附带夜演时段）视为全天可用。 */
    static boolean openAt(String text, int minute) {
        if (text == null || text.isBlank()) {
            return true;
        }
        // 高德偶尔返回全角冒号/短横，统一后再解析。
        String normalized = text.replace('：', ':').replace('–', '-').replace('－', '-');
        if ((normalized.contains("全天开放") || normalized.contains("全天免费")
                || normalized.contains("24小时") || normalized.contains("00:00-24:00")
                || normalized.contains("00:00-23:59"))
            && !normalized.contains("全天关闭") && !normalized.contains("暂停开放")) {
            return true;
        }
        Matcher matcher = OPEN_RANGE.matcher(normalized);
        boolean found = false;
        while (matcher.find()) {
            found = true;
            int start = minute(matcher.group(1), matcher.group(2));
            int end = minute(matcher.group(3), matcher.group(4));
            if (end <= start) {
                end += 24 * 60;
            }
            if (minute >= start && minute < end) {
                return true;
            }
        }
        return !found;
    }

    /** 提取夜游/演艺/晚间酒吧推荐入场时间：酒吧清吧默认 20:30（晚餐后），夜游地标默认 18:00。 */
    static Integer recommendedNightStartMinute(MapPoi poi, String openText) {
        return recommendedNightStartMinute(poi, openText, "nightlife".equals(PlanningContext.classifyActivityKind(poi)));
    }

    static Integer recommendedNightStartMinute(MapPoi poi, String openText, boolean isNightlife) {
        if (isNightlife) {
            if (openText != null && !openText.isBlank()) {
                Integer openStart = firstOpenStartMinute(openText);
                if (openStart != null && openStart >= 18 * 60 && openStart <= 22 * 60) {
                    return Math.max(20 * 60, openStart);
                }
            }
            return 20 * 60 + 30;
        }
        if (openText != null && !openText.isBlank()) {
            String normalized = openText.replace('：', ':').replace('–', '-').replace('－', '-');
            Matcher matcher = NIGHT_EVENT_START.matcher(normalized);
            if (matcher.find()) {
                int hour = Integer.parseInt(matcher.group(1));
                int minute = Integer.parseInt(matcher.group(2));
                if (hour >= 16 && hour <= 22 && minute >= 0 && minute < 60) {
                    return hour * 60 + minute;
                }
            }
        }
        if (poi != null && poi.name() != null && TripRouteEnricherService.isNightSpot(poi.name())) {
            return 18 * 60;
        }
        return null;
    }

    private static int minute(String hour, String minute) {
        return Integer.parseInt(hour) * 60 + Integer.parseInt(minute);
    }

    public static int estimateVisitMinutes(MapPoi poi) {
        return estimateVisitMinutes(poi, null);
    }

    /** 精细游览时长估算：按景点量级与业态差异化估算（主题乐园 240、酒吧清吧 105、咖啡茶馆 60、SPA温泉 120 等）。 */
    public static int estimateVisitMinutes(MapPoi poi, PlanningContext context) {
        if (poi == null) {
            return 90;
        }
        String kind = PlanningContext.classifyActivityKind(poi);
        if ("nightlife".equals(kind)) {
            return 105;
        }
        if ("cafe".equals(kind)) {
            return 60;
        }
        if ("shopping".equals(kind)) {
            return 120;
        }
        if ("experience".equals(kind)) {
            return 120;
        }
        String name = poi.name() == null ? "" : poi.name();
        String type = poi.type() == null ? "" : poi.type();
        if (THEME_PARK_KEYWORDS.stream().anyMatch(name::contains)) {
            return 240;
        }
        if (SUPER_SCENIC_KEYWORDS.stream().anyMatch(name::contains)) {
            return 150;
        }
        if (type.contains("博物馆") || name.contains("博物馆") || name.contains("博物院")
            || name.contains("美术馆") || name.contains("纪念馆") || name.contains("科技馆")) {
            return 120;
        }
        if (LIGHT_LANDMARK_KEYWORDS.stream().anyMatch(name::contains)) {
            return 60;
        }
        if (type.contains("公园") || name.contains("公园")) {
            return 90;
        }
        if (MEDIUM_SCENIC_KEYWORDS.stream().anyMatch(name::contains) || type.contains("步行街")) {
            return 90;
        }
        if (type.contains("风景名胜")) {
            return 120;
        }
        return 90;
    }

    /**
     * 动态晚间门禁：
     * 1. 若用户显式声明了回酒店/睡觉时间（如 23:00），优先遵从用户作息（带 15 分钟通勤缓冲）；
     * 2. 若末站是酒吧/清吧等 nightlife 业态或用户声明了夜生活诉求，默认放宽至 23:30；
     * 3. 否则延续传统日间/夜游门禁（20:00 / 21:30）。
     */
    static int dayEndLimit(PlanningContext context, PlannedDay day) {
        Integer userEnd = context == null ? null : context.preferredDayEndMinute();
        boolean hasNightlife = day != null && context != null && day.safeStops().stream()
            .map(s -> context.catalog().attraction(s.poiId()).orElse(null))
            .anyMatch(poi -> "nightlife".equals(PlanningContext.classifyActivityKind(poi)));
        if (userEnd != null) {
            int limit = userEnd + 15;
            return hasNightlife ? Math.max(limit, 23 * 60 + 15) : limit;
        }
        if (hasNightlife || (context != null && context.requirements() != null
            && context.requirements().safeConstraints().hasLateNightIntent())) {
            return 23 * 60 + 30;
        }
        if (context == null || context.requirements() == null
            || context.requirements().safeCompanions().hasElderly()
            || context.requirements().safeCompanions().hasChild()
            || "relaxed".equals(context.requirements().safePace())
            || day == null || day.safeStops().isEmpty()) {
            return DAY_END_LIMIT;
        }
        MapPoi lastPoi = context.catalog().attraction(day.safeStops().getLast().poiId()).orElse(null);
        if ("shopping".equals(PlanningContext.classifyActivityKind(lastPoi))) {
            return 22 * 60;
        }
        return isNightFriendly(lastPoi) ? NIGHT_DAY_END_LIMIT : DAY_END_LIMIT;
    }

    static boolean isNightFriendly(MapPoi poi) {
        if (poi == null) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name())
            + " " + (poi.type() == null ? "" : poi.type())
            + " " + (poi.tag() == null ? "" : poi.tag());
        return NIGHT_FRIENDLY_KEYWORDS.stream().anyMatch(text::contains);
    }

    private static int loadThreshold(PlanningContext context) {
        if (context.requirements().safeCompanions().hasElderly()
            || context.requirements().safeCompanions().hasChild()
            || "relaxed".equals(context.requirements().safePace())) {
            return 300;
        }
        if ("intense".equals(context.requirements().safePace())) {
            return 600;
        }
        return 510;
    }

    private static String formatTime(int value) {
        int safe = Math.max(0, value) % (24 * 60);
        return String.format("%02d:%02d", safe / 60, safe % 60);
    }

    private static final class DaySimulation {
        private int currentMinute;
        private MapPoint location;
        private int visitMinutes;
        private int travelMinutes;
        private int realLegs;
        private List<PlannedStop> scheduledStops = List.of();

        private DaySimulation(int startMinute, MapPoint startLocation) {
            this.currentMinute = startMinute;
            this.location = startLocation;
        }
    }
}
