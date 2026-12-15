package com.zkry.map.service;

import com.zkry.map.dto.MapPoi;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 4 档连锁酒店优先体系（全局唯一事实源）：
 * 平价/经济型（150-250）、中端（250-450）、中高端/高端（450-900）、奢华（900+），另保留特色民宿档。
 *
 * <p>供高德检索、候选池筛选、重心周边补搜、估价、质量评分与前端标签共享一致口径。
 */
public final class HotelBrandCatalog {

    private static final List<String> TIER1_CITIES = List.of("北京", "上海", "深圳", "广州", "香港", "澳门", "三亚");
    private static final List<String> NEW_TIER1_CITIES = List.of(
        "杭州", "成都", "南京", "苏州", "重庆", "西安", "武汉", "厦门", "青岛", "长沙", "天津", "宁波", "珠海"
    );

    public enum Tier {
        BUDGET(0, "平价/经济型", 150, 250, 200, "100105"),
        MID(1, "中端", 250, 450, 350, "100104|100105|100103"),
        UPPER_MID(2, "中高端/高端", 450, 900, 650, "100102|100103|100104"),
        LUXURY(3, "奢华", 900, 1600, 1200, "100102|100103"),
        HOMESTAY(-1, "特色民宿", 250, 500, 360, "100000");

        private final int rank;
        private final String label;
        private final int minPrice;
        private final int maxPrice;
        private final int midPrice;
        private final String amapTypes;

        Tier(int rank, String label, int minPrice, int maxPrice, int midPrice, String amapTypes) {
            this.rank = rank;
            this.label = label;
            this.minPrice = minPrice;
            this.maxPrice = maxPrice;
            this.midPrice = midPrice;
            this.amapTypes = amapTypes;
        }

        public int rank() {
            return rank;
        }

        public String label() {
            return label;
        }

        public int minPrice() {
            return minPrice;
        }

        public int maxPrice() {
            return maxPrice;
        }

        public int midPrice() {
            return midPrice;
        }

        public String amapTypes() {
            return amapTypes;
        }

        public boolean isChainTier() {
            return rank >= 0;
        }

        public String priceRangeLabel() {
            return this == LUXURY
                ? "¥" + minPrice + "+/晚"
                : "¥" + minPrice + "-¥" + maxPrice + "/晚";
        }

        public Tier adjacentFallback() {
            return switch (this) {
                case BUDGET -> MID;
                case MID -> UPPER_MID;
                case UPPER_MID -> MID;
                case LUXURY -> UPPER_MID;
                case HOMESTAY -> MID;
            };
        }
    }

    public record BrandMatch(String canonicalBrand, Tier tier) {
        public String badgeText() {
            return "知名连锁 · " + tier.label() + " · " + canonicalBrand;
        }
    }

    private record BrandRule(String canonicalBrand, Tier tier, List<String> aliases) {
    }

    /**
     * 按「子品牌/长词优先」排列，严格区分：
     * - 亚朵S（中高端） vs 亚朵（中端）
     * - 桔子水晶（中高端） vs 桔子（中端）
     * - 如家商旅（中端） vs 如家（经济型）
     * - 希尔顿花园（中高端） vs 希尔顿欢朋（中端）
     * - 锦江都城（中高端） vs 锦江之星（经济型）
     */
    private static final List<BrandRule> BRAND_RULES = List.of(
        // 奢华（900 元以上）
        new BrandRule("丽思卡尔顿", Tier.LUXURY, List.of("丽思卡尔顿", "ritz-carlton", "ritz carlton")),
        new BrandRule("瑞吉", Tier.LUXURY, List.of("瑞吉", "st. regis", "st regis")),
        new BrandRule("柏悦", Tier.LUXURY, List.of("柏悦", "park hyatt")),
        new BrandRule("华尔道夫", Tier.LUXURY, List.of("华尔道夫", "waldorf")),
        new BrandRule("洲际", Tier.LUXURY, List.of("洲际", "intercontinental")),
        new BrandRule("索菲特", Tier.LUXURY, List.of("索菲特", "sofitel")),
        new BrandRule("施柏阁", Tier.LUXURY, List.of("施柏阁", "steigenberger")),
        new BrandRule("宋品", Tier.LUXURY, List.of("宋品")),

        // 中高端 / 高端（450–900 元）— 长词子品牌置于基础品牌之前
        new BrandRule("桔子水晶", Tier.UPPER_MID, List.of("桔子水晶")),
        new BrandRule("亚朵S", Tier.UPPER_MID, List.of("亚朵s", "亚朵 s", "亚朵x", "亚朵 x", "萨和酒店")),
        new BrandRule("希尔顿花园", Tier.UPPER_MID, List.of("希尔顿花园")),
        new BrandRule("锦江都城", Tier.UPPER_MID, List.of("锦江都城")),
        new BrandRule("花间堂", Tier.UPPER_MID, List.of("花间堂")),
        new BrandRule("漫心", Tier.UPPER_MID, List.of("漫心")),
        new BrandRule("和颐", Tier.UPPER_MID, List.of("和颐至尚", "和颐至尊", "和颐")),
        new BrandRule("璞隐", Tier.UPPER_MID, List.of("璞隐")),

        // 中端（250–450 元）
        new BrandRule("希尔顿欢朋", Tier.MID, List.of("希尔顿欢朋", "欢朋酒店")),
        new BrandRule("如家商旅", Tier.MID, List.of("如家商旅", "如家精选")),
        new BrandRule("维也纳", Tier.MID, List.of("维也纳国际", "维也纳智好", "维也纳3好", "维也纳")),
        new BrandRule("麗枫", Tier.MID, List.of("麗枫", "丽枫")),
        new BrandRule("喆啡", Tier.MID, List.of("喆啡", "喆·啡")),
        new BrandRule("全季", Tier.MID, List.of("全季")),
        new BrandRule("亚朵", Tier.MID, List.of("亚朵", "轻居")),
        new BrandRule("桔子", Tier.MID, List.of("桔子酒店", "桔子精选", "桔子")),

        // 平价 / 经济型（150–250 元）
        new BrandRule("锦江之星", Tier.BUDGET, List.of("锦江之星")),
        new BrandRule("格林豪泰", Tier.BUDGET, List.of("格林豪泰", "格林东方")),
        new BrandRule("城市便捷", Tier.BUDGET, List.of("城市便捷")),
        new BrandRule("尚客优", Tier.BUDGET, List.of("尚客优")),
        new BrandRule("汉庭", Tier.BUDGET, List.of("汉庭")),
        new BrandRule("7天", Tier.BUDGET, List.of("7天", "7 天", "七天")),
        new BrandRule("海友", Tier.BUDGET, List.of("海友")),
        new BrandRule("如家", Tier.BUDGET, List.of("如家"))
    );

    private HotelBrandCatalog() {
    }

    /** 匹配酒店名中的知名连锁品牌与所属档次。 */
    public static Optional<BrandMatch> matchBrand(String hotelName) {
        if (hotelName == null || hotelName.isBlank()) {
            return Optional.empty();
        }
        String lower = hotelName.toLowerCase(Locale.ROOT);
        for (BrandRule rule : BRAND_RULES) {
            for (String alias : rule.aliases()) {
                if (lower.contains(alias.toLowerCase(Locale.ROOT))) {
                    return Optional.of(new BrandMatch(rule.canonicalBrand(), rule.tier()));
                }
            }
        }
        return Optional.empty();
    }

    public static boolean isTrustedChain(String hotelName) {
        return matchBrand(hotelName).isPresent();
    }

    /** 解析用户住宿偏好文本到 4 档之一（兼容新旧下拉选项值）。 */
    public static Tier parseTier(String accommodation) {
        String acc = accommodation == null ? "" : accommodation.trim();
        if (acc.isEmpty()) {
            return Tier.MID;
        }
        if (acc.contains("民宿") || acc.contains("客栈")) {
            return Tier.HOMESTAY;
        }
        if (acc.contains("中高端") || acc.contains("轻奢")
            || (acc.contains("高端") && !acc.contains("奢华") && !acc.contains("五星"))) {
            return Tier.UPPER_MID;
        }
        if (acc.contains("奢华") || acc.contains("五星") || acc.contains("豪华")) {
            return Tier.LUXURY;
        }
        if (acc.contains("平价") || acc.contains("经济") || acc.contains("快捷")) {
            return Tier.BUDGET;
        }
        return Tier.MID;
    }

    /**
     * 结合预算约束校准有效目标档次：
     * 用户未填预算或预算充裕时严格尊重其选择的档次；若所选档次远超单晚合理预算上限（总预算 45% / 天数），自动向下校准避免预算崩盘。
     */
    public static Tier resolveEffectiveTier(String accommodation, Integer totalBudget, int totalDays) {
        Tier chosen = parseTier(accommodation);
        if (chosen == Tier.HOMESTAY || totalBudget == null || totalBudget <= 0 || totalBudget >= 50000) {
            return chosen;
        }
        int nights = Math.max(1, totalDays);
        double nightlyBudget = totalBudget * 0.45 / nights;
        if (chosen == Tier.LUXURY && nightlyBudget < 550.0) {
            return nightlyBudget < 260.0 ? Tier.BUDGET : (nightlyBudget < 420.0 ? Tier.MID : Tier.UPPER_MID);
        }
        if (chosen == Tier.UPPER_MID && nightlyBudget < 320.0) {
            return nightlyBudget < 240.0 ? Tier.BUDGET : Tier.MID;
        }
        if (chosen == Tier.MID && nightlyBudget < 230.0) {
            return Tier.BUDGET;
        }
        return chosen;
    }

    /** 两个连锁档次的距离（0=完全匹配，1=相邻档，2+=跨档）。 */
    public static int tierDistance(Tier actual, Tier target) {
        if (actual == null || target == null || !actual.isChainTier() || !target.isChainTier()) {
            return 3;
        }
        return Math.abs(actual.rank() - target.rank());
    }

    /**
     * 酒店候选排序优先级等级（越小越优）：
     * 0 = 命中目标档连锁；1 = 命中相邻档连锁；2 = 其他档连锁；3 = 非连锁单体酒店。
     */
    public static int chainPriorityBucket(MapPoi hotel, Tier targetTier) {
        if (hotel == null || targetTier == Tier.HOMESTAY) {
            return 0;
        }
        Optional<BrandMatch> match = matchBrand(hotel.name());
        if (match.isEmpty()) {
            return 3;
        }
        int dist = tierDistance(match.get().tier(), targetTier);
        if (dist == 0) {
            return 0;
        }
        return dist == 1 ? 1 : 2;
    }

    /**
     * 重心选酒店的「等效距离惩罚（km）」：
     * 让目标档连锁在距重心 +3.8 km 以内直接胜过不知名单体酒店，相邻档连锁享 +2.0 km 优势，同时避免为了连锁硬拉去 15 km 外的郊区。
     */
    public static double centroidDistancePenaltyKm(MapPoi hotel, Tier targetTier) {
        if (hotel == null || targetTier == Tier.HOMESTAY) {
            return 0.0;
        }
        return switch (chainPriorityBucket(hotel, targetTier)) {
            case 0 -> 0.0;
            case 1 -> 1.6;
            case 2 -> 3.0;
            default -> 4.0;
        };
    }

    /** 为城市级高德检索生成单品牌查询词（高德 v5 keywords 为短语匹配，单品牌检索召回率最高）。 */
    public static List<String> citySearchKeywordBatches(Tier tier) {
        return switch (tier) {
            case BUDGET -> List.of("汉庭酒店", "如家酒店", "锦江之星", "格林豪泰");
            case MID -> List.of("全季酒店", "亚朵酒店", "维也纳酒店", "桔子酒店");
            case UPPER_MID -> List.of("桔子水晶酒店", "亚朵S酒店", "漫心酒店", "希尔顿花园酒店");
            case LUXURY -> List.of("洲际酒店", "丽思卡尔顿酒店", "柏悦酒店", "索菲特酒店");
            case HOMESTAY -> List.of("精品民宿");
        };
    }

    /** 为景点重心 3.5km 周边补搜生成单品牌关键词（配合全量周边酒店检索，精准召回目标档连锁）。 */
    public static List<String> aroundSearchKeywords(Tier tier) {
        return switch (tier) {
            case BUDGET -> List.of("汉庭", "如家");
            case MID -> List.of("全季", "亚朵");
            case UPPER_MID -> List.of("桔子水晶", "亚朵S");
            case LUXURY -> List.of("洲际", "柏悦");
            case HOMESTAY -> List.of("民宿");
        };
    }

    /** 统一酒店每晚参考房价估算：优先高德真实价，其次按命中的连锁品牌档次 × 城市消费系数，最后按目标档次中位价。 */
    public static int estimateNightlyPrice(String city, String hotelName, String hotelType, Double amapCost, String accommodation) {
        if (amapCost != null && amapCost >= 80.0) {
            return (int) Math.round(amapCost);
        }
        String safeCity = city == null ? "" : city;
        double cityFactor = TIER1_CITIES.stream().anyMatch(safeCity::contains) ? 1.18
            : (NEW_TIER1_CITIES.stream().anyMatch(safeCity::contains) ? 1.04 : 0.92);

        Optional<BrandMatch> match = matchBrand(hotelName);
        if (match.isPresent()) {
            Tier t = match.get().tier();
            int raw = (int) (Math.round((t.midPrice() * cityFactor) / 10.0) * 10);
            if (t == Tier.LUXURY) {
                return Math.max(t.minPrice(), raw);
            }
            return Math.max(t.minPrice(), Math.min(t.maxPrice(), raw));
        }

        String text = (hotelName == null ? "" : hotelName) + " " + (hotelType == null ? "" : hotelType);
        if (text.contains("五星") || text.contains("豪华") || text.contains("奢华") || text.contains("香格里拉")
            || text.contains("四季") || text.contains("万豪") || text.contains("凯悦") || text.contains("希尔顿")) {
            return (int) (Math.round((950 * cityFactor) / 10.0) * 10);
        }
        if (text.contains("四星") || text.contains("高档")) {
            return (int) (Math.round((560 * cityFactor) / 10.0) * 10);
        }
        if (text.contains("三星") || text.contains("舒适")) {
            return (int) (Math.round((340 * cityFactor) / 10.0) * 10);
        }
        if (text.contains("经济") || text.contains("快捷")) {
            return (int) (Math.round((200 * cityFactor) / 10.0) * 10);
        }

        Tier fallback = parseTier(accommodation);
        return (int) (Math.round((fallback.midPrice() * cityFactor) / 10.0) * 10);
    }

    /** 档次对应的价格区间展示文案。 */
    public static String priceRangeLabel(String hotelName, String accommodation) {
        return matchBrand(hotelName)
            .map(m -> m.tier().priceRangeLabel())
            .orElseGet(() -> parseTier(accommodation).priceRangeLabel());
    }
}
