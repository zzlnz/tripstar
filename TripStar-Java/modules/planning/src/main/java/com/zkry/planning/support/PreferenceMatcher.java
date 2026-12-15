package com.zkry.planning.support;

import com.zkry.map.dto.MapPoi;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 偏好同义词匹配器：把用户的宽泛偏好词（如「历史文化」「自然风光」）映射到高德 POI 名称与分类关键词。
 */
public final class PreferenceMatcher {

    private static final Map<List<String>, List<String>> SYNONYMS = new LinkedHashMap<>();

    static {
        SYNONYMS.put(
            List.of("自然", "风光", "风景", "山水", "海滨", "海滩", "户外", "徒步", "看海"),
            List.of("公园", "山", "湖", "海", "湾", "滩", "森林", "湿地", "植物园", "峡谷",
                "瀑布", "自然", "风景", "岛", "栈道", "草原", "江", "河")
        );
        SYNONYMS.put(
            List.of("历史", "文化", "古迹", "人文", "古城", "古镇", "博物馆"),
            List.of("博物", "故宫", "古城", "古镇", "寺", "庙", "塔", "祠", "遗址", "纪念",
                "故居", "书院", "文物", "老街", "历史", "文化", "非遗", "城墙", "牌坊", "坛", "陵", "阁", "楼")
        );
        SYNONYMS.put(
            List.of("美食", "小吃", "夜市", "吃货", "特色菜"),
            List.of("美食", "小吃", "老街", "步行街", "夜市", "食街", "市场", "坊", "巷", "茶", "商圈")
        );
        SYNONYMS.put(
            List.of("亲子", "带娃", "游乐", "乐园", "主题乐园", "游乐场"),
            List.of("乐园", "动物园", "海洋", "科技馆", "欢乐", "迪士尼", "长隆", "世界之窗",
                "方特", "儿童", "水族", "游乐", "冰雪", "野生动物", "植物园")
        );
        SYNONYMS.put(
            List.of("拍照", "打卡", "网红", "地标", "都市", "城市", "夜景"),
            List.of("塔", "广场", "地标", "观景", "文创", "艺术", "街区", "步行街", "创意",
                "夜景", "摩天轮", "中心", "外滩", "港", "湾", "桥", "建筑")
        );
        SYNONYMS.put(
            List.of("艺术", "文艺", "设计", "展览", "小众"),
            List.of("美术", "艺术", "文创", "创意", "书店", "画廊", "设计", "剧场", "音乐", "展", "博物")
        );
        SYNONYMS.put(
            List.of("休闲", "放松", "度假", "慢游", "康养", "散步"),
            List.of("公园", "湿地", "温泉", "度假", "海滩", "湖", "茶", "花园", "植物园", "海滨", "栈道", "湾")
        );
        SYNONYMS.put(
            List.of("购物", "逛街", "商圈"),
            List.of("步行街", "商圈", "广场", "商城", "奥特莱斯", "免税", "中心", "太古", "万象", "商业")
        );
        SYNONYMS.put(
            List.of("宗教", "祈福", "禅意", "寺庙"),
            List.of("寺", "庙", "禅", "庵", "道观", "教堂", "佛", "塔")
        );
    }

    private PreferenceMatcher() {
    }

    /** 判断单个 POI 是否命中任意一条用户偏好（支持直接子串 + 同义词扩展）。 */
    public static boolean matchesAny(MapPoi poi, List<String> preferences) {
        if (poi == null || preferences == null || preferences.isEmpty()) {
            return false;
        }
        String text = ((poi.name() == null ? "" : poi.name())
            + " " + (poi.type() == null ? "" : poi.type())
            + " " + (poi.tag() == null ? "" : poi.tag())).toLowerCase();
        for (String raw : preferences) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String pref = raw.trim().toLowerCase();
            if (text.contains(pref)) {
                return true;
            }
            for (String keyword : expandKeywords(pref)) {
                if (text.contains(keyword)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 展开单条偏好对应的 POI 关键词列表。 */
    public static List<String> expandKeywords(String preference) {
        if (preference == null || preference.isBlank()) {
            return List.of();
        }
        String normalized = preference.trim().toLowerCase();
        List<String> result = new ArrayList<>();
        for (Map.Entry<List<String>, List<String>> entry : SYNONYMS.entrySet()) {
            boolean hit = entry.getKey().stream()
                .anyMatch(trigger -> normalized.contains(trigger) || trigger.contains(normalized));
            if (hit) {
                result.addAll(entry.getValue());
            }
        }
        return result;
    }
}
