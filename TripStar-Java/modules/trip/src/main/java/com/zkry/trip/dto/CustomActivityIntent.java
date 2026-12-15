package com.zkry.trip.dto;

import java.util.List;

/**
 * 用户自由文本中的自定义活动/业态意图（如酒吧喝酒、下午茶咖啡、汉服旅拍、SPA、夜市宵夜等）。
 *
 * <p>由 {@code IntentCompiler} 编译产出，供采集层（定向高德分类/活水库检索）、规划层（独立业态槽位）
 * 与验收层（ConstraintVerifier）统一消费。
 */
public record CustomActivityIntent(
    /** 业态分类：nightlife | cafe | experience | food_special | shopping | sightseeing */
    String kind,
    /** 原始意图关键词，如「酒吧喝酒」「清吧」「精品咖啡」 */
    String keyword,
    /** 目标时段：morning | afternoon | evening | late_night | any */
    String time_slot,
    /** 目标天次（0-based），null 表示任意一天命中即可 */
    Integer day_index,
    /** 是否属于强约束（用户明确想去的活动） */
    boolean must_include,
    /** 建议高德检索 POI 分类码（竖线分隔），如 080304|080306 */
    String amap_types,
    /** 建议的中文搜索扩展词，如 ["清吧","精酿酒吧","Livehouse"] */
    List<String> search_keywords
) {

    public String safeKind() {
        return kind == null || kind.isBlank() ? "experience" : kind.trim().toLowerCase();
    }

    public String safeKeyword() {
        return keyword == null ? "" : keyword.trim();
    }

    public String safeTimeSlot() {
        return time_slot == null || time_slot.isBlank() ? "any" : time_slot.trim().toLowerCase();
    }

    public String safeAmapTypes() {
        return amap_types == null ? "" : amap_types.trim();
    }

    public List<String> safeSearchKeywords() {
        return search_keywords == null ? List.of() : search_keywords;
    }

    public boolean isLateNight() {
        String slot = safeTimeSlot();
        return "late_night".equals(slot) || "nightlife".equals(safeKind());
    }
}
