package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 候选目录：把高德真实 POI 编号成 A/H/R ID，AI 只能引用这些 ID。
 *
 * <p>同时保存城市维度索引，组装与校验都从这里取真实坐标，避免模型编造。
 */
public final class CandidateCatalog {

    private final Map<String, MapPoi> attractions = new LinkedHashMap<>();
    private final Map<String, MapPoi> hotels = new LinkedHashMap<>();
    private final Map<String, MapPoi> restaurants = new LinkedHashMap<>();
    private final Map<String, String> cityOfAttraction = new LinkedHashMap<>();
    private final Map<String, String> cityOfHotel = new LinkedHashMap<>();
    private final Map<String, String> cityOfRestaurant = new LinkedHashMap<>();
    private final Map<String, List<String>> cityAttractions = new LinkedHashMap<>();
    private final Map<String, List<String>> cityHotels = new LinkedHashMap<>();
    private final Map<String, List<String>> cityRestaurants = new LinkedHashMap<>();
    private final Map<String, MapPoint> cityCenters = new LinkedHashMap<>();
    private int attractionSeq;
    private int hotelSeq;
    private int restaurantSeq;

    public void center(String city, MapPoint point) {
        if (city != null && point != null) {
            cityCenters.put(city, point);
        }
    }

    public MapPoint center(String city) {
        return cityCenters.get(city);
    }

    public String addAttraction(String city, MapPoi poi) {
        String id = "A" + (++attractionSeq);
        attractions.put(id, poi);
        cityOfAttraction.put(id, city);
        cityAttractions.computeIfAbsent(city, key -> new ArrayList<>()).add(id);
        return id;
    }

    public String addHotel(String city, MapPoi poi) {
        String id = "H" + (++hotelSeq);
        hotels.put(id, poi);
        cityOfHotel.put(id, city);
        cityHotels.computeIfAbsent(city, key -> new ArrayList<>()).add(id);
        return id;
    }

    public String addRestaurant(String city, MapPoi poi) {
        String id = "R" + (++restaurantSeq);
        restaurants.put(id, poi);
        cityOfRestaurant.put(id, city);
        cityRestaurants.computeIfAbsent(city, key -> new ArrayList<>()).add(id);
        return id;
    }

    public Optional<MapPoi> attraction(String id) {
        return Optional.ofNullable(attractions.get(id));
    }

    public Optional<MapPoi> hotel(String id) {
        return Optional.ofNullable(hotels.get(id));
    }

    public Optional<MapPoi> restaurant(String id) {
        return Optional.ofNullable(restaurants.get(id));
    }

    public String cityOfAttraction(String id) {
        return cityOfAttraction.get(id);
    }

    public List<String> attractionIds(String city) {
        return cityAttractions.getOrDefault(city, List.of());
    }

    public List<String> hotelIds(String city) {
        return cityHotels.getOrDefault(city, List.of());
    }

    public List<String> restaurantIds(String city) {
        return cityRestaurants.getOrDefault(city, List.of());
    }

    public int attractionCount() {
        return attractions.size();
    }

    public boolean hasMinimumCoverage(int minPerCity, List<String> cities) {
        return cities.stream().allMatch(city -> attractionIds(city).size() >= minPerCity);
    }

    /** 给模型看的候选清单：ID=名称(评分)，不含坐标，避免模型做距离计算。 */
    public String renderPromptLines() {
        return renderCompactPromptLines(Map.of(), Set.of(), false);
    }

    /** 自由编排用：景点额外带精简末级类型标签，方便模型区分博物馆/公园/风景名胜。 */
    public String renderPromptLinesWithType() {
        return renderCompactPromptLines(Map.of(), Set.of(), true);
    }

    /**
     * 按城市天数与优先级裁剪候选清单，先裁剪再给模型，避免把 150~200+ 条原始候选与冗长高德三级分类全量塞进上下文。
     *
     * @param cityDays              各城市停留天数（用于按天数计算景点/餐厅上限）
     * @param priorityAttractionIds 必去/自定义业态/骨架短名单等高优景点 ID（优先保留不被截断）
     * @param includeType           是否为景点附带压缩后的末级短类型标签
     */
    public String renderCompactPromptLines(
        Map<String, Integer> cityDays,
        Set<String> priorityAttractionIds,
        boolean includeType
    ) {
        Set<String> priority = priorityAttractionIds == null ? Set.of() : priorityAttractionIds;
        StringBuilder sb = new StringBuilder();
        for (String city : cityAttractions.keySet()) {
            int days = cityDays == null ? 2 : Math.max(1, cityDays.getOrDefault(city, 2));
            int attrLimit = Math.min(26, Math.max(14, days * 6));
            int hotelLimit = 6;
            int foodLimit = Math.min(16, Math.max(8, days * 4));

            List<String> pickedAttrs = selectWithPriority(attractionIds(city), priority, attrLimit);
            List<String> pickedHotels = limitList(hotelIds(city), hotelLimit);
            List<String> pickedFood = limitList(restaurantIds(city), foodLimit);

            sb.append("城市：").append(city).append('\n');
            sb.append("  景点：").append(includeType ? renderWithType(pickedAttrs, attractions) : render(pickedAttrs, attractions)).append('\n');
            sb.append("  酒店：").append(render(pickedHotels, hotels)).append('\n');
            sb.append("  餐饮：").append(render(pickedFood, restaurants)).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 专供缺陷修复阶段的定向候选裁剪：只渲染存在缺陷的天所属城市，且剔除正常天已占用的景点，
     * 保留待修天原景点/必去点 + 同城未用高分 Top 12 景点 / Top 4 酒店 / Top 8 餐厅。
     */
    public String renderRepairPromptLines(
        Collection<String> targetCities,
        Set<String> occupiedInOtherDays,
        Set<String> priorityIds
    ) {
        Set<String> cities = (targetCities == null || targetCities.isEmpty())
            ? cityAttractions.keySet()
            : new LinkedHashSet<>(targetCities);
        Set<String> excluded = occupiedInOtherDays == null ? Set.of() : occupiedInOtherDays;
        Set<String> priority = priorityIds == null ? Set.of() : priorityIds;

        StringBuilder sb = new StringBuilder();
        for (String city : cityAttractions.keySet()) {
            if (!cities.contains(city)) {
                continue;
            }
            List<String> availableAttrs = attractionIds(city).stream()
                .filter(id -> !excluded.contains(id) || priority.contains(id))
                .toList();
            List<String> pickedAttrs = selectWithPriority(availableAttrs, priority, 12);
            List<String> pickedHotels = limitList(hotelIds(city), 4);
            List<String> pickedFood = limitList(restaurantIds(city), 8);

            sb.append("城市：").append(city).append('\n');
            sb.append("  景点：").append(renderWithType(pickedAttrs, attractions)).append('\n');
            sb.append("  酒店：").append(render(pickedHotels, hotels)).append('\n');
            sb.append("  餐饮：").append(render(pickedFood, restaurants)).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 压缩高德冗长的三级分类串（如「风景名胜;风景名胜相关;国家级景点」→「国家级景点」），显著减少候选 Token。
     */
    public static String compactType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "";
        }
        String[] parts = rawType.split("[;；|]+");
        String best = "";
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i].trim();
            if (p.isEmpty() || p.endsWith("相关")) {
                continue;
            }
            best = p;
            break;
        }
        if (best.isEmpty()) {
            best = parts[0].trim();
        }
        return best.length() > 8 ? best.substring(0, 8) : best;
    }

    private List<String> selectWithPriority(List<String> allIds, Set<String> priorityIds, int limit) {
        if (allIds == null || allIds.isEmpty()) {
            return List.of();
        }
        if (allIds.size() <= limit) {
            return allIds;
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (String id : allIds) {
            if (priorityIds.contains(id)) {
                selected.add(id);
                if (selected.size() >= limit) {
                    return List.copyOf(selected);
                }
            }
        }
        for (String id : allIds) {
            selected.add(id);
            if (selected.size() >= limit) {
                break;
            }
        }
        return List.copyOf(selected);
    }

    private List<String> limitList(List<String> ids, int limit) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return ids.size() <= limit ? ids : ids.subList(0, limit);
    }

    private String renderWithType(List<String> ids, Map<String, MapPoi> source) {
        if (ids.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            MapPoi poi = source.get(id);
            if (poi == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("；");
            }
            sb.append(id).append('=').append(poi.name());
            String slotLabel = PlanningContext.slotLabelFor(poi, null);
            if (!slotLabel.isBlank()) {
                sb.append('[').append(slotLabel).append(']');
            }
            String shortType = compactType(poi.type());
            boolean hasRating = poi.rating() != null && !poi.rating().isBlank();
            if (hasRating || !shortType.isBlank()) {
                sb.append('(');
                if (hasRating) {
                    sb.append('评').append(poi.rating());
                }
                if (!shortType.isBlank()) {
                    if (hasRating) {
                        sb.append(',');
                    }
                    sb.append(shortType);
                }
                sb.append(')');
            }
        }
        return sb.toString();
    }

    private String render(List<String> ids, Map<String, MapPoi> source) {
        if (ids.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            MapPoi poi = source.get(id);
            if (poi == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("；");
            }
            sb.append(id).append('=').append(poi.name());
            String slotLabel = PlanningContext.slotLabelFor(poi, null);
            if (!slotLabel.isBlank()) {
                sb.append('[').append(slotLabel).append(']');
            }
            if (poi.rating() != null && !poi.rating().isBlank()) {
                sb.append("(评").append(poi.rating()).append(')');
            }
        }
        return sb.toString();
    }
}
