package com.zkry.order.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 旅游预订主订单实体（对应 t_booking_order）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_booking_order")
public class BookingOrderEntity extends BaseEntity {

    private String orderNo;

    private Long userId;

    private Long tripPlanId;

    private String tripTitleSnapshot;

    private String idempotencyKey;

    private String contactName;

    private String contactPhone;

    private BigDecimal totalAmount;

    /**
     * 状态机：PENDING_PAY / PAID / CANCELLED / REFUNDED / CLOSED。
     */
    private String status;

    private LocalDateTime expireTime;

    private LocalDateTime payTime;

    private String payTradeNo;

    private String cancelReason;
}
