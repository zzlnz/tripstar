package com.zkry.trip.dto;

public record Hotel(
    String name,
    String address,
    Location location,
    String price_range,
    String rating,
    String distance,
    String type,
    Integer estimated_cost,
    String image_url,
    String chain_brand,
    String hotel_tier
) {
    /** 兼容旧 9 参构造。 */
    public Hotel(
        String name,
        String address,
        Location location,
        String price_range,
        String rating,
        String distance,
        String type,
        Integer estimated_cost,
        String image_url
    ) {
        this(name, address, location, price_range, rating, distance, type, estimated_cost, image_url, "", "");
    }
}
