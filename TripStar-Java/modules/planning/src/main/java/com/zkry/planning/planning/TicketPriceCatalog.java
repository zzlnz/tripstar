package com.zkry.planning.planning;

import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.trip.service.LiveTravelFactService;
import org.springframework.stereotype.Component;

/**
 * 门票/住宿参考辅助：景点门票不再读任何静态本地价表或猜 ¥60，仅识别明确免费公共场所，
 * 其余交由 LiveTravelFactService 联网实时核价；无法核实时显式标为 unknown（票价以官方为准）。
 */
@Component
public class TicketPriceCatalog {

    public record Price(Integer price, String source) {
    }

    public Price lookup(String city, String name, String type) {
        if (LiveTravelFactService.isClearlyFreePublicPlace(name, type)) {
            return new Price(0, "free_rule");
        }
        return new Price(null, "unknown");
    }

    /**
     * 高德酒店无真实均价时，统一通过 4 档连锁品牌目录与城市消费分级估算合理每晚房价。
     */
    public int estimateHotelNightlyPrice(String city, String hotelName, String hotelType, int fallbackMid) {
        if (HotelBrandCatalog.matchBrand(hotelName).isPresent()
            || (hotelType != null && !hotelType.isBlank())
            || (hotelName != null && (hotelName.contains("五星") || hotelName.contains("豪华")
                || hotelName.contains("四星") || hotelName.contains("经济")))) {
            return HotelBrandCatalog.estimateNightlyPrice(city, hotelName, hotelType, null, "");
        }
        return fallbackMid;
    }
}
