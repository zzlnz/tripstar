package com.zkry.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zkry.order.domain.BookingOrderEntity;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface BookingOrderMapper extends BaseMapper<BookingOrderEntity> {

    /**
     * 条件更新（CAS）：仅当订单处于预期状态且未超时时流转至已支付。
     *
     * @return 1 表示支付状态写入成功；0 表示状态已并发变更或已超时
     */
    int markPaidIfPending(
        @Param("orderId") Long orderId,
        @Param("expectedStatus") String expectedStatus,
        @Param("targetStatus") String targetStatus,
        @Param("payTime") LocalDateTime payTime,
        @Param("payTradeNo") String payTradeNo
    );

    /**
     * 条件更新（CAS）：按预期状态原子流转订单状态并记录原因（取消 / 退款 / 超时关单）。
     *
     * @return 1 表示抢占状态变更权成功；0 表示状态已并发变更
     */
    int transitionStatusWithReason(
        @Param("orderId") Long orderId,
        @Param("expectedStatus") String expectedStatus,
        @Param("targetStatus") String targetStatus,
        @Param("cancelReason") String cancelReason
    );
}
