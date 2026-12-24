package com.zkry.planning.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 行程质量审核校准参数装配配置。
 *
 * <p>默认启用 {@link ReviewCalibrationConfig#calibrated()}（通过 50 条分层校准集验证后的惩罚边界与封顶阈值）；
 * 可通过 {@code tripstar.planning.review.calibration-mode=default} 一键回退基线参数。
 */
@Configuration
public class PlanningReviewConfig {

    private static final Logger log = LoggerFactory.getLogger(PlanningReviewConfig.class);

    @Bean
    public ReviewCalibrationConfig reviewCalibrationConfig(
        @Value("${tripstar.planning.review.calibration-mode:calibrated}") String mode
    ) {
        if ("default".equalsIgnoreCase(mode) || "defaults".equalsIgnoreCase(mode)) {
            log.info("[PlanV2][Review] 使用默认基线审核参数 ReviewCalibrationConfig.defaults()");
            return ReviewCalibrationConfig.defaults();
        }
        log.info("[PlanV2][Review] 使用校准后审核参数 ReviewCalibrationConfig.calibrated()");
        return ReviewCalibrationConfig.calibrated();
    }
}
