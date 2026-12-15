package com.zkry.trip.dto;

/**
 * 手动调整行程后的时间轴提示。
 *
 * <p>只描述确定性重排发现的问题，不阻塞行程修改：用户可以接受提示后继续手动调整。
 */
public record TripTimelineWarning(
    String code,
    Integer day_index,
    String message
) {
}
