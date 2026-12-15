package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TicketPriceCatalogTest {

    private final TicketPriceCatalog catalog = new TicketPriceCatalog();

    @Test
    void recognizesOpenPublicPlacesAsFreeAndUnknownPaidSpotsAsNull() {
        assertThat(catalog.lookup("杭州", "清河坊历史文化特色街区", "风景名胜;风景名胜").price()).isZero();
        assertThat(catalog.lookup("杭州", "五柳巷历史街区", "风景名胜").price()).isZero();
        assertThat(catalog.lookup("杭州", "鼓楼", "风景名胜;古迹").price()).isZero();
        assertThat(catalog.lookup("杭州", "小河直街历史文化街区", "风景名胜").price()).isZero();
        assertThat(catalog.lookup("厦门", "沙坡尾艺术西区", "风景名胜").price()).isZero();

        TicketPriceCatalog.Price palace = catalog.lookup("北京", "故宫博物院", "博物馆");
        assertThat(palace.price()).isNull();
        assertThat(palace.source()).isEqualTo("unknown");

        TicketPriceCatalog.Price unknownPark = catalog.lookup("西安", "大雁塔文化休闲景区", "风景名胜");
        assertThat(unknownPark.price()).isNull();
        assertThat(unknownPark.source()).isEqualTo("unknown");
    }

    @Test
    void estimatesHotelPriceByStarAndCityTier() {
        int bjFiveStar = catalog.estimateHotelNightlyPrice("北京", "北京香格里拉酒店", "住宿服务;五星级宾馆", 450);
        int hzBudget = catalog.estimateHotelNightlyPrice("杭州", "汉庭酒店(西湖店)", "住宿服务;经济型连锁酒店", 450);
        assertThat(bjFiveStar).isGreaterThan(900);
        assertThat(hzBudget).isBetween(180, 260);
    }
}
