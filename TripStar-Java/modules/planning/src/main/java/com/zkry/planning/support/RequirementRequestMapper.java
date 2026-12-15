package com.zkry.planning.support;

import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.TripRequest;
import java.time.LocalDate;

/** 需求 → 旧 DTO 的适配：研究、预算与天气仍复用 trip 模块的既有能力。 */
public final class RequirementRequestMapper {

    private RequirementRequestMapper() {
    }

    public static TripRequest toRequest(TripRequirements requirements, LocalDate start) {
        int totalDays = Math.max(1, requirements.totalDays());
        return new TripRequest(
            requirements.primaryCity(),
            requirements.safeCities(),
            start.toString(),
            start.plusDays(totalDays - 1L).toString(),
            totalDays,
            requirements.safeBudget(),
            true,
            requirements.safeTransportation(),
            requirements.safeAccommodation(),
            requirements.safePreferences(),
            requirements.safeNotes(),
            "zh",
            requirements.safeTransportMode(),
            requirements.safeConstraints()
        );
    }
}
