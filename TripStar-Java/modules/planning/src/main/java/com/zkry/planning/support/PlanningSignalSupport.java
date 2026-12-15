package com.zkry.planning.support;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapWeatherForecast;
import com.zkry.trip.service.LiveTravelFactService;
import java.time.LocalDate;
import java.util.List;

/**
 * 外部实时信号（天气降水、室内/室外属性、法定假期强预约大馆）统一判定工具，
 * 供候选池、骨架排程、后处理、时间轴和五维评分共享一致口径。
 */
public final class PlanningSignalSupport {

    private static final List<String> INDOOR_KEYWORDS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "海洋馆", "水族馆", "规划馆",
        "艺术馆", "艺术中心", "展览馆", "自然馆", "大剧院", "音乐厅", "书店", "图书馆",
        "室内", "购物中心", "商场", "演艺", "剧场", "旧居", "故居", "会馆", "蜡像馆",
        "体验馆", "非遗馆", "档案馆", "陈列馆"
    );

    private static final List<String> PURE_OUTDOOR_KEYWORDS = List.of(
        "公园", "植物园", "森林", "湿地", "山", "湖", "瀑布", "峡谷", "海滩", "海滨",
        "沙滩", "海岛", "草原", "沙漠", "漂流", "栈道", "风景名胜", "风景区", "动物园",
        "野生动物", "古道", "步道", "露营", "郊野", "水世界", "水上乐园", "竹海", "花海"
    );

    private static final List<String> HIGH_QUEUE_LANDMARKS = List.of(
        "故宫", "国家博物馆", "天安门", "颐和园", "恭王府", "雍和宫",
        "拙政园", "苏州博物馆", "狮子林", "留园",
        "灵隐寺", "西湖游船", "雷峰塔",
        "兵马俑", "陕西历史博物馆", "大雁塔", "华清宫",
        "南京博物院", "中山陵", "总统府",
        "布达拉宫", "莫高窟", "三星堆", "九寨沟",
        "湖南省博物院", "岳麓书院", "湖北省博物馆", "黄鹤楼",
        "上海博物馆", "外滩观光", "东方明珠", "迪士尼", "环球影城", "长隆",
        "鼓浪屿", "厦门大学", "洪崖洞"
    );

    private static final List<String> CULTURAL_STREET_WHITELIST = List.of(
        "古街", "老街", "历史文化", "风情街", "胡同", "骑楼", "古巷",
        "回民街", "不夜城", "宽窄巷子", "锦里", "南锣鼓巷", "夫子庙", "书院门",
        "河坊街", "太古里", "春熙路", "王府井", "前门", "中山路", "上下九",
        "北京路", "解放碑", "磁器口", "曾厝垵", "沙坡尾", "大唐", "古城", "古镇",
        "水街", "十里洋场", "南京路", "中央大街", "八大关", "五大道", "三坊七巷",
        "太平老街", "坡子街", "东西巷"
    );

    private static final List<String> NON_TOURIST_STREET_KEYWORDS = List.of(
        "电子", "科技", "建材", "批发", "汽车", "家具", "五金", "电脑",
        "服饰城", "服装城", "小商品", "汽配", "机电", "钢材", "花鸟鱼虫市场"
    );

    private static final List<String> COMMERCIAL_STREET_INDICATORS = List.of(
        "步行街", "商业街", "商业步行街", "电子街", "一条街", "购物服务", "特色商业街"
    );

    private static final List<String> FAST_FOOD_KEYWORDS = List.of(
        "麻辣烫", "沙县", "黄焖鸡", "盖浇饭", "快餐", "炸鸡", "汉堡",
        "肯德基", "麦当劳", "德克士", "必胜客", "华莱士", "米村拌饭", "老乡鸡", "乡村基",
        "杨国福", "张亮"
    );

    private PlanningSignalSupport() {
    }

    /** 是否属于雨天友好的室内/半室内场馆。 */
    public static boolean isIndoorFriendly(MapPoi poi) {
        if (poi == null) {
            return false;
        }
        String text = poiText(poi);
        return INDOOR_KEYWORDS.stream().anyMatch(text::contains);
    }

    /** 是否属于雨天体验明显下降的纯户外自然/公园类景点。 */
    public static boolean isPureOutdoor(MapPoi poi) {
        if (poi == null || isIndoorFriendly(poi)) {
            return false;
        }
        String text = poiText(poi);
        return PURE_OUTDOOR_KEYWORDS.stream().anyMatch(text::contains);
    }

    /** 实时预报（排除 >16 天历史气候参考）是否构成雨雪天（降水概率 ≥60% 或明确预报雨雪）。 */
    public static boolean isRainyForecast(MapWeatherForecast weather) {
        if (weather == null || "historical".equalsIgnoreCase(weather.source())) {
            return false;
        }
        if (weather.precipProb() != null && weather.precipProb() >= 60) {
            return true;
        }
        String desc = weather.dayWeather() == null ? "" : weather.dayWeather();
        return desc.contains("雨") || desc.contains("雪");
    }

    /** 实时预报是否构成中大雨/强降水天（降水概率 ≥70% 或中雨/大雨/暴雨/雷阵雨/雪）。 */
    public static boolean isHeavyRainForecast(MapWeatherForecast weather) {
        if (weather == null || "historical".equalsIgnoreCase(weather.source())) {
            return false;
        }
        if (weather.precipProb() != null && weather.precipProb() >= 70) {
            return true;
        }
        String desc = weather.dayWeather() == null ? "" : weather.dayWeather();
        return desc.contains("中雨") || desc.contains("大雨") || desc.contains("暴雨")
            || desc.contains("雷阵雨") || desc.contains("雪");
    }

    /** 统计某城在行程窗口 [start, start + days - 1] 内的实时雨天数。 */
    public static int countRainyDays(List<MapWeatherForecast> weathers, LocalDate start, int days) {
        if (weathers == null || weathers.isEmpty() || start == null || days <= 0) {
            return 0;
        }
        LocalDate end = start.plusDays(days - 1L);
        int count = 0;
        for (MapWeatherForecast w : weathers) {
            if (w == null || w.date() == null || w.date().isBlank()) {
                continue;
            }
            try {
                LocalDate d = LocalDate.parse(w.date().trim());
                if (!d.isBefore(start) && !d.isAfter(end) && isRainyForecast(w)) {
                    count++;
                }
            } catch (Exception ignored) {
                // ignore non-ISO date
            }
        }
        return count;
    }

    /** 是否属于强预约 / 高排队热门核心场馆（节假日及旺季不宜同半天扎堆）。 */
    public static boolean isHighQueueReservationSpot(MapPoi poi, LiveTravelFactService.SpotFact fact) {
        if (poi == null) {
            return false;
        }
        String name = poi.name() == null ? "" : poi.name();
        if (HIGH_QUEUE_LANDMARKS.stream().anyMatch(name::contains)) {
            return true;
        }
        if (fact != null && Boolean.TRUE.equals(fact.reservationRequired())) {
            String tip = fact.reservationTip() == null ? "" : fact.reservationTip();
            if (tip.contains("提前") || tip.contains("实名") || tip.contains("抢票")
                || name.contains("博物") || name.contains("乐园") || name.contains("园林")) {
                return true;
            }
        }
        return false;
    }

    /** 是否属于知名文旅历史街区白名单（免受普通商业步行街降权/过滤）。 */
    public static boolean isWhitelistedCulturalStreet(MapPoi poi) {
        if (poi == null) {
            return false;
        }
        String text = poiText(poi);
        return CULTURAL_STREET_WHITELIST.stream().anyMatch(text::contains);
    }

    /** 是否属于明显非旅游的商业/电子/批发步行街（如西部电子商业步行街），应直接过滤。 */
    public static boolean isNonTouristStreet(MapPoi poi) {
        if (poi == null || isWhitelistedCulturalStreet(poi)) {
            return false;
        }
        String text = poiText(poi);
        return isCommercialStreetCandidate(poi)
            && NON_TOURIST_STREET_KEYWORDS.stream().anyMatch(text::contains);
    }

    /** 是否属于非文旅白名单的普通商业/购物步行街（降权并限额，避免挤占核心人文自然景区）。 */
    public static boolean isGenericCommercialStreet(MapPoi poi) {
        if (poi == null || isWhitelistedCulturalStreet(poi)) {
            return false;
        }
        return isCommercialStreetCandidate(poi);
    }

    private static boolean isCommercialStreetCandidate(MapPoi poi) {
        String text = (poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type());
        return COMMERCIAL_STREET_INDICATORS.stream().anyMatch(text::contains);
    }

    /** 是否属于快餐/麻辣烫类简餐（旅行正餐排序时优先让位给地方特色/正餐馆）。 */
    public static boolean isFastFoodRestaurant(MapPoi poi) {
        if (poi == null) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + " " + (poi.type() == null ? "" : poi.type());
        return FAST_FOOD_KEYWORDS.stream().anyMatch(text::contains);
    }

    private static String poiText(MapPoi poi) {
        return (poi.name() == null ? "" : poi.name()) + " "
            + (poi.type() == null ? "" : poi.type()) + " "
            + (poi.tag() == null ? "" : poi.tag());
    }
}
