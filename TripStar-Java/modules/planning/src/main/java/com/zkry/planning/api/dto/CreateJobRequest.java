package com.zkry.planning.api.dto;

import com.zkry.planning.domain.TripRequirements;

/** 直接创建规划任务：表单入口与「按新需求重新生成」共用。 */
public record CreateJobRequest(TripForm form, TripRequirements requirements) {
}
