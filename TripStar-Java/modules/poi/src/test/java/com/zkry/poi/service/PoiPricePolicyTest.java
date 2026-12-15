package com.zkry.poi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.poi.domain.PoiEntity;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert;
import com.zkry.poi.mapper.PoiMapper;
import com.zkry.poi.mapper.PoiSkuMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PoiPricePolicyTest {

    @Test
    @DisplayName("自动沉淀无实价的景点入库时 refPrice 保持 null，不编造 50 元假价")
    void upsertKnowledgePoiWithoutPriceKeepsNullRefPrice() {
        PoiMapper poiMapper = mock(PoiMapper.class);
        PoiSkuMapper skuMapper = mock(PoiSkuMapper.class);
        PoiCacheService cacheService = mock(PoiCacheService.class);
        AmapMapContextService amapService = mock(AmapMapContextService.class);
        PoiService service = new PoiService(poiMapper, skuMapper, cacheService, amapService);

        when(poiMapper.selectOne(any())).thenReturn(null);

        PoiEntity saved = service.upsertKnowledgePoi(new KnowledgePoiUpsert(
            "B_UNVERIFIED_1", "深圳", "KK one时尚潮流购物中心", PoiService.CAT_ATTRACTION, "shopping",
            "福田区滨河大道", BigDecimal.valueOf(114.03), BigDecimal.valueOf(22.52),
            BigDecimal.valueOf(4.7), "10:00-22:00", 1, 90,
            null, "购物中心", "", "潮流逛街",
            "", "", "", "", "", BigDecimal.valueOf(70.0), "amap"
        ));

        assertThat(saved).isNotNull();
        assertThat(saved.getRefPrice()).isNull();
        verify(skuMapper, never()).insert(any(PoiSkuEntity.class));
    }

    @Test
    @DisplayName("高德自动拉取无真实价格的非免费景点时 refPrice 为 null 且不创建 50 元假门票 SKU")
    void upsertFromAmapPoiWithoutRealCostDoesNotFabricate50YuanPriceOrSku() {
        PoiMapper poiMapper = mock(PoiMapper.class);
        PoiSkuMapper skuMapper = mock(PoiSkuMapper.class);
        PoiCacheService cacheService = mock(PoiCacheService.class);
        AmapMapContextService amapService = mock(AmapMapContextService.class);
        PoiService service = new PoiService(poiMapper, skuMapper, cacheService, amapService);

        when(poiMapper.selectOne(any())).thenReturn(null);
        when(poiMapper.selectCount(any())).thenReturn(0L);

        MapPoi unpricedPoi = new MapPoi(
            "深圳某艺术展馆", "南山区深南大道", new MapPoint(113.94, 22.54),
            "风景名胜;展览", "4.6", "", "", "10:00-18:00", "10:00-18:00", true,
            "B_AMAP_NO_PRICE", -1.0, "", ""
        );
        service.upsertFromAmapPoi("深圳", PoiService.CAT_ATTRACTION, unpricedPoi);

        ArgumentCaptor<PoiEntity> captor = ArgumentCaptor.forClass(PoiEntity.class);
        verify(poiMapper).insert(captor.capture());
        assertThat(captor.getValue().getRefPrice()).isNull();
        assertThat(captor.getValue().getDescription()).doesNotContain("系统估算价");
        verify(skuMapper, never()).insert(any(PoiSkuEntity.class));
    }

    @Test
    @DisplayName("高德自动拉取包含真实参考价时保留该参考价")
    void upsertFromAmapPoiWithRealCostPreservesRealPrice() {
        PoiMapper poiMapper = mock(PoiMapper.class);
        PoiSkuMapper skuMapper = mock(PoiSkuMapper.class);
        PoiCacheService cacheService = mock(PoiCacheService.class);
        AmapMapContextService amapService = mock(AmapMapContextService.class);
        PoiService service = new PoiService(poiMapper, skuMapper, cacheService, amapService);

        when(poiMapper.selectOne(any())).thenReturn(null);
        when(poiMapper.selectCount(any())).thenReturn(0L);

        MapPoi pricedPoi = new MapPoi(
            "Silver spoon 银勺", "香蜜湖街道特发小区", new MapPoint(114.02, 22.54),
            "餐饮服务;咖啡厅", "4.5", "", "", "10:00-19:00", "10:00-19:00", true,
            "B_AMAP_PRICED", 51.0, "", "咖啡"
        );
        service.upsertFromAmapPoi("深圳", PoiService.CAT_ATTRACTION, pricedPoi);

        ArgumentCaptor<PoiEntity> captor = ArgumentCaptor.forClass(PoiEntity.class);
        verify(poiMapper).insert(captor.capture());
        assertThat(captor.getValue().getRefPrice()).isEqualByComparingTo("51.00");
    }
}
