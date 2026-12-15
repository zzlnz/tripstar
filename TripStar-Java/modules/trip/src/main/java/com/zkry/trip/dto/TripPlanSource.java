package com.zkry.trip.dto;

/** 行程参考来源：只做展示，不参与后续计算。 */
public record TripPlanSource(String type, String label, String detail) {
}
