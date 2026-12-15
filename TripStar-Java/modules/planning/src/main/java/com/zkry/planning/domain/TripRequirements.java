package com.zkry.planning.domain;

import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.UserConstraints;
import java.time.LocalDate;
import java.util.List;

/**
 * 结构化需求快照：对话提取 + Java 归一化后的唯一事实来源。
 *
 * <p>下游规划、校验、审核都只读这个模型，避免各处再解析自然语言。
 *
 * <p>budget 始终是整趟总预算；budget_scope 记录用户口述口径（per_person 时已在合并阶段
 * 按同行人数折算成总额），仅用于展示与追溯。
 */
public record TripRequirements(
    List<CityStay> cities,
    String start_date,
    Integer budget,
    String budget_scope,
    String transportation,
    String accommodation,
    Companions companions,
    String pace,
    List<String> preferences,
    List<String> must_see,
    List<String> avoid,
    String notes,
    double confidence,
    UserConstraints constraints
) {

    /** 兼容旧 13 参数构造：未编译结构化约束时使用空约束。 */
    public TripRequirements(
        List<CityStay> cities,
        String start_date,
        Integer budget,
        String budget_scope,
        String transportation,
        String accommodation,
        Companions companions,
        String pace,
        List<String> preferences,
        List<String> must_see,
        List<String> avoid,
        String notes,
        double confidence
    ) {
        this(cities, start_date, budget, budget_scope, transportation, accommodation, companions,
            pace, preferences, must_see, avoid, notes, confidence, UserConstraints.empty());
    }

    public UserConstraints safeConstraints() {
        return constraints == null ? UserConstraints.empty() : constraints;
    }

    public TripRequirements withConstraints(UserConstraints nextConstraints) {
        UserConstraints safe = nextConstraints == null ? UserConstraints.empty() : nextConstraints;
        String nextPace = safe.safePaceOverride().isBlank() ? safePace() : safe.safePaceOverride();
        return new TripRequirements(
            cities, start_date, budget, budget_scope, transportation, accommodation, companions,
            nextPace, preferences, must_see, avoid, notes, confidence, safe
        );
    }

    public List<CityStay> safeCities() {
        return cities == null ? List.of() : cities;
    }

    public int totalDays() {
        return safeCities().stream().mapToInt(CityStay::safeDays).sum();
    }

    public String primaryCity() {
        List<CityStay> list = safeCities();
        return list.isEmpty() ? "" : list.getFirst().city();
    }

    public String safeStartDate() {
        return start_date == null || start_date.isBlank() ? LocalDate.now().plusDays(1).toString() : start_date.trim();
    }

    public Integer safeBudget() {
        return budget != null && budget >= 300 ? budget : null;
    }

    /** 预算口径：total（默认）/ per_person；budget 本身始终是整趟总额。 */
    public String safeBudgetScope() {
        String value = budget_scope == null ? "" : budget_scope.trim().toLowerCase();
        return "per_person".equals(value) ? "per_person" : "total";
    }

    public String safeTransportation() {
        String normalized = normalizeTransportation(transportation);
        return normalized.isBlank() ? "公共交通" : normalized;
    }

    /** 交通口径归一化为三种：自驾 / 打车 / 公共交通；空值返回空串表示尚未确认。 */
    public static String normalizeTransportation(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String text = value.trim();
        if (text.contains("自驾") || text.contains("租车")) {
            return "自驾";
        }
        if (text.contains("打车") || text.contains("出租") || text.contains("网约车")
            || text.contains("滴滴") || text.contains("包车")) {
            return "打车";
        }
        return "公共交通";
    }

    public String safeTransportMode() {
        return usesCar() ? "drive" : "transit";
    }

    /** 自驾与打车都走真实驾车路网，只有公共交通才走公交路网。 */
    public boolean usesCar() {
        return !"公共交通".equals(safeTransportation());
    }

    public String safeAccommodation() {
        return accommodation == null || accommodation.isBlank() ? "舒适型酒店" : accommodation.trim();
    }

    public Companions safeCompanions() {
        return companions == null ? Companions.unknown() : companions;
    }

    public String safePace() {
        String override = safeConstraints().safePaceOverride();
        if ("relaxed".equals(override) || "intense".equals(override) || "normal".equals(override)) {
            return override;
        }
        return pace == null || pace.isBlank() ? "normal" : pace.trim();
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

    public String safeNotes() {
        return notes == null ? "" : notes.trim();
    }

    /** 每天景点上限：带老人/小孩或轻松节奏时收紧。 */
    public int maxStopsPerDay() {
        if (safeCompanions().hasElderly() || safeCompanions().hasChild() || "relaxed".equals(safePace())) {
            return 2;
        }
        return 4;
    }
}
