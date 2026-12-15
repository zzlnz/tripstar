package com.zkry.trip.service;

import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.TripTimelineWarning;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 时间轴重排：手动加入/调整行程后，为缺少起止时间的站点补全可执行的时间段。
 *
 * <p>三条约束：
 * <ul>
 *   <li>已有时间一律不覆盖，只补空；避免把 AI 或用户排好的时间改乱。</li>
 *   <li>补全时按「上一站结束 + 站间通勤」顺延，并给下一站留 10 分钟缓冲。</li>
 *   <li>当天超过 20:00 只提示不截断，让用户决定是否移到别的天。</li>
 * </ul>
 */
@Service
public class TripTimelineRescheduler {

    static final int DAY_START_MINUTE = 9 * 60 + 30;
    static final int DEFAULT_VISIT_MINUTES = 120;
    static final int TRANSFER_MINUTES = 20;
    static final int STOP_BUFFER_MINUTES = 10;
    static final int MIN_VISIT_MINUTES = 30;
    static final int DAY_END_LIMIT = 20 * 60;

    public Result reschedule(List<DayPlan> days) {
        if (days == null || days.isEmpty()) {
            return new Result(List.of(), List.of(), 0);
        }
        List<DayPlan> updatedDays = new ArrayList<>(days.size());
        List<TripTimelineWarning> warnings = new ArrayList<>();
        int adjustedStops = 0;
        for (DayPlan day : days) {
            List<Attraction> attractions = day.attractions() == null ? List.of() : day.attractions();
            if (attractions.isEmpty()) {
                updatedDays.add(day);
                continue;
            }
            int dayIndex = day.day_index() == null ? updatedDays.size() : day.day_index();
            List<Attraction> updated = new ArrayList<>(attractions.size());
            Integer previousEnd = null;
            boolean overrunReported = false;
            boolean changed = false;
            for (int i = 0; i < attractions.size(); i++) {
                Attraction attraction = attractions.get(i);
                int start = parseMinute(attraction.start_time());
                int end = parseMinute(attraction.end_time());
                if (start >= 0 && end > start) {
                    if (previousEnd != null && start < previousEnd) {
                        warnings.add(new TripTimelineWarning(
                            "TIME_CONFLICT",
                            dayIndex,
                            "Day " + (dayIndex + 1) + "「" + attraction.name() + "」"
                                + formatTime(start) + " 开始，早于上一站结束 " + formatTime(previousEnd)
                        ));
                    }
                    previousEnd = previousEnd == null ? end : Math.max(previousEnd, end);
                    updated.add(attraction);
                    continue;
                }

                int visit = attraction.visit_duration() == null || attraction.visit_duration() <= 0
                    ? DEFAULT_VISIT_MINUTES
                    : attraction.visit_duration();
                int nextStart = nextExplicitStart(attractions, i + 1);
                int startMinute = previousEnd == null ? DAY_START_MINUTE : previousEnd + TRANSFER_MINUTES;
                startMinute = Math.max(startMinute, DAY_START_MINUTE);
                if (nextStart > 0) {
                    // 下一站有明确开始时，压缩当前站游览时长而不是覆盖用户已有时间。
                    if (startMinute >= nextStart) {
                        startMinute = Math.max(DAY_START_MINUTE, nextStart - visit);
                    }
                    int latestEnd = nextStart - STOP_BUFFER_MINUTES;
                    if (startMinute + visit > latestEnd) {
                        visit = Math.max(MIN_VISIT_MINUTES, latestEnd - startMinute);
                    }
                }
                int endMinute = startMinute + visit;
                if (endMinute > DAY_END_LIMIT && !overrunReported) {
                    overrunReported = true;
                    warnings.add(new TripTimelineWarning(
                        "DAY_OVERRUN",
                        dayIndex,
                        "Day " + (dayIndex + 1) + " 重排后 " + formatTime(endMinute)
                            + " 才结束，超过 20:00，可考虑把这站移到其他天"
                    ));
                }
                updated.add(attraction.withSchedule(
                    visit,
                    formatTime(startMinute),
                    formatTime(endMinute)
                ));
                previousEnd = endMinute;
                adjustedStops++;
                changed = true;
            }
            if (changed) {
                updatedDays.add(new DayPlan(
                    day.date(), day.day_index(), day.city(), day.is_transfer_day(), day.transfer_info(),
                    day.description(), day.transportation(), day.accommodation(), day.hotel(),
                    List.copyOf(updated), day.meals(), day.safeAlternatives()
                ));
            } else {
                updatedDays.add(day);
            }
        }
        return new Result(List.copyOf(updatedDays), List.copyOf(warnings), adjustedStops);
    }

    private int nextExplicitStart(List<Attraction> attractions, int from) {
        for (int i = from; i < attractions.size(); i++) {
            int start = parseMinute(attractions.get(i).start_time());
            if (start >= 0) {
                return start;
            }
        }
        return -1;
    }

    /** 解析 HH:mm；格式不合法返回 -1，交给后续补全逻辑处理。 */
    private int parseMinute(String value) {
        if (value == null || value.isBlank()) {
            return -1;
        }
        String text = value.trim();
        int colon = text.indexOf(':');
        if (colon <= 0 || colon == text.length() - 1) {
            return -1;
        }
        try {
            int hour = Integer.parseInt(text.substring(0, colon));
            int minute = Integer.parseInt(text.substring(colon + 1));
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                return -1;
            }
            return hour * 60 + minute;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private String formatTime(int minute) {
        int safe = Math.max(0, Math.min(23 * 60 + 59, minute));
        return String.format("%02d:%02d", safe / 60, safe % 60);
    }

    /** 重排结果：新日程、提示列表与被补全时间的站点数。 */
    public record Result(
        List<DayPlan> days,
        List<TripTimelineWarning> warnings,
        int adjustedStops
    ) {
    }
}
