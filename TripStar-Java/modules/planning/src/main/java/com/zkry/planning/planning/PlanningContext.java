package com.zkry.planning.planning;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.support.PlanningSignalSupport;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.service.LiveTravelFactService;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规划输入上下文：需求 + 高德上下文 + 候选目录 + 逐日城市 + 前置实时信号（跨城交通、实时门票/闭馆事实、法定节假日）。
 */
public record PlanningContext(
    TripRequirements requirements,
    MapPlanningContext mapContext,
    CandidateCatalog catalog,
    List<String> dayCities,
    boolean drive,
    Map<String, IntercityTransport> intercityTransports,
    Map<String, Map<String, LiveTravelFactService.SpotFact>> spotFacts,
    Map<Integer, HolidayCalendarService.HolidayInfo> dayHolidays
) {

    /** 兼容旧 5 参构造器（单测与不传实时信号场景）。 */
    public PlanningContext(
        TripRequirements requirements,
        MapPlanningContext mapContext,
        CandidateCatalog catalog,
        List<String> dayCities,
        boolean drive
    ) {
        this(requirements, mapContext, catalog, dayCities, drive, Map.of(), Map.of(), Map.of());
    }

    public PlanningContext {
        intercityTransports = intercityTransports == null ? Map.of() : Map.copyOf(intercityTransports);
        spotFacts = spotFacts == null ? Map.of() : copyNested(spotFacts);
        dayHolidays = dayHolidays == null ? Map.of() : Map.copyOf(dayHolidays);
    }

    public static PlanningContext of(
        TripRequirements requirements,
        MapPlanningContext mapContext,
        CandidateCatalog catalog
    ) {
        return of(requirements, mapContext, catalog, Map.of(), Map.of(), Map.of());
    }

    public static PlanningContext of(
        TripRequirements requirements,
        MapPlanningContext mapContext,
        CandidateCatalog catalog,
        Map<String, IntercityTransport> intercityTransports,
        Map<String, Map<String, LiveTravelFactService.SpotFact>> spotFacts,
        Map<Integer, HolidayCalendarService.HolidayInfo> dayHolidays
    ) {
        List<String> dayCities = new ArrayList<>();
        for (CityStay stay : requirements.safeCities()) {
            if (stay == null || stay.city() == null || stay.days() == null) {
                continue;
            }
            for (int i = 0; i < stay.safeDays(); i++) {
                dayCities.add(stay.city());
            }
        }
        return new PlanningContext(
            requirements,
            mapContext,
            catalog,
            List.copyOf(dayCities),
            requirements.usesCar(),
            intercityTransports,
            spotFacts,
            dayHolidays
        );
    }

    /** 合并新核验的景点事实，返回更新后的不可变上下文。 */
    public PlanningContext withMergedSpotFacts(Map<String, Map<String, LiveTravelFactService.SpotFact>> extra) {
        if (extra == null || extra.isEmpty()) {
            return this;
        }
        Map<String, Map<String, LiveTravelFactService.SpotFact>> merged = new LinkedHashMap<>();
        spotFacts.forEach((city, map) -> merged.put(city, new LinkedHashMap<>(map)));
        extra.forEach((city, map) -> {
            if (city != null && map != null && !map.isEmpty()) {
                merged.computeIfAbsent(city, k -> new LinkedHashMap<>()).putAll(map);
            }
        });
        return new PlanningContext(
            requirements, mapContext, catalog, dayCities, drive,
            intercityTransports, merged, dayHolidays
        );
    }

    public int totalDays() {
        return dayCities.size();
    }

    public LocalDate dateOfDay(int dayIndex) {
        if (requirements == null || dayIndex < 0) {
            return null;
        }
        try {
            return LocalDate.parse(requirements.safeStartDate()).plusDays(dayIndex);
        } catch (Exception ex) {
            return null;
        }
    }

    public boolean isTransferDay(int dayIndex) {
        if (dayIndex <= 0 || dayIndex >= dayCities.size()) {
            return false;
        }
        String prev = dayCities.get(dayIndex - 1);
        String curr = dayCities.get(dayIndex);
        return prev != null && curr != null && !prev.isBlank() && !curr.isBlank() && !prev.equals(curr);
    }

    public IntercityTransport transferLeg(String fromCity, String toCity) {
        if (fromCity == null || toCity == null || intercityTransports.isEmpty()) {
            return null;
        }
        return intercityTransports.get(fromCity.trim() + "->" + toCity.trim());
    }

    public IntercityTransport transferLegForDay(int dayIndex) {
        if (!isTransferDay(dayIndex)) {
            return null;
        }
        return transferLeg(dayCities.get(dayIndex - 1), dayCities.get(dayIndex));
    }

    /**
     * 当天游览起步分钟数：普通日默认 09:00（若用户指定起床/出发时间则严格遵从）；
     * 跨城转场日取「真实高铁/航班抵达+缓冲」与「用户偏好出发时间」的较晚值。
     */
    public int transferStartMinute(int dayIndex) {
        Integer userStart = requirements == null ? null : requirements.safeConstraints().preferredDayStartMinute();
        int baseStart = userStart != null ? userStart : 9 * 60;
        if (!isTransferDay(dayIndex)) {
            return baseStart;
        }
        IntercityTransport leg = transferLegForDay(dayIndex);
        int transferStart;
        if (leg != null && leg.duration_minutes() != null && leg.duration_minutes() > 0) {
            int estimated = 8 * 60 + 30 + leg.duration_minutes() + 60;
            int rounded = ((estimated + 7) / 15) * 15;
            transferStart = Math.max(10 * 60, Math.min(15 * 60 + 30, rounded));
        } else {
            transferStart = 11 * 60;
        }
        return Math.max(baseStart, transferStart);
    }

    /** 用户期望的最晚回酒店分钟数（支持次日凌晨，如 00:30 -> 1470）；未指定返回 null。 */
    public Integer preferredDayEndMinute() {
        return requirements == null ? null : requirements.safeConstraints().preferredDayEndMinute();
    }

    /** 判断 POI 归属的活动业态分类：nightlife | cafe | experience | shopping | sightseeing。 */
    public static String classifyActivityKind(MapPoi poi) {
        if (poi == null) {
            return "sightseeing";
        }
        String text = ((poi.name() == null ? "" : poi.name()) + " "
            + (poi.type() == null ? "" : poi.type()) + " "
            + (poi.tag() == null ? "" : poi.tag())).toLowerCase();
        if (containsAny(text, "酒吧", "清吧", "小酒馆", "酒馆", "livehouse", "精酿", "鸡尾酒", "威士忌", "爵士吧", "夜店", "酒廊")) {
            return "nightlife";
        }
        if (containsAny(text, "咖啡", "茶馆", "茶室", "下午茶", "围炉煮茶", "甜品", "烘焙")) {
            return "cafe";
        }
        if (containsAny(text, "spa", "按摩", "足疗", "温泉", "泡汤", "汤泉", "洗浴", "汗蒸", "汉服", "旅拍", "写真",
            "手作", "陶艺", "密室", "剧本杀", "相声", "脱口秀", "话剧", "音乐会", "剧场", "采耳")) {
            return "experience";
        }
        if (containsAny(text, "夜市", "大排档", "宵夜", "夜宵")) {
            return "food_special";
        }
        if (containsAny(text, "购物中心", "购物服务", "百货", "奥特莱斯", "奥莱", "买手店", "创意市集", "免税店", "商场",
            "kk one", "kkone", "kk mall", "kkmall", "卓悦汇", "卓悦中心", "壹方城", "壹方天地",
            "万象城", "万象天地", "万象汇", "海岸城", "coco park", "cocopark", "益田假日",
            "大悦城", "太古汇", "合生汇", "skp", "ifs", "国金中心", "银泰", "in77",
            "来福士", "龙湖天街", "万达广场", "吾悦广场", "正佳广场", "k11", "恒隆广场", "荟聚")) {
            return "shopping";
        }
        return "sightseeing";
    }

    /** 面向前端展示的业态时段徽章文案。 */
    public static String slotLabelFor(MapPoi poi, String activityKind) {
        String kind = activityKind == null || activityKind.isBlank() ? classifyActivityKind(poi) : activityKind;
        return switch (kind) {
            case "nightlife" -> "晚间微醺";
            case "cafe" -> "午后茶歇";
            case "experience" -> "特色体验";
            case "food_special" -> "特色寻味";
            case "shopping" -> "逛街购物";
            default -> "";
        };
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    /** 结合基础节奏、跨城耗时与法定假期，计算指定天次的合理景点数上限。 */
    public int maxStopsForDay(int dayIndex) {
        int cap = requirements == null ? 3 : requirements.maxStopsPerDay();
        if (isTransferDay(dayIndex)) {
            IntercityTransport leg = transferLegForDay(dayIndex);
            if (leg != null && leg.duration_minutes() != null && leg.duration_minutes() >= 240) {
                cap = 1;
            } else if (leg != null && leg.duration_minutes() != null && leg.duration_minutes() >= 150) {
                cap = Math.min(cap, 2);
            } else {
                cap = Math.max(1, Math.min(cap - 1, 2));
            }
        }
        if (isStatutoryHoliday(dayIndex)) {
            boolean sensitive = requirements != null
                && (requirements.safeCompanions().hasElderly() || requirements.safeCompanions().hasChild());
            cap = Math.min(cap, sensitive ? 2 : 3);
        }
        return Math.max(1, cap);
    }

    public HolidayCalendarService.HolidayInfo holidayOfDay(int dayIndex) {
        return dayHolidays.get(dayIndex);
    }

    public boolean isStatutoryHoliday(int dayIndex) {
        HolidayCalendarService.HolidayInfo info = dayHolidays.get(dayIndex);
        return info != null && info.statutoryHoliday();
    }

    public MapWeatherForecast weatherOfDay(int dayIndex) {
        if (mapContext == null || dayIndex < 0 || dayIndex >= dayCities.size()) {
            return null;
        }
        LocalDate date = dateOfDay(dayIndex);
        if (date == null) {
            return null;
        }
        String city = dayCities.get(dayIndex);
        String iso = date.toString();
        for (MapCityContext cityCtx : mapContext.safeCities()) {
            if (cityCtx.city() != null && cityCtx.city().equals(city)) {
                for (MapWeatherForecast w : cityCtx.safeWeatherForecasts()) {
                    if (w != null && iso.equals(w.date())) {
                        return w;
                    }
                }
            }
        }
        return null;
    }

    public boolean isRainyDay(int dayIndex) {
        return PlanningSignalSupport.isRainyForecast(weatherOfDay(dayIndex));
    }

    public boolean isHeavyRainDay(int dayIndex) {
        return PlanningSignalSupport.isHeavyRainForecast(weatherOfDay(dayIndex));
    }

    public LiveTravelFactService.SpotFact spotFact(String city, String spotName) {
        if (city == null || spotName == null || spotFacts.isEmpty()) {
            return null;
        }
        Map<String, LiveTravelFactService.SpotFact> cityMap = spotFacts.get(city);
        if (cityMap == null || cityMap.isEmpty()) {
            return null;
        }
        LiveTravelFactService.SpotFact exact = cityMap.get(spotName.trim());
        if (exact != null) {
            return exact;
        }
        return cityMap.get(spotName);
    }

    /**
     * 综合高德开放时间与实时核验的季节性开放时间：
     * 两者皆可解析时，若实时核验给出了更早的季节性闭园时间（如冬季 16:30 闭园），优先采用更保守的实况时间。
     */
    public String effectiveOpenHours(String city, MapPoi poi) {
        if (poi == null) {
            return "";
        }
        String amapHours = poi.openTimeWeek() != null && !poi.openTimeWeek().isBlank()
            ? poi.openTimeWeek()
            : (poi.openTimeToday() == null ? "" : poi.openTimeToday());
        LiveTravelFactService.SpotFact fact = spotFact(city, poi.name());
        String factHours = fact != null && fact.openHours() != null ? fact.openHours().trim() : "";
        if (factHours.isBlank()) {
            return amapHours;
        }
        if (amapHours.isBlank()) {
            return factHours;
        }
        Integer amapClose = TimelineJudge.lastCloseMinute(amapHours);
        Integer factClose = TimelineJudge.lastCloseMinute(factHours);
        if (factClose != null && (amapClose == null || factClose < amapClose)) {
            return factHours;
        }
        return amapHours;
    }

    /**
     * 强证据闭馆判定（供 TimelineJudge 硬校验使用）：
     * 仅在实时核验 closedDays 或开放时间文案明确写出当天星期闭馆时返回 true，避免无数据时的启发式误伤。
     */
    public boolean isVerifiedClosedOnDay(int dayIndex, String city, MapPoi poi) {
        if (poi == null) {
            return false;
        }
        LocalDate date = dateOfDay(dayIndex);
        if (date == null) {
            return false;
        }
        LiveTravelFactService.SpotFact fact = spotFact(city, poi.name());
        String closedDays = fact != null && fact.closedDays() != null ? fact.closedDays() : "";
        if (isStatutoryHoliday(dayIndex) && !closedDays.contains("节假日闭馆")) {
            return false;
        }
        if (HolidayCalendarService.matchesClosedDays(date.getDayOfWeek(), closedDays)) {
            return true;
        }
        String hours = effectiveOpenHours(city, poi);
        if (HolidayCalendarService.matchesClosedDays(date.getDayOfWeek(), hours)) {
            return true;
        }
        return date.getDayOfWeek() == DayOfWeek.MONDAY
            && hours != null
            && (hours.contains("周二至周日") || hours.contains("周二到周日") || hours.contains("周二-周日"));
    }

    /**
     * 综合闭馆判定（供骨架排程与跨天互换使用）：
     * 包含强证据闭馆（周一~周日）及博物馆周一闭馆启发式规则，法定假期自动豁免。
     */
    public boolean isClosedOnDay(int dayIndex, String city, MapPoi poi) {
        if (isVerifiedClosedOnDay(dayIndex, city, poi)) {
            return true;
        }
        if (poi == null) {
            return false;
        }
        LocalDate date = dateOfDay(dayIndex);
        if (date == null || isStatutoryHoliday(dayIndex)) {
            return false;
        }
        return date.getDayOfWeek() == DayOfWeek.MONDAY
            && HolidayCalendarService.isLikelyMondayClosed(poi.name(), effectiveOpenHours(city, poi));
    }

    private static Map<String, Map<String, LiveTravelFactService.SpotFact>> copyNested(
        Map<String, Map<String, LiveTravelFactService.SpotFact>> raw
    ) {
        Map<String, Map<String, LiveTravelFactService.SpotFact>> out = new LinkedHashMap<>();
        raw.forEach((city, map) -> {
            if (city != null && map != null) {
                out.put(city, Map.copyOf(map));
            }
        });
        return Map.copyOf(out);
    }
}
