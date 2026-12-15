package com.zkry.planning.review;

import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.QualityReview;
import java.util.List;
import org.springframework.stereotype.Component;

/** 审核门控：定义「通过」的硬条件，避免各处重复判断。 */
@Component
public class ReviewGate {

    public boolean passed(QualityReview review) {
        return review != null && review.passed();
    }

    /** 需要回喂修复的缺陷：AI 审核问题 + 确定性校验的高危项。 */
    public List<PlanDefect> blocking(QualityReview review, List<PlanDefect> deterministic) {
        List<PlanDefect> result = new java.util.ArrayList<>();
        if (review != null) {
            // verdict=needs_repair 时连中等问题一起修，否则修复会因为「只有 medium」而原地空转。
            boolean repairAll = !"pass".equalsIgnoreCase(review.verdict()) || !review.passed();
            result.addAll(review.safeIssues().stream()
                .filter(defect -> defect.blocking()
                    || (repairAll && "medium".equalsIgnoreCase(defect.severity())))
                .toList());
        }
        if (deterministic != null) {
            result.addAll(deterministic.stream().filter(PlanDefect::blocking).toList());
        }
        return result;
    }
}
