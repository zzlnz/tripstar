package com.zkry.planning.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.QualityReview;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 审核门控：通过条件与回喂修复的缺陷筛选。 */
class ReviewGateTest {

    private final ReviewGate gate = new ReviewGate();

    private QualityReview review(int score, String verdict, List<PlanDefect> issues) {
        return new QualityReview(score, Map.of(), issues, verdict, "summary", List.of(), "ai");
    }

    private PlanDefect defect(String severity) {
        return new PlanDefect("TEST", severity, 0, "Day 1", "detail-" + severity);
    }

    @Test
    void passesOnlyWhenScoreHighAndNoBlockingIssue() {
        assertThat(gate.passed(review(85, "pass", List.of(defect("medium"))))).isTrue();
        assertThat(gate.passed(review(79, "pass", List.of()))).isFalse();
        assertThat(gate.passed(review(90, "pass", List.of(defect("high"))))).isFalse();
        assertThat(gate.passed(review(90, "fail", List.of()))).isFalse();
        assertThat(gate.passed(null)).isFalse();
    }

    @Test
    void blockingIncludesHighIssuesAndDeterministicHigh() {
        QualityReview review = review(70, "needs_repair", List.of(defect("high"), defect("low")));
        List<PlanDefect> blocking = gate.blocking(review, List.of(defect("high"), defect("medium")));

        assertThat(blocking).hasSize(2);
        assertThat(blocking).allMatch(item -> "high".equals(item.severity()));
    }

    @Test
    void needsRepairAlsoFeedsMediumIssuesToRepairer() {
        QualityReview review = review(70, "needs_repair", List.of(defect("medium")));
        List<PlanDefect> blocking = gate.blocking(review, List.of());

        assertThat(blocking).hasSize(1);
        assertThat(blocking.getFirst().severity()).isEqualTo("medium");
    }

    @Test
    void passingReviewOnlyFeedsHighIssues() {
        QualityReview review = review(90, "pass", List.of(defect("medium")));
        assertThat(gate.blocking(review, List.of())).isEmpty();
    }
}
