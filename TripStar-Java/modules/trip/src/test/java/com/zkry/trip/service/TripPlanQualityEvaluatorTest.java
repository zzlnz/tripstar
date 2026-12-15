package com.zkry.trip.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripQualityReview;
import com.zkry.trip.dto.WeatherInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

class TripPlanQualityEvaluatorTest {

    private final TripPlanQualityEvaluator evaluator = new TripPlanQualityEvaluator();

    @Test
    void detectsMondayMuseumClosureAndImprovesWhenSwappedToPark() {
        Hotel atour = new Hotel("亚朵酒店(王府井店)", "王府井", new Location(116.412, 39.914),
            "¥420/晚", "4.8", "市中心", "中端舒适", 420, "", "亚朵", "中端");
        DayPlan mondayBad = new DayPlan("2026-12-14", 0, "北京", false, "", "Day 1", "公共交通", "中端舒适",
            atour, List.of(new Attraction("故宫博物院", "东城区", new Location(116.397, 39.918), 180, "", "博物馆", 4.9, "", 60)), List.of());
        TripPlan badPlan = new TripPlan("北京", List.of("北京"), "2026-12-14", "2026-12-14",
            List.of(mondayBad), List.of(), "", new Budget(60, 420, 160, 40, 0, 680), "transit", "北京1日", List.of());

        TripQualityReview before = evaluator.evaluate(badPlan, 1000, "中端舒适");
        assertTrue(before.issues().stream().anyMatch(i -> "CLOSED_DAY_CONFLICT".equals(i.code())));

        DayPlan mondayGood = new DayPlan("2026-12-14", 0, "北京", false, "", "Day 1", "公共交通", "中端舒适",
            atour, List.of(new Attraction("天坛公园", "东城区", new Location(116.410, 39.882), 150, "", "公园", 4.8, "", 15)), List.of());
        TripPlan fixedPlan = new TripPlan("北京", List.of("北京"), "2026-12-14", "2026-12-14",
            List.of(mondayGood), List.of(), "", new Budget(15, 420, 160, 40, 0, 635), "transit", "北京1日", List.of());

        TripQualityReview after = evaluator.evaluate(fixedPlan, 1000, "中端舒适");
        assertTrue(after.issues().stream().noneMatch(i -> "CLOSED_DAY_CONFLICT".equals(i.code())));
        assertTrue(after.score() > before.score());
        assertEquals("pass", after.verdict());
    }

    @Test
    void detectsRainyOutdoorRiskAndImprovesWhenReplacedWithIndoorMuseum() {
        Hotel jiHotel = new Hotel("全季酒店(王府井店)", "王府井", new Location(116.412, 39.914),
            "¥360/晚", "4.8", "市中心", "中端舒适", 360, "", "全季", "中端");
        DayPlan day = new DayPlan("2026-12-15", 0, "北京", false, "", "Day 1", "公共交通", "中端舒适",
            jiHotel, List.of(new Attraction("颐和园", "海淀区", new Location(116.275, 39.999), 180, "", "公园", 4.9, "", 30)), List.of());
        List<WeatherInfo> rainy = List.of(
            new WeatherInfo("2026-12-15", "北京", "大雨", "小雨", 8, 1, "北风", "3级", "amap", 85, "雨天")
        );
        TripPlan rainyOutdoor = new TripPlan("北京", List.of("北京"), "2026-12-15", "2026-12-15",
            List.of(day), rainy, "", new Budget(30, 360, 150, 50, 0, 590), "transit", "雨天游", List.of());

        TripQualityReview before = evaluator.evaluate(rainyOutdoor, 1000, "中端舒适");
        assertTrue(before.issues().stream().anyMatch(i -> "RAINY_OUTDOOR_RISK".equals(i.code())));

        DayPlan fixedDay = new DayPlan("2026-12-15", 0, "北京", false, "", "Day 1", "公共交通", "中端舒适",
            jiHotel, List.of(new Attraction("中国国家博物馆", "东城区", new Location(116.401, 39.905), 180, "", "博物馆", 4.9, "", 0)), List.of());
        TripPlan fixed = new TripPlan("北京", List.of("北京"), "2026-12-15", "2026-12-15",
            List.of(fixedDay), rainy, "", new Budget(0, 360, 150, 30, 0, 540), "transit", "雨天室内游", List.of());

        TripQualityReview after = evaluator.evaluate(fixed, 1000, "中端舒适");
        assertTrue(after.dimensions().get("adaptation") > before.dimensions().get("adaptation"));
        assertTrue(after.score() > before.score());
    }

    @Test
    void detectsOverBudgetAndRewardsBudgetSavingHotelSwap() {
        Hotel luxury = new Hotel("北京丽思卡尔顿酒店", "建国路", new Location(116.479, 39.910),
            "¥1500/晚", "4.9", "CBD", "奢华酒店", 1500, "", "丽思卡尔顿", "奢华");
        DayPlan day = new DayPlan("2026-12-15", 0, "北京", false, "", "Day 1", "公共交通", "奢华酒店",
            luxury, List.of(new Attraction("天坛公园", "东城区", new Location(116.410, 39.882), 150, "", "公园", 4.8, "", 15)), List.of());
        TripPlan overBudget = new TripPlan("北京", List.of("北京"), "2026-12-15", "2026-12-15",
            List.of(day), List.of(), "", new Budget(15, 1500, 150, 35, 0, 1700), "transit", "预算超标", List.of());

        TripQualityReview before = evaluator.evaluate(overBudget, 1000, "经济平价");
        assertTrue(before.issues().stream().anyMatch(i -> "BUDGET_OVER".equals(i.code())));

        Hotel hanting = new Hotel("汉庭酒店(天坛店)", "东城区", new Location(116.414, 39.886),
            "¥220/晚", "4.6", "景区旁", "经济平价", 220, "", "汉庭", "平价/经济型");
        DayPlan dayFixed = new DayPlan("2026-12-15", 0, "北京", false, "", "Day 1", "公共交通", "经济平价",
            hanting, day.attractions(), List.of());
        TripPlan withinBudget = new TripPlan("北京", List.of("北京"), "2026-12-15", "2026-12-15",
            List.of(dayFixed), List.of(), "", new Budget(15, 220, 150, 20, 0, 405), "transit", "省钱版", List.of());

        TripQualityReview after = evaluator.evaluate(withinBudget, 1000, "经济平价");
        assertTrue(after.dimensions().get("budget_fit") > before.dimensions().get("budget_fit"));
        assertTrue(after.score() > before.score());
    }

    @Test
    void givesHighPassingScoreForCleanChainSunnyItinerary() {
        Hotel crystal = new Hotel("桔子水晶酒店(西湖南山路店)", "上城区", new Location(120.160, 30.240),
            "¥520/晚", "4.8", "西湖旁", "中高端", 520, "", "桔子水晶", "中高端/高端");
        DayPlan day1 = new DayPlan("2026-12-15", 0, "杭州", false, "", "Day 1", "公共交通", "中高端",
            crystal, List.of(
                new Attraction("西湖风景名胜区", "西湖区", new Location(120.150, 30.250), 150, "", "公园", 4.9, "", 0),
                new Attraction("清河坊历史文化特色街区", "上城区", new Location(120.167, 30.242), 120, "", "街区", 4.7, "", 0)
            ), List.of());
        List<WeatherInfo> sunny = List.of(new WeatherInfo("2026-12-15", "杭州", "晴", "晴", 16, 7, "东风", "2级"));
        TripPlan clean = new TripPlan("杭州", List.of("杭州"), "2026-12-15", "2026-12-15",
            List.of(day1), sunny, "", new Budget(0, 520, 180, 30, 0, 730), "transit", "杭州1日游", List.of());

        TripQualityReview review = evaluator.evaluate(clean, 1000, "中高端");
        assertEquals("pass", review.verdict());
        assertTrue(review.score() >= 85);
    }
}
