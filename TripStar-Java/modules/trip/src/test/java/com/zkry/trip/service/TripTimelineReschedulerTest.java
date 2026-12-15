package com.zkry.trip.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.TripTimelineWarning;
import java.util.List;
import org.junit.jupiter.api.Test;

class TripTimelineReschedulerTest {

    private final TripTimelineRescheduler rescheduler = new TripTimelineRescheduler();

    @Test
    void fillsMissingTimesRightAfterPreviousStop() {
        DayPlan day = day(0, List.of(
            attraction("广州塔", 120, "09:30", "11:30"),
            attraction("沙面岛", 120, "", "")
        ));

        TripTimelineRescheduler.Result result = rescheduler.reschedule(List.of(day));

        List<Attraction> updated = result.days().getFirst().attractions();
        assertThat(updated.get(1).start_time()).isEqualTo("11:50");
        assertThat(updated.get(1).end_time()).isEqualTo("13:50");
        assertThat(result.adjustedStops()).isEqualTo(1);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void keepsExistingTimesUntouched() {
        DayPlan day = day(0, List.of(
            attraction("广州塔", 120, "09:30", "11:30"),
            attraction("沙面岛", 90, "14:00", "15:30")
        ));

        TripTimelineRescheduler.Result result = rescheduler.reschedule(List.of(day));

        assertThat(result.adjustedStops()).isZero();
        assertThat(result.warnings()).isEmpty();
        assertThat(result.days()).containsExactly(day);
    }

    @Test
    void warnsWhenDayRunsPastLimit() {
        DayPlan day = day(0, List.of(
            attraction("广州塔", 120, "17:00", "19:00"),
            attraction("沙面岛", 120, "", "")
        ));

        TripTimelineRescheduler.Result result = rescheduler.reschedule(List.of(day));

        assertThat(result.days().getFirst().attractions().get(1).end_time()).isEqualTo("21:20");
        assertThat(result.warnings())
            .extracting(TripTimelineWarning::code)
            .containsExactly("DAY_OVERRUN");
    }

    @Test
    void reportsConflictWhenLaterStopStartsBeforePreviousEnd() {
        DayPlan day = day(0, List.of(
            attraction("广州塔", 120, "10:00", "12:00"),
            attraction("沙面岛", 120, "11:30", "13:00")
        ));

        TripTimelineRescheduler.Result result = rescheduler.reschedule(List.of(day));

        assertThat(result.warnings())
            .extracting(TripTimelineWarning::code)
            .containsExactly("TIME_CONFLICT");
    }

    @Test
    void leavesDayWithoutAttractionsUntouched() {
        DayPlan day = day(0, List.of());

        TripTimelineRescheduler.Result result = rescheduler.reschedule(List.of(day));

        assertThat(result.adjustedStops()).isZero();
        assertThat(result.warnings()).isEmpty();
        assertThat(result.days()).containsExactly(day);
    }

    private DayPlan day(int index, List<Attraction> attractions) {
        return new DayPlan(
            "2026-12-13", index, "广州", false, "",
            "市区游览", "打车", "舒适型酒店", null, attractions, List.of(), List.of()
        );
    }

    private Attraction attraction(String name, int minutes, String start, String end) {
        return new Attraction(
            name, "广州市", new Location(113.3, 23.1), minutes, "测试景点", "景点",
            4.6, "", 0, start, end
        );
    }
}
