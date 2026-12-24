package com.zkry.ai.adapter.springai;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zkry.ai.spi.LlmClientAdapter;
import com.zkry.ai.spi.LlmRequest;
import com.zkry.ai.spi.LlmResponse;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.core.observability.TripstarMetrics;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * DashScope + Spring AI 底层 LLM 适配器实现。
 *
 * <p>集中隔离 {@link DashScopeApi}、{@link DashScopeChatModel}、{@link DashScopeChatOptions} 与
 * {@link ChatClient} 的创建与调用；支持 Caffeine 客户端复用、注入式 {@link RestClient.Builder}
 * （用于自动接入 OTel 出站追踪）以及 {@code cached_tokens} 真实用量提取。
 */
@Component
public class DashScopeSpringAiClientAdapter implements LlmClientAdapter {

    private static final Logger log = LoggerFactory.getLogger(DashScopeSpringAiClientAdapter.class);
    private static final Duration DASHSCOPE_CONNECT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DASHSCOPE_READ_TIMEOUT = Duration.ofMinutes(5);
    private static final String DEFAULT_MODEL = "qwen4-max";

    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final RestClient.Builder baseRestClientBuilder;
    private final Cache<String, ChatModel> chatModelCache = Caffeine.newBuilder()
        .maximumSize(32)
        .expireAfterAccess(Duration.ofMinutes(30))
        .recordStats()
        .build();

    public DashScopeSpringAiClientAdapter(
        TripstarRuntimeSettingsService runtimeSettingsService,
        TripstarMetrics tripstarMetrics
    ) {
        this(runtimeSettingsService, tripstarMetrics, null);
    }

    @Autowired
    public DashScopeSpringAiClientAdapter(
        TripstarRuntimeSettingsService runtimeSettingsService,
        @Autowired(required = false) ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        @Autowired(required = false) ObjectProvider<RestClient.Builder> restClientBuilderProvider
    ) {
        this(
            runtimeSettingsService,
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable(),
            restClientBuilderProvider == null ? null : restClientBuilderProvider.getIfAvailable()
        );
    }

    DashScopeSpringAiClientAdapter(
        TripstarRuntimeSettingsService runtimeSettingsService,
        TripstarMetrics tripstarMetrics,
        RestClient.Builder baseRestClientBuilder
    ) {
        this.runtimeSettingsService = runtimeSettingsService;
        this.baseRestClientBuilder = baseRestClientBuilder;
        if (tripstarMetrics != null) {
            tripstarMetrics.registerCaffeineCache("dashscope_chat_model", this.chatModelCache);
        }
    }

    @Override
    public boolean isAvailable() {
        return runtimeSettingsService != null && runtimeSettingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY);
    }

    @Override
    public Optional<LlmResponse> generate(LlmRequest request) {
        Optional<ChatModel> chatModel = resolveChatModel(
            request.model(),
            request.temperature(),
            request.readTimeout(),
            request.enableWebSearch(),
            request.disableThinking(),
            request.maxTokens()
        );
        if (chatModel.isEmpty()) {
            return Optional.empty();
        }
        String fallbackModel = resolveModelName(chatModel.get(), request.model());
        ChatResponse chatResponse = ChatClient.create(chatModel.get())
            .prompt()
            .system(request.systemPrompt())
            .user(request.userPrompt())
            .call()
            .chatResponse();
        return Optional.of(toResponse(fallbackModel, chatResponse));
    }

    /** 供同包内 {@link SpringAiAlibabaAgentAdapter} 复用底层 {@link ChatModel}，不向业务模块泄露。 */
    Optional<ChatModel> resolveChatModel(
        String modelOverride,
        Double temperature,
        Duration readTimeout,
        boolean enableWebSearch,
        boolean disableThinking,
        Integer maxTokens
    ) {
        if (runtimeSettingsService == null) {
            return Optional.empty();
        }
        Optional<String> apiKey = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_API_KEY);
        if (apiKey.isEmpty()) {
            return Optional.empty();
        }
        String primaryModel = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_MODEL).orElse(DEFAULT_MODEL);
        String model = (modelOverride != null && !modelOverride.isBlank()) ? modelOverride.trim() : primaryModel;
        String baseUrl = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_BASE_URL).orElse("");
        Duration effectiveTimeout = readTimeout == null ? DASHSCOPE_READ_TIMEOUT : readTimeout;
        Integer effectiveMaxTokens = maxTokens != null ? maxTokens : (temperature != null ? 2048 : null);
        String cacheKey = apiKey.get().hashCode() + "|" + baseUrl + "|" + model + "|"
            + temperature + "|" + effectiveTimeout.toMillis() + "|" + enableWebSearch
            + "|" + disableThinking + "|" + effectiveMaxTokens;
        ChatModel cached = chatModelCache.getIfPresent(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        try {
            SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
            requestFactory.setConnectTimeout(DASHSCOPE_CONNECT_TIMEOUT);
            requestFactory.setReadTimeout(effectiveTimeout);

            RestClient.Builder restBuilder = baseRestClientBuilder != null
                ? baseRestClientBuilder.clone()
                : RestClient.builder();
            restBuilder.requestFactory(requestFactory);

            DashScopeApi.Builder apiBuilder = DashScopeApi.builder()
                .apiKey(apiKey.get())
                .restClientBuilder(restBuilder);
            if (!baseUrl.isBlank()) {
                apiBuilder.baseUrl(baseUrl);
            }
            var optionsBuilder = DashScopeChatOptions.builder()
                .model(model)
                .multiModel(supportsMultiModel(model));
            if (temperature != null) {
                optionsBuilder.temperature(temperature);
            }
            if (disableThinking) {
                optionsBuilder.enableThinking(Boolean.FALSE);
            }
            if (effectiveMaxTokens != null) {
                optionsBuilder.maxTokens(effectiveMaxTokens);
            }
            if (enableWebSearch) {
                optionsBuilder.enableSearch(Boolean.TRUE);
            }
            ChatModel created = DashScopeChatModel.builder()
                .dashScopeApi(apiBuilder.build())
                .defaultOptions(optionsBuilder.build())
                .build();
            chatModelCache.put(cacheKey, created);
            return Optional.of(created);
        } catch (Exception ex) {
            log.warn("[AI-Adapter] DashScope ChatModel 创建失败 model={} reason={}", model, ex.getMessage(), ex);
            return Optional.empty();
        }
    }

    public static boolean supportsMultiModel(String model) {
        if (model == null) {
            return false;
        }
        String normalized = model.trim().toLowerCase();
        return normalized.startsWith("qwen4-max")
            || normalized.startsWith("qwen3.8-flash")
            || normalized.contains("vl");
    }

    static LlmResponse toResponse(String fallbackModel, ChatResponse response) {
        if (response == null) {
            return new LlmResponse("", fallbackModel, 0L, 0L, 0L, 0L);
        }
        String text = null;
        if (response.getResult() != null && response.getResult().getOutput() != null) {
            text = response.getResult().getOutput().getText();
        }
        String effectiveModel = fallbackModel;
        Usage usage = null;
        if (response.getMetadata() != null) {
            String metaModel = response.getMetadata().getModel();
            if (metaModel != null && !metaModel.isBlank()) {
                effectiveModel = metaModel.trim();
            }
            usage = response.getMetadata().getUsage();
        }
        long prompt = usage != null && usage.getPromptTokens() != null ? usage.getPromptTokens().longValue() : 0L;
        long completion = usage != null && usage.getCompletionTokens() != null ? usage.getCompletionTokens().longValue() : 0L;
        long total = usage != null && usage.getTotalTokens() != null ? usage.getTotalTokens().longValue() : (prompt + completion);
        long cached = extractCachedTokens(usage);
        return new LlmResponse(text == null ? "" : text, effectiveModel, prompt, completion, total, cached);
    }

    static String resolveModelName(ChatModel model, String fallback) {
        if (model != null && model.getDefaultOptions() != null && model.getDefaultOptions().getModel() != null) {
            String m = model.getDefaultOptions().getModel().trim();
            if (!m.isBlank()) {
                return m;
            }
        }
        return (fallback == null || fallback.isBlank()) ? DEFAULT_MODEL : fallback;
    }

    /** 从 Spring AI {@link Usage#getNativeUsage()} 中兼容提取 DashScope/OpenAI 的 {@code cached_tokens}。 */
    static long extractCachedTokens(Usage usage) {
        if (usage == null || usage.getNativeUsage() == null) {
            return 0L;
        }
        Object nativeUsage = usage.getNativeUsage();
        if (nativeUsage instanceof Map<?, ?> map) {
            Object direct = map.get("cached_tokens");
            long directVal = toLong(direct);
            if (directVal > 0) {
                return directVal;
            }
            Object details = map.get("prompt_tokens_details");
            if (details instanceof Map<?, ?> detailMap) {
                return toLong(detailMap.get("cached_tokens"));
            }
        }
        // 尝试反射读取 DashScope Usage 对象的 promptTokensDetails().cachedTokens() / getCachedTokens()
        try {
            var m = nativeUsage.getClass().getMethod("getPromptTokensDetails");
            Object details = m.invoke(nativeUsage);
            if (details != null) {
                var cm = details.getClass().getMethod("getCachedTokens");
                return toLong(cm.invoke(details));
            }
        } catch (Exception ignored) {
            // 不同版本 SDK 返回结构不同，安全忽略
        }
        return 0L;
    }

    private static long toLong(Object val) {
        if (val instanceof Number n) {
            return Math.max(0L, n.longValue());
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(s.trim()));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }
}
