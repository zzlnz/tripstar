package com.zkry.trip.service;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.IntercityTransport;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripRequest;
import com.zkry.trip.dto.WeatherInfo;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 确定性行程校验器与事实数据构建器（替代耗时且不稳定的 ReviewAgent）。
 *
 * <p>核心职责：
 * 1. 天气日期硬校验：仅写入与行程日期精确匹配的高德天气预报，超出预报窗口的日期明确标注“预报未覆盖”，彻底杜绝天气编造；
 * 2. 预算精确计算：由 Java 汇总景点门票、酒店、餐饮、市内交通和跨城交通，避免模型算错账；
 * 3. 结构完整性校验：毫秒级校验天数、日期、景点与预算一致性。
 */
@Service
public class TripPlanValidator {

    public static final String WEATHER_UNCOVERED = "预报未覆盖";

    public LocalDate resolveStartDate(TripRequest request) {
        if (request != null && request.start_date() != null && !request.start_date().isBlank()) {
            try {
                return LocalDate.parse(request.start_date().trim());
            } catch (DateTimeParseException ignored) {
                // fallback to tomorrow
            }
        }
        return LocalDate.now().plusDays(1);
    }

    /**
     * 生成与行程每一天精确对应的城市顺序列表。
     */
    public List<String> buildDayCitySchedule(TripRequest request) {
        int totalDays = Math.max(1, request.safeTravelDays());
        List<String> schedule = new ArrayList<>(totalDays);
        List<CityStay> cities = request.normalizedCities();
        for (CityStay stay : cities) {
            int stayDays = Math.max(1, stay.safeDays());
            for (int i = 0; i < stayDays && schedule.size() < totalDays; i++) {
                schedule.add(stay.city());
            }
        }
        String fallbackCity = request.primaryCity();
        while (schedule.size() < totalDays) {
            schedule.add(fallbackCity);
        }
        return List.copyOf(schedule);
    }

    /**
     * 按行程日期严格匹配高德天气预报；未命中预报窗口的日期明确标注“预报未覆盖”。
     */
    public List<WeatherInfo> buildExactWeatherInfos(TripRequest request, MapPlanningContext mapContext) {
        LocalDate startDate = resolveStartDate(request);
        List<String> dayCities = buildDayCitySchedule(request);

        Map<String, Map<String, MapWeatherForecast>> forecastByCityAndDate = new LinkedHashMap<>();
        if (mapContext != null) {
            for (MapCityContext cityContext : mapContext.safeCities()) {
                Map<String, MapWeatherForecast> byDate = new LinkedHashMap<>();
                for (MapWeatherForecast forecast : cityContext.safeWeatherForecasts()) {
                    if (forecast != null && forecast.date() != null && !forecast.date().isBlank()) {
                        byDate.put(forecast.date().trim(), forecast);
                    }
                }
                forecastByCityAndDate.put(cityContext.city(), byDate);
            }
        }

        List<WeatherInfo> result = new ArrayList<>(dayCities.size());
        for (int i = 0; i < dayCities.size(); i++) {
            String date = startDate.plusDays(i).toString();
            String city = dayCities.get(i);
            MapWeatherForecast matched = forecastByCityAndDate
                .getOrDefault(city, Map.of())
                .get(date);
            if (matched != null) {
                result.add(new WeatherInfo(
                    date,
                    city,
                    safeText(matched.dayWeather(), "未知"),
                    safeText(matched.nightWeather(), "未知"),
                    matched.dayTemp(),
                    matched.nightTemp(),
                    safeText(matched.windDirection(), ""),
                    safeText(matched.windPower(), ""),
                    matched.safeSource(),
                    matched.precipProb(),
                    matched.safeAdvisory()
                ));
            } else {
                result.add(new WeatherInfo(
                    date,
                    city,
                    WEATHER_UNCOVERED,
                    WEATHER_UNCOVERED,
                    null,
                    null,
                    "",
                    "",
                    "uncovered",
                    null,
                    ""
                ));
            }
        }
        return List.copyOf(result);
    }

    /**
     * 由 Java 精确汇总行程预算，杜绝 LLM 算数错误。
     */
    public Budget calculateBudget(List<DayPlan> days, String defaultTransportation) {
        return calculateBudget(days, defaultTransportation, List.of());
    }

    /**
     * 由 Java 精确汇总行程预算（支持优先采用跨城大交通真实参考价），杜绝 LLM 算数错误。
     */
    public Budget calculateBudget(
        List<DayPlan> days,
        String defaultTransportation,
        List<IntercityTransport> intercityTransports
    ) {
        if (days == null || days.isEmpty()) {
            return new Budget(0, 0, 0, 0, 0, 0);
        }
        int totalAttractions = 0;
        int unverifiedTicketCount = 0;
        int totalHotels = 0;
        int totalMeals = 0;
        int totalTransport = 0;
        int totalInterCity = 0;
        boolean hasRealInterCity = intercityTransports != null && !intercityTransports.isEmpty();
        if (hasRealInterCity) {
            for (IntercityTransport leg : intercityTransports) {
                if (leg != null && leg.estimated_cost() != null && leg.estimated_cost() > 0) {
                    totalInterCity += leg.estimated_cost();
                }
            }
        }

        for (DayPlan day : days) {
            if (day.attractions() != null) {
                for (Attraction attraction : day.attractions()) {
                    if (attraction == null) {
                        continue;
                    }
                    if (attraction.ticket_price() == null || "unknown".equals(attraction.price_type())) {
                        unverifiedTicketCount++;
                    } else if (attraction.ticket_price() > 0) {
                        totalAttractions += attraction.ticket_price();
                    }
                }
            }
            if (day.hotel() != null && day.hotel().estimated_cost() != null && day.hotel().estimated_cost() > 0) {
                totalHotels += day.hotel().estimated_cost();
            }
            if (day.meals() != null) {
                for (Meal meal : day.meals()) {
                    if (meal != null && meal.estimated_cost() != null && meal.estimated_cost() > 0) {
                        totalMeals += meal.estimated_cost();
                    }
                }
            }
            String mode = day.transportation() == null || day.transportation().isBlank()
                ? defaultTransportation
                : day.transportation();
            totalTransport += estimateDailyLocalTransport(mode);
            if (!hasRealInterCity && Boolean.TRUE.equals(day.is_transfer_day())) {
                totalInterCity += estimateInterCityCost(days, day);
            }
        }

        int total = totalAttractions + totalHotels + totalMeals + totalTransport + totalInterCity;
        return new Budget(totalAttractions, totalHotels, totalMeals, totalTransport, totalInterCity, total, unverifiedTicketCount);
    }

    private int estimateInterCityCost(List<DayPlan> days, DayPlan transferDay) {
        int idx = days.indexOf(transferDay);
        if (idx <= 0) {
            return 180;
        }
        DayPlan prev = days.get(idx - 1);
        com.zkry.trip.dto.Location fromLoc = firstAvailableLocation(prev);
        com.zkry.trip.dto.Location toLoc = firstAvailableLocation(transferDay);
        if (fromLoc != null && toLoc != null) {
            double km = haversineKm(fromLoc, toLoc);
            if (km < 160) return 90;
            if (km < 450) return 200;
            if (km < 950) return 420;
            return 720;
        }
        return 200;
    }

    private com.zkry.trip.dto.Location firstAvailableLocation(DayPlan day) {
        if (day.hotel() != null && day.hotel().location() != null && day.hotel().location().longitude() != null) {
            return day.hotel().location();
        }
        if (day.attractions() != null) {
            for (Attraction a : day.attractions()) {
                if (a != null && a.location() != null && a.location().longitude() != null) {
                    return a.location();
                }
            }
        }
        return null;
    }

    private double haversineKm(com.zkry.trip.dto.Location a, com.zkry.trip.dto.Location b) {
        double r = 6371.0;
        double dLat = Math.toRadians(b.latitude() - a.latitude());
        double dLon = Math.toRadians(b.longitude() - a.longitude());
        double sinLat = Math.sin(dLat / 2);
        double sinLon = Math.sin(dLon / 2);
        double h = sinLat * sinLat
            + Math.cos(Math.toRadians(a.latitude())) * Math.cos(Math.toRadians(b.latitude())) * sinLon * sinLon;
        return 2 * r * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    public int estimateDailyLocalTransport(String transportation) {
        if (transportation == null) {
            return 45;
        }
        if (transportation.contains("自驾") || transportation.contains("包车")) {
            return 160;
        }
        if (transportation.contains("打车") || transportation.contains("网约车") || transportation.contains("出租")) {
            return 110;
        }
        if (transportation.contains("步行") || transportation.contains("骑行")) {
            return 20;
        }
        return 45;
    }

    /**
     * 毫秒级确定性结构校验。
     */
    public ValidationResult validate(TripRequest request, TripPlan plan) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (plan == null) {
            return new ValidationResult(false, List.of("行程对象为空"), List.of());
        }
        int expectedDays = Math.max(1, request.safeTravelDays());
        List<DayPlan> days = plan.days() == null ? List.of() : plan.days();
        if (days.size() != expectedDays) {
            errors.add("行程天数不匹配：期望 " + expectedDays + " 天，实际 " + days.size() + " 天");
        }
        for (int i = 0; i < days.size(); i++) {
            DayPlan day = days.get(i);
            if (day.date() == null || day.date().isBlank()) {
                errors.add("第 " + (i + 1) + " 天缺少日期");
            }
            if (day.attractions() == null || day.attractions().isEmpty()) {
                warnings.add("第 " + (i + 1) + " 天没有安排景点");
            }
        }
        if (plan.budget() == null) {
            errors.add("缺少预算汇总");
        } else if (request.safeBudget() != null && plan.budget().total() != null && plan.budget().total() > request.safeBudget() * 1.15) {
            warnings.add("估算总费用 ¥" + plan.budget().total() + " 超出目标预算 ¥" + request.safeBudget());
        }
        return new ValidationResult(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings));
    }

    private String safeText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    public record ValidationResult(boolean valid, List<String> errors, List<String> warnings) {
    }
}
