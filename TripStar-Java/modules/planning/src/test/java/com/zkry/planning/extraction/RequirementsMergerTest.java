package com.zkry.planning.extraction;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.CityStay;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 需求合并与归一化：城市/天数/预算/同行人/偏好白名单等硬规则。 */
class RequirementsMergerTest {

    private final RequirementsMerger merger = new RequirementsMerger();

    private RequirementDelta delta(
        List<CityStay> cities,
        String startDate,
        Integer budget,
        String transportation,
        String accommodation,
        String companionType,
        Integer companionCount,
        String pace,
        List<String> preferences,
        List<String> mustSee,
        List<String> avoid,
        String notes
    ) {
        return new RequirementDelta(
            cities, startDate, budget, transportation, accommodation,
            companionType, companionCount, pace, preferences, mustSee, avoid, notes
        );
    }

    @Test
    void mergesCitiesAndClampsTotalDays() {
        String future = LocalDate.now().plusDays(20).toString();
        TripRequirements merged = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("北京", 3), new CityStay("上海", 20)),
                future, 4000, "自驾", "五星酒店", null, null, "normal",
                List.of(), List.of(), List.of(), null
            )
        );

        assertThat(merged.safeCities()).containsExactly(
            new CityStay("北京", 3),
            new CityStay("上海", 12)
        );
        assertThat(merged.totalDays()).isEqualTo(RequirementsMerger.MAX_DAYS);
        assertThat(merged.safeStartDate()).isEqualTo(future);
        assertThat(merged.safeBudget()).isEqualTo(4000);
        assertThat(merged.safeTransportation()).isEqualTo("自驾");
        assertThat(merged.safeAccommodation()).isEqualTo("豪华酒店");
        assertThat(merged.confidence()).isGreaterThan(0.9);
    }

    @Test
    void dropsProvinceWhenConcreteCitiesArrive() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("云南", 5)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        TripRequirements second = merger.merge(
            first,
            delta(List.of(new CityStay("大理", 2), new CityStay("丽江", 3)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        // 「云南 5 天」是范围占位，不能与大理/丽江的具体天数叠加成 10 天。
        assertThat(second.safeCities()).containsExactly(
            new CityStay("大理", 2),
            new CityStay("丽江", 3)
        );
        assertThat(second.totalDays()).isEqualTo(5);
        assertThat(merger.missingFields(second)).isEmpty();
    }

    @Test
    void keepsProvinceOnlyUntilConcreteCityAppears() {
        TripRequirements merged = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("云南", 5)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(merged.safeCities()).containsExactly(new CityStay("云南", 5));
        assertThat(merger.missingFields(merged)).isEmpty();
    }

    @Test
    void concreteDayPlanReplacesStalePlaceholderCity() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("昆明", null)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );
        assertThat(merger.missingFields(first)).containsExactly("停留天数");

        TripRequirements second = merger.merge(
            first,
            delta(List.of(new CityStay("大理", 2), new CityStay("丽江", 3)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        // 「云南」先带出无天数的昆明，用户随后给出大理+丽江的具体分配，占位城市不应继续阻塞。
        assertThat(second.safeCities()).containsExactly(
            new CityStay("大理", 2),
            new CityStay("丽江", 3)
        );
        assertThat(second.totalDays()).isEqualTo(5);
        assertThat(merger.missingFields(second)).isEmpty();
    }

    @Test
    void explicitCityWithoutDaysStillBlocksReady() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("昆明", null)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        TripRequirements second = merger.merge(
            first,
            delta(List.of(new CityStay("昆明", null), new CityStay("大理", 2)),
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(second.safeCities()).containsExactly(
            new CityStay("昆明", null),
            new CityStay("大理", 2)
        );
        assertThat(merger.missingFields(second)).containsExactly("停留天数");
    }

    @Test
    void concreteDaysKeepPreviouslyAllocatedCities() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("大理", 2)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        TripRequirements second = merger.merge(
            first,
            delta(List.of(new CityStay("丽江", 3)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(second.safeCities()).containsExactly(
            new CityStay("大理", 2),
            new CityStay("丽江", 3)
        );
        assertThat(merger.missingFields(second)).isEmpty();
    }

    @Test
    void pastDatesBecomeTomorrowAndInvalidDatesKeepPreviousValue() {
        TripRequirements past = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("南京", 2)),
                LocalDate.now().minusDays(5).toString(), null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        String tomorrow = LocalDate.now().plusDays(1).toString();
        assertThat(past.safeStartDate()).isEqualTo(tomorrow);

        TripRequirements invalid = merger.merge(
            past,
            delta(List.of(), "下个月初", null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );
        assertThat(invalid.safeStartDate()).isEqualTo(tomorrow);
    }

    @Test
    void elderlyOrChildForcesRelaxedPaceAndLowerStops() {
        TripRequirements merged = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("北京", 3)),
                null, null, null, null, "带父母和娃", 4, "intense",
                List.of(), List.of(), List.of(), null
            )
        );

        assertThat(merged.safePace()).isEqualTo("relaxed");
        assertThat(merged.safeCompanions().hasElderly()).isTrue();
        assertThat(merged.maxStopsPerDay()).isEqualTo(2);
    }

    @Test
    void filtersPreferencesByWhitelistAndLimit() {
        TripRequirements merged = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("成都", 2)),
                null, null, null, null, null, null, null,
                List.of("美食", "网红打卡", "自然风光", "历史文化", "艺术"),
                List.of("大熊猫基地", "大熊猫基地", "宽窄巷子"),
                List.of("酒吧", "酒吧"),
                "少走路"
            )
        );

        assertThat(merged.safePreferences()).containsExactly("美食", "自然风光", "历史文化");
        assertThat(merged.safeMustSee()).containsExactly("大熊猫基地", "宽窄巷子");
        assertThat(merged.safeAvoid()).containsExactly("酒吧");
        assertThat(merged.safeNotes()).isEqualTo("少走路");
    }

    @Test
    void laterTurnsOverrideInsteadOfAppending() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("北京", 3)),
                null, 5000, null, "经济型酒店", null, null, "normal",
                List.of(), List.of(), List.of(), null
            )
        );
        TripRequirements second = merger.merge(
            first,
            delta(
                List.of(new CityStay("北京", 5)),
                null, 4000, null, "民宿", null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );

        assertThat(second.safeCities()).containsExactly(new CityStay("北京", 5));
        assertThat(second.safeBudget()).isEqualTo(4000);
        assertThat(second.safeAccommodation()).isEqualTo("民宿");
    }

    @Test
    void rejectsOutOfRangeBudgetAndKeepsPreviousValue() {
        TripRequirements base = merger.merge(
            merger.empty(),
            delta(
                List.of(new CityStay("杭州", 2)),
                null, 3000, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
        TripRequirements merged = merger.merge(
            base,
            delta(List.of(), null, 50, null, null, null, null, null, List.of(), List.of(), List.of(), null)
        );

        assertThat(merged.safeBudget()).isEqualTo(3000);
    }

    @Test
    void conversationFieldsAskForDateBudgetAndCompanions() {
        TripRequirements partial = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(merger.missingConversationFields(partial))
            .containsExactly("出发日期", "预算", "同行人", "住宿", "出行方式");

        TripRequirements complete = merger.merge(
            partial,
            delta(List.of(), "2027-01-01", 4000, "打车", "舒适型酒店", "情侣", 2, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(merger.missingConversationFields(complete)).isEmpty();
    }

    @Test
    void keepsUnlimitedBudgetButStillAsksAccommodationAndTransport() {
        TripRequirements unlimited = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3)), "2027-01-01", 100000, null, null, "情侣", 2, null,
                List.of(), List.of(), List.of(), null)
        );

        // 预算不设限不等于信息齐全：住宿与出行方式仍需追问。
        assertThat(merger.missingConversationFields(unlimited))
            .containsExactly("住宿", "出行方式");
    }

    @Test
    void normalizesTaxiToDriveMode() {
        TripRequirements merged = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3)), null, null, "打车", null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );

        assertThat(merged.safeTransportation()).isEqualTo("打车");
        assertThat(merged.safeTransportMode()).isEqualTo("drive");
    }

    @Test
    void missingFieldsOnlyBlockOnCityAndDays() {
        assertThat(merger.missingFields(merger.empty())).containsExactly("目的地城市");

        TripRequirements noDays = new TripRequirements(
            List.of(new CityStay("北京", null)),
            null, null, null, "公共交通", "舒适型酒店",
            com.zkry.planning.domain.Companions.unknown(), "normal",
            List.of(), List.of(), List.of(), "", 0.6
        );
        assertThat(merger.missingFields(noDays)).containsExactly("停留天数");
        assertThat(merger.missingFields(merger.merge(merger.empty(),
            delta(List.of(new CityStay("北京", 3)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)))).isEmpty();
    }

    @Test
    void blankDeltaKeepsSnapshot() {
        TripRequirements base = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("西安", 3)), null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null)
        );
        TripRequirements merged = merger.merge(base, null);

        assertThat(merged).isEqualTo(base);
    }

    @Test
    void replacesCitiesWhenUserChangesDestination() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3), new CityStay("天津", 2)),
                null, null, null, null, null, null, null, List.of(), List.of(), List.of(), null)
        );

        TripRequirements second = merger.merge(first, new RequirementDelta(
            List.of(new CityStay("成都", 4)), true, null, null, null, null, null, null, null, null,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null
        ));

        // 改口换城市：旧分配全部作废，不能叠加成 9 天。
        assertThat(second.safeCities()).containsExactly(new CityStay("成都", 4));
        assertThat(second.totalDays()).isEqualTo(4);
    }

    @Test
    void removesRevokedTags() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3)), null, null, null, null, null, null, null,
                List.of("美食"), List.of("故宫", "天坛"), List.of("酒吧"), null)
        );

        TripRequirements second = merger.merge(first, new RequirementDelta(
            List.of(), false, null, null, null, null, null, null, null, null,
            List.of(), List.of("美食"), List.of(), List.of("故宫"), List.of(), List.of("酒吧"), null
        ));

        assertThat(second.safePreferences()).isEmpty();
        assertThat(second.safeMustSee()).containsExactly("天坛");
        assertThat(second.safeAvoid()).isEmpty();
    }

    @Test
    void newTagsWinOverOldOnesWhenOverLimit() {
        TripRequirements first = merger.merge(
            merger.empty(),
            delta(List.of(new CityStay("北京", 3)), null, null, null, null, null, null, null,
                List.of("历史文化", "自然风光", "美食"), List.of(), List.of(), null)
        );

        TripRequirements second = merger.merge(first, new RequirementDelta(
            List.of(), false, null, null, null, null, null, null, null, null,
            List.of("艺术"), List.of(), List.of(), List.of(), List.of(), List.of(), null
        ));

        // 本轮新增不能被静默丢弃：超限先淘汰最旧的旧标签。
        assertThat(second.safePreferences()).containsExactly("自然风光", "美食", "艺术");
    }
}
