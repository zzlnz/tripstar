package com.zkry.planning.support;

import com.zkry.map.dto.MapPoi;
import java.time.LocalDate;
import java.util.List;

/**
 * 季节性过滤与品类分桶工具：
 * 1. 按出行月份对明显过季景点（如冬季花海/漂流、夏季滑雪）降权；
 * 2. 将景点归类为 6 大主题桶，供 MMR 多样性选点防止连续多天同质化。
 */
public final class SeasonalPoiFilter {

    private static final List<String> WINTER_UNSUITABLE = List.of(
        "花海", "油菜花", "郁金香", "荷花", "赏荷", "樱花", "桃花", "薰衣草", "向日葵",
        "牡丹园", "玫瑰园", "漂流", "水上乐园", "水世界", "海滨浴场", "游泳场"
    );
    private static final List<String> SUMMER_UNSUITABLE = List.of(
        "滑雪", "雪场", "冰雪大世界", "赏雪", "雾凇", "红叶", "赏枫", "银杏"
    );
    private static final List<String> AUTUMN_UNSUITABLE = List.of(
        "赏樱", "樱花", "油菜花", "郁金香", "桃花", "滑雪"
    );

    private static final List<String> HISTORY_KEYWORDS = List.of(
        "博物", "故宫", "古城", "古镇", "寺", "庙", "塔", "祠", "遗址", "纪念",
        "故居", "书院", "文物", "历史", "文化", "城墙", "牌坊", "坛", "陵", "阁", "楼", "古村"
    );
    private static final List<String> WATERFRONT_KEYWORDS = List.of(
        "海滩", "海滨", "海湾", "沙滩", "海岸", "海岛", "码头", "邮轮", "渔村", "栈道", "海上世界"
    );
    private static final List<String> ART_MODERN_KEYWORDS = List.of(
        "美术", "艺术", "文创", "创意", "规划馆", "科技馆", "设计", "画廊", "剧场", "音乐厅", "书店"
    );
    private static final List<String> THEME_LEISURE_KEYWORDS = List.of(
        "乐园", "动物园", "海洋馆", "水族", "欢乐谷", "迪士尼", "长隆", "世界之窗", "方特", "游乐", "野生动物"
    );
    private static final List<String> STREET_LANDMARK_KEYWORDS = List.of(
        "老街", "步行街", "夜市", "广场", "地标", "观景", "摩天轮", "中心", "太古", "外滩", "街区", "坊", "巷"
    );
    private static final List<String> NATURE_KEYWORDS = List.of(
        "公园", "植物园", "山", "湖", "森林", "湿地", "峡谷", "瀑布", "自然", "风景区", "生态", "花园"
    );

    private SeasonalPoiFilter() {
    }

    /** 从 yyyy-MM-dd 日期字符串提取月份（1~12），解析失败返回 0。 */
    public static int parseMonth(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return 0;
        }
        try {
            return LocalDate.parse(isoDate.trim()).getMonthValue();
        } catch (Exception ex) {
            return 0;
        }
    }

    /** 季节不适配惩罚分（0.0 = 应季，1.2~1.5 = 明显过季）。 */
    public static double penalty(MapPoi poi, int month) {
        if (poi == null || month < 1 || month > 12) {
            return 0.0;
        }
        String text = ((poi.name() == null ? "" : poi.name())
            + " " + (poi.tag() == null ? "" : poi.tag())).trim();
        if (month == 11 || month == 12 || month == 1 || month == 2) {
            if (WINTER_UNSUITABLE.stream().anyMatch(text::contains)) {
                return 1.5;
            }
        } else if (month >= 6 && month <= 8) {
            if (SUMMER_UNSUITABLE.stream().anyMatch(text::contains)) {
                return 1.5;
            }
        } else if (month == 9 || month == 10) {
            if (AUTUMN_UNSUITABLE.stream().anyMatch(text::contains)) {
                return 1.2;
            }
        }
        return 0.0;
    }

    public static boolean isOffSeason(MapPoi poi, int month) {
        return penalty(poi, month) >= 1.0;
    }

    /** 将景点归入 6 大主题桶，用于跨天多样性（MMR）控制。 */
    public static String categoryBucket(MapPoi poi) {
        if (poi == null) {
            return "OTHER";
        }
        String text = (poi.name() == null ? "" : poi.name())
            + " " + (poi.type() == null ? "" : poi.type())
            + " " + (poi.tag() == null ? "" : poi.tag());
        if (HISTORY_KEYWORDS.stream().anyMatch(text::contains)) {
            return "HISTORY_CULTURE";
        }
        if (ART_MODERN_KEYWORDS.stream().anyMatch(text::contains)) {
            return "ART_MODERN";
        }
        if (THEME_LEISURE_KEYWORDS.stream().anyMatch(text::contains)) {
            return "THEME_LEISURE";
        }
        if (WATERFRONT_KEYWORDS.stream().anyMatch(text::contains)) {
            return "WATERFRONT";
        }
        if (STREET_LANDMARK_KEYWORDS.stream().anyMatch(text::contains)) {
            return "STREET_LANDMARK";
        }
        if (NATURE_KEYWORDS.stream().anyMatch(text::contains)) {
            return "NATURE_PARK";
        }
        return "OTHER";
    }

    public static String seasonLabel(int month) {
        if (month == 12 || month == 1 || month == 2) {
            return month + "月（冬季）";
        }
        if (month >= 3 && month <= 5) {
            return month + "月（春季）";
        }
        if (month >= 6 && month <= 8) {
            return month + "月（夏季）";
        }
        if (month >= 9 && month <= 11) {
            return month + "月（秋季）";
        }
        return "";
    }
}
