package com.zkry.trip.dto;

import java.util.List;

/**
 * 编译后的结构化用户约束：将表单与自然语言补充要求统一翻译为机器可执行的强/软约束。
 *
 * <p>下游采集、候选精排、时间轴判官、路线后处理、约束验收器都以该模型为唯一契约，
 * 避免各模块重复用零散正则猜测用户意图。
 */
public record UserConstraints(
    /** 每日出发时间，格式 HH:mm（例如 "10:00"）；为空表示使用系统默认 09:00 */
    String preferred_day_start,
    /** 每日最晚回酒店时间，格式 HH:mm（例如 "23:00" 或 "00:30"）；为空表示使用默认作息 */
    String preferred_day_end,
    /** 是否允许晚间/深夜活动（如酒吧、夜市、晚睡诉求） */
    boolean allow_late_night,
    /** 自定义多业态活动意图列表 */
    List<CustomActivityIntent> custom_activities,
    /** 饮食忌口与口味偏好，如 ["不吃辣","不吃海鲜","清淡"] */
    List<String> dietary_restrictions,
    /** 节奏偏好覆盖：relaxed | normal | intense | "" */
    String pace_override,
    /** 每日建议步行上限（公里），null 表示默认 */
    Integer max_walking_km_per_day,
    /** 住宿位置偏好，如 "地铁站附近"、"西湖边" */
    String accommodation_location_pref,
    /** 氛围/调性标签，如 ["小众","出片","微醺","慢节奏"] */
    List<String> vibe_preferences,
    /** 避雷关键词列表 */
    List<String> avoid_keywords
) {

    public static UserConstraints empty() {
        return new UserConstraints(
            "", "", false, List.of(), List.of(), "", null, "", List.of(), List.of()
        );
    }

    public String safePreferredDayStart() {
        return preferred_day_start == null ? "" : preferred_day_start.trim();
    }

    public String safePreferredDayEnd() {
        return preferred_day_end == null ? "" : preferred_day_end.trim();
    }

    public List<CustomActivityIntent> safeCustomActivities() {
        return custom_activities == null ? List.of() : custom_activities;
    }

    public List<String> safeDietaryRestrictions() {
        return dietary_restrictions == null ? List.of() : dietary_restrictions;
    }

    public String safePaceOverride() {
        return pace_override == null ? "" : pace_override.trim().toLowerCase();
    }

    public String safeAccommodationLocationPref() {
        return accommodation_location_pref == null ? "" : accommodation_location_pref.trim();
    }

    public List<String> safeVibePreferences() {
        return vibe_preferences == null ? List.of() : vibe_preferences;
    }

    public List<String> safeAvoidKeywords() {
        return avoid_keywords == null ? List.of() : avoid_keywords;
    }

    public boolean isEmpty() {
        return safePreferredDayStart().isEmpty()
            && safePreferredDayEnd().isEmpty()
            && !allow_late_night
            && safeCustomActivities().isEmpty()
            && safeDietaryRestrictions().isEmpty()
            && safePaceOverride().isEmpty()
            && max_walking_km_per_day == null
            && safeAccommodationLocationPref().isEmpty()
            && safeVibePreferences().isEmpty()
            && safeAvoidKeywords().isEmpty();
    }

    public boolean hasLateNightIntent() {
        if (allow_late_night) {
            return true;
        }
        Integer endMin = parseMinuteOfDay(preferred_day_end, true);
        if (endMin != null && endMin >= 22 * 60) {
            return true;
        }
        return safeCustomActivities().stream().anyMatch(CustomActivityIntent::isLateNight);
    }

    /** 解析偏好出发时间（分钟），范围限制在 06:00~14:00；无效返回 null。 */
    public Integer preferredDayStartMinute() {
        Integer m = parseMinuteOfDay(preferred_day_start, false);
        if (m == null || m < 6 * 60 || m > 14 * 60) {
            return null;
        }
        return m;
    }

    /**
     * 解析偏好最晚回酒店时间（分钟）；支持次日凌晨（00:00~03:00 自动 +1440 分钟）。
     * 有效区间 18:00(1080) ~ 次日 03:00(1620)。
     */
    public Integer preferredDayEndMinute() {
        Integer m = parseMinuteOfDay(preferred_day_end, true);
        if (m == null || m < 18 * 60 || m > 27 * 60) {
            return null;
        }
        return m;
    }

    public static Integer parseMinuteOfDay(String hhmm, boolean allowNextDayEarlyMorning) {
        if (hhmm == null || hhmm.isBlank()) {
            return null;
        }
        String normalized = hhmm.trim().replace('：', ':');
        String[] parts = normalized.split(":");
        if (parts.length != 2) {
            return null;
        }
        try {
            int hour = Integer.parseInt(parts[0].trim());
            int min = Integer.parseInt(parts[1].trim());
            if (min < 0 || min >= 60 || hour < 0 || hour > 26) {
                return null;
            }
            int total = hour * 60 + min;
            if (allowNextDayEarlyMorning && hour <= 3) {
                total += 24 * 60;
            }
            return total;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static String formatMinuteOfDay(int minute) {
        int normalized = Math.floorMod(minute, 24 * 60);
        return String.format("%02d:%02d", normalized / 60, normalized % 60);
    }
}
