package com.zkry.trip.service;

import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.RequirementHighlight;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 补充要求在行程中的命中追踪与高亮刷新工具（供组装与局部调整阶段共用）。
 */
public final class TripRequirementHighlightSupport {

    private static final Set<String> STOP_TOKENS = Set.of(
        "晚上", "白天", "酒店", "景点", "餐厅", "附近", "旁边", "地方", "城市", "行程", "安排"
    );

    private TripRequirementHighlightSupport() {
    }

    public static List<RequirementHighlight> buildHighlights(
        List<String> mustSee,
        String userNotes,
        List<DayPlan> days
    ) {
        LinkedHashSet<String> items = new LinkedHashSet<>();
        if (mustSee != null) {
            for (String m : mustSee) {
                if (m != null && !m.isBlank()) {
                    items.add(m.trim());
                }
            }
        }
        if (userNotes != null && !userNotes.isBlank()) {
            String[] clauses = userNotes.split("[,，。；;\\n\\r!！?？]+");
            for (String c : clauses) {
                String trimmed = c.trim();
                if (trimmed.length() >= 2) {
                    items.add(trimmed);
                }
                if (items.size() >= 8) {
                    break;
                }
            }
        }
        return refreshHighlights(items.stream().toList(), days);
    }

    public static List<RequirementHighlight> refreshHighlights(
        List<String> requirementTexts,
        List<DayPlan> days
    ) {
        if (requirementTexts == null || requirementTexts.isEmpty()) {
            return List.of();
        }
        List<RequirementHighlight> out = new ArrayList<>(requirementTexts.size());
        for (String text : requirementTexts) {
            if (text != null && !text.isBlank()) {
                out.add(matchInDays(text.trim(), days));
            }
        }
        return List.copyOf(out);
    }

    public static List<RequirementHighlight> refreshExisting(
        List<RequirementHighlight> existing,
        String userNotes,
        List<DayPlan> days
    ) {
        if (existing != null && !existing.isEmpty()) {
            List<String> texts = existing.stream()
                .map(RequirementHighlight::text)
                .filter(t -> t != null && !t.isBlank())
                .distinct()
                .toList();
            return refreshHighlights(texts, days);
        }
        return buildHighlights(List.of(), userNotes, days);
    }

    private static final List<String> NIGHTLIFE_SIGNALS = List.of(
        "酒吧", "清吧", "喝酒", "小酒馆", "酒馆", "微醺", "精酿", "livehouse", "爵士吧", "夜生活"
    );
    private static final List<String> CAFE_SIGNALS = List.of(
        "咖啡", "下午茶", "茶馆", "茶室", "饮茶"
    );
    private static final List<String> SHOPPING_SIGNALS = List.of(
        "商场", "购物中心", "逛街", "购物", "kkone", "kk one", "卓悦汇", "壹方城", "万象城", "万象天地", "海岸城", "大悦城", "银泰"
    );
    private static final List<String> LATE_RETURN_SIGNALS = List.of(
        "回酒店", "回去睡", "睡觉", "再回", "晚睡", "点回", "点睡"
    );

    public static RequirementHighlight matchInDays(String requirementText, List<DayPlan> days) {
        String core = extractCore(requirementText);
        String lowerReq = requirementText == null ? "" : requirementText.toLowerCase();
        boolean nightlifeIntent = NIGHTLIFE_SIGNALS.stream().anyMatch(lowerReq::contains);
        boolean cafeIntent = CAFE_SIGNALS.stream().anyMatch(lowerReq::contains);
        boolean shoppingIntent = SHOPPING_SIGNALS.stream().anyMatch(lowerReq::contains);
        boolean lateReturnIntent = LATE_RETURN_SIGNALS.stream().anyMatch(lowerReq::contains);

        if (days != null && (!core.isBlank() || nightlifeIntent || cafeIntent || shoppingIntent || lateReturnIntent)) {
            // 1. 优先匹配自定义业态意图（如酒吧喝酒 -> nightlife 卡片），避免误命中酒店或普通餐厅
            if (nightlifeIntent) {
                for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                    DayPlan day = days.get(dIdx);
                    if (day == null || day.attractions() == null) continue;
                    int dayNum = day.day_index() != null ? day.day_index() : dIdx;
                    for (int aIdx = 0; aIdx < day.attractions().size(); aIdx++) {
                        Attraction a = day.attractions().get(aIdx);
                        if (a == null) continue;
                        String combined = ((a.name() == null ? "" : a.name()) + " "
                            + (a.category() == null ? "" : a.category()) + " "
                            + (a.slot_label() == null ? "" : a.slot_label())).toLowerCase();
                        if ("nightlife".equals(a.safeActivityKind())
                            || NIGHTLIFE_SIGNALS.stream().anyMatch(combined::contains)) {
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "attraction", a.name(),
                                "card-day-" + dayNum + "-attr-" + aIdx);
                        }
                    }
                }
            }
            if (cafeIntent) {
                for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                    DayPlan day = days.get(dIdx);
                    if (day == null || day.attractions() == null) continue;
                    int dayNum = day.day_index() != null ? day.day_index() : dIdx;
                    for (int aIdx = 0; aIdx < day.attractions().size(); aIdx++) {
                        Attraction a = day.attractions().get(aIdx);
                        if (a == null) continue;
                        String combined = ((a.name() == null ? "" : a.name()) + " "
                            + (a.category() == null ? "" : a.category())).toLowerCase();
                        if ("cafe".equals(a.safeActivityKind())
                            || CAFE_SIGNALS.stream().anyMatch(combined::contains)) {
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "attraction", a.name(),
                                "card-day-" + dayNum + "-attr-" + aIdx);
                        }
                    }
                }
            }
            if (shoppingIntent) {
                String normReq = lowerReq.replaceAll("\\s+", "");
                for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                    DayPlan day = days.get(dIdx);
                    if (day == null || day.attractions() == null) continue;
                    int dayNum = day.day_index() != null ? day.day_index() : dIdx;
                    for (int aIdx = 0; aIdx < day.attractions().size(); aIdx++) {
                        Attraction a = day.attractions().get(aIdx);
                        if (a == null) continue;
                        String normName = ((a.name() == null ? "" : a.name()) + " "
                            + (a.category() == null ? "" : a.category())).toLowerCase().replaceAll("\\s+", "");
                        if ("shopping".equals(a.safeActivityKind())
                            || SHOPPING_SIGNALS.stream().anyMatch(s -> normReq.contains(s.replaceAll("\\s+", "")) && normName.contains(s.replaceAll("\\s+", "")))) {
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "attraction", a.name(),
                                "card-day-" + dayNum + "-attr-" + aIdx);
                        }
                    }
                }
            }
            if (lateReturnIntent) {
                for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                    DayPlan day = days.get(dIdx);
                    if (day == null || day.hotel() == null) continue;
                    String ret = day.safeHotelReturnTime();
                    if (!ret.isBlank()) {
                        Integer retMin = com.zkry.trip.dto.UserConstraints.parseMinuteOfDay(ret, true);
                        if (retMin != null && retMin >= 21 * 60 + 30) {
                            int dayNum = day.day_index() != null ? day.day_index() : dIdx;
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "hotel",
                                day.hotel().name() + "（预计 " + ret + " 返回）",
                                "card-day-" + dayNum + "-hotel");
                        }
                    }
                }
            }

            for (int dIdx = 0; dIdx < days.size(); dIdx++) {
                DayPlan day = days.get(dIdx);
                if (day == null) continue;
                int dayNum = day.day_index() != null ? day.day_index() : dIdx;
                if (day.attractions() != null) {
                    for (int aIdx = 0; aIdx < day.attractions().size(); aIdx++) {
                        Attraction a = day.attractions().get(aIdx);
                        if (a != null && matchesText(core, a.name(), a.category(), a.description(), a.address())) {
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "attraction", a.name(),
                                "card-day-" + dayNum + "-attr-" + aIdx);
                        }
                    }
                }
                if (day.meals() != null) {
                    for (Meal m : day.meals()) {
                        if (m != null && matchesText(core, m.name(), m.description(), m.address(), "")) {
                            return new RequirementHighlight(
                                requirementText, true, dayNum, "meal", m.name(),
                                "card-day-" + dayNum + "-meal-" + m.type() + "-" + m.name());
                        }
                    }
                }
                if (day.hotel() != null && matchesText(
                    core, day.hotel().name(), day.hotel().address(), day.hotel().chain_brand(), day.hotel().hotel_tier())) {
                    return new RequirementHighlight(
                        requirementText, true, dayNum, "hotel", day.hotel().name(),
                        "card-day-" + dayNum + "-hotel");
                }
            }
        }
        return new RequirementHighlight(requirementText, false, null, "", "", "");
    }

    static String extractCore(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim()
            .replaceAll("^(我想|想|希望|请|尽量|最好|晚上|白天|上午|下午|去|吃|喝|住|逛|看|打卡)+", "")
            .replaceAll("(的|了|一下|一些)$", "")
            .trim();
        // 仅当末尾“吧”不是“酒吧/清吧/餐吧/网吧/氧吧/茶吧/水吧/咖吧/书吧/唱吧”等名词构成字时才移除语气助词
        if (cleaned.endsWith("吧") && cleaned.length() >= 2) {
            char prev = cleaned.charAt(cleaned.length() - 2);
            if ("酒清餐网氧茶水咖书唱".indexOf(prev) < 0) {
                cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
            }
        }
        return cleaned.isBlank() ? raw.trim() : cleaned;
    }

    private static boolean matchesText(String keyword, String... fields) {
        if (keyword == null || keyword.isBlank()) return false;
        StringBuilder combined = new StringBuilder();
        for (String f : fields) {
            if (f != null) combined.append(' ').append(f);
        }
        String haystack = combined.toString();
        if (haystack.contains(keyword)) {
            return true;
        }
        Matcher m = Pattern.compile("[\\u4e00-\\u9fa5A-Za-z0-9]{2,8}").matcher(keyword);
        while (m.find()) {
            String token = m.group().replaceAll("^(南京|北京|上海|杭州|成都|西安|厦门|深圳)的?", "");
            if (token.length() >= 2 && !STOP_TOKENS.contains(token) && haystack.contains(token)) {
                return true;
            }
        }
        return false;
    }
}
