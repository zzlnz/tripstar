package com.zkry.planning.extraction;

import com.zkry.planning.api.dto.TripForm;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.CityStay;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 表单入口 → 需求模型：跳过对话，但同样走归一化与校验。 */
@Component
public class RequirementsFactory {

    private static final Set<String> PREFERENCES = Set.of(
        "历史文化", "自然风光", "美食", "亲子", "艺术", "购物", "休闲"
    );

    public TripRequirements fromForm(TripForm form) {
        if (form == null) {
            return new RequirementsMerger().empty();
        }
        List<CityStay> cities = new ArrayList<>();
        int total = 0;
        for (CityStay stay : form.safeCities()) {
            if (stay == null || stay.city() == null || stay.city().isBlank() || total >= 15) {
                continue;
            }
            int days = stay.safeDays();
            int actual = Math.min(days, 15 - total);
            cities.add(new CityStay(stay.city().trim(), actual));
            total += actual;
        }
        List<String> preferences = form.safePreferences().stream()
            .filter(PREFERENCES::contains)
            .distinct()
            .limit(3)
            .toList();
        String accommodation = form.accommodation() == null || form.accommodation().isBlank()
            ? "舒适型酒店"
            : form.accommodation().trim();
        String transportation = TripRequirements.normalizeTransportation(form.transportation());
        List<String> mustSee = form.safeMustSee().stream()
            .filter(item -> item != null && !item.isBlank())
            .map(String::trim)
            .distinct()
            .limit(12)
            .toList();
        List<String> avoid = form.safeAvoid().stream()
            .filter(item -> item != null && !item.isBlank())
            .map(String::trim)
            .distinct()
            .limit(6)
            .toList();
        return new TripRequirements(
            List.copyOf(cities),
            RequirementsMerger.normalizeStartDate(form.start_date()),
            form.budget() != null && form.budget() >= 300 && form.budget() <= 100000 ? form.budget() : null,
            "total",
            transportation.isBlank() ? "公共交通" : transportation,
            accommodation,
            Companions.unknown(),
            "normal",
            preferences,
            mustSee,
            avoid,
            form.free_text_input() == null ? "" : form.free_text_input().trim(),
            cities.isEmpty() ? 0.2 : 0.95
        );
    }
}
