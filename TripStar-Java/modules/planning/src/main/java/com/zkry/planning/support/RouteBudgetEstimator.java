package com.zkry.planning.support;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.planning.TicketPriceCatalog;
import java.util.Comparator;
import java.util.List;

/**
 * 路线预算实时估算器：与 PlanAssembler / TripPlanValidator 保持同口径，
 * 供 RouteQualityScorer、RouteSummaryFormatter、ObjectiveReviewBaseline 共享使用。
 */
public final class RouteBudgetEstimator {

    private static volatile TicketPriceCatalog sharedTickets;

    private RouteBudgetEstimator() {
    }

    public record Estimate(
        int attractions,
        int hotels,
        int meals,
        int transport,
        int interCity,
        int total,
        int targetBudget
    ) {
        public boolean hasTarget() {
            return targetBudget > 0;
        }

        public double ratio() {
            return targetBudget > 0 ? (double) total / targetBudget : 0.85;
        }

        public int ratioPercent() {
            return targetBudget > 0 ? (int) Math.round(100.0 * total / targetBudget) : 0;
        }

        public String summaryLine() {
            String detail = "住宿 ¥" + hotels
                + " + 餐饮 ¥" + meals
                + " + 门票 ¥" + attractions
                + " + 市内交通 ¥" + transport
                + (interCity > 0 ? " + 城际交通 ¥" + interCity : "");
            if (!hasTarget()) {
                return "估算总花费 ¥" + total + "（" + detail + "；未指定预算上限）";
            }
            String verdict = ratio() <= 1.0
                ? "未超预算"
                : (ratio() <= 1.1 ? "略超预算" : "超出预算");
            return "估算总花费 ¥" + total + " / 目标预算 ¥" + targetBudget
                + "（占比 " + ratioPercent() + "%，" + verdict + "：" + detail + "）";
        }
    }

    public static Estimate estimate(PlanningContext context, PlannedRoute route) {
        return estimate(context, route, defaultTickets());
    }

    public static Estimate estimate(PlanningContext context, PlannedRoute route, TicketPriceCatalog tickets) {
        if (context == null || route == null || route.safeDays().isEmpty()) {
            return new Estimate(0, 0, 0, 0, 0, 0, targetBudget(context));
        }
        TicketPriceCatalog catalog = tickets == null ? defaultTickets() : tickets;
        List<PlannedDay> days = route.safeDays().stream()
            .sorted(Comparator.comparingInt(PlannedDay::dayIndex))
            .toList();

        int attractions = 0;
        int hotels = 0;
        int meals = 0;
        int transport = 0;
        int interCity = 0;

        String prevCity = "";
        MapPoint prevPoint = null;
        String transportation = context.requirements().safeTransportation();
        String accommodation = context.requirements().safeAccommodation();

        for (PlannedDay day : days) {
            String city = day.dayIndex() >= 0 && day.dayIndex() < context.dayCities().size()
                ? context.dayCities().get(day.dayIndex())
                : "";
            for (PlannedStop stop : day.safeStops()) {
                MapPoi poi = context.catalog().attraction(stop.poiId()).orElse(null);
                if (poi != null) {
                    attractions += ticketPrice(context, catalog, city, poi);
                }
            }
            MapPoi hotel = day.hotelPoiId() == null ? null : context.catalog().hotel(day.hotelPoiId()).orElse(null);
            hotels += hotelNightCost(city, hotel, accommodation);

            List<String> mealIds = day.safeMealPoiIds();
            for (int i = 0; i < mealIds.size(); i++) {
                MapPoi meal = context.catalog().restaurant(mealIds.get(i)).orElse(null);
                meals += mealCost(meal, i == 0);
            }
            transport += dailyLocalTransport(transportation);

            MapPoint currentPoint = firstPoint(context, day, city);
            if (!prevCity.isBlank() && !city.isBlank() && !prevCity.equals(city)) {
                var realLeg = context.transferLeg(prevCity, city);
                if (realLeg != null && realLeg.estimated_cost() != null && realLeg.estimated_cost() > 0) {
                    interCity += realLeg.estimated_cost();
                } else {
                    interCity += interCityCost(prevPoint, currentPoint);
                }
            }
            prevCity = city;
            if (currentPoint != null) {
                prevPoint = currentPoint;
            }
        }

        int total = attractions + hotels + meals + transport + interCity;
        return new Estimate(attractions, hotels, meals, transport, interCity, total, targetBudget(context));
    }

    private static int targetBudget(PlanningContext context) {
        if (context == null || context.requirements() == null || context.requirements().safeBudget() == null) {
            return 0;
        }
        return context.requirements().safeBudget();
    }

    public static int ticketPrice(PlanningContext context, TicketPriceCatalog tickets, String city, MapPoi poi) {
        if (poi == null) {
            return 0;
        }
        var liveFact = context == null ? null : context.spotFact(city, poi.name());
        if (liveFact != null && liveFact.hasPrice()) {
            return liveFact.ticketPrice();
        }
        return 0;
    }

    public static int ticketPrice(TicketPriceCatalog tickets, String city, MapPoi poi) {
        return ticketPrice(null, tickets, city, poi);
    }

    public static int hotelNightCost(String city, MapPoi hotel, String accommodation) {
        if (hotel == null) {
            return HotelBrandCatalog.parseTier(accommodation).midPrice();
        }
        return HotelBrandCatalog.estimateNightlyPrice(
            city, hotel.name(), hotel.type(), hotel.cost(), accommodation);
    }

    public static int hotelNightCost(MapPoi hotel, String accommodation) {
        return hotelNightCost("", hotel, accommodation);
    }

    public static int mealCost(MapPoi meal, boolean lunch) {
        int fallback = lunch ? 70 : 90;
        if (meal != null && meal.hasRealCost() && meal.cost() > 0) {
            return meal.safeCostInt(fallback);
        }
        return fallback;
    }

    public static int dailyLocalTransport(String transportation) {
        if (transportation == null) {
            return 45;
        }
        if (transportation.contains("自驾") || transportation.contains("包车")) {
            return 160;
        }
        if (transportation.contains("打车") || transportation.contains("网约车") || transportation.contains("出租")) {
            return 110;
        }
        if (transportation.contains("步行") || transportation.contains("骑行")) {
            return 20;
        }
        return 45;
    }

    private static int[] hotelRange(String accommodation) {
        if (accommodation.contains("经济")) {
            return new int[] {200, 350};
        }
        if (accommodation.contains("豪华")) {
            return new int[] {800, 1500};
        }
        if (accommodation.contains("民宿")) {
            return new int[] {250, 500};
        }
        return new int[] {350, 600};
    }

    private static MapPoint firstPoint(PlanningContext context, PlannedDay day, String city) {
        for (PlannedStop stop : day.safeStops()) {
            MapPoint pt = context.catalog().attraction(stop.poiId()).map(MapPoi::location).orElse(null);
            if (pt != null && pt.available()) {
                return pt;
            }
        }
        return context.catalog().center(city);
    }

    private static int interCityCost(MapPoint from, MapPoint to) {
        if (from == null || to == null || !from.available() || !to.available()) {
            return 200;
        }
        double km = GeoUtils.km(from, to);
        if (km < 160) {
            return 90;
        }
        if (km < 450) {
            return 200;
        }
        if (km < 950) {
            return 420;
        }
        return 720;
    }

    private static TicketPriceCatalog defaultTickets() {
        TicketPriceCatalog local = sharedTickets;
        if (local == null) {
            synchronized (RouteBudgetEstimator.class) {
                local = sharedTickets;
                if (local == null) {
                    local = new TicketPriceCatalog();
                    sharedTickets = local;
                }
            }
        }
        return local;
    }
}
