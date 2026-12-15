package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    /** 给模型看的候选清单：ID=名称(评分,类型)，不含坐标，避免模型做距离计算。 */
    public String renderPromptLines() {
        StringBuilder sb = new StringBuilder();
        for (String city : cityAttractions.keySet()) {
            sb.append("城市：").append(city).append('\n');
            sb.append("  景点：").append(render(attractionIds(city), attractions)).append('\n');
            sb.append("  酒店：").append(render(hotelIds(city), hotels)).append('\n');
            sb.append("  餐饮：").append(render(restaurantIds(city), restaurants)).append('\n');
        }
        return sb.toString().trim();
    }

    /** 自由编排用：景点额外带类型，方便模型区分博物馆/公园/风景名胜。 */
    public String renderPromptLinesWithType() {
        StringBuilder sb = new StringBuilder();
        for (String city : cityAttractions.keySet()) {
            sb.append("城市：").append(city).append('\n');
            sb.append("  景点：").append(renderWithType(attractionIds(city), attractions)).append('\n');
            sb.append("  酒店：").append(render(hotelIds(city), hotels)).append('\n');
            sb.append("  餐饮：").append(render(restaurantIds(city), restaurants)).append('\n');
        }
        return sb.toString().trim();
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
            if (poi.rating() != null && !poi.rating().isBlank()) {
                sb.append("(评").append(poi.rating());
                if (poi.type() != null && !poi.type().isBlank()) {
                    sb.append(',').append(poi.type());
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
