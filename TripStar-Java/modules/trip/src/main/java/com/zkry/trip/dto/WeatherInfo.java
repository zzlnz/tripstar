package com.zkry.trip.dto;

public record WeatherInfo(
    String date,
    String city,
    String day_weather,
    String night_weather,
    Integer day_temp,
    Integer night_temp,
    String wind_direction,
    String wind_power,
    String source,
    Integer precip_prob,
    String advisory
) {
    /** 兼容旧 8 参数构造。 */
    public WeatherInfo(
        String date,
        String city,
        String day_weather,
        String night_weather,
        Integer day_temp,
        Integer night_temp,
        String wind_direction,
        String wind_power
    ) {
        this(date, city, day_weather, night_weather, day_temp, night_temp, wind_direction, wind_power,
            "amap", null, "");
    }
}
