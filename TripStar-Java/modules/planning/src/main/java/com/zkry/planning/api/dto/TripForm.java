package com.zkry.planning.api.dto;

import com.zkry.trip.dto.CityStay;
import java.util.List;

/** 表单入口的请求体：字段与旧首页表单一致，便于前端直接复用，同时支持可选必去/避开列表。 */
public record TripForm(
    List<CityStay> cities,
    String start_date,
    Integer budget,
    String transportation,
    String accommodation,
    List<String> preferences,
    String free_text_input,
    List<String> must_see,
    List<String> avoid
) {
    public TripForm(
        List<CityStay> cities,
        String start_date,
        Integer budget,
        String transportation,
        String accommodation,
        List<String> preferences,
        String free_text_input
    ) {
        this(cities, start_date, budget, transportation, accommodation, preferences, free_text_input, List.of(), List.of());
    }

    public List<CityStay> safeCities() {
        return cities == null ? List.of() : cities;
    }

    public List<String> safePreferences() {
        return preferences == null ? List.of() : preferences;
    }

    public List<String> safeMustSee() {
        return must_see == null ? List.of() : must_see;
    }

    public List<String> safeAvoid() {
        return avoid == null ? List.of() : avoid;
    }
}
