package com.zkry.ai.prompt;

public final class TripstarPrompt {

    public static final String XHS_EXTRACTION_SYSTEM = "prompts/tripstar/xhs-extraction-system.md";
    public static final String XHS_EXTRACTION_USER = "prompts/tripstar/xhs-extraction-user.md";
    public static final String RESEARCH_XHS_SEARCH_SYSTEM = "prompts/tripstar/research-xhs-search-system.md";
    public static final String RESEARCH_XHS_SEARCH_USER = "prompts/tripstar/research-xhs-search-user.md";
    public static final String RESEARCH_XHS_DETAIL_SYSTEM = "prompts/tripstar/research-xhs-detail-system.md";
    public static final String RESEARCH_XHS_DETAIL_USER = "prompts/tripstar/research-xhs-detail-user.md";
    public static final String RESEARCH_AMAP_POI_SYSTEM = "prompts/tripstar/research-amap-poi-system.md";
    public static final String RESEARCH_AMAP_POI_USER = "prompts/tripstar/research-amap-poi-user.md";
    public static final String RESEARCH_AMAP_WEATHER_SYSTEM = "prompts/tripstar/research-amap-weather-system.md";
    public static final String RESEARCH_AMAP_WEATHER_USER = "prompts/tripstar/research-amap-weather-user.md";
    public static final String RESEARCH_AMAP_HOTEL_SYSTEM = "prompts/tripstar/research-amap-hotel-system.md";
    public static final String RESEARCH_AMAP_HOTEL_USER = "prompts/tripstar/research-amap-hotel-user.md";

    // 指定笔记模式的提示词仍由资源文件统一管理，Java 代码只引用路径常量。
    public static final String XHS_NOTE_VISION_SYSTEM = "prompts/tripstar/xhs-note-vision-system.md";
    public static final String XHS_NOTE_VISION_USER = "prompts/tripstar/xhs-note-vision-user.md";
    public static final String XHS_NOTE_HOTEL_FOOD_SYSTEM = "prompts/tripstar/xhs-note-hotel-food-system.md";
    public static final String XHS_NOTE_HOTEL_FOOD_USER = "prompts/tripstar/xhs-note-hotel-food-user.md";

    public static final String PLANNER_SYSTEM = "prompts/tripstar/planner-system.md";
    public static final String PLANNER_USER = "prompts/tripstar/planner-user.md";
    public static final String XHS_NOTE_PLANNER_USER = "prompts/tripstar/planner-xhs-note-user.md";
    public static final String REVIEW_SYSTEM = "prompts/tripstar/review-system.md";
    public static final String REVIEW_USER = "prompts/tripstar/review-user.md";
    public static final String XHS_NOTE_REVIEW_USER = "prompts/tripstar/review-xhs-note-user.md";
    public static final String CHAT_SYSTEM = "prompts/tripstar/chat-system.md";
    public static final String CHAT_USER = "prompts/tripstar/chat-user.md";

    // 结果页 AI 增强：自然语言改行程、行程体检、预算优化、可执行聊天。
    public static final String AI_ADJUST_SYSTEM = "prompts/tripstar/ai-adjust-system.md";
    public static final String AI_ADJUST_USER = "prompts/tripstar/ai-adjust-user.md";
    public static final String HEALTH_REVIEW_SYSTEM = "prompts/tripstar/health-review-system.md";
    public static final String HEALTH_REVIEW_USER = "prompts/tripstar/health-review-user.md";
    public static final String BUDGET_OPTIMIZE_SYSTEM = "prompts/tripstar/budget-optimize-system.md";
    public static final String BUDGET_OPTIMIZE_USER = "prompts/tripstar/budget-optimize-user.md";
    public static final String CHAT_ACTION_SYSTEM = "prompts/tripstar/chat-action-system.md";
    public static final String CHAT_ACTION_USER = "prompts/tripstar/chat-action-user.md";

    // 首页对话式规划：先聊怎么玩，再把建议转成规划参数。
    public static final String PLAN_ADVICE_SYSTEM = "prompts/tripstar/plan-advice-system.md";
    public static final String PLAN_ADVICE_USER = "prompts/tripstar/plan-advice-user.md";

    // v2 规划流水线：需求获取 → 选点 → 独立审核 → 缺陷修复。
    public static final String PLAN_V2_CONVERSATION_SYSTEM = "prompts/planning/conversation-system.md";
    public static final String PLAN_V2_EXTRACT_USER = "prompts/planning/requirements-extract-user.md";
    public static final String PLAN_V2_ROUTE_SYSTEM = "prompts/planning/route-select-system.md";
    public static final String PLAN_V2_ROUTE_USER = "prompts/planning/route-select-user.md";
    // 骨架内受限选择：AI 只在算法给定短名单里选点与主题。
    public static final String PLAN_V2_SKELETON_SYSTEM = "prompts/planning/skeleton-select-system.md";
    public static final String PLAN_V2_SKELETON_USER = "prompts/planning/skeleton-select-user.md";
    // AI 自由编排：AI 自己写每天景点、酒店、餐食、主题与安排说明。
    public static final String PLAN_V2_FREE_ROUTE_SYSTEM = "prompts/planning/free-route-system.md";
    public static final String PLAN_V2_FREE_ROUTE_USER = "prompts/planning/free-route-user.md";
    public static final String PLAN_V2_REVIEW_SYSTEM = "prompts/planning/quality-review-system.md";
    public static final String PLAN_V2_REVIEW_USER = "prompts/planning/quality-review-user.md";
    public static final String PLAN_V2_REPAIR_SYSTEM = "prompts/planning/route-repair-system.md";
    public static final String PLAN_V2_REPAIR_USER = "prompts/planning/route-repair-user.md";

    private TripstarPrompt() {
    }
}
