package com.zkry.planning.planning;

import com.zkry.planning.domain.PlannedRoute;

/** 规划策略：只负责「选什么、怎么分天」，不负责预算/天气/文案。 */
public interface PlanningStrategy {

    String id();

    PlannedRoute plan(PlanningContext context);
}
