package com.zkry.trip.dto;

import com.zkry.map.dto.MapPoi;
import java.util.List;

/**
 * 景点 / 餐饮 / 住宿多方向智能替换推荐 DTO。
 */
public final class AlternativeDtos {

    private AlternativeDtos() {
    }

    public record AlternativeRequest(
        TripPlan plan,
        Integer day_index,
        String target_type,
        Integer item_index,
        String meal_type,
        String direction,
        List<String> exclude_names
    ) {
    }

    public record DirectionOption(
        String key,
        String label,
        String description
    ) {
    }

    public record AlternativeOption(
        String name,
        String address,
        Location location,
        String category,
        String rating,
        Integer estimated_price,
        Integer price_delta,
        Double distance_km,
        String distance_text,
        String reason,
        String image_url,
        String open_time,
        String chain_brand,
        String hotel_tier,
        MapPoi raw_poi
    ) {
    }

    public record AlternativeResponse(
        String target_type,
        String direction,
        String current_name,
        List<DirectionOption> directions,
        List<AlternativeOption> options
    ) {
    }
}
