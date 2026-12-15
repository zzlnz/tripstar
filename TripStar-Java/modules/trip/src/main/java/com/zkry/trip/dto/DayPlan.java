package com.zkry.trip.dto;

import java.util.List;

public record DayPlan(
    String date,
    Integer day_index,
    String city,
    Boolean is_transfer_day,
    String transfer_info,
    String description,
    String transportation,
    String accommodation,
    Hotel hotel,
    List<Attraction> attractions,
    List<Meal> meals,
    List<Attraction> alternatives,
    String holiday_info,
    String hotel_return_time
) {
    /** 兼容旧 11 参数构造：没有备选点、节假日标注与回酒店时间。 */
    public DayPlan(
        String date,
        Integer day_index,
        String city,
        Boolean is_transfer_day,
        String transfer_info,
        String description,
        String transportation,
        String accommodation,
        Hotel hotel,
        List<Attraction> attractions,
        List<Meal> meals
    ) {
        this(date, day_index, city, is_transfer_day, transfer_info, description, transportation,
            accommodation, hotel, attractions, meals, List.of(), "", "");
    }

    /** 兼容旧 12 参数构造：没有节假日标注与回酒店时间。 */
    public DayPlan(
        String date,
        Integer day_index,
        String city,
        Boolean is_transfer_day,
        String transfer_info,
        String description,
        String transportation,
        String accommodation,
        Hotel hotel,
        List<Attraction> attractions,
        List<Meal> meals,
        List<Attraction> alternatives
    ) {
        this(date, day_index, city, is_transfer_day, transfer_info, description, transportation,
            accommodation, hotel, attractions, meals, alternatives, "", "");
    }

    /** 兼容旧 13 参数构造：没有动态回酒店时间。 */
    public DayPlan(
        String date,
        Integer day_index,
        String city,
        Boolean is_transfer_day,
        String transfer_info,
        String description,
        String transportation,
        String accommodation,
        Hotel hotel,
        List<Attraction> attractions,
        List<Meal> meals,
        List<Attraction> alternatives,
        String holiday_info
    ) {
        this(date, day_index, city, is_transfer_day, transfer_info, description, transportation,
            accommodation, hotel, attractions, meals, alternatives, holiday_info, "");
    }

    public List<Attraction> safeAlternatives() {
        return alternatives == null ? List.of() : alternatives;
    }

    public String safeHolidayInfo() {
        return holiday_info == null ? "" : holiday_info;
    }

    public String safeHotelReturnTime() {
        return hotel_return_time == null ? "" : hotel_return_time.trim();
    }
}
