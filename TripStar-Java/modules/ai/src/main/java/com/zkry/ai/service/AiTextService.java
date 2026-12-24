package com.zkry.ai.service;

import com.zkry.ai.adapter.springai.DashScopeSpringAiClientAdapter;
import com.zkry.ai.spi.LlmClientAdapter;
import com.zkry.ai.spi.LlmRequest;
import com.zkry.ai.spi.LlmResponse;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.core.observability.TripstarMetrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 统一 AI 文本生成服务（业务门面层）。
 *
 * <p>底层模型 SDK 通过 {@link LlmClientAdapter} 隔离，不向业务层泄露 Spring AI 或 DashScope API。
 */
@Service
public class AiTextService {

    private static final Logger log = LoggerFactory.getLogger(AiTextService.class);
    /** 运行时未配置模型时的兜底：千问4 Max。 */
    static final String DEFAULT_MODEL = "qwen4-max";
    /** 审核与联网核价默认轻量模型，可通过 tripstar.ai.fast-model 覆盖。 */
    static final String DEFAULT_FAST_MODEL = "qwen3.8-flash";

    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final LlmClientAdapter clientAdapter;
    private final String fastModel;
    private final boolean smartRoutingEnabled;
    private final TripstarMetrics tripstarMetrics;
    private final ObservationRegistry observationRegistry;
    private final ThreadLocal<String> routeTierOverride = new ThreadLocal<>();
    private final ThreadLocal<String> lastFailureReason = new ThreadLocal<>();
    private final ThreadLocal<String> agentNameOverride = new ThreadLocal<>();

    public AiTextService(TripstarRuntimeSettingsService runtimeSettingsService) {
        this(runtimeSettingsService, DEFAULT_FAST_MODEL, true, (TripstarMetrics) null);
    }

    public AiTextService(TripstarRuntimeSettingsService runtimeSettingsService, String fastModel) {
        this(runtimeSettingsService, fastModel, true, (TripstarMetrics) null);
    }

    public AiTextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        String fastModel,
        boolean smartRoutingEnabled
    ) {
        this(runtimeSettingsService, fastModel, smartRoutingEnabled, (TripstarMetrics) null);
    }

    public AiTextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        String fastModel,
        boolean smartRoutingEnabled,
        TripstarMetrics tripstarMetrics
    ) {
        this(
            runtimeSettingsService,
            new DashScopeSpringAiClientAdapter(runtimeSettingsService, tripstarMetrics),
            fastModel,
            smartRoutingEnabled,
            tripstarMetrics,
            ObservationRegistry.NOOP
        );
    }

    @Autowired
    public AiTextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        LlmClientAdapter clientAdapter,
        @Value("${tripstar.ai.fast-model:" + DEFAULT_FAST_MODEL + "}") String fastModel,
        @Value("${tripstar.ai.smart-routing-enabled:true}") boolean smartRoutingEnabled,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        ObjectProvider<ObservationRegistry> observationRegistryProvider
    ) {
        this(
            runtimeSettingsService,
            clientAdapter,
            fastModel,
            smartRoutingEnabled,
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable(),
            observationRegistryProvider == null ? ObservationRegistry.NOOP : observationRegistryProvider.getIfAvailable(() -> ObservationRegistry.NOOP)
        );
    }

    public AiTextService(
        TripstarRuntimeSettingsService runtimeSettingsService,
        LlmClientAdapter clientAdapter,
        String fastModel,
        boolean smartRoutingEnabled,
        TripstarMetrics tripstarMetrics,
        ObservationRegistry observationRegistry
    ) {
        this.runtimeSettingsService = runtimeSettingsService;
        this.clientAdapter = clientAdapter;
        this.fastModel = fastModel == null ? "" : fastModel.trim();
        this.smartRoutingEnabled = smartRoutingEnabled;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.observationRegistry = observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP;
    }

    public String fastModel() {
        return fastModel;
    }

    public boolean isSmartRoutingEnabled() {
        return smartRoutingEnabled;
    }

    public String resolvePrimaryModel() {
        return runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_MODEL).orElse(DEFAULT_MODEL);
    }

    public boolean shouldTryFastModel(String primaryModel) {
        return smartRoutingEnabled
            && fastModel != null
            && !fastModel.isBlank()
            && !fastModel.equalsIgnoreCase(primaryModel);
    }

    public boolean isAvailable() {
        boolean available = clientAdapter != null && clientAdapter.isAvailable();
        log.debug("[AI] 运行时 AI 配置可用性检查 available={}", available);
        return available;
    }

    public boolean isWebSearchEnabled() {
        return isAvailable() && runtimeSettingsService.booleanValue(TripstarSettingKeys.LIVE_WEB_ENRICH_ENABLED, true);
    }

    public Optional<String> generate(String systemPrompt, String userPrompt) {
        return generateForAgent("text_generate", systemPrompt, userPrompt, null, null);
    }

    public Optional<String> generate(String systemPrompt, String userPrompt, Double temperature, Duration readTimeout) {
        return generateForAgent("text_generate", systemPrompt, userPrompt, temperature, readTimeout);
    }

    public Optional<String> generateForAgent(
        String agentName,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        String prevAgent = agentNameOverride.get();
        try {
            agentNameOverride.set(normalizeAgent(agentName, "text_generate"));
            return executeGenerate(resolvePrimaryModel(), systemPrompt, userPrompt, temperature, readTimeout);
        } finally {
            restoreThreadLocal(agentNameOverride, prevAgent);
        }
    }

    public Optional<String> generateFast(
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        return generateFastForAgent("text_generate", systemPrompt, userPrompt, temperature, readTimeout);
    }

    public Optional<String> generateFastForAgent(
        String agentName,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        String safeAgent = normalizeAgent(agentName, "text_generate");
        String primaryModel = resolvePrimaryModel();
        if (shouldTryFastModel(primaryModel)) {
            String prevTier = routeTierOverride.get();
            String prevReason = lastFailureReason.get();
            String prevAgent = agentNameOverride.get();
            try {
                agentNameOverride.set(safeAgent);
                routeTierOverride.set("fast");
                lastFailureReason.remove();
                Optional<String> fastResult = executeGenerate(
                    fastModel, systemPrompt, userPrompt, temperature, readTimeout);
                if (fastResult.isPresent()) {
                    return fastResult;
                }
                String reason = lastFailureReason.get();
                if (reason == null || reason.isBlank()) {
                    reason = "empty";
                }
                tripstarMetrics.recordAiFallback(safeAgent, fastModel, primaryModel, reason);
                log.warn("[AI] 快速模型 {} 调用未返回有效结果，回退主模型 {} agent={}", fastModel, primaryModel, safeAgent);
                routeTierOverride.set("fallback");
                return executeGenerate(primaryModel, systemPrompt, userPrompt, temperature, readTimeout);
            } finally {
                restoreThreadLocal(agentNameOverride, prevAgent);
                restoreThreadLocal(routeTierOverride, prevTier);
                restoreThreadLocal(lastFailureReason, prevReason);
            }
        }
        return generateForAgent(safeAgent, systemPrompt, userPrompt, temperature, readTimeout);
    }

    public Optional<String> generateWithWebSearchFast(
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        return generateWithWebSearchFastForAgent("web_search", systemPrompt, userPrompt, temperature, readTimeout);
    }

    public Optional<String> generateWithWebSearchFastForAgent(
        String agentName,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        if (!isWebSearchEnabled()) {
            log.debug("[AI] 联网实时核验已关闭或未配置 AI Key");
            return Optional.empty();
        }
        String safeAgent = normalizeAgent(agentName, "web_search");
        String primaryModel = resolvePrimaryModel();
        if (shouldTryFastModel(primaryModel)) {
            String prevTier = routeTierOverride.get();
            String prevReason = lastFailureReason.get();
            String prevAgent = agentNameOverride.get();
            try {
                agentNameOverride.set(safeAgent);
                routeTierOverride.set("fast");
                lastFailureReason.remove();
                Optional<String> fastResult = executeWebSearch(
                    fastModel, systemPrompt, userPrompt, temperature, readTimeout);
                if (fastResult.isPresent()) {
                    return fastResult;
                }
                String reason = lastFailureReason.get();
                if (reason == null || reason.isBlank()) {
                    reason = "empty";
                }
                tripstarMetrics.recordAiFallback(safeAgent, fastModel, primaryModel, reason);
                log.warn("[AI][WebSearch] 快速模型 {} 调用未返回有效结果，回退主模型 {} agent={}",
                    fastModel, primaryModel, safeAgent);
                routeTierOverride.set("fallback");
                return executeWebSearch(primaryModel, systemPrompt, userPrompt, temperature, readTimeout);
            } finally {
                restoreThreadLocal(agentNameOverride, prevAgent);
                restoreThreadLocal(routeTierOverride, prevTier);
                restoreThreadLocal(lastFailureReason, prevReason);
            }
        }
        return generateWithWebSearch(systemPrompt, userPrompt, temperature, readTimeout);
    }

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
        String prevAgent = agentNameOverride.get();
        try {
            if (prevAgent == null || prevAgent.isBlank()) {
                agentNameOverride.set("web_search");
            }
            return executeWebSearch(resolvePrimaryModel(), systemPrompt, userPrompt, temperature, readTimeout);
        } finally {
            restoreThreadLocal(agentNameOverride, prevAgent);
        }
    }

    Optional<String> executeGenerate(
        String model,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        String agent = currentAgent("text_generate");
        return invokeAdapter(agent, model, systemPrompt, userPrompt, temperature, readTimeout, false);
    }

    Optional<String> executeWebSearch(
        String model,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout
    ) {
        String agent = currentAgent("web_search");
        return invokeAdapter(agent, model, systemPrompt, userPrompt, temperature == null ? 0.1 : temperature, readTimeout, true);
    }

    private Optional<String> invokeAdapter(
        String agent,
        String model,
        String systemPrompt,
        String userPrompt,
        Double temperature,
        Duration readTimeout,
        boolean enableWebSearch
    ) {
        if (clientAdapter == null) {
            lastFailureReason.set("error");
            return Optional.empty();
        }
        String routeTier = currentRouteTier();
        boolean disableThinking = temperature != null;
        Integer maxTokens = temperature != null ? 2048 : null;
        LlmRequest request = new LlmRequest(
            agent, model, systemPrompt, userPrompt, temperature, readTimeout, enableWebSearch, disableThinking, maxTokens
        );

        Observation obs = observationRegistry != ObservationRegistry.NOOP
            ? Observation.createNotStarted("tripstar.ai.call", observationRegistry)
                .lowCardinalityKeyValue("agent", agent)
                .lowCardinalityKeyValue("model", model == null ? DEFAULT_MODEL : model)
                .lowCardinalityKeyValue("route_tier", routeTier)
                .start()
            : null;
        Observation.Scope scope = obs != null ? obs.openScope() : null;

        long startedAt = System.currentTimeMillis();
        String tag = enableWebSearch ? "[AI][WebSearch]" : "[AI]";
        log.info("{} 开始调用 agent={} model={} systemLen={} userLen={} timeoutSec={}",
            tag, agent, model, length(systemPrompt), length(userPrompt),
            readTimeout == null ? -1 : readTimeout.toSeconds());
        try {
            Optional<LlmResponse> respOpt = clientAdapter.generate(request);
            long elapsedMs = System.currentTimeMillis() - startedAt;
            if (respOpt.isEmpty()) {
                lastFailureReason.set("error");
                if (obs != null) {
                    obs.lowCardinalityKeyValue("outcome", "empty");
                }
                return Optional.empty();
            }
            LlmResponse resp = respOpt.get();
            String effectiveModel = (resp.model() == null || resp.model().isBlank()) ? model : resp.model();
            tripstarMetrics.recordAiTokensAndCost(
                agent, effectiveModel, resp.promptTokens(), resp.completionTokens(), resp.cachedTokens());
            String content = resp.text();
            if (content == null || content.isBlank()) {
                lastFailureReason.set("empty");
                tripstarMetrics.recordAiCall(agent, effectiveModel, routeTier, "empty", elapsedMs);
                if (obs != null) {
                    obs.lowCardinalityKeyValue("outcome", "empty");
                }
                log.warn("{} 返回空内容 agent={} model={} elapsedMs={}", tag, agent, effectiveModel, elapsedMs);
                return Optional.empty();
            }
            tripstarMetrics.recordAiCall(agent, effectiveModel, routeTier, "success", elapsedMs);
            if (obs != null) {
                obs.lowCardinalityKeyValue("outcome", "success");
            }
            log.info("{} 调用成功 agent={} model={} responseLength={} elapsedMs={} promptTokens={} completionTokens={} totalTokens={} cachedTokens={}",
                tag, agent, effectiveModel, content.length(), elapsedMs,
                resp.promptTokens(), resp.completionTokens(), resp.totalTokens(), resp.cachedTokens());
            return Optional.of(content.trim());
        } catch (Exception ex) {
            long elapsedMs = System.currentTimeMillis() - startedAt;
            lastFailureReason.set("error");
            tripstarMetrics.recordAiCall(agent, model, routeTier, "error", elapsedMs);
            if (obs != null) {
                obs.lowCardinalityKeyValue("outcome", "error");
                obs.error(ex);
            }
            log.warn("{} 调用失败 agent={} model={} elapsedMs={} reason={}",
                tag, agent, model, elapsedMs, ex.getMessage());
            return Optional.empty();
        } finally {
            if (scope != null) {
                scope.close();
            }
            if (obs != null) {
                obs.stop();
            }
        }
    }

    static boolean supportsMultiModel(String model) {
        return DashScopeSpringAiClientAdapter.supportsMultiModel(model);
    }

    private String currentRouteTier() {
        String override = routeTierOverride.get();
        return (override == null || override.isBlank()) ? "primary" : override;
    }

    private String currentAgent(String fallback) {
        String override = agentNameOverride.get();
        return (override == null || override.isBlank()) ? fallback : override;
    }

    private static String normalizeAgent(String agentName, String fallback) {
        return (agentName == null || agentName.isBlank()) ? fallback : agentName.trim();
    }

    private static void restoreThreadLocal(ThreadLocal<String> local, String previous) {
        if (previous == null) {
            local.remove();
        } else {
            local.set(previous);
        }
    }

    private int length(String value) {
        return value == null ? 0 : value.length();
    }
}
