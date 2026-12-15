package com.zkry.ai.service;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

@Service
public class AiTextService {

    private static final Logger log = LoggerFactory.getLogger(AiTextService.class);
    private static final Duration DASHSCOPE_CONNECT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DASHSCOPE_READ_TIMEOUT = Duration.ofMinutes(5);
    /** 运行时未配置模型时的兜底：千问4 Max。 */
    static final String DEFAULT_MODEL = "qwen4-max";
    /** 审核与联网核价默认轻量模型，可通过 tripstar.ai.fast-model 覆盖。 */
    static final String DEFAULT_FAST_MODEL = "qwen3.8-flash";

    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final String fastModel;

    public AiTextService(TripstarRuntimeSettingsService runtimeSettingsService) {
        this(runtimeSettingsService, DEFAULT_FAST_MODEL);
    }

    @Autowired
    public AiTextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        @Value("${tripstar.ai.fast-model:" + DEFAULT_FAST_MODEL + "}") String fastModel
    ) {
        this.runtimeSettingsService = runtimeSettingsService;
        this.fastModel = fastModel == null ? "" : fastModel.trim();
    }

    public String fastModel() {
        return fastModel;
    }

    public boolean isAvailable() {
        boolean available = runtimeSettingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY);
        log.debug("[AI] 运行时 AI 配置可用性检查 available={}", available);
        return available;
    }

    /**
     * 统一封装 Spring AI Alibaba 文本生成调用。
     *
     * <p>业务层只关心“有没有生成出文本”，失败原因在这里记录日志并返回 Optional.empty()。
     * 日志只记录长度和耗时，不打印完整 prompt，避免把用户输入或密钥相关上下文写进控制台。
     */
    public Optional<String> generate(String systemPrompt, String userPrompt) {
        Optional<ChatModel> chatModel = chatModel();
        if (chatModel.isEmpty()) {
            log.info("[AI] AI Key 未配置，跳过 LLM 调用 systemPromptLength={} userPromptLength={}",
                length(systemPrompt), length(userPrompt));
            return Optional.empty();
        }
        long startedAt = System.currentTimeMillis();
        log.info("[AI] 开始调用 Spring AI Alibaba systemPromptLength={} userPromptLength={} modelClass={}",
            length(systemPrompt), length(userPrompt), chatModel.get().getClass().getSimpleName());
        try {
            String content = ChatClient.create(chatModel.get())
                .prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .content();
            if (content == null || content.isBlank()) {
                log.warn("[AI] Spring AI Alibaba 返回空内容 elapsedMs={}", System.currentTimeMillis() - startedAt);
                return Optional.empty();
            }
            log.info("[AI] Spring AI Alibaba 调用成功 responseLength={} elapsedMs={}",
                content.length(), System.currentTimeMillis() - startedAt);
            return Optional.of(content.trim());
        } catch (Exception ex) {
            log.warn("[AI] Spring AI Alibaba 调用失败 elapsedMs={} reason={}",
                System.currentTimeMillis() - startedAt, ex.getMessage(), ex);
            return Optional.empty();
        }
    }

    public Optional<ChatModel> chatModel() {
        return chatModel(null, DASHSCOPE_READ_TIMEOUT);
    }

    /**
     * 快速非思考模式模型（用于 ReAct 等多轮交互场景，避免每轮工具调用开启深度思考导致几十秒延迟）。
     */
    public Optional<ChatModel> fastChatModel(Double temperature, Duration readTimeout) {
        String primaryModel = resolvePrimaryModel();
        String targetModel = shouldTryFastModel(primaryModel) ? fastModel : primaryModel;
        double safeTemp = temperature == null ? 0.2 : temperature;
        Duration safeTimeout = readTimeout == null ? Duration.ofSeconds(25) : readTimeout;
        Optional<ChatModel> fast = chatModel(targetModel, safeTemp, safeTimeout, false);
        if (fast.isPresent() || targetModel.equals(primaryModel)) {
            return fast;
        }
        return chatModel(primaryModel, safeTemp, safeTimeout, false);
    }

    public Optional<ChatModel> chatModel(Double temperature, Duration readTimeout) {
        return chatModel(temperature, readTimeout, false);
    }

    public Optional<ChatModel> chatModel(Double temperature, Duration readTimeout, boolean enableWebSearch) {
        return chatModel(null, temperature, readTimeout, enableWebSearch);
    }

    public Optional<ChatModel> chatModel(
        String modelOverride,
        Double temperature,
        Duration readTimeout,
        boolean enableWebSearch
    ) {
        Optional<String> apiKey = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_API_KEY);
        if (apiKey.isEmpty()) {
            return Optional.empty();
        }
        String primaryModel = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_MODEL).orElse(DEFAULT_MODEL);
        String model = (modelOverride != null && !modelOverride.isBlank()) ? modelOverride.trim() : primaryModel;
        String baseUrl = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_BASE_URL).orElse("");
        Duration effectiveTimeout = readTimeout == null ? DASHSCOPE_READ_TIMEOUT : readTimeout;
        try {
            SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
            requestFactory.setConnectTimeout(DASHSCOPE_CONNECT_TIMEOUT);
            requestFactory.setReadTimeout(effectiveTimeout);

            DashScopeApi.Builder apiBuilder = DashScopeApi.builder()
                .apiKey(apiKey.get())
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory));
            if (!baseUrl.isBlank()) {
                apiBuilder.baseUrl(baseUrl);
            }
            var optionsBuilder = DashScopeChatOptions.builder()
                .model(model)
                .multiModel(supportsMultiModel(model));
            if (temperature != null) {
                optionsBuilder.temperature(temperature);
                optionsBuilder.enableThinking(Boolean.FALSE);
                optionsBuilder.maxToken(2048);
            }
            if (enableWebSearch) {
                optionsBuilder.enableSearch(Boolean.TRUE);
            }
            return Optional.of(DashScopeChatModel.builder()
                .dashScopeApi(apiBuilder.build())
                .defaultOptions(optionsBuilder.build())
                .build());
        } catch (Exception ex) {
            log.warn("[AI] 运行时 DashScope ChatModel 创建失败 model={} reason={}", model, ex.getMessage(), ex);
            return Optional.empty();
        }
    }

    public boolean isWebSearchEnabled() {
        return isAvailable() && runtimeSettingsService.booleanValue(TripstarSettingKeys.LIVE_WEB_ENRICH_ENABLED, true);
    }

    /**
     * 优先使用轻量快速模型执行联网核验；为空、与主模型相同或调用失败时自动回退主模型。
     */
    public Optional<String> generateWithWebSearchFast(
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        if (!isWebSearchEnabled()) {
            log.debug("[AI] 联网实时核验已关闭或未配置 AI Key");
            return Optional.empty();
        }
        String primaryModel = resolvePrimaryModel();
        if (shouldTryFastModel(primaryModel)) {
            Optional<String> fastResult = executeWebSearch(fastModel, systemPrompt, userPrompt, temperature, readTimeout);
            if (fastResult.isPresent()) {
                return fastResult;
            }
            log.warn("[AI][WebSearch] 快速模型 {} 调用未返回有效结果，回退主模型 {}", fastModel, primaryModel);
        }
        return generateWithWebSearch(systemPrompt, userPrompt, temperature, readTimeout);
    }

    /**
     * 开启千问原生联网搜索（DashScope enable_search=true）执行事实核验与实时票价/交通采集。
     */
    public Optional<String> generateWithWebSearch(
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        if (!isWebSearchEnabled()) {
            log.debug("[AI] 联网实时核验已关闭或未配置 AI Key");
            return Optional.empty();
        }
        return executeWebSearch(resolvePrimaryModel(), systemPrompt, userPrompt, temperature, readTimeout);
    }

    Optional<String> executeWebSearch(
        String model,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        Optional<ChatModel> chatModel = chatModel(model, temperature == null ? 0.1 : temperature, readTimeout, true);
        if (chatModel.isEmpty()) {
            return Optional.empty();
        }
        long startedAt = System.currentTimeMillis();
        log.info("[AI][WebSearch] 开始联网检索 model={} systemLen={} userLen={} timeoutSec={}",
            model, length(systemPrompt), length(userPrompt), readTimeout == null ? -1 : readTimeout.toSeconds());
        try {
            String content = ChatClient.create(chatModel.get())
                .prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .content();
            if (content == null || content.isBlank()) {
                log.warn("[AI][WebSearch] 返回空内容 model={} elapsedMs={}", model, System.currentTimeMillis() - startedAt);
                return Optional.empty();
            }
            log.info("[AI][WebSearch] 联网检索成功 model={} responseLength={} elapsedMs={}",
                model, content.length(), System.currentTimeMillis() - startedAt);
            return Optional.of(content.trim());
        } catch (Exception ex) {
            log.warn("[AI][WebSearch] 联网检索失败 model={} elapsedMs={} reason={}",
                model, System.currentTimeMillis() - startedAt, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 优先使用轻量快速模型生成文本；为空、与主模型相同或调用失败时自动回退主模型。
     */
    public Optional<String> generateFast(
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        String primaryModel = resolvePrimaryModel();
        if (shouldTryFastModel(primaryModel)) {
            Optional<String> fastResult = executeGenerate(fastModel, systemPrompt, userPrompt, temperature, readTimeout);
            if (fastResult.isPresent()) {
                return fastResult;
            }
            log.warn("[AI] 快速模型 {} 调用未返回有效结果，回退主模型 {}", fastModel, primaryModel);
        }
        return generate(systemPrompt, userPrompt, temperature, readTimeout);
    }

    public Optional<String> generate(String systemPrompt, String userPrompt, Double temperature, Duration readTimeout) {
        return executeGenerate(resolvePrimaryModel(), systemPrompt, userPrompt, temperature, readTimeout);
    }

    Optional<String> executeGenerate(
        String model,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        Optional<ChatModel> chatModel = chatModel(model, temperature, readTimeout, false);
        if (chatModel.isEmpty()) {
            return Optional.empty();
        }
        long startedAt = System.currentTimeMillis();
        log.info("[AI] 直接调用 ChatClient model={} systemLen={} userLen={} temperature={} timeoutSec={}",
            model, length(systemPrompt), length(userPrompt), temperature, readTimeout == null ? -1 : readTimeout.toSeconds());
        try {
            String content = ChatClient.create(chatModel.get())
                .prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .content();
            if (content == null || content.isBlank()) {
                log.warn("[AI] ChatClient 返回空内容 model={} elapsedMs={}", model, System.currentTimeMillis() - startedAt);
                return Optional.empty();
            }
            log.info("[AI] ChatClient 调用成功 model={} responseLength={} elapsedMs={}",
                model, content.length(), System.currentTimeMillis() - startedAt);
            return Optional.of(content.trim());
        } catch (Exception ex) {
            log.warn("[AI] ChatClient 调用失败 model={} elapsedMs={} reason={}",
                model, System.currentTimeMillis() - startedAt, ex.getMessage());
            return Optional.empty();
        }
    }

    private String resolvePrimaryModel() {
        return runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_MODEL).orElse(DEFAULT_MODEL);
    }

    private boolean shouldTryFastModel(String primaryModel) {
        return fastModel != null && !fastModel.isBlank() && !fastModel.equalsIgnoreCase(primaryModel);
    }

    /**
     * 是否走 DashScope 多模态端点。
     *
     * <p>千问4 Max 与 qwen3.8-flash 支持多模态理解，沿用 multiModel=true；
     * 纯文本模型（如 qwen-plus）强制走多模态端点会被服务端拒绝，因此按模型能力降级。
     */
    static boolean supportsMultiModel(String model) {
        if (model == null) {
            return false;
        }
        String normalized = model.trim().toLowerCase();
        return normalized.startsWith("qwen4-max")
            || normalized.startsWith("qwen3.8-flash")
            || normalized.contains("vl");
    }

    private int length(String value) {
        return value == null ? 0 : value.length();
    }
}
