package com.zkry.trip.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import java.util.List;
import org.junit.jupiter.api.Test;

class TripPlanValidatorTest {

    private final TripPlanValidator validator = new TripPlanValidator();

    @Test
    void calculateBudgetCountsUnverifiedTicketsSeparatelyAndExcludesNullFromTotal() {
        Location loc = new Location(116.4, 39.9);
        Attraction verified = new Attraction(
            "故宫博物院", "东城区", loc, 120, "", "博物馆", 4.9, "",
            40, "09:00", "11:00", null, "08:30-16:30", "",
            "web_live", true, "提前预约", "周一闭馆",
            "seasonal", "11-3月淡季¥40", "故宫小程序", "2026-12-13"
        );
        Attraction unknownNull = new Attraction(
            "某神秘园区", "朝阳区", loc, 90, "", "景点", 4.5, "",
            null, "14:00", "15:30", null, "", "",
            "unknown", null, "", "",
            "unknown", "", "", ""
        );
        Attraction free = new Attraction(
            "南锣鼓巷", "东城区", loc, 60, "", "街区", 4.6, "",
            0, "16:00", "17:00", null, "全天", "",
            "free_rule", false, "", "",
            "free", "开放公共场所", "", ""
        );
        Hotel hotel = new Hotel("全季酒店", "东城区", loc, "¥350/晚", "4.7", "1km", "中端舒适", 350, "");
        DayPlan day = new DayPlan("2026-12-20", 0, "北京", false, "", "Day 1", "公共交通", "中端舒适",
            hotel, List.of(verified, unknownNull, free), List.of());

        Budget budget = validator.calculateBudget(List.of(day), "公共交通");

        assertEquals(40, budget.total_attractions());
        assertEquals(1, budget.unverified_ticket_count());
        assertEquals(350, budget.total_hotels());
        assertEquals(45, budget.total_transportation());
        assertEquals(435, budget.total());
    }
}
