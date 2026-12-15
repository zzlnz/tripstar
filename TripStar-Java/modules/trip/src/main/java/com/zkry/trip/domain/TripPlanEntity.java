package com.zkry.trip.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zkry.common.mybatis.domain.BaseEntity;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 持久化行程主表实体（对应 t_trip_plan）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_trip_plan")
public class TripPlanEntity extends BaseEntity {

    private String planUid;

    private Long userId;

    private String title;

    private String city;

    private String citiesJson;

    private LocalDate startDate;

    private LocalDate endDate;

    private Integer totalDays;

    private BigDecimal targetBudget;

    private BigDecimal estimatedCost;

    /**
     * 来源模式：MANUAL / AI_FREE / RULE_FALLBACK。
     */
    private String sourceMode;

    private String strategyUsed;

    private Integer reviewScore;

    private String planJson;

    private String reviewJson;
}
