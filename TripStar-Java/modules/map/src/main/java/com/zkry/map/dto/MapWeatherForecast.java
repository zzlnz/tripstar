package com.zkry.map.dto;

public record MapWeatherForecast(
    String date,
    String city,
    String dayWeather,
    String nightWeather,
    Integer dayTemp,
    Integer nightTemp,
    String windDirection,
    String windPower,
    String source,
    Integer precipProb,
    String advisory
) {
    /** 兼容旧 8 参数构造（默认来源 amap）。 */
    public MapWeatherForecast(
        String date,
        String city,
        String dayWeather,
        String nightWeather,
        Integer dayTemp,
        Integer nightTemp,
        String windDirection,
        String windPower
    ) {
        this(date, city, dayWeather, nightWeather, dayTemp, nightTemp, windDirection, windPower,
            "amap", null, "");
    }

    public String safeSource() {
        return source == null || source.isBlank() ? "amap" : source;
    }

    public String safeAdvisory() {
        return advisory == null ? "" : advisory;
    }
}
