package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.trip.dto.CityStay;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 算法骨架：配额、片区、必去锁定、避开、酒店餐食与短名单。 */
class RouteSkeletonBuilderTest {

    private final RequirementsMerger merger = new RequirementsMerger();
    private final RouteSkeletonBuilder builder = new RouteSkeletonBuilder(new RouteQualityScorer());

    private MapPoi poi(String name, String rating, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), "风景名胜", rating, "", "");
    }

    private String rating(int index) {
        return String.format("%.1f", 4.0 + (index % 5) * 0.2);
    }

    private TripRequirements requirements(
        List<CityStay> cities,
        List<String> mustSee,
        List<String> avoid,
        String pace,
        String companionType
    ) {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                cities, null, null, null, null, companionType,
                companionType == null ? null : 2, pace,
                List.of(), mustSee, avoid, null
            )
        );
    }

    private CandidateCatalog cityCatalog(String city, MapPoint center, int count, String prefix) {
        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center(city, center);
        for (int i = 0; i < count; i++) {
            double offset = 0.004 * (i % 4 + 1);
            double lng = center.longitude() + (i < 4 ? offset : -offset);
            double lat = center.latitude() + 0.003 * (i / 4);
            catalog.addAttraction(city, poi(prefix + (i + 1) + "号", rating(i), lng, lat));
        }
        catalog.addHotel(city, poi(city + "饭店", "4.8", center.longitude(), center.latitude()));
        catalog.addHotel(city, poi(city + "酒店", "4.5", center.longitude() + 0.01, center.latitude() + 0.01));
        catalog.addRestaurant(city, poi(city + "午餐铺", "4.5", center.longitude() + 0.001, center.latitude()));
        catalog.addRestaurant(city, poi(city + "晚餐铺", "4.6", center.longitude() - 0.001, center.latitude()));
        catalog.addRestaurant(city, poi(city + "面馆", "4.4", center.longitude() + 0.002, center.latitude()));
        catalog.addRestaurant(city, poi(city + "烤鸭店", "4.7", center.longitude() - 0.002, center.latitude()));
        return catalog;
    }

    private CandidateCatalog beijingCatalog(int count) {
        return cityCatalog("北京", new MapPoint(116.4, 39.9), count, "景点");
    }

    private PlanningContext context(TripRequirements requirements, CandidateCatalog catalog) {
        List<MapCityContext> cities = requirements.safeCities().stream()
            .distinct()
            .map(stay -> new MapCityContext(
                stay.city(), catalog.center(stay.city()), List.of(), List.of(), List.of(), List.of()))
            .toList();
        return PlanningContext.of(
            requirements, new MapPlanningContext(cities, true, "amap", "test"), catalog);
    }

    private TripRequirements beijing(int days, List<String> mustSee, List<String> avoid) {
        return requirements(List.of(new CityStay("北京", days)), mustSee, avoid, "normal", null);
    }

    @Test
    void buildsBalancedDaysWithSharedHotelMealsAndShortlists() {
        CandidateCatalog catalog = beijingCatalog(12);
        RouteSkeleton skeleton = builder.build(context(beijing(3, List.of(), List.of()), catalog));

        assertThat(skeleton.safeDays()).hasSize(3);
        assertThat(skeleton.deterministicScore()).isGreaterThan(0);
        assertThat(skeleton.strategyNote()).contains("算法骨架");
        Set<String> hotels = new HashSet<>();
        for (DaySkeleton day : skeleton.safeDays()) {
            assertThat(day.city()).isEqualTo("北京");
            assertThat(day.minStops()).isEqualTo(2);
            assertThat(day.maxStops()).isEqualTo(4);
            assertThat(day.safeShortlist()).isNotEmpty().hasSizeLessThanOrEqualTo(8);
            assertThat(day.safeMealPoiIds()).hasSize(2);
            assertThat(day.safeZoneName()).isNotBlank();
            assertThat(day.safeThemeHint()).isNotBlank();
            assertThat(day.safeThemeHint().length()).isLessThanOrEqualTo(10);
            assertThat(day.safeShortlist()).allMatch(id -> "北京".equals(catalog.cityOfAttraction(id)));
            hotels.add(day.hotelId());
        }
        assertThat(hotels).hasSize(1);

        PlannedRoute greedy = builder.greedyRoute(skeleton);
        assertThat(greedy.strategyId()).isEqualTo("hybrid-algo");
        assertThat(greedy.safeDays()).hasSize(3);
        Set<String> used = new HashSet<>();
        for (PlannedDay day : greedy.safeDays()) {
            assertThat(day.safeStops().size()).isBetween(2, 4);
            day.safeStops().forEach(stop -> assertThat(used.add(stop.poiId())).isTrue());
            assertThat(day.safeMealPoiIds()).hasSize(2);
        }
    }

    @Test
    void locksMustSeeAttractionIntoShortlistAndGreedyRoute() {
        CandidateCatalog catalog = beijingCatalog(12);
        RouteSkeleton skeleton = builder.build(context(beijing(2, List.of("景点1号"), List.of()), catalog));
        String mustSeeId = catalog.attractionIds("北京").stream()
            .filter(id -> "景点1号".equals(catalog.attraction(id).orElseThrow().name()))
            .findFirst()
            .orElseThrow();

        assertThat(skeleton.safeDays()).anyMatch(day -> day.safeLocked().contains(mustSeeId));
        PlannedRoute greedy = builder.greedyRoute(skeleton);
        assertThat(greedy.safeDays())
            .flatExtracting(day -> day.safeStops().stream().map(stop -> stop.poiId()).toList())
            .contains(mustSeeId);
    }

    @Test
    void relaxedOrElderlyTripUsesTwoStopsPerDay() {
        CandidateCatalog catalog = beijingCatalog(12);
        TripRequirements relaxed = requirements(
            List.of(new CityStay("北京", 2)), List.of(), List.of(), "relaxed", null);
        RouteSkeleton relaxedSkeleton = builder.build(context(relaxed, catalog));
        assertThat(relaxedSkeleton.safeDays()).allMatch(day -> day.minStops() == 2 && day.maxStops() == 2);
        assertThat(builder.greedyRoute(relaxedSkeleton).safeDays())
            .allMatch(day -> day.safeStops().size() == 2);

        TripRequirements elderly = requirements(
            List.of(new CityStay("北京", 2)), List.of(), List.of(), "normal", "带老人");
        RouteSkeleton elderlySkeleton = builder.build(context(elderly, catalog));
        assertThat(elderlySkeleton.safeDays()).allMatch(day -> day.maxStops() == 2);
        assertThat(builder.greedyRoute(elderlySkeleton).safeDays())
            .allMatch(day -> day.safeStops().size() <= 2);
    }

    @Test
    void avoidedAttractionNeverAppearsInSkeletonOrGreedyRoute() {
        CandidateCatalog catalog = beijingCatalog(12);
        RouteSkeleton skeleton = builder.build(context(beijing(2, List.of(), List.of("景点2号")), catalog));
        String avoidedId = catalog.attractionIds("北京").stream()
            .filter(id -> "景点2号".equals(catalog.attraction(id).orElseThrow().name()))
            .findFirst()
            .orElseThrow();

        assertThat(skeleton.safeDays()).allMatch(day -> !day.safeShortlist().contains(avoidedId));
        PlannedRoute greedy = builder.greedyRoute(skeleton);
        assertThat(greedy.safeDays())
            .flatExtracting(day -> day.safeStops().stream().map(stop -> stop.poiId()).toList())
            .doesNotContain(avoidedId);
    }

    @Test
    void remoteMustSeeGetsADedicatedSingleStopDay() {
        CandidateCatalog catalog = beijingCatalog(12);
        catalog.addAttraction("北京", poi("八达岭长城", "4.9", 116.0, 40.36));
        RouteSkeleton skeleton = builder.build(context(beijing(2, List.of("八达岭长城"), List.of()), catalog));
        String remoteId = catalog.attractionIds("北京").stream()
            .filter(id -> "八达岭长城".equals(catalog.attraction(id).orElseThrow().name()))
            .findFirst()
            .orElseThrow();

        DaySkeleton remoteDay = skeleton.safeDays().stream()
            .filter(DaySkeleton::remoteDay)
            .findFirst()
            .orElseThrow();
        assertThat(remoteDay.minStops()).isEqualTo(1);
        assertThat(remoteDay.maxStops()).isEqualTo(1);
        assertThat(remoteDay.safeLocked()).containsExactly(remoteId);

        PlannedRoute greedy = builder.greedyRoute(skeleton);
        PlannedDay greedyRemote = greedy.safeDays().stream()
            .filter(day -> day.dayIndex() == remoteDay.dayIndex())
            .findFirst()
            .orElseThrow();
        assertThat(greedyRemote.safeStops()).hasSize(1);
        assertThat(greedyRemote.safeStops().getFirst().poiId()).isEqualTo(remoteId);
    }

    @Test
    void shortlistsNeverCrossCityBoundaries() {        CandidateCatalog catalog = cityCatalog("北京", new MapPoint(116.4, 39.9), 8, "北京景点");
        CandidateCatalog shanghai = cityCatalog("上海", new MapPoint(121.47, 31.23), 8, "上海景点");
        for (String id : shanghai.attractionIds("上海")) {
            catalog.addAttraction("上海", shanghai.attraction(id).orElseThrow());
        }
        for (String id : shanghai.hotelIds("上海")) {
            catalog.addHotel("上海", shanghai.hotel(id).orElseThrow());
        }
        for (String id : shanghai.restaurantIds("上海")) {
            catalog.addRestaurant("上海", shanghai.restaurant(id).orElseThrow());
        }
        TripRequirements requirements = requirements(
            List.of(new CityStay("北京", 1), new CityStay("上海", 2)),
            List.of(), List.of(), "normal", null);
        RouteSkeleton skeleton = builder.build(context(requirements, catalog));

        assertThat(skeleton.safeDays()).hasSize(3);
        for (DaySkeleton day : skeleton.safeDays()) {
            assertThat(day.safeShortlist())
                .allMatch(id -> day.city().equals(catalog.cityOfAttraction(id)));
        }
        assertThat(skeleton.safeDays().stream().filter(DaySkeleton::transferDay).count()).isEqualTo(1);
    }

    @Test
    void doesNotCrashWhenOneCityHasNoCandidates() {
        // 例如把省份当城市：云南的候选全被距离/类型过滤后，不能抛 IndexOutOfBounds。
        CandidateCatalog catalog = beijingCatalog(6);
        TripRequirements requirements = requirements(
            List.of(new CityStay("北京", 1), new CityStay("云南", 1)),
            List.of(), List.of(), "normal", null);

        RouteSkeleton skeleton = builder.build(context(requirements, catalog));

        assertThat(skeleton.safeDays()).hasSize(2);
        assertThat(skeleton.safeDays().get(1).city()).isEqualTo("云南");
    }

    @Test
    void allRemoteCityFallsBackToRemoteDays() {
        CandidateCatalog catalog = new CandidateCatalog();
        MapPoint center = new MapPoint(116.4, 39.9);
        catalog.center("北京", center);
        catalog.addAttraction("北京", poi("八达岭长城", "4.8", 116.0, 40.36));
        catalog.addHotel("北京", poi("北京饭店", "4.8", center.longitude(), center.latitude()));
        catalog.addRestaurant("北京", poi("午餐铺", "4.5", center.longitude() + 0.001, center.latitude()));
        catalog.addRestaurant("北京", poi("晚餐铺", "4.6", center.longitude() - 0.001, center.latitude()));
        TripRequirements requirements = requirements(
            List.of(new CityStay("北京", 1)), List.of(), List.of(), "normal", null);

        RouteSkeleton skeleton = builder.build(context(requirements, catalog));

        DaySkeleton day = skeleton.safeDays().getFirst();
        assertThat(day.remoteDay()).isTrue();
        assertThat(day.minStops()).isEqualTo(1);
        assertThat(day.maxStops()).isEqualTo(1);
        assertThat(day.safeShortlist()).isNotEmpty();
    }
}
