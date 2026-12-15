package com.zkry.map.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class HolidayCalendarServiceTest {

    private final HolidayCalendarService service = new HolidayCalendarService();

    @Test
    void detectsMondayClosedMuseumsAndRespectsOpenDailyHints() {
        assertTrue(HolidayCalendarService.isLikelyMondayClosed("浙江省博物馆", "09:00-17:00"));
        assertTrue(HolidayCalendarService.isLikelyMondayClosed("故宫博物院", "周二至周日 08:30-17:00"));
        assertFalse(HolidayCalendarService.isLikelyMondayClosed("西湖风景区", "00:00-24:00"));
        assertFalse(HolidayCalendarService.isLikelyMondayClosed("某某博物馆", "全年无休 09:00-18:00"));
    }

    @Test
    void identifiesStatutoryHolidaysAndKeepsMuseumsOpenOnGoldenWeek() {
        HolidayCalendarService.HolidayInfo nationalDay = service.lookup(LocalDate.of(2026, 10, 1));
        assertTrue(nationalDay.statutoryHoliday());
        assertTrue(nationalDay.label().contains("国庆"));
        assertTrue(nationalDay.crowdWarning().contains("预约"));

        // 2026-10-05 is Monday during National Day holiday — museums typically stay open
        assertFalse(service.isClosedOn(LocalDate.of(2026, 10, 5), "故宫博物院", "08:30-17:00", ""));
        // Regular Monday 2026-10-12 — closed
        assertTrue(service.isClosedOn(LocalDate.of(2026, 10, 12), "故宫博物院", "08:30-17:00", ""));
    }
}
