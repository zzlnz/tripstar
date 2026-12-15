package com.zkry.planning.domain;

import com.zkry.trip.dto.CityStay;
import java.util.List;

/**
 * 单轮对话产出的需求增量，只包含本轮新增或修改的字段；null 表示未提及。
 *
 * <p>cities_replace=true 表示本轮 cities 是完整新分配（用户改口换城市），旧的分配全部作废；
 * remove_* 表示用户明确撤销的标签（不再偏好/不再必去/不再避开）；
 * budget_scope 标明预算口径：total（整趟总额）或 per_person（人均，合并时按同行人数折算成总额）。
 */
public record RequirementDelta(
    List<CityStay> cities,
    Boolean cities_replace,
    String start_date,
    Integer budget,
    String budget_scope,
    String transportation,
    String accommodation,
    String companion_type,
    Integer companion_count,
    String pace,
    List<String> preferences,
    List<String> remove_preferences,
    List<String> must_see,
    List<String> remove_must_see,
    List<String> avoid,
    List<String> remove_avoid,
    String notes
) {

    /** 不涉及替换/撤销/预算口径的增量：按字段顺序填 12 项即可。 */
    public RequirementDelta(
        List<CityStay> cities,
        String start_date,
        Integer budget,
        String transportation,
        String accommodation,
        String companion_type,
        Integer companion_count,
        String pace,
        List<String> preferences,
        List<String> must_see,
        List<String> avoid,
        String notes
    ) {
        this(cities, false, start_date, budget, null, transportation, accommodation,
            companion_type, companion_count, pace,
            preferences, List.of(), must_see, List.of(), avoid, List.of(), notes);
    }

    public List<CityStay> safeCities() {
        return cities == null ? List.of() : cities;
    }

    public boolean replacesCities() {
        return Boolean.TRUE.equals(cities_replace);
    }

    /** 预算口径：per_person / total；未提及时返回空串，沿用上一轮口径。 */
    public String safeBudgetScope() {
        return budget_scope == null ? "" : budget_scope.trim().toLowerCase();
    }

    public List<String> safePreferences() {
        return preferences == null ? List.of() : preferences;
    }

    public List<String> safeRemovePreferences() {
        return remove_preferences == null ? List.of() : remove_preferences;
    }

    public List<String> safeMustSee() {
        return must_see == null ? List.of() : must_see;
    }

    public List<String> safeRemoveMustSee() {
        return remove_must_see == null ? List.of() : remove_must_see;
    }

    public List<String> safeAvoid() {
        return avoid == null ? List.of() : avoid;
    }

    public List<String> safeRemoveAvoid() {
        return remove_avoid == null ? List.of() : remove_avoid;
    }

    public boolean isEmpty() {
        return safeCities().isEmpty()
            && start_date == null && budget == null && transportation == null
            && accommodation == null && companion_type == null && companion_count == null && pace == null
            && safePreferences().isEmpty() && safeMustSee().isEmpty()
            && safeAvoid().isEmpty() && safeRemovePreferences().isEmpty()
            && safeRemoveMustSee().isEmpty() && safeRemoveAvoid().isEmpty()
            && (notes == null || notes.isBlank());
    }
}
