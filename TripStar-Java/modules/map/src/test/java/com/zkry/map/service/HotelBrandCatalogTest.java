package com.zkry.map.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog.BrandMatch;
import com.zkry.map.service.HotelBrandCatalog.Tier;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class HotelBrandCatalogTest {

    @Test
    void distinguishesSubBrandsFromBaseBrandsAccurately() {
        Optional<BrandMatch> atourS = HotelBrandCatalog.matchBrand("亚朵S酒店(杭州西湖店)");
        assertThat(atourS).isPresent();
        assertThat(atourS.get().canonicalBrand()).isEqualTo("亚朵S");
        assertThat(atourS.get().tier()).isEqualTo(Tier.UPPER_MID);

        Optional<BrandMatch> atour = HotelBrandCatalog.matchBrand("亚朵酒店(观前街店)");
        assertThat(atour).isPresent();
        assertThat(atour.get().canonicalBrand()).isEqualTo("亚朵");
        assertThat(atour.get().tier()).isEqualTo(Tier.MID);

        Optional<BrandMatch> crystalOrange = HotelBrandCatalog.matchBrand("桔子水晶酒店(上海外滩店)");
        assertThat(crystalOrange).isPresent();
        assertThat(crystalOrange.get().canonicalBrand()).isEqualTo("桔子水晶");
        assertThat(crystalOrange.get().tier()).isEqualTo(Tier.UPPER_MID);

        Optional<BrandMatch> orange = HotelBrandCatalog.matchBrand("桔子酒店(南京路店)");
        assertThat(orange).isPresent();
        assertThat(orange.get().canonicalBrand()).isEqualTo("桔子");
        assertThat(orange.get().tier()).isEqualTo(Tier.MID);

        Optional<BrandMatch> homeinnBiz = HotelBrandCatalog.matchBrand("如家商旅酒店(北京国贸店)");
        assertThat(homeinnBiz).isPresent();
        assertThat(homeinnBiz.get().canonicalBrand()).isEqualTo("如家商旅");
        assertThat(homeinnBiz.get().tier()).isEqualTo(Tier.MID);

        Optional<BrandMatch> homeinn = HotelBrandCatalog.matchBrand("如家酒店(火车站店)");
        assertThat(homeinn).isPresent();
        assertThat(homeinn.get().canonicalBrand()).isEqualTo("如家");
        assertThat(homeinn.get().tier()).isEqualTo(Tier.BUDGET);

        Optional<BrandMatch> sevenDays = HotelBrandCatalog.matchBrand("七天连锁酒店");
        assertThat(sevenDays).isPresent();
        assertThat(sevenDays.get().canonicalBrand()).isEqualTo("7天");
        assertThat(sevenDays.get().tier()).isEqualTo(Tier.BUDGET);

        Optional<BrandMatch> lifeng = HotelBrandCatalog.matchBrand("丽枫酒店(春熙路店)");
        assertThat(lifeng).isPresent();
        assertThat(lifeng.get().canonicalBrand()).isEqualTo("麗枫");
        assertThat(lifeng.get().tier()).isEqualTo(Tier.MID);

        Optional<BrandMatch> ritz = HotelBrandCatalog.matchBrand("上海浦东丽思卡尔顿酒店");
        assertThat(ritz).isPresent();
        assertThat(ritz.get().canonicalBrand()).isEqualTo("丽思卡尔顿");
        assertThat(ritz.get().tier()).isEqualTo(Tier.LUXURY);
    }

    @Test
    void calibratesEffectiveTierWhenBudgetIsTight() {
        assertThat(HotelBrandCatalog.resolveEffectiveTier("中端舒适", null, 3)).isEqualTo(Tier.MID);
        assertThat(HotelBrandCatalog.resolveEffectiveTier("中高端/高端", 4500, 3)).isEqualTo(Tier.UPPER_MID);
        // 预算只有 1200 元 3 天（单晚预算份额 ¥180），默认中端自动校准为平价/经济型
        assertThat(HotelBrandCatalog.resolveEffectiveTier("舒适型酒店", 1200, 3)).isEqualTo(Tier.BUDGET);
        // 奢华但预算仅 2000 元 3 天（单晚份额 ¥300），自动校准到中端防超支
        assertThat(HotelBrandCatalog.resolveEffectiveTier("奢华五星", 2000, 3)).isEqualTo(Tier.MID);
        assertThat(HotelBrandCatalog.resolveEffectiveTier("特色民宿", 1200, 3)).isEqualTo(Tier.HOMESTAY);
    }

    @Test
    void prioritizesMatchedChainOverIndependentHotel() {
        MapPoi jiHotel = new MapPoi("全季酒店(平江路店)", "", new MapPoint(120.6, 31.3), "", "4.7", "", "");
        MapPoi crystal = new MapPoi("桔子水晶酒店(观前街店)", "", new MapPoint(120.6, 31.3), "", "4.8", "", "");
        MapPoi unknown = new MapPoi("桐星国际酒店", "", new MapPoint(120.6, 31.3), "", "4.7", "", "");

        assertThat(HotelBrandCatalog.chainPriorityBucket(jiHotel, Tier.MID)).isEqualTo(0);
        assertThat(HotelBrandCatalog.chainPriorityBucket(crystal, Tier.MID)).isEqualTo(1);
        assertThat(HotelBrandCatalog.chainPriorityBucket(unknown, Tier.MID)).isEqualTo(3);

        assertThat(HotelBrandCatalog.centroidDistancePenaltyKm(jiHotel, Tier.MID))
            .isLessThan(HotelBrandCatalog.centroidDistancePenaltyKm(crystal, Tier.MID));
        assertThat(HotelBrandCatalog.centroidDistancePenaltyKm(crystal, Tier.MID))
            .isLessThan(HotelBrandCatalog.centroidDistancePenaltyKm(unknown, Tier.MID));
    }

    @Test
    void estimatesPriceWithinBrandTierBand() {
        assertThat(HotelBrandCatalog.estimateNightlyPrice("杭州", "汉庭酒店(西湖店)", "", null, "中端"))
            .isBetween(150, 250);
        assertThat(HotelBrandCatalog.estimateNightlyPrice("杭州", "亚朵酒店(西湖店)", "", null, "中端"))
            .isBetween(250, 450);
        assertThat(HotelBrandCatalog.estimateNightlyPrice("杭州", "桔子水晶酒店(西湖店)", "", null, "中端"))
            .isBetween(450, 900);
        assertThat(HotelBrandCatalog.estimateNightlyPrice("杭州", "杭州柏悦酒店", "", null, "中端"))
            .isGreaterThanOrEqualTo(900);
    }
}
