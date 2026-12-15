package com.zkry.planning.extraction;

import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.CityStay;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 需求合并与归一化：把每轮 delta 合并进当前快照，并给出还需追问的字段。
 *
 * <p>纯函数、无外部依赖，是 v2 最需要单测覆盖的一层。
 */
@Component
public class RequirementsMerger {

    public static final int MAX_DAYS = 15;
    private static final Set<String> PREFERENCE_WHITELIST = new LinkedHashSet<>(List.of(
        "历史文化", "自然风光", "美食", "亲子", "艺术", "购物", "休闲"
    ));
    private static final Set<String> PACES = Set.of("relaxed", "normal", "intense");
    /** 省级名称不是可规划城市：一旦同时出现具体城市，就把省级占位条目移除。 */
    private static final Set<String> PROVINCE_LEVEL = Set.of(
        "河北", "山西", "辽宁", "吉林", "黑龙江", "江苏", "浙江", "安徽", "福建", "江西",
        "山东", "河南", "湖北", "湖南", "广东", "海南", "四川", "贵州", "云南", "陕西",
        "甘肃", "青海", "台湾", "内蒙古", "广西", "西藏", "宁夏", "新疆"
    );

    public TripRequirements empty() {
        return new TripRequirements(
            List.of(), null, null, "total", "", "",
            Companions.unknown(), "normal", List.of(), List.of(), List.of(), "", 0
        );
    }

    public TripRequirements merge(TripRequirements current, RequirementDelta delta) {
        TripRequirements base = current == null ? empty() : current;
        if (delta == null) {
            return base;
        }
        List<CityStay> cities = mergeCities(base.safeCities(), delta.safeCities(), delta.replacesCities());
        String startDate = notBlank(delta.start_date())
            ? normalizeStartDate(delta.start_date())
            : base.start_date();
        if (startDate == null) {
            // 本轮日期无法解析时保留上一轮的有效日期，避免把已确认的信息清空。
            startDate = base.start_date();
        }
        startDate = normalizeStartDate(startDate);
        String transportation = notBlank(delta.transportation())
            ? TripRequirements.normalizeTransportation(delta.transportation())
            : base.transportation();
        String accommodation = notBlank(delta.accommodation())
            ? normalizeAccommodation(delta.accommodation())
            : base.accommodation();
        // 同行人数支持单独更新：只说「一共 4 个人」时保留上一轮的类型。
        Companions companions = base.safeCompanions();
        if (notBlank(delta.companion_type())) {
            companions = new Companions(delta.companion_type().trim(),
                delta.companion_count() != null ? delta.companion_count() : base.safeCompanions().count());
        } else if (delta.companion_count() != null) {
            companions = new Companions(base.safeCompanions().type(), delta.companion_count());
        }
        String budgetScope = notBlank(delta.safeBudgetScope())
            ? normalizeBudgetScope(delta.safeBudgetScope())
            : base.safeBudgetScope();
        Integer budget = delta.budget() != null ? delta.budget() : base.budget();
        if (delta.budget() != null && "per_person".equals(budgetScope)) {
            // 人均口径按同行人数折算成整趟总额，下游预算校验才有一致口径。
            budget = Math.min(100000, delta.budget() * Math.max(1, companions.safeCount()));
        }
        if (budget != null && (budget < 300 || budget > 100000)) {
            budget = base.budget();
        }
        String pace = PACES.contains(lower(delta.pace())) ? lower(delta.pace()) : base.safePace();
        if (companions.hasElderly() || companions.hasChild()) {
            pace = "relaxed";
        }
        List<String> preferences = mergeTags(
            base.safePreferences(), delta.safePreferences(), delta.safeRemovePreferences(), 3, PREFERENCE_WHITELIST);
        List<String> mustSee = mergeTags(
            base.safeMustSee(), delta.safeMustSee(), delta.safeRemoveMustSee(), 6, null);
        List<String> avoid = mergeTags(
            base.safeAvoid(), delta.safeAvoid(), delta.safeRemoveAvoid(), 6, null);
        String notes = mergeNotes(base.safeNotes(), delta.notes());
        double confidence = confidence(cities);
        return new TripRequirements(
            cities, startDate, budget, budgetScope, transportation, accommodation, companions, pace,
            preferences, mustSee, avoid, notes, confidence
        );
    }

    /** 只把「城市 + 天数」视为阻塞字段；其他字段缺省有默认值。 */
    public List<String> missingFields(TripRequirements requirements) {        List<String> missing = new ArrayList<>();
        if (requirements == null || requirements.safeCities().isEmpty()) {
            missing.add("目的地城市");
            return missing;
        }
        boolean daysMissing = requirements.safeCities().stream().anyMatch(city -> city.days() == null);
        if (daysMissing || requirements.totalDays() <= 0) {
            missing.add("停留天数");
        }
        return missing;
    }

    /**
     * 对话生成前建议补齐的字段：城市天数、出发日期、预算、同行人。
     *
     * <p>用于「尽量问满需求后再给路线方案」；表单/接口直接建任务仍只校验
     * {@link #missingFields(TripRequirements)}，避免破坏既有入口。
     */
    public List<String> missingConversationFields(TripRequirements requirements) {
        List<String> missing = new ArrayList<>(missingFields(requirements));
        if (requirements == null || requirements.safeCities().isEmpty()) {
            return missing;
        }
        if (requirements.start_date() == null || requirements.start_date().isBlank()) {
            missing.add("出发日期");
        }
        if (requirements.safeBudget() == null) {
            missing.add("预算");
        }
        if (requirements.safeCompanions().safeType().isBlank()) {
            missing.add("同行人");
        }
        if (requirements.accommodation() == null || requirements.accommodation().isBlank()) {
            missing.add("住宿");
        }
        if (requirements.transportation() == null || requirements.transportation().isBlank()) {
            missing.add("出行方式");
        }
        return missing;
    }

    /**
     * 出发日期归一化：只接受 yyyy-MM-dd；早于今天统一顺延到明天。
     *
     * @return 合法日期字符串；空值或无法解析时返回 null，由调用方决定回退值
     */
    public static String normalizeStartDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(value.trim());
            LocalDate today = LocalDate.now();
            return date.isBefore(today) ? today.plusDays(1).toString() : date.toString();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private List<CityStay> mergeCities(List<CityStay> base, List<CityStay> delta, boolean replace) {
        if (delta.isEmpty()) {
            return base;
        }
        Map<String, Integer> daysByName = new LinkedHashMap<>();
        if (!replace) {
            Set<String> deltaNames = new LinkedHashSet<>();
            boolean hasConcreteDays = false;
            for (CityStay stay : delta) {
                if (stay == null || stay.city() == null || stay.city().isBlank()) {
                    continue;
                }
                deltaNames.add(stay.city().trim());
                if (stay.days() != null && stay.days() > 0) {
                    hasConcreteDays = true;
                }
            }
            for (CityStay stay : base) {
                if (stay == null || stay.city() == null || stay.city().isBlank()) {
                    continue;
                }
                String name = stay.city().trim();
                // 用户给出新的具体天数分配时，旧的无天数占位城市（如「云南」带出的「昆明」）
                // 与旧的省级范围条目不应继续保留，否则会阻塞或叠加天数。
                if (hasConcreteDays && !deltaNames.contains(name)
                    && (stay.days() == null || isProvinceLevel(name))) {
                    continue;
                }
                daysByName.put(name, stay.days());
            }
        }
        for (CityStay stay : delta) {
            if (stay == null || stay.city() == null || stay.city().isBlank()) {
                continue;
            }
            String name = stay.city().trim();
            if (stay.days() == null) {
                daysByName.putIfAbsent(name, null);
            } else {
                daysByName.put(name, Math.max(1, Math.min(MAX_DAYS, stay.days())));
            }
        }
        List<CityStay> result = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Integer> entry : daysByName.entrySet()) {
            int remaining = MAX_DAYS - total;
            if (remaining <= 0) {
                break;
            }
            Integer days = entry.getValue();
            if (days == null) {
                result.add(new CityStay(entry.getKey(), null));
                continue;
            }
            int actual = Math.min(days, remaining);
            result.add(new CityStay(entry.getKey(), actual));
            total += actual;
        }
        return List.copyOf(result);
    }

    private boolean isProvinceLevel(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String base = name.trim()
            .replace("省", "")
            .replace("自治区", "")
            .replace("维吾尔", "")
            .replace("壮族", "")
            .replace("回族", "");
        return PROVINCE_LEVEL.contains(base);
    }

    /**
     * 标签合并：先按 remove 撤销旧标签，再追加本轮新增；超出上限时优先淘汰最旧的旧标签，
     * 保证本轮新增的标签不会被静默丢弃。
     */
    private List<String> mergeTags(
        List<String> base,
        List<String> delta,
        List<String> remove,
        int limit,
        Set<String> whitelist
    ) {
        Set<String> removed = new LinkedHashSet<>();
        for (String tag : remove) {
            if (tag != null && !tag.isBlank()) {
                removed.add(tag.trim());
            }
        }
        List<String> kept = new ArrayList<>();
        for (String tag : base) {
            if (tag == null || tag.isBlank()) {
                continue;
            }
            String value = tag.trim();
            if (!removed.contains(value) && !kept.contains(value)) {
                kept.add(value);
            }
        }
        List<String> added = new ArrayList<>();
        for (String tag : delta) {
            if (tag == null || tag.isBlank()) {
                continue;
            }
            String value = tag.trim();
            if (whitelist != null && !whitelist.contains(value)) {
                continue;
            }
            if (!kept.contains(value) && !added.contains(value)) {
                added.add(value);
            }
        }
        int overflow = kept.size() + added.size() - limit;
        for (int i = 0; i < overflow && !kept.isEmpty(); i++) {
            kept.removeFirst();
        }
        List<String> merged = new ArrayList<>(kept);
        merged.addAll(added);
        return List.copyOf(merged.size() > limit ? merged.subList(0, limit) : merged);
    }

    private String mergeNotes(String base, String delta) {
        if (delta == null || delta.isBlank()) {
            return base;
        }
        String value = delta.trim();
        if (value.length() > 200) {
            value = value.substring(0, 200);
        }
        if (base == null || base.isBlank()) {
            return value;
        }
        if (base.contains(value)) {
            return base;
        }
        return (base + "；" + value).substring(0, Math.min(240, base.length() + value.length() + 1));
    }

    private double confidence(List<CityStay> cities) {
        if (cities.isEmpty()) {
            return 0.2;
        }
        boolean daysMissing = cities.stream().anyMatch(city -> city.days() == null);
        return daysMissing ? 0.60 : 0.92;
    }

    private String normalizeAccommodation(String value) {
        String text = value.trim();
        if (text.contains("经济")) {
            return "经济型酒店";
        }
        if (text.contains("豪华") || text.contains("五星")) {
            return "豪华酒店";
        }
        if (text.contains("民宿")) {
            return "民宿";
        }
        return "舒适型酒店";
    }

    private String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    /** 预算口径归一化：只认 per_person / total，其余写法按总额处理。 */
    private String normalizeBudgetScope(String value) {
        String scope = lower(value);
        return scope.contains("per") || scope.contains("人均") ? "per_person" : "total";
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
