package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 父子景区合并：名称包含 + 类型族 + 2km + 评分/名称择优。 */
class PoiParentChildMergerTest {

    private MapPoi poi(String name, String type, String rating, double lng, double lat) {
        return new MapPoi(name, "地址", new MapPoint(lng, lat), type, rating, "", "");
    }

    @Test
    void mergesXihuWithXihuTaiziwanAndKeepsHigherRating() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("西湖", "风景名胜;公园", "4.6", 120.150, 30.270),
            poi("西湖-太子湾", "风景名胜;公园", "4.8", 120.145, 30.265)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("西湖-太子湾");
    }

    @Test
    void mergesPalaceMuseumWithPalaceAcrossAttractionTypes() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("故宫", "风景名胜", "4.8", 116.397, 39.917),
            poi("故宫博物院", "科教文化服务;博物馆", "4.9", 116.397, 39.916)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("故宫博物院");
    }

    @Test
    void keepsForbiddenCityAndJingshanBecauseNamesAreNotNested() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("故宫", "风景名胜", "4.9", 116.397, 39.917),
            poi("景山公园", "风景名胜;公园", "4.6", 116.396, 39.925)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("故宫", "景山公园");
    }

    @Test
    void doesNotMergeBeyondTwoKilometers() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("西湖", "风景名胜;公园", "4.9", 120.150, 30.270),
            poi("西湖-太子湾", "风景名胜;公园", "4.8", 120.150, 30.300)
        ));

        assertThat(merged).hasSize(2);
    }

    @Test
    void doesNotMergeDifferentTypeFamilies() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("西湖", "风景名胜;公园", "4.9", 120.150, 30.270),
            poi("西湖天地", "购物服务;购物中心;商场", "4.7", 120.148, 30.268)
        ));

        assertThat(merged).hasSize(2);
    }

    @Test
    void keepsShorterNameWhenRatingIsTied() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("故宫", "风景名胜", "4.8", 116.397, 39.917),
            poi("故宫博物院", "科教文化服务;博物馆", "4.8", 116.397, 39.916)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("故宫");
    }

    @Test
    void protectsMustSeeFromHigherRatedParent() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("故宫", "风景名胜", "4.9", 116.397, 39.917),
            poi("故宫博物院", "科教文化服务;博物馆", "4.5", 116.397, 39.916)
        ), Set.of("故宫博物院"));

        assertThat(merged).extracting(MapPoi::name).containsExactly("故宫博物院");
    }

    @Test
    void doesNotUseGenericShortNameAsParent() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("公园", "风景名胜;公园", "4.9", 116.397, 39.917),
            poi("人民公园", "风景名胜;公园", "4.6", 116.397, 39.916)
        ));

        assertThat(merged).hasSize(2);
    }

    @Test
    void mergesSemanticVariantWithSamePrefixAndSuffix() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("越秀公园", "风景名胜;公园", "4.8", 113.260, 23.130),
            poi("越秀山公园", "风景名胜;公园", "4.6", 113.261, 23.131)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("越秀公园");
    }

    @Test
    void doesNotMergeSimilarNamesWithDifferentSuffixes() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("人民公园", "风景名胜;公园", "4.8", 113.260, 23.130),
            poi("人民广场", "风景名胜;广场", "4.6", 113.261, 23.131)
        ));

        assertThat(merged).hasSize(2);
    }

    @Test
    void doesNotMergeWhenLocationIsMissing() {
        MapPoi noLocation = new MapPoi("西湖", "地址", null, "风景名胜;公园", "4.9", "", "");

        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            noLocation,
            poi("西湖-太子湾", "风景名胜;公园", "4.8", 120.145, 30.265)
        ));

        assertThat(merged).hasSize(2);
    }

    @Test
    void mergesUltraNearSamePrefixScenicSitesLikeLingyinTempleAndFeilaifeng() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("灵隐寺", "风景名胜;寺庙", "4.8", 120.101, 30.241),
            poi("灵隐飞来峰景区", "风景名胜;风景名胜", "4.7", 120.1012, 30.2411)
        ), Set.of("灵隐寺"));

        assertThat(merged).extracting(MapPoi::name).containsExactly("灵隐寺");
    }

    @Test
    void mergesUmbrellaScenicZoneWithHyphenatedSubSiteWithinFourPointFiveKm() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("西湖风景名胜区", "风景名胜;公园", "4.9", 120.150, 30.250),
            poi("杭州西湖风景名胜区-太子湾公园", "风景名胜;公园", "4.8", 120.145, 30.223)
        ));

        assertThat(merged).hasSize(1);
    }

    @Test
    void mergesSameMuseumBranchesAcrossCityLikeShenzhenMuseum() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("深圳博物馆金田路馆", "科教文化服务;博物馆", "4.8", 114.061, 22.546),
            poi("深圳博物馆新馆", "科教文化服务;博物馆", "4.7", 114.060, 22.615)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("深圳博物馆金田路馆");
    }

    @Test
    void mergesZhejiangMuseumGushanAndZhijiangBranches() {
        List<MapPoi> merged = PoiParentChildMerger.merge(List.of(
            poi("浙江省博物馆孤山馆区", "科教文化服务;博物馆", "4.7", 120.144, 30.252),
            poi("浙江省博物馆之江馆区", "风景名胜;风景名胜", "4.9", 120.088, 30.142)
        ));

        assertThat(merged).extracting(MapPoi::name).containsExactly("浙江省博物馆之江馆区");
    }
}
