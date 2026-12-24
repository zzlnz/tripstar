package com.zkry.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.planning.review.PlanningReviewConfig;
import com.zkry.planning.review.ReviewCalibrationConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * 架构防腐门禁：
 * 1. 验证业务模块（map / trip / planning / poi / order / identity）完全隔离 Spring AI 与 Spring AI Alibaba 依赖；
 * 2. 验证 {@code modules/ai} 业务门面类（AiTextService / AiAgentService / AiStructuredOutputService）同样零框架泄露；
 * 3. 验证 {@link PlanningReviewConfig} 默认装配校准后的 {@link ReviewCalibrationConfig#calibrated()}。
 */
class AiAdapterIsolationTest {

    @Test
    void businessModulesMustNotImportSpringAiOrSpringAiAlibaba() throws IOException {
        Path root = resolveTripstarJavaRoot();
        List<String> guardedDirs = List.of(
            "modules/map/src/main/java",
            "modules/trip/src/main/java",
            "modules/planning/src/main/java",
            "modules/poi/src/main/java",
            "modules/order/src/main/java",
            "modules/identity/src/main/java",
            "modules/ai/src/main/java/com/zkry/ai/service",
            "modules/ai/src/main/java/com/zkry/ai/spi",
            "modules/ai/src/main/java/com/zkry/ai/tool"
        );

        List<String> violations = new ArrayList<>();
        for (String rel : guardedDirs) {
            Path dir = root.resolve(rel);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    for (String line : content.split("\\R")) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("import org.springframework.ai.")
                            || trimmed.startsWith("import com.alibaba.cloud.ai.")) {
                            violations.add(root.relativize(file) + " -> " + trimmed);
                        }
                    }
                }
            }
        }
        assertThat(violations)
            .withFailMessage("发现业务层直接泄露 Spring AI / Spring AI Alibaba 依赖：\n%s", String.join("\n", violations))
            .isEmpty();
    }

    @Test
    void planningReviewConfigDefaultsToCalibratedProfile() {
        PlanningReviewConfig cfg = new PlanningReviewConfig();
        assertThat(cfg.reviewCalibrationConfig("calibrated")).isEqualTo(ReviewCalibrationConfig.calibrated());
        assertThat(cfg.reviewCalibrationConfig("default")).isEqualTo(ReviewCalibrationConfig.defaults());
    }

    private static Path resolveTripstarJavaRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (cwd.getFileName() != null && "app".equals(cwd.getFileName().toString())) {
            return cwd.getParent();
        }
        if (Files.isDirectory(cwd.resolve("modules/ai"))) {
            return cwd;
        }
        return cwd.resolve("TripStar-Java");
    }
}
