package com.zkry.trip.dto;

import java.util.List;

public record TripPlan(
    String city,
    List<String> cities,
    String start_date,
    String end_date,
    List<DayPlan> days,
    List<WeatherInfo> weather_info,
    String overall_suggestions,
    Budget budget,
    String transport_mode,
    String title,
    List<TripPlanSource> sources,
    List<IntercityTransport> intercity_transports,
    String user_notes,
    List<RequirementHighlight> requirement_highlights
) {

    /** 兼容旧 9 参数构造：没有标题、来源与跨城交通。 */
    public TripPlan(
        String city,
        List<String> cities,
        String start_date,
        String end_date,
        List<DayPlan> days,
        List<WeatherInfo> weather_info,
        String overall_suggestions,
        Budget budget,
        String transport_mode
    ) {
        this(city, cities, start_date, end_date, days, weather_info, overall_suggestions, budget,
            transport_mode, "", List.of(), List.of(), "", List.of());
    }

    /** 兼容旧 11 参数构造：没有跨城交通与补充要求高亮。 */
    public TripPlan(
        String city,
        List<String> cities,
        String start_date,
        String end_date,
        List<DayPlan> days,
        List<WeatherInfo> weather_info,
        String overall_suggestions,
        Budget budget,
        String transport_mode,
        String title,
        List<TripPlanSource> sources
    ) {
        this(city, cities, start_date, end_date, days, weather_info, overall_suggestions, budget,
            transport_mode, title, sources, List.of(), "", List.of());
    }

    /** 兼容旧 12 参数构造：没有补充要求高亮。 */
    public TripPlan(
        String city,
        List<String> cities,
        String start_date,
        String end_date,
        List<DayPlan> days,
        List<WeatherInfo> weather_info,
        String overall_suggestions,
        Budget budget,
        String transport_mode,
        String title,
        List<TripPlanSource> sources,
        List<IntercityTransport> intercity_transports
    ) {
        this(city, cities, start_date, end_date, days, weather_info, overall_suggestions, budget,
            transport_mode, title, sources, intercity_transports, "", List.of());
    }

    /** 规范出行模式：drive（自驾/打车）或 transit（公共交通）。 */
    public String safeTransportMode() {
        String transportation = days == null || days.isEmpty() ? null : days.getFirst().transportation();
        return TripTransportMode.normalize(transport_mode, transportation);
    }

    public String safeTitle() {
        return title == null ? "" : title.trim();
    }

    public List<TripPlanSource> safeSources() {
        return sources == null ? List.of() : sources;
    }

    public List<IntercityTransport> safeIntercityTransports() {
        return intercity_transports == null ? List.of() : intercity_transports;
    }

    public String safeUserNotes() {
        return user_notes == null ? "" : user_notes;
    }

    public List<RequirementHighlight> safeRequirementHighlights() {
        return requirement_highlights == null ? List.of() : requirement_highlights;
    }
}
