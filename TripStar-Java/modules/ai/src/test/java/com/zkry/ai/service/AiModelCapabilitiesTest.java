package com.zkry.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 模型能力判定：只有多模态模型才允许走 DashScope 多模态端点；并验证快速模型分层与回退。 */
class AiModelCapabilitiesTest {

    @Test
    void multimodalModelsKeepMultiModelEndpoint() {
        assertThat(AiTextService.supportsMultiModel("qwen4-max")).isTrue();
        assertThat(AiTextService.supportsMultiModel("qwen4-max-preview")).isTrue();
        assertThat(AiTextService.supportsMultiModel("qwen3.8-flash")).isTrue();
        assertThat(AiTextService.supportsMultiModel("qwen-vl-max")).isTrue();
        assertThat(AiTextService.supportsMultiModel("QWEN4-MAX")).isTrue();
    }

    @Test
    void textOnlyModelsFallBackToTextEndpoint() {
        assertThat(AiTextService.supportsMultiModel("qwen-plus")).isFalse();
        assertThat(AiTextService.supportsMultiModel("qwen-turbo")).isFalse();
        assertThat(AiTextService.supportsMultiModel("")).isFalse();
        assertThat(AiTextService.supportsMultiModel(null)).isFalse();
    }

    @Test
    void defaultModelIsQwen4Max() {
        assertThat(AiTextService.DEFAULT_MODEL).isEqualTo("qwen4-max");
        assertThat(AiTextService.DEFAULT_FAST_MODEL).isEqualTo("qwen3.8-flash");
    }

    @Test
    void generateFastUsesFastModelFirstAndAvoidsDuplicateCallOnSuccess() {
        List<String> calledModels = new ArrayList<>();
        var settings = new TripstarRuntimeSettingsService("", "sk-test", "qwen4-max");
        AiTextService service = new AiTextService(settings, "qwen3.8-flash") {
            @Override
            Optional<String> executeGenerate(String model, String sys, String user, Double temp, Duration timeout) {
                calledModels.add(model);
                return Optional.of("fast-ok");
            }
        };

        Optional<String> result = service.generateFast("sys", "usr", 0.2, Duration.ofSeconds(10));

        assertThat(result).contains("fast-ok");
        assertThat(calledModels).containsExactly("qwen3.8-flash");
    }

    @Test
    void generateFastAndWebSearchFastFallBackToPrimaryModelWhenFastFails() {
        List<String> genModels = new ArrayList<>();
        List<String> webModels = new ArrayList<>();
        var settings = new TripstarRuntimeSettingsService("", "sk-test", "qwen4-max");
        AiTextService service = new AiTextService(settings, "qwen3.8-flash") {
            @Override
            Optional<String> executeGenerate(String model, String sys, String user, Double temp, Duration timeout) {
                genModels.add(model);
                return "qwen4-max".equals(model) ? Optional.of("primary-ok") : Optional.empty();
            }

            @Override
            Optional<String> executeWebSearch(String model, String sys, String user, Double temp, Duration timeout) {
                webModels.add(model);
                return "qwen4-max".equals(model) ? Optional.of("primary-web-ok") : Optional.empty();
            }
        };

        assertThat(service.generateFast("sys", "usr", 0.2, Duration.ofSeconds(10))).contains("primary-ok");
        assertThat(genModels).containsExactly("qwen3.8-flash", "qwen4-max");

        assertThat(service.generateWithWebSearchFast("sys", "usr", 0.1, Duration.ofSeconds(10)))
            .contains("primary-web-ok");
        assertThat(webModels).containsExactly("qwen3.8-flash", "qwen4-max");
    }
}
