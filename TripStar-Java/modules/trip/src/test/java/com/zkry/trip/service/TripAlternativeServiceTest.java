package com.zkry.trip.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.trip.dto.AlternativeDtos.AlternativeRequest;
import com.zkry.trip.dto.AlternativeDtos.AlternativeResponse;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanAdjustRequest;
import com.zkry.trip.dto.TripPlanResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

class TripAlternativeServiceTest {

    @Test
    void suggestsDirectionalAlternativesForMealAndHotel() throws Exception {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        when(amap.searchPoisAround(eq("南京"), org.mockito.ArgumentMatchers.any(), anyInt(), eq("050000"), anyString(), anyInt()))
            .thenReturn(List.of(
                new MapPoi("金陵鸭血粉丝汤(锁金村店)", "玄武区锁金村", new MapPoint(118.812, 32.078), "餐饮服务;小吃", "4.8", "", "", "", "", false, "", 28.0, "", "鸭血粉丝汤"),
                new MapPoi("肯德基(新街口店)", "秦淮区", new MapPoint(118.785, 32.042), "餐饮服务;快餐", "4.5", "", "", "", "", false, "", 38.0, "", "快餐")
            ));
        when(amap.searchPois(eq("南京"), anyString(), eq("050000"), anyInt()))
            .thenReturn(List.of());
        when(amap.searchPois(eq("南京"), anyString(), eq("100100"), anyInt()))
            .thenReturn(List.of(
                new MapPoi("汉庭酒店(南京新街口店)", "秦淮区", new MapPoint(118.786, 32.041), "住宿服务;经济型酒店", "4.7", "", "", "", "", false, "", 210.0, "", "")
            ));

        TripAlternativeService service = new TripAlternativeService(amap);
        TripPlan plan = samplePlan();

        AlternativeResponse mealResp = service.suggest(new AlternativeRequest(
            plan, 0, "meal", 0, "lunch", "nearby_local", List.of()));
        assertEquals("meal", mealResp.target_type());
        assertFalse(mealResp.options().isEmpty());
        // 非省钱方向默认过滤纯快餐肯德基
        assertTrue(mealResp.options().stream().noneMatch(o -> o.name().contains("肯德基")));
        assertEquals("金陵鸭血粉丝汤(锁金村店)", mealResp.options().getFirst().name());

        AlternativeResponse hotelResp = service.suggest(new AlternativeRequest(
            plan, 0, "hotel", null, null, "cheaper", List.of()));
        assertEquals("hotel", hotelResp.target_type());
        assertFalse(hotelResp.options().isEmpty());
        assertTrue(hotelResp.options().stream().anyMatch(o -> o.name().contains("汉庭")));
    }

    @Test
    void superNearMealFiltersFarCandidatesAndUsesHonestWalkReason() throws Exception {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        // 总统府坐标为 (118.797, 32.044)
        when(amap.searchPoisAround(eq("南京"), org.mockito.ArgumentMatchers.any(), eq(900), eq("050000"), eq(""), anyInt()))
            .thenReturn(List.of(
                new MapPoi("总统府旁金陵菜馆", "长江路290号", new MapPoint(118.799, 32.045), "餐饮服务;中餐厅;苏菜", "4.7", "", "", "", "", false, "", 78.0, "", ""),
                new MapPoi("1912老门东小厨", "太平北路52号", new MapPoint(118.803, 32.047), "餐饮服务;中餐厅", "4.6", "", "", "", "", false, "", 88.0, "", ""),
                new MapPoi("蜜雪冰城(长江路店)", "长江路295号", new MapPoint(118.798, 32.044), "餐饮服务;冷饮店", "4.6", "", "", "", "", false, "", 9.0, "", "")
            ));
        when(amap.searchPoisAround(eq("南京"), org.mockito.ArgumentMatchers.any(), eq(1500), eq("050000"), eq(""), anyInt()))
            .thenReturn(List.of(
                new MapPoi("楼外楼(远郊分店)", "远区30号", new MapPoint(118.835, 32.044), "餐饮服务;中餐厅;综合酒楼", "4.8", "", "", "", "", false, "", 155.0, "", "")
            ));

        TripAlternativeService service = new TripAlternativeService(amap);
        AlternativeResponse resp = service.suggest(new AlternativeRequest(
            samplePlan(), 0, "meal", 0, "lunch", "super_near", List.of()));

        assertEquals(2, resp.options().size());
        assertTrue(resp.options().stream().noneMatch(o -> o.name().contains("楼外楼")));
        assertTrue(resp.options().stream().noneMatch(o -> o.name().contains("蜜雪冰城")));
        assertTrue(resp.options().getFirst().distance_km() <= 1.2);
        assertTrue(resp.options().getFirst().reason().contains("步行约"));
    }

    @Test
    void superNearMealNeverClaimsWalkableWhenOnlyFarRestaurantExists() throws Exception {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        when(amap.searchPoisAround(eq("南京"), org.mockito.ArgumentMatchers.any(), anyInt(), eq("050000"), anyString(), anyInt()))
            .thenReturn(List.of());
        when(amap.searchPois(eq("南京"), anyString(), eq("050000"), anyInt()))
            .thenReturn(List.of(
                new MapPoi("楼外楼(西湖店)", "孤山路30号", new MapPoint(118.835, 32.044), "餐饮服务;中餐厅;综合酒楼", "4.6", "", "", "", "", false, "", 155.0, "", "")
            ));

        TripAlternativeService service = new TripAlternativeService(amap);
        AlternativeResponse resp = service.suggest(new AlternativeRequest(
            samplePlan(), 0, "meal", 0, "lunch", "super_near", List.of()));

        assertEquals(1, resp.options().size());
        assertFalse(resp.options().getFirst().reason().contains("步行即达"));
        assertTrue(resp.options().getFirst().reason().contains("打车") || resp.options().getFirst().reason().contains("公交"));
    }

    @Test
    void adjustServiceReplacesMealAndAllCityHotelsDeterministically() {
        AmapMapContextService amap = mock(AmapMapContextService.class);
        TripPlanValidator validator = new TripPlanValidator();
        TripTimelineRescheduler rescheduler = new TripTimelineRescheduler();
        TripPlanAdjustService adjustService = new TripPlanAdjustService(amap, validator, rescheduler);

        TripPlan plan = samplePlan();
        MapPoi newMealPoi = new MapPoi(
            "锁金村金陵鸭血粉丝汤", "玄武区锁金村8号", new MapPoint(118.813, 32.079),
            "餐饮服务;小吃", "4.9", "", "", "", "", false, "", 32.0, "", "招牌鸭血粉丝");

        TripPlanResponse mealUpdated = adjustService.adjust("p1", new TripPlanAdjustRequest(
            plan, "replace_meal_poi", 0, 0, null, "lunch", null, 3000, newMealPoi, null));
        assertEquals("锁金村金陵鸭血粉丝汤", mealUpdated.data().days().getFirst().meals().getFirst().name());
        assertEquals(32, mealUpdated.data().days().getFirst().meals().getFirst().estimated_cost());

        MapPoi newHotelPoi = new MapPoi(
            "亚朵酒店(南京总统府店)", "玄武区中山东路", new MapPoint(118.798, 32.044),
            "住宿服务;中端酒店", "4.8", "", "", "", "", false, "", 390.0, "", "");
        TripPlanResponse hotelUpdated = adjustService.adjust("p1", new TripPlanAdjustRequest(
            mealUpdated.data(), "replace_hotel_poi", 0, null, null, "all_city_days", null, 3000, newHotelPoi, null));
        assertEquals("亚朵酒店(南京总统府店)", hotelUpdated.data().days().get(0).hotel().name());
        assertEquals("亚朵酒店(南京总统府店)", hotelUpdated.data().days().get(1).hotel().name());
    }

    private TripPlan samplePlan() {
        Hotel hotel = new Hotel("全季酒店(南京夫子庙店)", "秦淮区", new Location(118.788, 32.021),
            "¥360/晚", "4.7", "市中心", "中端舒适", 360, "", "全季", "中端舒适");
        DayPlan day1 = new DayPlan("2026-12-14", 0, "南京", false, "", "Day 1", "公共交通", "中端舒适",
            hotel,
            List.of(new Attraction("总统府", "玄武区", new Location(118.797, 32.044), 120, "", "历史古迹", 4.8, "", 35)),
            List.of(new Meal("lunch", "南京大牌档", "夫子庙", new Location(118.789, 32.022), "淮扬菜", 85, "")));
        DayPlan day2 = new DayPlan("2026-12-15", 1, "南京", false, "", "Day 2", "公共交通", "中端舒适",
            hotel,
            List.of(new Attraction("中山陵", "玄武区", new Location(118.848, 32.058), 150, "", "风景名胜", 4.9, "", 0)),
            List.of(new Meal("lunch", "小厨娘淮扬菜", "新街口", new Location(118.784, 32.041), "淮扬菜", 95, "")));
        return new TripPlan("南京", List.of("南京"), "2026-12-14", "2026-12-15",
            List.of(day1, day2), List.of(), "", new Budget(35, 720, 180, 90, 0, 1025), "transit", "南京2日", List.of());
    }
}
