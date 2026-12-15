package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 候选池提纯：黑名单、距离、评分、同名/连锁去重、必去保留。 */
class CandidatePoolBuilderTest {

    private final CandidatePoolBuilder builder = new CandidatePoolBuilder();
    private final RequirementsMerger merger = new RequirementsMerger();

    private MapPoi poi(String name, String type, String rating, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), type, rating, "", "");
    }

    private TripRequirements requirements(List<String> mustSee) {
        return requirements(mustSee, List.of());
    }

    private TripRequirements requirements(List<String> mustSee, List<String> avoid) {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 3)),
                null, null, null, null, null, null, null,
                List.of(), mustSee, avoid, null
            )
        );
    }

    @Test
    void filtersBlacklistDistanceRatingAndDuplicateNames() {
        MapPoint center = new MapPoint(116.407, 39.904);
        List<MapPoi> attractions = List.of(
            poi("故宫博物院", "风景名胜", "4.8", 116.397, 39.917),
            poi("某科技公司", "公司企业", "4.9", 116.407, 39.904),
            poi("故宫博物院(分馆)", "风景名胜", "4.7", 116.407, 39.904),
            poi("远方景区", "风景名胜", "4.9", 117.507, 39.904),
            poi("低分景点", "风景名胜", "3.0", 116.407, 39.904),
            poi("点名小馆", "公司企业", "2.5", 116.407, 39.904)
        );
        List<MapPoi> hotels = List.of(
            poi("全季酒店(王府井店)", "酒店", "4.5", 116.41, 39.91),
            poi("北京饭店", "酒店", "4.8", 116.40, 39.91),
            // 地理编码异常时高德可能返回其他城市的酒店，必须按中心距离剔除。
            poi("南京某酒店", "酒店", "4.9", 118.78, 32.09)
        );
        List<MapPoi> restaurants = List.of(
            poi("肯德基(王府井店)", "餐饮", "4.1", 116.41, 39.91),
            poi("肯德基(西单店)", "餐饮", "4.0", 116.37, 39.91),
            poi("便宜坊", "餐饮", "4.6", 116.40, 39.90)
        );
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, attractions, hotels, restaurants, List.of())),
            true, "amap", "test"
        );

        CandidateCatalog catalog = builder.build(context, requirements(List.of("点名小馆")));
        List<String> names = catalog.attractionIds("北京").stream()
            .map(id -> catalog.attraction(id).orElseThrow().name())
            .toList();

        assertThat(names).contains("故宫博物院", "点名小馆", "低分景点");
        assertThat(names).doesNotContain("某科技公司", "远方景区", "故宫博物院(分馆)");
        assertThat(catalog.hotelIds("北京")).hasSize(2);
        assertThat(catalog.restaurantIds("北京")).hasSize(2);
    }

    @Test
    void removesCrossTypeDuplicateWithSameNameAndLocation() {
        MapPoint center = new MapPoint(113.32, 23.10);
        List<MapPoi> attractions = List.of(poi("广州塔", "风景名胜", "4.8", 113.32, 23.10));
        List<MapPoi> hotels = List.of(poi("广州塔", "酒店", "4.7", 113.32, 23.10));
        List<MapPoi> restaurants = List.of(poi("广州塔", "餐饮", "4.6", 113.32, 23.10));
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("广州", center, attractions, hotels, restaurants, List.of())),
            true, "amap", "test"
        );

        CandidateCatalog catalog = builder.build(context, requirements(List.of()));

        assertThat(catalog.attractionIds("广州")).hasSize(1);
        assertThat(catalog.hotelIds("广州")).isEmpty();
        assertThat(catalog.restaurantIds("广州")).isEmpty();
    }

    @Test
    void emptyContextProducesEmptyCatalog() {
        CandidateCatalog catalog = builder.build(null, requirements(List.of()));

        assertThat(catalog.attractionCount()).isZero();
        assertThat(catalog.hotelIds("北京")).isEmpty();
        assertThat(catalog.restaurantIds("北京")).isEmpty();
    }

    @Test
    void cityWithoutCenterIsSkippedInsteadOfMixingOtherCities() {
        List<MapPoi> attractions = List.of(poi("故宫博物院", "风景名胜", "4.8", 116.397, 39.917));
        List<MapPoi> hotels = List.of(poi("南京某酒店", "酒店", "4.9", 118.78, 32.09));
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("北京", null, attractions, hotels, List.of(), List.of())),
            true, "amap", "geocode-failed"
        );

        CandidateCatalog catalog = builder.build(context, requirements(List.of()));

        assertThat(catalog.attractionCount()).isZero();
        assertThat(catalog.hotelIds("北京")).isEmpty();
        assertThat(catalog.center("北京")).isNull();
    }

    @Test
    void mergesParentChildAttractionsBeforeBuildingCatalog() {
        MapPoint center = new MapPoint(120.15, 30.27);
        List<MapPoi> attractions = List.of(
            poi("西湖", "风景名胜;公园", "4.6", 120.150, 30.270),
            poi("西湖-太子湾", "风景名胜;公园", "4.8", 120.145, 30.265),
            poi("灵隐寺", "风景名胜;寺庙", "4.7", 120.10, 30.24)
        );
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("杭州", center, attractions, List.of(), List.of(), List.of())),
            true, "amap", "test"
        );

        CandidateCatalog catalog = builder.build(context, requirements(List.of()));
        List<String> names = catalog.attractionIds("杭州").stream()
            .map(id -> catalog.attraction(id).orElseThrow().name())
            .toList();

        assertThat(names).contains("西湖-太子湾", "灵隐寺");
        assertThat(names).doesNotContain("西湖");
    }

    @Test
    void doesNotMergeSameNameAcrossCities() {
        List<MapPoi> beijing = List.of(poi("同名景区", "风景名胜", "4.8", 116.401, 39.901));
        List<MapPoi> hangzhou = List.of(poi("同名景区", "风景名胜", "4.8", 120.151, 30.271));
        MapPlanningContext context = new MapPlanningContext(
            List.of(
                new MapCityContext("北京", new MapPoint(116.4, 39.9), beijing, List.of(), List.of(), List.of()),
                new MapCityContext("杭州", new MapPoint(120.15, 30.27), hangzhou, List.of(), List.of(), List.of())
            ),
            true, "amap", "test"
        );
        TripRequirements requirements = merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 1), new CityStay("杭州", 1)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );

        CandidateCatalog catalog = builder.build(context, requirements);

        assertThat(catalog.attractionIds("北京")).hasSize(1);
        assertThat(catalog.attractionIds("杭州")).hasSize(1);
        assertThat(catalog.attraction(catalog.attractionIds("北京").getFirst()).orElseThrow().name())
            .isEqualTo("同名景区");
        assertThat(catalog.attraction(catalog.attractionIds("杭州").getFirst()).orElseThrow().name())
            .isEqualTo("同名景区");
    }

    @Test
    void avoidListWinsOverMustSeeAndFiltersAllCategories() {
        MapPoint center = new MapPoint(116.407, 39.904);
        List<MapPoi> attractions = List.of(
            poi("故宫博物院", "风景名胜", "4.8", 116.397, 39.917),
            poi("景山公园", "风景名胜", "4.6", 116.397, 39.925)
        );
        List<MapPoi> hotels = List.of(
            poi("全季酒店(王府井店)", "酒店", "4.5", 116.41, 39.91),
            poi("北京饭店", "酒店", "4.8", 116.40, 39.91)
        );
        List<MapPoi> restaurants = List.of(
            poi("全聚德(前门店)", "餐饮", "4.5", 116.40, 39.90),
            poi("便宜坊", "餐饮", "4.6", 116.40, 39.90)
        );
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("北京", center, attractions, hotels, restaurants, List.of())),
            true, "amap", "test"
        );

        CandidateCatalog catalog = builder.build(
            context,
            requirements(List.of("故宫博物院"), List.of("故宫", "全季", "全聚德"))
        );

        List<String> attractionNames = catalog.attractionIds("北京").stream()
            .map(id -> catalog.attraction(id).orElseThrow().name())
            .toList();
        List<String> hotelNames = catalog.hotelIds("北京").stream()
            .map(id -> catalog.hotel(id).orElseThrow().name())
            .toList();
        List<String> restaurantNames = catalog.restaurantIds("北京").stream()
            .map(id -> catalog.restaurant(id).orElseThrow().name())
            .toList();

        assertThat(attractionNames).containsExactly("景山公园");
        assertThat(hotelNames).containsExactly("北京饭店");
        assertThat(restaurantNames).containsExactly("便宜坊");
    }

    @Test
    void filtersNonTouristStreetsAndCapsGenericCommercialStreetsWhileKeepingCulturalStreets() {
        MapPoint center = new MapPoint(108.94, 34.26);
        List<MapPoi> attractions = List.of(
            poi("陕西历史博物馆", "风景名胜;博物馆", "4.8", 108.95, 34.22),
            poi("大雁塔", "风景名胜;精选景点", "4.8", 108.96, 34.22),
            poi("大唐不夜城", "风景名胜;精选景点", "4.8", 108.96, 34.21),
            poi("回民街", "风景名胜;特色商业街", "4.8", 108.94, 34.26),
            poi("西安书院门步行街", "购物服务;特色商业街;步行街", "4.7", 108.95, 34.25),
            poi("西部电子商业步行街", "购物服务;特色商业街;步行街", "4.9", 108.91, 34.23),
            poi("普通一号步行街", "购物服务;特色商业街;步行街", "4.9", 108.941, 34.261),
            poi("普通二号商业街", "购物服务;特色商业街;步行街", "4.8", 108.942, 34.262),
            poi("普通三号步行街", "购物服务;特色商业街;步行街", "4.7", 108.943, 34.263),
            poi("普通四号步行街", "购物服务;特色商业街;步行街", "4.6", 108.944, 34.264),
            poi("西安城墙", "风景名胜;精选景点", "4.8", 108.95, 34.255),
            poi("西安钟楼", "风景名胜;精选景点", "4.8", 108.947, 34.259),
            poi("小雁塔", "风景名胜;精选景点", "4.7", 108.942, 34.239)
        );
        MapPlanningContext context = new MapPlanningContext(
            List.of(new MapCityContext("西安", center, attractions, List.of(), List.of(), List.of())),
            true, "amap", "test"
        );

        CandidateCatalog catalog = builder.build(context, requirements(List.of()));
        List<String> names = catalog.attractionIds("西安").stream()
            .map(id -> catalog.attraction(id).orElseThrow().name())
            .toList();

        assertThat(names).doesNotContain("西部电子商业步行街");
        assertThat(names).doesNotContain("普通一号步行街", "普通二号商业街", "普通三号步行街", "普通四号步行街");
        assertThat(names).contains("陕西历史博物馆", "大雁塔", "大唐不夜城", "回民街", "西安书院门步行街", "西安城墙", "西安钟楼");
    }
}
