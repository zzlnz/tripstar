package com.zkry.order.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 预订订单子项实体（对应 t_booking_order_item）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_booking_order_item")
public class BookingOrderItemEntity extends BaseEntity {

    private Long orderId;

    private Long poiId;

    private Long skuId;

    private String poiNameSnapshot;

    private String skuNameSnapshot;

    private String skuType;

    private LocalDate useDate;

    private BigDecimal unitPrice;

    private Integer quantity;

    private BigDecimal subtotalAmount;
}
