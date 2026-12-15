package com.zkry.order.dto;

import com.zkry.order.domain.BookingOrderItemEntity;
import com.zkry.trip.dto.TripPlan;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;

public final class OrderDtos {

    private OrderDtos() {
    }

    @Data
    public static class BookingPreviewRequest {
        private Long tripPlanId;
        private TripPlan plan;
        private BigDecimal targetBudget;
    }

    @Data
    public static class BookingPreviewItemVO {
        private int dayIndex;
        private String useDate;
        private Long poiId;
        private String poiName;
        private Long skuId;
        private String skuName;
        private String skuType;
        private BigDecimal unitPrice;
        private int availableStock;
        private int suggestedQuantity;
        private boolean selected;
    }

    @Data
    public static class BookingPreviewVO {
        private Long tripPlanId;
        private String tripTitle;
        private BigDecimal totalAmount;
        private BigDecimal targetBudget;
        private List<BookingPreviewItemVO> items;
        private List<String> unmatchedItems;
    }

    @Data
    public static class BookingCreateItemInput {
        private Long skuId;
        private String useDate;
        private Integer quantity;
    }

    @Data
    public static class BookingCreateRequest {
        private Long tripPlanId;
        private String tripTitle;
        private String idempotencyKey;
        private String contactName;
        private String contactPhone;
        private List<BookingCreateItemInput> items;
    }

    @Data
    public static class CancelOrderRequest {
        private String reason;
    }

    @Data
    public static class BookingOrderVO {
        private Long id;
        private String orderNo;
        private Long userId;
        private Long tripPlanId;
        private String tripTitleSnapshot;
        private String contactName;
        private String contactPhone;
        private BigDecimal totalAmount;
        private String status;
        private LocalDateTime expireTime;
        private LocalDateTime payTime;
        private String payTradeNo;
        private String cancelReason;
        private LocalDateTime createTime;
        private List<BookingOrderItemEntity> items;
    }
}
