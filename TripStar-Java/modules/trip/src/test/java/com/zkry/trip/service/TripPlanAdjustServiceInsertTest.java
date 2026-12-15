package com.zkry.trip.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zkry.common.core.exception.BizException;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanAdjustRequest;
import com.zkry.trip.dto.TripPlanResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * add_poi 任意位置插入：首站前 / 两站之间 / 末尾追加，以及重复与缺坐标防御。
 * 不依赖高德与 AI：坐标补齐/路网丰富服务缺省时走确定性时间轴重排。
 */
class TripPlanAdjustServiceInsertTest {

    private final TripPlanAdjustService service =
        new TripPlanAdjustService(null, new TripPlanValidator(), new TripTimelineRescheduler());

    @Test
    void insertsBetweenTwoStopsAndKeepsUserTimes() {
        TripPlan plan = plan(List.of(
            attraction("卓悦中心东区", "09:30", "11:30"),
            attraction("卓悦中心", "14:00", "16:00")
        ));

        TripPlanResponse response = service.adjust("t-insert", request(plan, 1, poi("深圳书城中心城")));

        List<Attraction> stops = response.data().days().getFirst().attractions();
        assertThat(stops).extracting(Attraction::name)
            .containsExactly("卓悦中心东区", "深圳书城中心城", "卓悦中心");
        assertThat(stops.get(1).start_time()).isEqualTo("11:50");
        assertThat(stops.get(1).end_time()).isEqualTo("13:50");
        // 用户已排时间不被覆盖
        assertThat(stops.get(2).start_time()).isEqualTo("14:00");
        assertThat(stops.get(2).end_time()).isEqualTo("16:00");
        assertThat(response.message()).contains("插入为第 2 站");
    }

    @Test
    void insertsBeforeFirstStop() {
        TripPlan plan = plan(List.of(
            attraction("卓悦中心东区", "09:30", "11:30"),
            attraction("卓悦中心", "14:00", "16:00")
        ));

        TripPlanResponse response = service.adjust("t-insert", request(plan, 0, poi("莲花山公园")));

        assertThat(response.data().days().getFirst().attractions())
            .extracting(Attraction::name)
            .containsExactly("莲花山公园", "卓悦中心东区", "卓悦中心");
    }

    @Test
    void appendsWhenIndexMissingOrAtTail() {
        TripPlan plan = plan(List.of(attraction("卓悦中心东区", "09:30", "11:30")));

        TripPlanResponse missing = service.adjust("t-insert", request(plan, null, poi("莲花山公园")));
        assertThat(missing.data().days().getFirst().attractions())
            .extracting(Attraction::name)
            .containsExactly("卓悦中心东区", "莲花山公园");
        assertThat(missing.message()).doesNotContain("插入为第");

        TripPlanResponse tail = service.adjust("t-insert", request(plan, 1, poi("深圳市民中心")));
        assertThat(tail.data().days().getFirst().attractions())
            .extracting(Attraction::name)
            .containsExactly("卓悦中心东区", "深圳市民中心");
    }

    @Test
    void rejectsDuplicateAndMissingCoordinates() {
        TripPlan plan = plan(List.of(attraction("卓悦中心东区", "09:30", "11:30")));

        assertThatThrownBy(() -> service.adjust("t-insert", request(plan, 0, poi("卓悦中心东区"))))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("已在当天行程中");

        MapPoi noLocation = new MapPoi("无名地点", "深圳", null, "风景名胜", "4.5", "", "");
        assertThatThrownBy(() -> service.adjust("t-insert", request(plan, 0, noLocation)))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("缺少经纬度坐标");
    }

    private TripPlanAdjustRequest request(TripPlan plan, Integer insertIndex, MapPoi poi) {
        return new TripPlanAdjustRequest(plan, "add_poi", 0, insertIndex, null, null, null, null, poi, null);
    }

    private MapPoi poi(String name) {
        return new MapPoi(name, "深圳市福田区", new MapPoint(114.05, 22.54), "风景名胜;公园", "4.7", "", "");
    }

    private TripPlan plan(List<Attraction> attractions) {
        DayPlan day = new DayPlan(
            "2026-12-18", 0, "深圳", false, "",
            "城市漫步", "公交", "舒适型酒店", null, attractions, List.of(), List.of()
        );
        return new TripPlan(
            "深圳", List.of("深圳"), "2026-12-18", "2026-12-18",
            List.of(day), List.of(), "", null, "transit"
        );
    }

    private Attraction attraction(String name, String start, String end) {
        return new Attraction(
            name, "深圳市福田区", new Location(114.06, 22.54), 120, "测试景点", "购物",
            4.8, "", 0, start, end
        );
    }
}