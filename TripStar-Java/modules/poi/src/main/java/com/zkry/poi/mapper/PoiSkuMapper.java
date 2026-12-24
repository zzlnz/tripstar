package com.zkry.poi.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zkry.poi.domain.PoiSkuEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PoiSkuMapper extends BaseMapper<PoiSkuEntity> {

    /**
     * 乐观锁 CAS 原子扣减库存，防止高并发超卖。
     *
     * @return 1 表示扣减成功，0 表示版本冲突或库存不足
     */
    int deductStockWithVersion(
        @Param("skuId") Long skuId,
        @Param("quantity") int quantity,
        @Param("version") int version
    );

    /**
     * 取消订单 / 退款 / 超时关单时回补库存。
     */
    int restoreStock(@Param("skuId") Long skuId, @Param("quantity") int quantity);

    /**
     * 后台更新 SKU（乐观锁 version CAS，防止并发下单扣库存被覆盖）。
     */
    int updateSkuWithVersion(
        @Param("sku") PoiSkuEntity sku,
        @Param("expectedVersion") int expectedVersion
    );
}
