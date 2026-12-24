package com.zkry.ai.adapter.springai;

import static org.assertj.core.api.Assertions.assertThat;

import com.zkry.ai.tool.AiTool;
import com.zkry.ai.tool.AiToolParam;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.tool.ToolCallback;

class AiToolCallbackBridgeTest {

    public static class SampleTools {
        @AiTool(name = "echo_weather", description = "查询指定城市天气")
        public String echoWeather(
            @AiToolParam(description = "城市名", required = true) String city,
            @AiToolParam(description = "查询天数", required = false) Integer days,
            @AiToolParam(description = "仅室内", required = false) Boolean indoorOnly
        ) {
            return city + "|days=" + (days == null ? -1 : days) + "|indoor=" + Boolean.TRUE.equals(indoorOnly);
        }
    }

    @Test
    void generatesSchemaAndInvokesAiToolWithTypeCoercionAndOptionalParams() {
        List<ToolCallback> callbacks = AiToolCallbackBridge.toCallbacks(new SampleTools());
        assertThat(callbacks).hasSize(1);

        ToolCallback cb = callbacks.get(0);
        assertThat(cb.getToolDefinition().name()).isEqualTo("echo_weather");
        assertThat(cb.getToolDefinition().description()).isEqualTo("查询指定城市天气");
        String schema = cb.getToolDefinition().inputSchema();
        assertThat(schema).contains("\"city\"", "\"days\"", "\"indoorOnly\"", "\"integer\"", "\"boolean\"", "\"required\":[\"city\"]");

        assertThat(cb.call("{\"city\":\"杭州\",\"days\":3,\"indoorOnly\":true}"))
            .isEqualTo("杭州|days=3|indoor=true");
        assertThat(cb.call("{\"city\":\"北京\"}"))
            .isEqualTo("北京|days=-1|indoor=false");
    }

    @Test
    void extractsCachedTokensFromNativeUsageMaps() {
        Usage direct = new Usage() {
            @Override public Integer getPromptTokens() { return 1200; }
            @Override public Integer getCompletionTokens() { return 100; }
            @Override public Object getNativeUsage() { return Map.of("cached_tokens", 1024); }
        };
        Usage nested = new Usage() {
            @Override public Integer getPromptTokens() { return 1200; }
            @Override public Integer getCompletionTokens() { return 100; }
            @Override public Object getNativeUsage() { return Map.of("prompt_tokens_details", Map.of("cached_tokens", 512)); }
        };
        assertThat(DashScopeSpringAiClientAdapter.extractCachedTokens(direct)).isEqualTo(1024L);
        assertThat(DashScopeSpringAiClientAdapter.extractCachedTokens(nested)).isEqualTo(512L);
    }
}
