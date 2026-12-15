package com.zkry.trip.dto;

import com.zkry.map.dto.MapPoi;
import java.util.List;

/**
 * 行程局部调整请求。
 *
 * <p>支持完全脱离 AI 的确定性调整：
 * - update_plan / recalculate / remove_attraction / move_attraction / swap_days / add_attraction / add_poi / replace_hotel；
 * - optimize_day_route：按高德坐标 2-opt 一键顺路重排当天景点；
 * - reorder_day_attractions：按用户拖拽后的 order_indices 重排当天顺序并重算真实站间交通与时间轴；
 * - swap_similar_poi：同片区 5km 内秒换一个未去过的精选景点；
 * - ai_adjust / apply_ops：AI 调整或 ReAct 白名单操作落盘。
 */
public record TripPlanAdjustRequest(
    TripPlan plan,
    String action,
    Integer day_index,
    Integer item_index,
    Integer target_day_index,
    String keyword,
    String instruction,
    Integer budget,
    MapPoi poi,
    List<AiAdjustOp> ops,
    List<Integer> order_indices
) {
    /** 兼容旧 10 参数构造。 */
    public TripPlanAdjustRequest(
        TripPlan plan,
        String action,
        Integer day_index,
        Integer item_index,
        Integer target_day_index,
        String keyword,
        String instruction,
        Integer budget,
        MapPoi poi,
        List<AiAdjustOp> ops
    ) {
        this(plan, action, day_index, item_index, target_day_index, keyword, instruction, budget, poi, ops, null);
    }
}
