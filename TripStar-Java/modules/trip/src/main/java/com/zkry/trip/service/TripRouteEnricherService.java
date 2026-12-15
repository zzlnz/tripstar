package com.zkry.trip.service;

import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.TravelLeg;
import com.zkry.map.service.AmapDirectionService;
import com.zkry.map.service.HolidayCalendarService;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.TransitLegInfo;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 行程「圆周旅迹级」真实时空与交通衔接增强服务。
 *
 * <p>核心职责：
 * 1. 计算每一天「酒店 → 首站」「上一站 → 下一站」的高德真实通勤段（方式、线路、耗时、距离、票价）；
 * 2. 基于真实路程 + 游览时长 + 午休窗口重算每站起止时间（替代死板的 09:30/14:00 写死时间）；
 * 3. 自动补齐真实开放时间、周一闭馆预警、室内雨天适宜标记与夜景建议。
 */
@Service
public class TripRouteEnricherService {

    private static final int DEFAULT_START_MINUTE = 9 * 60; // 09:00 出发
    private static final int BUFFER_MINUTES = 10;
    private static final int LUNCH_WINDOW_START = 11 * 60 + 45;
    private static final int LUNCH_WINDOW_END = 13 * 60 + 15;
    private static final int LUNCH_BREAK_MINUTES = 75;

    private static final List<String> MONDAY_CLOSED_KEYWORDS = List.of(
        "博物馆", "博物院", "故宫", "美术馆", "科技馆", "纪念馆"
    );
    private static final List<String> NIGHT_KEYWORDS = List.of(
        "夜市", "外滩", "洪崖洞", "不夜城", "夫子庙", "锦里", "宽窄巷子", "夜景",
        "酒吧", "清吧", "小酒馆", "酒馆", "Livehouse", "livehouse", "精酿", "爵士", "微醺"
    );
    private static final List<String> INDOOR_KEYWORDS = List.of(
        "博物馆", "科技馆", "美术馆", "纪念馆", "展览馆", "海洋馆", "水族馆", "室内"
    );

    private final AmapDirectionService directionService;

    @Autowired(required = false)
    private PoiService poiService;

    @Autowired(required = false)
    private HolidayCalendarService holidayCalendarService;

    public TripRouteEnricherService(AmapDirectionService directionService) {
        this.directionService = directionService;
    }

    public List<DayPlan> enrichDays(List<DayPlan> days, String defaultTransportMode) {
        if (days == null || days.isEmpty()) {
            return List.of();
        }
        List<DayPlan> result = new ArrayList<>(days.size());
        for (DayPlan day : days) {
            result.add(enrichDay(day, defaultTransportMode, false));
        }
        return List.copyOf(result);
    }

    public DayPlan enrichDay(DayPlan day, String defaultTransportMode, boolean forceRecomputeTimes) {
        if (day == null || day.attractions() == null || day.attractions().isEmpty()) {
            return day;
        }
        String city = day.city() == null ? "" : day.city();
        String mode = resolveMode(defaultTransportMode, day.transportation());
        boolean isMonday = isMonday(day.date());

        List<Attraction> enriched = new ArrayList<>(day.attractions().size());
        Hotel hotel = day.hotel();
        MapPoint prevPoint = hotel != null ? toMapPoint(hotel.location()) : null;
        String prevName = hotel != null && hotel.name() != null && !hotel.name().isBlank() ? hotel.name() : "";

        int dayBaseStart = resolveDayBaseStart(day);
        int cursorMinute = dayBaseStart;
        boolean lunchInserted = dayBaseStart >= 13 * 60 + 30;
        boolean statutoryHoliday = day.holiday_info() != null && day.holiday_info().contains("法定假期");
        int stopBuffer = statutoryHoliday ? BUFFER_MINUTES + 15 : BUFFER_MINUTES;

        for (int i = 0; i < day.attractions().size(); i++) {
            Attraction attr = day.attractions().get(i);
            if (attr == null) {
                continue;
            }
            MapPoint currPoint = toMapPoint(attr.location());
            TransitLegInfo legInfo = null;
            int travelMinutes = 0;

            if (prevPoint != null && currPoint != null) {
                TravelLeg leg = directionService.leg(mode, prevPoint, currPoint, city);
                if (leg != null) {
                    travelMinutes = Math.max(1, leg.durationMinutes());
                    String legMode = leg.distanceMeters() < 900 && "transit".equals(mode) ? "walking" : mode;
                    String summary = leg.safeSummary().isBlank()
                        ? ("walking".equals(legMode) ? "步行" : ("drive".equals(legMode) ? "驾车/打车" : "公交/地铁"))
                        : leg.safeSummary();
                    legInfo = new TransitLegInfo(
                        prevName,
                        legMode,
                        travelMinutes,
                        leg.distanceMeters(),
                        leg.costYuan(),
                        summary,
                        leg.source()
                    );
                }
            }

            // 推演真实时间轴：如果跨越午餐窗口且是第 2 站起，自动预留午餐时间。
            if (i > 0 && !lunchInserted && cursorMinute + travelMinutes >= LUNCH_WINDOW_START
                && cursorMinute <= LUNCH_WINDOW_END) {
                cursorMinute = Math.max(cursorMinute, 12 * 60) + LUNCH_BREAK_MINUTES;
                lunchInserted = true;
            }
            int arrival = i == 0
                ? (dayBaseStart > DEFAULT_START_MINUTE
                    ? dayBaseStart
                    : Math.max(DEFAULT_START_MINUTE, DEFAULT_START_MINUTE + Math.min(travelMinutes, 45)))
                : cursorMinute + travelMinutes + stopBuffer;
            int duration = attr.visit_duration() == null || attr.visit_duration() < 30 ? 120 : attr.visit_duration();

            // 夜景地标若是当日最后一站且到达过早，顺延到傍晚 17:30 后游览更合理。
            if (i == day.attractions().size() - 1 && isNightSpot(attr.name()) && arrival < 17 * 60 + 30 && i > 0) {
                arrival = 17 * 60 + 30;
            }
            int depart = Math.min(22 * 60, arrival + duration);
            cursorMinute = depart;

            boolean keepScheduled = !forceRecomputeTimes
                && attr.start_time() != null && !attr.start_time().isBlank()
                && attr.end_time() != null && !attr.end_time().isBlank();
            String startTime = keepScheduled ? attr.start_time() : formatTime(arrival);
            String endTime = keepScheduled ? attr.end_time() : formatTime(depart);

            String openTime = attr.open_time() == null ? "" : attr.open_time().trim();
            String tips = attr.tips() == null ? "" : attr.tips().trim();
            String imageUrl = attr.image_url() == null ? "" : attr.image_url().trim();

            if (poiService != null && (openTime.isBlank() || imageUrl.isBlank())) {
                Optional<PoiDetailVO> local = poiService.findByCityAndName(city, attr.name());
                if (local.isPresent()) {
                    if (openTime.isBlank() && local.get().getOpenTime() != null) {
                        openTime = local.get().getOpenTime();
                    }
                    if (imageUrl.isBlank() && local.get().getImageUrl() != null) {
                        imageUrl = local.get().getImageUrl();
                    }
                }
            }

            List<String> tipParts = new ArrayList<>();
            if (!tips.isBlank()) {
                tipParts.add(tips);
            }
            LocalDate parsedDate = parseDate(day.date());
            boolean closedToday = holidayCalendarService != null && parsedDate != null
                ? holidayCalendarService.isClosedOn(parsedDate, attr.name(), openTime, attr.closed_days())
                : (isMonday && HolidayCalendarService.isLikelyMondayClosed(attr.name(), openTime));
            if (closedToday && !tips.contains("闭馆")) {
                tipParts.add("当天可能闭馆（建议核实或互换至其他天）");
            }
            if (isIndoor(attr.name(), attr.category()) && !tips.contains("室内")) {
                tipParts.add("全室内场馆，雨雪天适宜");
            }
            if (isNightSpot(attr.name()) && !tips.contains("夜景")) {
                tipParts.add("傍晚亮灯后游览体验更佳");
            }

            enriched.add(attr.withEnrichedRoute(
                duration,
                imageUrl,
                startTime,
                endTime,
                legInfo,
                openTime,
                String.join(" · ", tipParts)
            ));

            if (currPoint != null) {
                prevPoint = currPoint;
                prevName = attr.name();
            }
        }

        String hotelReturnTime = computeHotelReturnTime(day, enriched, mode, city, prevPoint);
        return new DayPlan(
            day.date(),
            day.day_index(),
            day.city(),
            day.is_transfer_day(),
            day.transfer_info(),
            day.description(),
            day.transportation(),
            day.accommodation(),
            day.hotel(),
            List.copyOf(enriched),
            day.meals(),
            day.safeAlternatives(),
            day.safeHolidayInfo(),
            hotelReturnTime
        );
    }

    private String computeHotelReturnTime(
        DayPlan day,
        List<Attraction> attractions,
        String mode,
        String city,
        MapPoint lastPoint
    ) {
        if (!day.safeHotelReturnTime().isBlank()) {
            return day.safeHotelReturnTime();
        }
        int lastEnd = -1;
        if (attractions != null && !attractions.isEmpty()) {
            for (int i = attractions.size() - 1; i >= 0; i--) {
                Attraction attr = attractions.get(i);
                Integer parsed = parseHm(attr == null ? null : attr.end_time());
                if (parsed != null) {
                    lastEnd = parsed;
                    break;
                }
            }
        }
        if (lastEnd < 0) {
            return "21:00";
        }
        int backMinutes = 20;
        MapPoint hotelPt = day.hotel() != null ? toMapPoint(day.hotel().location()) : null;
        if (lastPoint != null && hotelPt != null) {
            try {
                TravelLeg backLeg = directionService.leg(mode, lastPoint, hotelPt, city);
                if (backLeg != null && backLeg.durationMinutes() > 0) {
                    backMinutes = Math.max(8, Math.min(75, backLeg.durationMinutes()));
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
        int rawReturn = lastEnd + backMinutes;
        // 若日间行程结束很早且有晚餐，默认至少在晚餐后（约 20:00）回酒店，避免出现 16:30 就回酒店睡觉。
        boolean hasDinner = day.meals() != null && day.meals().stream()
            .anyMatch(m -> m != null && "dinner".equalsIgnoreCase(m.type()));
        if (hasDinner && rawReturn < 19 * 60 + 45) {
            rawReturn = 20 * 60;
        }
        int rounded = ((rawReturn + 4) / 5) * 5;
        int normalized = Math.floorMod(rounded, 24 * 60);
        return String.format("%02d:%02d", normalized / 60, normalized % 60);
    }

    private LocalDate parseDate(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(isoDate.trim());
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    public static boolean isMondayClosed(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return MONDAY_CLOSED_KEYWORDS.stream().anyMatch(name::contains);
    }

    public static boolean isNightSpot(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return NIGHT_KEYWORDS.stream().anyMatch(name::contains);
    }

    public static boolean isIndoor(String name, String category) {
        String text = (name == null ? "" : name) + " " + (category == null ? "" : category);
        return INDOOR_KEYWORDS.stream().anyMatch(text::contains);
    }

    private boolean isMonday(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return false;
        }
        try {
            return LocalDate.parse(isoDate.trim()).getDayOfWeek() == DayOfWeek.MONDAY;
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    private String resolveMode(String defaultTransportMode, String dayTransportation) {
        if (defaultTransportMode != null && defaultTransportMode.equalsIgnoreCase("drive")) {
            return "drive";
        }
        if (dayTransportation != null && (dayTransportation.contains("自驾") || dayTransportation.contains("打车") || dayTransportation.contains("包车"))) {
            return "drive";
        }
        return "transit";
    }

    private MapPoint toMapPoint(Location location) {
        if (location == null || location.longitude() == null || location.latitude() == null) {
            return null;
        }
        return new MapPoint(location.longitude(), location.latitude());
    }

    private int resolveDayBaseStart(DayPlan day) {
        if (day != null && day.attractions() != null && !day.attractions().isEmpty()) {
            Attraction first = day.attractions().getFirst();
            Integer parsed = parseHm(first == null ? null : first.start_time());
            if (parsed != null && parsed >= 7 * 60 && parsed <= 16 * 60) {
                return parsed;
            }
        }
        if (day != null && Boolean.TRUE.equals(day.is_transfer_day())) {
            return 11 * 60;
        }
        return DEFAULT_START_MINUTE;
    }

    private Integer parseHm(String hhmm) {
        if (hhmm == null || hhmm.isBlank()) {
            return null;
        }
        String[] parts = hhmm.trim().split(":");
        if (parts.length != 2) {
            return null;
        }
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h >= 0 && h < 24 && m >= 0 && m < 60) {
                return h * 60 + m;
            }
        } catch (NumberFormatException ignored) {
            // ignore
        }
        return null;
    }

    private String formatTime(int minute) {
        int safe = Math.max(0, Math.min(23 * 60 + 59, minute));
        return String.format("%02d:%02d", safe / 60, safe % 60);
    }
}
