package com.zkry.trip.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;

public final class SavedTripDtos {

    private SavedTripDtos() {
    }

    @Data
    public static class SavedTripSummaryVO {
        private Long id;
        private String planUid;
        private String title;
        private String city;
        private LocalDate startDate;
        private LocalDate endDate;
        private Integer totalDays;
        private BigDecimal targetBudget;
        private BigDecimal estimatedCost;
        private String sourceMode;
        private String strategyUsed;
        private Integer reviewScore;
        private LocalDateTime createTime;
        private LocalDateTime updateTime;
    }

    @Data
    public static class SavedTripDetailVO extends SavedTripSummaryVO {
        private TripPlan plan;
        private Object review;
    }

    @Data
    public static class ManualTripDayInput {
        private String city;
        private List<Long> attractionIds;
        private Long hotelId;
        private List<Long> restaurantIds;
    }

    @Data
    public static class ManualTripCreateRequest {
        private String title;
        private String city;
        private String startDate;
        private BigDecimal targetBudget;
        private String transportation;
        private String accommodation;
        private List<ManualTripDayInput> days;
    }

    @Data
    public static class TripPlanSaveRequest {
        private String planUid;
        private String title;
        private BigDecimal targetBudget;
        private String sourceMode;
        private String strategyUsed;
        private TripPlan plan;
        private Object review;
    }
}
