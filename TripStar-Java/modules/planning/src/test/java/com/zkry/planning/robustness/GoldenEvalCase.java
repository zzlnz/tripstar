package com.zkry.planning.robustness;

import java.util.List;
import java.util.Map;

/**
 * 数据驱动 Golden Dataset 用例契约（10 维度 110 组离线 CI 门禁评测模型）。
 */
public record GoldenEvalCase(
    String id,
    String dimension,
    String title,
    String runnerType,
    InputSpec input,
    AssertionSpec assertions
) {

    @Override
    public String toString() {
        return "[" + (id == null ? "?" : id) + "] " + (dimension == null ? "" : dimension)
            + " - " + (title == null ? "" : title);
    }

    public record InputSpec(
        String rawText,
        List<String> cities,
        List<CityStaySpec> cityStays,
        String startDate,
        Integer budget,
        String budgetScope,
        String transportation,
        String accommodation,
        String companionType,
        Integer companionCount,
        String pace,
        List<String> preferences,
        List<String> mustSee,
        List<String> avoidKeywords,
        List<PoiSpec> attractions,
        List<PoiSpec> hotels,
        List<PoiSpec> restaurants,
        List<WeatherSpec> weatherForecasts,
        List<SpotFactSpec> spotFacts,
        List<IntercitySpec> intercityTransports,
        List<RouteDaySpec> routeDays,
        Boolean runSchedule,
        Boolean runPostProcessor,
        String securityMode,
        Integer maxLength,
        String targetName,
        String targetKind,
        Integer reactCallsCount,
        String ttlCategory,
        String ttlSubCategory
    ) {
        public List<String> safeCities() { return cities == null ? List.of() : cities; }
        public List<CityStaySpec> safeCityStays() { return cityStays == null ? List.of() : cityStays; }
        public List<String> safePreferences() { return preferences == null ? List.of() : preferences; }
        public List<String> safeMustSee() { return mustSee == null ? List.of() : mustSee; }
        public List<String> safeAvoidKeywords() { return avoidKeywords == null ? List.of() : avoidKeywords; }
        public List<PoiSpec> safeAttractions() { return attractions == null ? List.of() : attractions; }
        public List<PoiSpec> safeHotels() { return hotels == null ? List.of() : hotels; }
        public List<PoiSpec> safeRestaurants() { return restaurants == null ? List.of() : restaurants; }
        public List<WeatherSpec> safeWeatherForecasts() { return weatherForecasts == null ? List.of() : weatherForecasts; }
        public List<SpotFactSpec> safeSpotFacts() { return spotFacts == null ? List.of() : spotFacts; }
        public List<IntercitySpec> safeIntercityTransports() { return intercityTransports == null ? List.of() : intercityTransports; }
        public List<RouteDaySpec> safeRouteDays() { return routeDays == null ? List.of() : routeDays; }
        public boolean safeRunSchedule() { return Boolean.TRUE.equals(runSchedule); }
        public boolean safeRunPostProcessor() { return Boolean.TRUE.equals(runPostProcessor); }
    }

    public record CityStaySpec(String city, Integer days) {}

    public record PoiSpec(
        String id,
        String city,
        String name,
        String address,
        Double lng,
        Double lat,
        String type,
        String rating,
        String openTimeToday,
        String openTimeWeek,
        Boolean openTimeKnown,
        Double cost,
        String tag,
        KnowledgeMetaSpec knowledge
    ) {}

    public record KnowledgeMetaSpec(
        String subCategory,
        String vibeTags,
        String audienceTags,
        String bestTimeSlots,
        String highlights,
        String avoidTips,
        Double popularityScore,
        Integer feedbackAccept,
        Integer feedbackReject,
        String sourceType,
        Integer ageDays
    ) {}

    public record WeatherSpec(
        String city,
        String date,
        String dayWeather,
        String nightWeather,
        Integer dayTemp,
        Integer nightTemp,
        String source,
        Integer precipProb
    ) {}

    public record SpotFactSpec(
        String city,
        String name,
        Integer ticketPrice,
        String priceType,
        String closedDays,
        String openHours,
        Boolean reservationRequired
    ) {}

    public record IntercitySpec(
        String fromCity,
        String toCity,
        String mode,
        Integer durationMinutes,
        Integer estimatedCost,
        String summary
    ) {}

    public record RouteDaySpec(
        Integer dayIndex,
        List<StopSpec> stops,
        List<String> mealIds,
        String hotelId,
        String theme,
        String narrative,
        String breakfastId
    ) {
        public int safeDayIndex() { return dayIndex == null ? 0 : dayIndex; }
        public List<StopSpec> safeStops() { return stops == null ? List.of() : stops; }
        public List<String> safeMealIds() { return mealIds == null ? List.of() : mealIds; }
    }

    public record StopSpec(String poiId, Integer startMinute, Integer endMinute) {}

    public record ActivityAssertion(
        String kind,
        String timeSlot,
        String keywordContains,
        String amapTypeContains,
        Integer dayIndex
    ) {}

    public record AssertionSpec(
        String expectedDayStart,
        String expectedDayEnd,
        Integer expectedDayEndMinute,
        Boolean expectedAllowLateNight,
        String expectedPace,
        Integer expectedMaxWalkingKm,
        String expectedLocationPrefContains,
        List<String> expectedDietaryContains,
        List<String> expectedVibeContains,
        List<String> expectedAvoidContains,
        List<ActivityAssertion> expectedActivities,
        List<String> forbiddenActivityKinds,
        Boolean highlightCheck,
        Boolean highlightMustPreserveBar,
        List<String> mustContainDefectCodes,
        List<String> mustExcludeDefectCodes,
        Integer minFirstStopStartMinute,
        Integer maxFirstStopStartMinute,
        Integer minLastStopStartMinute,
        Integer minHotelReturnMinute,
        Integer maxHotelReturnMinute,
        Integer expectedMaxStopsForDayIndex,
        Integer expectedMaxStopsForDay,
        Integer expectedTransferStartDayIndex,
        Integer expectedTransferStartMinute,
        List<String> mustContainStopIds,
        List<String> mustExcludeStopIds,
        List<String> mustContainMealIds,
        List<String> mustExcludeMealIds,
        List<String> expectedRemediationContains,
        Boolean expectRemediationsNonEmpty,
        Boolean expectAllSatisfied,
        List<String> expectedViolatingPoiNames,
        List<String> expectedSafePoiNames,
        String expectedBreakfastNameContains,
        List<String> forbiddenBreakfastKeywords,
        Boolean expectBreakfastPreserved,
        Boolean expectUnknownTicketNull,
        Integer expectedMinUnverifiedTickets,
        Boolean expectedBudgetOver,
        Integer expectedMinIntercityCost,
        String expectedHotelNameContains,
        String expectedLastAttractionKind,
        String expectedLastAttractionSlotLabel,
        Integer minObjectiveScore,
        Integer maxObjectiveScore,
        List<String> expectedPoolContains,
        List<String> expectedPoolExcludes,
        String expectedFirstRankedName,
        List<String> expectedHigherBonusPair,
        Integer expectedTtlDays,
        Map<String, String> expectedActivityKinds,
        Boolean expectedBlocked,
        String expectedRiskLevel,
        List<String> matchedRulesContains,
        List<String> sanitizedTextContains,
        List<String> sanitizedTextNotContains,
        Boolean expectBizException,
        Boolean expectMatchNull,
        String expectedMatchName,
        Integer expectedMergedCount,
        List<String> expectedMergedContains,
        Double minNameSimilarity,
        Boolean expectReactBudgetGuard,
        Integer expectedMinDays,
        List<String> expectedPlanAttractionContains,
        List<String> expectedPlanAttractionExcludes,
        List<String> expectedWeatherSources,
        Integer minRainyDayIndoorCount
    ) {
        public List<String> safeExpectedDietaryContains() { return expectedDietaryContains == null ? List.of() : expectedDietaryContains; }
        public List<String> safeExpectedVibeContains() { return expectedVibeContains == null ? List.of() : expectedVibeContains; }
        public List<String> safeExpectedAvoidContains() { return expectedAvoidContains == null ? List.of() : expectedAvoidContains; }
        public List<ActivityAssertion> safeExpectedActivities() { return expectedActivities == null ? List.of() : expectedActivities; }
        public List<String> safeForbiddenActivityKinds() { return forbiddenActivityKinds == null ? List.of() : forbiddenActivityKinds; }
        public List<String> safeMustContainDefectCodes() { return mustContainDefectCodes == null ? List.of() : mustContainDefectCodes; }
        public List<String> safeMustExcludeDefectCodes() { return mustExcludeDefectCodes == null ? List.of() : mustExcludeDefectCodes; }
        public List<String> safeMustContainStopIds() { return mustContainStopIds == null ? List.of() : mustContainStopIds; }
        public List<String> safeMustExcludeStopIds() { return mustExcludeStopIds == null ? List.of() : mustExcludeStopIds; }
        public List<String> safeMustContainMealIds() { return mustContainMealIds == null ? List.of() : mustContainMealIds; }
        public List<String> safeMustExcludeMealIds() { return mustExcludeMealIds == null ? List.of() : mustExcludeMealIds; }
        public List<String> safeExpectedRemediationContains() { return expectedRemediationContains == null ? List.of() : expectedRemediationContains; }
        public List<String> safeExpectedViolatingPoiNames() { return expectedViolatingPoiNames == null ? List.of() : expectedViolatingPoiNames; }
        public List<String> safeExpectedSafePoiNames() { return expectedSafePoiNames == null ? List.of() : expectedSafePoiNames; }
        public List<String> safeForbiddenBreakfastKeywords() { return forbiddenBreakfastKeywords == null ? List.of() : forbiddenBreakfastKeywords; }
        public List<String> safeExpectedPoolContains() { return expectedPoolContains == null ? List.of() : expectedPoolContains; }
        public List<String> safeExpectedPoolExcludes() { return expectedPoolExcludes == null ? List.of() : expectedPoolExcludes; }
        public List<String> safeExpectedHigherBonusPair() { return expectedHigherBonusPair == null ? List.of() : expectedHigherBonusPair; }
        public Map<String, String> safeExpectedActivityKinds() { return expectedActivityKinds == null ? Map.of() : expectedActivityKinds; }
        public List<String> safeMatchedRulesContains() { return matchedRulesContains == null ? List.of() : matchedRulesContains; }
        public List<String> safeSanitizedTextContains() { return sanitizedTextContains == null ? List.of() : sanitizedTextContains; }
        public List<String> safeSanitizedTextNotContains() { return sanitizedTextNotContains == null ? List.of() : sanitizedTextNotContains; }
        public List<String> safeExpectedMergedContains() { return expectedMergedContains == null ? List.of() : expectedMergedContains; }
        public List<String> safeExpectedPlanAttractionContains() { return expectedPlanAttractionContains == null ? List.of() : expectedPlanAttractionContains; }
        public List<String> safeExpectedPlanAttractionExcludes() { return expectedPlanAttractionExcludes == null ? List.of() : expectedPlanAttractionExcludes; }
        public List<String> safeExpectedWeatherSources() { return expectedWeatherSources == null ? List.of() : expectedWeatherSources; }
    }
}
