package com.zkry.poi.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * POI 可预订商品 SKU（景点门票 / 酒店房型），对应 t_poi_sku 表。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_poi_sku")
public class PoiSkuEntity extends BaseEntity {

    private Long poiId;

    private String skuName;

    /**
     * SKU 类型：TICKET（门票） / ROOM（房型）。
     */
    private String skuType;

    private BigDecimal price;

    private Integer totalStock;

    private Integer availableStock;

    /**
     * 乐观锁版本号，用于并发扣减库存防超卖。
     */
    private Integer version;

    /**
     * 状态：1 在售，0 停售。
     */
    private Integer status;
}
