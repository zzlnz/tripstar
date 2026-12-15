package com.zkry.planning.support;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.trip.service.LiveTravelFactService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 路线 → prompt 文本：为 AI 审核与修复提供带实测距离、营业时间与预算明细的客观摘要，
 * 避免大模型脱离事实臆测“预算超支”或“餐厅绕路”。
 */
public final class RouteSummaryFormatter {

    private RouteSummaryFormatter() {
    }

    public static String format(PlanningContext context, PlannedRoute route) {
        if (context == null || route == null || route.safeDays().isEmpty()) {
            return "（空行程）";
        }
        StringBuilder sb = new StringBuilder();
        List<PlannedDay> days = route.safeDays().stream()
            .sorted(Comparator.comparingInt(PlannedDay::dayIndex))
            .toList();

        long totalCommuteMin = 0;
        int countedDays = 0;
        double maxLegKm = 0;
        double mealKmSum = 0;
        int mealKmCount = 0;
        double hotelKmSum = 0;
        int hotelKmCount = 0;
        Set<String> visitedNames = new HashSet<>();

        for (PlannedDay day : days) {
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            sb.append("Day ").append(day.dayIndex() + 1).append("（").append(city).append("）");
            if (!day.safeTheme().isBlank()) {
                sb.append(" 主题：").append(day.safeTheme());
            }
            sb.append('\n');

            MapPoi hotel = day.hotelPoiId() == null
                ? null
                : context.catalog().hotel(day.hotelPoiId()).orElse(null);
            MapPoint startPt = hotel != null && hotel.location() != null
                ? hotel.location()
                : context.catalog().center(city);

            List<String> stopLabels = new ArrayList<>();
            List<String> legLabels = new ArrayList<>();
            MapPoint current = startPt;
            String currentName = hotel != null ? "酒店" : "市中心";
            int dayMinutes = 0;
            double dayHotelKm = 0;
            int dayHotelCount = 0;
            MapPoint firstStopPt = null;
            MapPoint lastStopPt = null;

            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi == null) {
                    continue;
                }
                if (poi.name() != null) {
                    visitedNames.add(poi.name());
                }
                var fact = context.spotFact(city, poi.name());
                var resolved = LiveTravelFactService.resolveAttractionPricing(poi.name(), poi.type(), fact);
                StringBuilder label = new StringBuilder();
                if (stop.hasTime()) {
                    label.append(fmtClock(stop.startMinute())).append('-').append(fmtClock(stop.endMinute())).append(' ');
                }
                label.append(poi.name()).append('（');
                if (resolved.isUnknownPrice()) {
                    label.append("门票以官方为准");
                } else if (resolved.ticketPrice() != null && resolved.ticketPrice() == 0) {
                    label.append("free_reservation".equals(resolved.safePriceType()) ? "免费需预约" : "免费");
                } else {
                    label.append("门票¥").append(resolved.ticketPrice());
                }
                String open = context.effectiveOpenHours(city, poi);
                if (open != null && !open.isBlank()) {
                    label.append("，开放 ").append(open.trim());
                }
                if (fact != null && fact.closedDays() != null && !fact.closedDays().isBlank()) {
                    label.append("，").append(fact.closedDays().trim());
                }
                label.append('）');
                stopLabels.add(label.toString());

                if (poi.location() != null && poi.location().available()) {
                    if (firstStopPt == null) {
                        firstStopPt = poi.location();
                    }
                    lastStopPt = poi.location();
                    if (current != null && current.available()) {
                        double km = GeoUtils.km(current, poi.location());
                        int min = GeoUtils.minutes(current, poi.location(), context.drive());
                        dayMinutes += min;
                        maxLegKm = Math.max(maxLegKm, km);
                        legLabels.add(currentName + "→" + poi.name() + " " + fmtKm(km) + "km/" + min + "分");
                    }
                    if (hotel != null && hotel.location() != null && hotel.location().available()) {
                        double hk = GeoUtils.km(hotel.location(), poi.location());
                        dayHotelKm += hk;
                        dayHotelCount++;
                        hotelKmSum += hk;
                        hotelKmCount++;
                    }
                    current = poi.location();
                    currentName = poi.name();
                }
            }

            if (hotel != null && hotel.location() != null && hotel.location().available()
                && current != null && current.available() && !day.safeStops().isEmpty()) {
                double backKm = GeoUtils.km(current, hotel.location());
                int backMin = GeoUtils.minutes(current, hotel.location(), context.drive());
                dayMinutes += backMin;
                maxLegKm = Math.max(maxLegKm, backKm);
                legLabels.add(currentName + "→酒店 " + fmtKm(backKm) + "km/" + backMin + "分");
            }
            if (!day.safeStops().isEmpty()) {
                totalCommuteMin += dayMinutes;
                countedDays++;
            }

            sb.append("  景点：").append(stopLabels.isEmpty() ? "无" : String.join("、", stopLabels)).append('\n');

            if (hotel == null) {
                sb.append("  酒店：未指定\n");
            } else {
                int nightCost = RouteBudgetEstimator.hotelNightCost(hotel, context.requirements().safeAccommodation());
                sb.append("  酒店：").append(hotel.name())
                    .append("（约¥").append(nightCost).append("/晚");
                if (dayHotelCount > 0) {
                    sb.append("，距当日景点均距 ").append(fmtKm(dayHotelKm / dayHotelCount)).append("km");
                }
                sb.append("）\n");
            }

            List<String> mealLabels = new ArrayList<>();
            List<String> mealIds = day.safeMealPoiIds();
            for (int i = 0; i < mealIds.size(); i++) {
                MapPoi meal = context.catalog().restaurant(mealIds.get(i)).orElse(null);
                if (meal == null) {
                    continue;
                }
                boolean isLunch = i == 0;
                int cost = RouteBudgetEstimator.mealCost(meal, isLunch);
                StringBuilder ml = new StringBuilder(isLunch ? "午餐 " : "晚餐 ");
                ml.append(meal.name()).append("（人均约¥").append(cost);
                if (meal.location() != null && meal.location().available()) {
                    if (isLunch && firstStopPt != null) {
                        double km = GeoUtils.km(firstStopPt, meal.location());
                        mealKmSum += km;
                        mealKmCount++;
                        ml.append("，距首站 ").append(fmtKm(km)).append("km");
                    } else if (!isLunch) {
                        double kmLast = lastStopPt != null ? GeoUtils.km(lastStopPt, meal.location()) : -1;
                        double kmHotel = hotel != null && hotel.location() != null && hotel.location().available()
                            ? GeoUtils.km(hotel.location(), meal.location()) : -1;
                        double bestKm = Double.MAX_VALUE;
                        if (kmLast >= 0) {
                            bestKm = Math.min(bestKm, kmLast);
                            ml.append("，距末站 ").append(fmtKm(kmLast)).append("km");
                        }
                        if (kmHotel >= 0) {
                            bestKm = Math.min(bestKm, kmHotel);
                            ml.append(kmLast >= 0 ? "/距酒店 " : "，距酒店 ").append(fmtKm(kmHotel)).append("km");
                        }
                        if (bestKm < Double.MAX_VALUE) {
                            mealKmSum += bestKm;
                            mealKmCount++;
                        }
                    }
                }
                ml.append("）");
                mealLabels.add(ml.toString());
            }
            sb.append("  餐食：").append(mealLabels.isEmpty() ? "缺失" : String.join("；", mealLabels)).append('\n');
            sb.append("  通勤估算：").append(dayMinutes).append(" 分钟");
            if (!legLabels.isEmpty()) {
                sb.append("（").append(String.join("；", legLabels)).append("）");
            }
            sb.append('\n');
        }

        // 追加客观事实汇总块，防止审核模型脱离真实数据臆测预算与距离。
        RouteBudgetEstimator.Estimate budget = RouteBudgetEstimator.estimate(context, route);
        sb.append("【客观核验汇总（程序已核算，请直接采信，禁止脱离以下事实臆测）】\n");
        sb.append("  预算核算：").append(budget.summaryLine()).append('\n');
        if (!context.requirements().safeMustSee().isEmpty()) {
            List<String> mustStatus = new ArrayList<>();
            for (String item : context.requirements().safeMustSee()) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                String trimmed = item.trim();
                boolean hit = visitedNames.stream().anyMatch(n -> n.contains(trimmed));
                mustStatus.add(trimmed + (hit ? "（已覆盖）" : "（未覆盖）"));
            }
            if (!mustStatus.isEmpty()) {
                sb.append("  必去核验：").append(String.join("、", mustStatus)).append('\n');
            }
        }
        long avgCommute = countedDays == 0 ? 0 : Math.round((double) totalCommuteMin / countedDays);
        sb.append("  动线指标：日均通勤约 ").append(avgCommute)
            .append(" 分钟，最长单段 ").append(fmtKm(maxLegKm)).append("km");
        if (mealKmCount > 0) {
            sb.append("，餐食距动线均距 ").append(fmtKm(mealKmSum / mealKmCount)).append("km");
        }
        if (hotelKmCount > 0) {
            sb.append("，酒店距景点均距 ").append(fmtKm(hotelKmSum / hotelKmCount)).append("km");
        }
        return sb.toString().trim();
    }

    private static String fmtKm(double km) {
        return String.format(Locale.ROOT, "%.1f", Math.max(0.0, km));
    }

    private static String fmtClock(int minutes) {
        int safe = Math.max(0, Math.min(23 * 60 + 59, minutes));
        return String.format(Locale.ROOT, "%02d:%02d", safe / 60, safe % 60);
    }
}
