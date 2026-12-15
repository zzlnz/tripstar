package com.zkry.trip.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 行程每日结构化明细表实体（对应 t_trip_day_item），用于关联本地 POI 与 SKU。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_trip_day_item")
public class TripDayItemEntity extends BaseEntity {

    private Long tripPlanId;

    private Integer dayIndex;

    /**
     * 明细类型：ATTRACTION / HOTEL / MEAL。
     */
    private String itemType;

    private Long poiId;

    private Long skuId;

    private String itemName;

    private String startTime;

    private String endTime;

    private BigDecimal estimatedCost;

    private Integer sortOrder;
}
