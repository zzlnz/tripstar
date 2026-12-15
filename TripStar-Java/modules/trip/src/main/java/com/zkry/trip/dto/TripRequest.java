package com.zkry.trip.dto;

import java.util.List;

public record TripRequest(
    String city,
    List<CityStay> cities,
    String start_date,
    String end_date,
    Integer travel_days,
    Integer budget,
    Boolean use_ai,
    String transportation,
    String accommodation,
    List<String> preferences,
    String free_text_input,
    String language,
    String transport_mode,
    UserConstraints constraints
) {
    /** 兼容旧 13 参数构造：未编译结构化约束时自动使用空约束。 */
    public TripRequest(
        String city,
        List<CityStay> cities,
        String start_date,
        String end_date,
        Integer travel_days,
        Integer budget,
        Boolean use_ai,
        String transportation,
        String accommodation,
        List<String> preferences,
        String free_text_input,
        String language,
        String transport_mode
    ) {
        this(city, cities, start_date, end_date, travel_days, budget, use_ai, transportation,
            accommodation, preferences, free_text_input, language, transport_mode, UserConstraints.empty());
    }

    public UserConstraints safeConstraints() {
        return constraints == null ? UserConstraints.empty() : constraints;
    }
    public boolean useAiEnabled() {
        return use_ai == null || Boolean.TRUE.equals(use_ai);
    }
    public Integer safeBudget() {
        return budget != null && budget > 0 ? budget : null;
    }

    public String budgetLabel() {
        return safeBudget() == null ? "未指定" : "¥" + safeBudget();
    }
    public List<CityStay> normalizedCities() {
        if (cities != null && !cities.isEmpty()) {
            return cities;
        }
        if (isBlank(city)) {
            return List.of();
        }
        return List.of(new CityStay(city, safeTravelDays()));
    }

    public int safeTravelDays() {
        if (travel_days != null && travel_days > 0) {
            return travel_days;
        }
        if (cities == null || cities.isEmpty()) {
            return 1;
        }
        return cities.stream().mapToInt(CityStay::safeDays).sum();
    }

    public String primaryCity() {
        List<CityStay> normalized = normalizedCities();
        return normalized.isEmpty() ? "" : normalized.getFirst().city();
    }

    public List<String> safePreferences() {
        return preferences == null ? List.of() : preferences;
    }

    public String safeLanguage() {
        return isBlank(language) ? "zh" : language;
    }

    public String safeTransportation() {
        return isBlank(transportation) ? "公共交通" : transportation;
    }

    /** 规范出行模式：drive（自驾/打车）或 transit（公共交通）。 */
    public String safeTransportMode() {
        return TripTransportMode.normalize(transport_mode, transportation);
    }

    public String safeAccommodation() {
        return isBlank(accommodation) ? "舒适型酒店" : accommodation;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
