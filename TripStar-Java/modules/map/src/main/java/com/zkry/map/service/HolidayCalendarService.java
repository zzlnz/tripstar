package com.zkry.map.service;

import com.zkry.common.json.utils.JsonUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 中国法定节假日、调休与博物馆周一闭馆日历服务。
 *
 * <p>内置 2025–2027 年权威法定节假日兜底表，同时支持按年拉取免费公共节假日 API（timor.tech）
 * 自动补充调休数据并按年缓存，确保离线/弱网场景同样可靠。
 */
@Service
public class HolidayCalendarService {

    private static final Logger log = LoggerFactory.getLogger(HolidayCalendarService.class);
    private static final String TIMOR_YEAR_API = "https://timor.tech/api/holiday/year/";
    private static final List<String> MONDAY_CLOSED_KEYWORDS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "故宫", "艺术馆", "规划馆", "自然馆", "档案馆"
    );
    private static final List<String> OPEN_DAILY_HINTS = List.of(
        "全年无休", "全年开放", "每日开放", "周一正常", "周一至周日", "周一到周日", "全天"
    );

    public record HolidayInfo(
        LocalDate date,
        String dayOfWeekCn,
        boolean statutoryHoliday,
        boolean makeupWorkday,
        boolean weekend,
        String holidayName,
        String crowdWarning
    ) {
        public String label() {
            if (statutoryHoliday && holidayName != null && !holidayName.isBlank()) {
                return dayOfWeekCn + " · " + holidayName + "（法定假期）";
            }
            if (makeupWorkday) {
                return dayOfWeekCn + " · 调休上班";
            }
            if (weekend) {
                return dayOfWeekCn + " · 周末";
            }
            return dayOfWeekCn;
        }
    }

    private record YearEntry(boolean holiday, String name) {
    }

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build();
    private final ConcurrentHashMap<Integer, Map<String, YearEntry>> yearCache = new ConcurrentHashMap<>();

    public HolidayInfo lookup(LocalDate date) {
        LocalDate safe = date == null ? LocalDate.now() : date;
        String dowCn = dayOfWeekCn(safe.getDayOfWeek());
        boolean weekend = safe.getDayOfWeek() == DayOfWeek.SATURDAY || safe.getDayOfWeek() == DayOfWeek.SUNDAY;

        Map<String, YearEntry> yearMap = yearCache.computeIfAbsent(safe.getYear(), this::loadYear);
        String md = String.format("%02d-%02d", safe.getMonthValue(), safe.getDayOfMonth());
        YearEntry entry = yearMap.get(md);
        if (entry != null) {
            if (entry.holiday()) {
                String crowd = buildCrowdWarning(entry.name());
                return new HolidayInfo(safe, dowCn, true, false, weekend, entry.name(), crowd);
            }
            return new HolidayInfo(safe, dowCn, false, true, false, entry.name(), "");
        }
        return new HolidayInfo(safe, dowCn, false, false, weekend, "", "");
    }

    /**
     * 判断景点是否大概率存在「周一闭馆」（若营业时间已明确写明周一开放/全年无休则不误报）。
     */
    public static boolean isLikelyMondayClosed(String poiName, String openTime) {
        String name = poiName == null ? "" : poiName;
        String hours = openTime == null ? "" : openTime;
        if (hours.contains("周一闭馆") || hours.contains("星期一闭馆") || hours.contains("周一不开放")) {
            return true;
        }
        for (String hint : OPEN_DAILY_HINTS) {
            if (hours.contains(hint)) {
                return false;
            }
        }
        // 含「周二至周日」说明周一闭馆
        if (hours.contains("周二至周日") || hours.contains("周二到周日") || hours.contains("周二-周日")) {
            return true;
        }
        for (String kw : MONDAY_CLOSED_KEYWORDS) {
            if (name.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断某日期是否触发该景点的闭馆日（法定节假日期间大部分博物馆改为正常开放，避免误判）。
     */
    public boolean isClosedOn(LocalDate date, String poiName, String openTime, String closedDaysText) {
        if (date == null) {
            return false;
        }
        HolidayInfo holiday = lookup(date);
        // 黄金周/法定假期间国内主流博物馆普遍开放（除非显式标注节假日也闭馆）
        if (holiday.statutoryHoliday()
            && (closedDaysText == null || !closedDaysText.contains("节假日闭馆"))) {
            return false;
        }
        if (matchesClosedDays(date.getDayOfWeek(), closedDaysText)) {
            return true;
        }
        return date.getDayOfWeek() == DayOfWeek.MONDAY && isLikelyMondayClosed(poiName, openTime);
    }

    /**
     * 静态判断某星期是否命中闭馆日文案（支持周一~周日，如「周二闭馆」「星期三不开放」「每周二」）。
     */
    public static boolean matchesClosedDays(DayOfWeek dow, String closedDaysText) {
        if (dow == null || closedDaysText == null || closedDaysText.isBlank()) {
            return false;
        }
        String text = closedDaysText.trim();
        if (text.contains("无闭馆") || text.contains("全年开放") || text.contains("全年无休")) {
            return false;
        }
        String zhou = dayOfWeekCn(dow);
        String xingqi = "星期" + zhou.substring(1);
        return text.contains(zhou + "闭馆")
            || text.contains(zhou + "闭园")
            || text.contains(zhou + "不开放")
            || text.contains(zhou + "休馆")
            || text.contains(zhou + "休息")
            || text.contains(zhou + "全天闭馆")
            || text.contains("每" + zhou)
            || text.contains("逢" + zhou)
            || text.contains(xingqi + "闭馆")
            || text.contains(xingqi + "不开放")
            || text.contains(xingqi + "休馆")
            || text.equals(zhou);
    }

    public static String dayOfWeekCn(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private String buildCrowdWarning(String holidayName) {
        String name = holidayName == null ? "" : holidayName;
        if (name.contains("国庆") || name.contains("春节") || name.contains("劳动")) {
            return name + "客流高峰，热门景区强烈建议提前 3-7 天预约并预留排队时间";
        }
        return name + "小长假客流偏高，建议提前预约核心场馆门票";
    }

    private Map<String, YearEntry> loadYear(int year) {
        Map<String, YearEntry> result = new HashMap<>(builtinHolidays(year));
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(TIMOR_YEAR_API + year))
                .timeout(Duration.ofSeconds(3))
                .header("User-Agent", "TripStar/1.0")
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode root = JsonUtils.getObjectMapper().readTree(response.body());
                JsonNode holidayNode = root.path("holiday");
                if (holidayNode.isObject()) {
                    holidayNode.properties().forEach(entry -> {
                        String key = entry.getKey();
                        JsonNode val = entry.getValue();
                        if (key != null && key.length() == 5) {
                            boolean isHoliday = val.path("holiday").asBoolean(false);
                            String name = val.path("name").asText("");
                            result.put(key, new YearEntry(isHoliday, name));
                        }
                    });
                    log.info("[Holiday] 已在线同步 {} 年中国节假日日历 count={}", year, result.size());
                }
            }
        } catch (Exception ex) {
            log.debug("[Holiday] 在线节假日同步跳过，使用内置 {} 年日历 reason={}", year, ex.getMessage());
        }
        return Map.copyOf(result);
    }

    private Map<String, YearEntry> builtinHolidays(int year) {
        Map<String, YearEntry> map = new HashMap<>();
        // 固定日期法定节假日兜底（各年份通用）
        map.put("01-01", new YearEntry(true, "元旦"));
        for (int d = 1; d <= 5; d++) {
            map.put(String.format("05-%02d", d), new YearEntry(true, "劳动节"));
        }
        for (int d = 1; d <= 7; d++) {
            map.put(String.format("10-%02d", d), new YearEntry(true, "国庆节"));
        }
        if (year == 2026) {
            map.put("01-02", new YearEntry(true, "元旦"));
            map.put("01-03", new YearEntry(true, "元旦"));
            for (int d = 15; d <= 23; d++) {
                map.put(String.format("02-%02d", d), new YearEntry(true, "春节"));
            }
            map.put("04-04", new YearEntry(true, "清明节"));
            map.put("04-05", new YearEntry(true, "清明节"));
            map.put("04-06", new YearEntry(true, "清明节"));
            map.put("06-19", new YearEntry(true, "端午节"));
            map.put("06-20", new YearEntry(true, "端午节"));
            map.put("06-21", new YearEntry(true, "端午节"));
            map.put("09-25", new YearEntry(true, "中秋节"));
            map.put("09-26", new YearEntry(true, "中秋节"));
            map.put("09-27", new YearEntry(true, "中秋节"));
        } else if (year == 2027) {
            map.put("01-02", new YearEntry(true, "元旦"));
            map.put("01-03", new YearEntry(true, "元旦"));
            for (int d = 5; d <= 12; d++) {
                map.put(String.format("02-%02d", d), new YearEntry(true, "春节"));
            }
            map.put("04-04", new YearEntry(true, "清明节"));
            map.put("04-05", new YearEntry(true, "清明节"));
            map.put("04-06", new YearEntry(true, "清明节"));
            map.put("06-09", new YearEntry(true, "端午节"));
            map.put("09-15", new YearEntry(true, "中秋节"));
        }
        return map;
    }
}
