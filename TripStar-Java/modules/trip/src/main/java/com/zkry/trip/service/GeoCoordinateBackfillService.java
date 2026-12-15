package com.zkry.trip.service;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 全链路经纬度兜底补齐服务：确保输出到前端的景点、餐食、酒店尽量 100% 具备有效高德坐标。
 */
@Service
public class GeoCoordinateBackfillService {

    private static final Logger log = LoggerFactory.getLogger(GeoCoordinateBackfillService.class);

    @Autowired(required = false)
    private AmapMapContextService amapMapContextService;

    public GeoCoordinateBackfillService() {
    }

    public GeoCoordinateBackfillService(AmapMapContextService amapMapContextService) {
        this.amapMapContextService = amapMapContextService;
    }

    public static boolean isValid(Location loc) {
        return loc != null
            && loc.longitude() != null
            && loc.latitude() != null
            && Math.abs(loc.longitude()) > 0.1
            && Math.abs(loc.latitude()) > 0.1;
    }

    public TripPlan backfill(TripPlan plan) {
        if (plan == null || plan.days() == null || plan.days().isEmpty() || amapMapContextService == null) {
            return plan;
        }
        List<DayPlan> patched = backfillDays(plan.days(), plan.city());
        return new TripPlan(
            plan.city(),
            plan.cities(),
            plan.start_date(),
            plan.end_date(),
            patched,
            plan.weather_info(),
            plan.overall_suggestions(),
            plan.budget(),
            plan.safeTransportMode(),
            plan.safeTitle(),
            plan.safeSources(),
            plan.safeIntercityTransports(),
            plan.safeUserNotes(),
            plan.safeRequirementHighlights()
        );
    }

    public List<DayPlan> backfillDays(List<DayPlan> days, String fallbackCity) {
        if (days == null || days.isEmpty() || amapMapContextService == null) {
            return days == null ? List.of() : days;
        }
        List<DayPlan> result = new ArrayList<>(days.size());
        Set<String> usedMeals = new HashSet<>();
        for (DayPlan day : days) {
            if (day != null && day.meals() != null) {
                day.meals().forEach(m -> {
                    if (m != null && m.name() != null && !isPlaceholderMeal(m.name())) {
                        usedMeals.add(m.name());
                    }
                });
            }
        }

        for (DayPlan day : days) {
            if (day == null) {
                continue;
            }
            String city = (day.city() == null || day.city().isBlank())
                ? (fallbackCity == null ? "" : fallbackCity.trim())
                : day.city().trim();
            if (city.isBlank()) {
                result.add(day);
                continue;
            }

            List<Attraction> attrs = backfillAttractions(city, day.attractions());
            MapPoint dayAnchor = resolveDayAnchor(city, attrs, day.hotel());
            Hotel hotel = backfillHotel(city, day.hotel(), dayAnchor);
            List<Meal> meals = backfillMeals(city, day.meals(), hotel, attrs, dayAnchor, usedMeals);

            result.add(new DayPlan(
                day.date(),
                day.day_index(),
                day.city(),
                day.is_transfer_day(),
                day.transfer_info(),
                day.description(),
                day.transportation(),
                day.accommodation(),
                hotel,
                attrs,
                meals,
                day.safeAlternatives(),
                day.safeHolidayInfo()
            ));
        }
        return List.copyOf(result);
    }

    private List<Attraction> backfillAttractions(String city, List<Attraction> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<Attraction> out = new ArrayList<>(source.size());
        for (Attraction a : source) {
            if (a == null) {
                continue;
            }
            if (isValid(a.location())) {
                out.add(a);
                continue;
            }
            MapPoi matched = searchFirstWithCoords(city, a.name(), "");
            if (matched != null && matched.location() != null && matched.location().available()) {
                out.add(new Attraction(
                    a.name(),
                    isBlank(a.address()) ? matched.address() : a.address(),
                    new Location(matched.location().longitude(), matched.location().latitude()),
                    a.visit_duration(),
                    a.description(),
                    a.category(),
                    a.rating(),
                    isBlank(a.image_url()) ? matched.photoUrl() : a.image_url(),
                    a.ticket_price(),
                    a.start_time(),
                    a.end_time(),
                    a.transit_from_prev(),
                    isBlank(a.open_time()) ? matched.openTimeToday() : a.open_time(),
                    a.tips(),
                    a.price_source(),
                    a.reservation_required(),
                    a.reservation_tip(),
                    a.closed_days(),
                    a.price_type(),
                    a.price_note(),
                    a.official_channel(),
                    a.verified_at()
                ));
            } else {
                out.add(a);
            }
        }
        return List.copyOf(out);
    }

    private Hotel backfillHotel(String city, Hotel hotel, MapPoint anchor) {
        if (hotel == null || isValid(hotel.location())) {
            return hotel;
        }
        MapPoi matched = !isPlaceholderHotel(hotel.name())
            ? searchFirstWithCoords(city, hotel.name(), "100000")
            : null;
        if (matched == null && anchor != null && anchor.available()) {
            matched = searchAroundFirst(city, anchor, 3500, "100100", "");
        }
        if (matched == null) {
            matched = searchFirstWithCoords(city, city + " 全季酒店", "100100");
        }
        if (matched == null || matched.location() == null || !matched.location().available()) {
            return hotel;
        }
        String finalName = isPlaceholderHotel(hotel.name()) ? matched.name() : hotel.name();
        String finalAddress = (isPlaceholderHotel(hotel.name()) || isBlank(hotel.address()) || hotel.address().endsWith("市中心"))
            ? (isBlank(matched.address()) ? hotel.address() : matched.address())
            : hotel.address();
        return new Hotel(
            finalName,
            finalAddress,
            new Location(matched.location().longitude(), matched.location().latitude()),
            hotel.price_range(),
            hotel.rating(),
            hotel.distance(),
            hotel.type(),
            hotel.estimated_cost(),
            isBlank(hotel.image_url()) ? matched.photoUrl() : hotel.image_url(),
            hotel.chain_brand(),
            hotel.hotel_tier()
        );
    }

    private List<Meal> backfillMeals(
        String city,
        List<Meal> meals,
        Hotel hotel,
        List<Attraction> attrs,
        MapPoint dayAnchor,
        Set<String> usedMeals
    ) {
        if (meals == null || meals.isEmpty()) {
            return List.of();
        }
        MapPoint hotelPt = hotel != null && isValid(hotel.location())
            ? new MapPoint(hotel.location().longitude(), hotel.location().latitude())
            : dayAnchor;
        MapPoint firstAttrPt = !attrs.isEmpty() && isValid(attrs.getFirst().location())
            ? new MapPoint(attrs.getFirst().location().longitude(), attrs.getFirst().location().latitude())
            : dayAnchor;
        MapPoint lastAttrPt = !attrs.isEmpty() && isValid(attrs.getLast().location())
            ? new MapPoint(attrs.getLast().location().longitude(), attrs.getLast().location().latitude())
            : dayAnchor;

        List<Meal> out = new ArrayList<>(meals.size());
        for (Meal m : meals) {
            if (m == null) {
                continue;
            }
            if (isValid(m.location())) {
                out.add(m);
                continue;
            }
            boolean placeholder = isPlaceholderMeal(m.name());
            MapPoi matched = placeholder ? null : searchFirstWithCoords(city, m.name(), "050000");
            if (matched == null) {
                MapPoint anchor = "breakfast".equals(m.type())
                    ? hotelPt
                    : ("lunch".equals(m.type()) ? firstAttrPt : lastAttrPt);
                String kw = "breakfast".equals(m.type()) ? "早餐 面馆 汤包" : "特色餐厅 美食";
                if (anchor != null && anchor.available()) {
                    List<MapPoi> around = safeSearchAround(city, anchor, "breakfast".equals(m.type()) ? 1200 : 2000, "050000", kw);
                    matched = around.stream()
                        .filter(p -> p != null && p.location() != null && p.location().available() && !usedMeals.contains(p.name()))
                        .findFirst()
                        .orElse(around.isEmpty() ? null : around.getFirst());
                }
            }
            if (matched != null && matched.location() != null && matched.location().available()) {
                String finalName = placeholder ? matched.name() : m.name();
                usedMeals.add(finalName);
                out.add(new Meal(
                    m.type(),
                    finalName,
                    (placeholder || isBlank(m.address())) ? matched.address() : m.address(),
                    new Location(matched.location().longitude(), matched.location().latitude()),
                    m.description(),
                    m.estimated_cost(),
                    isBlank(m.image_url()) ? matched.photoUrl() : m.image_url(),
                    m.safeStartTime()
                ));
            } else {
                out.add(m);
            }
        }
        return List.copyOf(out);
    }

    private MapPoint resolveDayAnchor(String city, List<Attraction> attrs, Hotel hotel) {
        if (attrs != null) {
            for (Attraction a : attrs) {
                if (a != null && isValid(a.location())) {
                    return new MapPoint(a.location().longitude(), a.location().latitude());
                }
            }
        }
        if (hotel != null && isValid(hotel.location())) {
            return new MapPoint(hotel.location().longitude(), hotel.location().latitude());
        }
        try {
            return amapMapContextService.geocode(city).point();
        } catch (Exception ex) {
            return null;
        }
    }

    private MapPoi searchFirstWithCoords(String city, String keyword, String types) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        try {
            List<MapPoi> list = amapMapContextService.searchPois(city, keyword.trim(), types, 3);
            return list.stream()
                .filter(p -> p != null && p.location() != null && p.location().available())
                .findFirst()
                .orElse(null);
        } catch (Exception ex) {
            log.debug("[CoordBackfill] 搜索坐标失败 city={} kw={} reason={}", city, keyword, ex.getMessage());
            return null;
        }
    }

    private MapPoi searchAroundFirst(String city, MapPoint center, int radius, String types, String kw) {
        List<MapPoi> list = safeSearchAround(city, center, radius, types, kw);
        return list.stream()
            .filter(p -> p != null && p.location() != null && p.location().available())
            .findFirst()
            .orElse(null);
    }

    private List<MapPoi> safeSearchAround(String city, MapPoint center, int radius, String types, String kw) {
        try {
            return amapMapContextService.searchPoisAround(city, center, radius, types, kw, 6);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private boolean isPlaceholderMeal(String name) {
        if (name == null || name.isBlank()) return true;
        return name.contains("当地特色午餐") || name.contains("风味晚餐") || name.contains("特色餐") || name.contains("自理");
    }

    private boolean isPlaceholderHotel(String name) {
        if (name == null || name.isBlank()) return true;
        return name.endsWith("舒适型酒店") || name.endsWith("经济型酒店") || name.endsWith("豪华型酒店")
            || name.endsWith("中端舒适酒店") || name.endsWith("酒店") && name.length() <= 6;
    }

    private boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
