package com.zkry.ai.service;

import com.zkry.ai.adapter.springai.DashScopeSpringAiClientAdapter;
import com.zkry.ai.adapter.springai.SpringAiAlibabaAgentAdapter;
import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.spi.AgentRequest;
import com.zkry.ai.spi.AgentResponse;
import com.zkry.ai.spi.AgentRuntimeAdapter;
import com.zkry.common.core.observability.TripstarMetrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * ReAct Agent 统一调用门面（底层运行时通过 {@link AgentRuntimeAdapter} 隔离）。
 */
@Service
public class AiAgentService {

    private static final Logger log = LoggerFactory.getLogger(AiAgentService.class);

    private final AiTextService aiTextService;
    private final AgentRuntimeAdapter runtimeAdapter;
    private final AiPromptTraceService promptTraceService;
    private final TripstarMetrics tripstarMetrics;
    private final ObservationRegistry observationRegistry;

    public AiAgentService(AiTextService aiTextService, AiPromptTraceService promptTraceService) {
        this(aiTextService, promptTraceService, (TripstarMetrics) null);
    }

    public AiAgentService(
        AiTextService aiTextService,
        AiPromptTraceService promptTraceService,
        TripstarMetrics tripstarMetrics
    ) {
        this(
            aiTextService,
            new SpringAiAlibabaAgentAdapter(new DashScopeSpringAiClientAdapter(null, tripstarMetrics)),
            promptTraceService,
            tripstarMetrics,
            ObservationRegistry.NOOP
        );
    }

    @Autowired
    public AiAgentService(
        AiTextService aiTextService,
        AgentRuntimeAdapter runtimeAdapter,
        AiPromptTraceService promptTraceService,
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        ObjectProvider<ObservationRegistry> observationRegistryProvider
    ) {
        this(
            aiTextService,
            runtimeAdapter,
            promptTraceService,
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable(),
            observationRegistryProvider == null ? ObservationRegistry.NOOP : observationRegistryProvider.getIfAvailable(() -> ObservationRegistry.NOOP)
        );
    }

    public AiAgentService(
        AiTextService aiTextService,
        AgentRuntimeAdapter runtimeAdapter,
        AiPromptTraceService promptTraceService,
        TripstarMetrics tripstarMetrics,
        ObservationRegistry observationRegistry
    ) {
        this.aiTextService = aiTextService;
        this.runtimeAdapter = runtimeAdapter;
        this.promptTraceService = promptTraceService;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.observationRegistry = observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP;
    }

    public boolean isAvailable() {
        return runtimeAdapter != null ? runtimeAdapter.isAvailable() : aiTextService.isAvailable();
    }

    public Optional<String> call(TripstarAgent agent, String instruction, String userPrompt, String threadId) {
        return call(agent, instruction, userPrompt, threadId, new Object[0]);
    }

    /**
     * 调用可带工具对象的 Agent。业务模块工具方法统一使用 {@code @AiTool} / {@code @AiToolParam}。
     */
    public Optional<String> call(
        TripstarAgent agent,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return call(agent.id(), instruction, userPrompt, threadId, methodTools);
    }

    public Optional<String> call(String agentName, String instruction, String userPrompt, String threadId) {
        return call(agentName, instruction, userPrompt, threadId, new Object[0]);
    }

    public Optional<String> call(
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        String primaryModel = aiTextService.resolvePrimaryModel();
        return invokeAgent(
            primaryModel, agentName, instruction, userPrompt, threadId, null, null, null, false, "primary", methodTools);
    }

    /**
     * 快速非思考模式 ReAct 调用入口：受 {@code tripstar.ai.smart-routing-enabled} 全局开关控制，
     * 开启时优先走 {@code fastModel}，并施加总执行超时上限。
     */
    public Optional<String> callFast(
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Duration totalTimeout,
        Object... methodTools
    ) {
        Duration effectiveTotal = totalTimeout == null ? Duration.ofSeconds(35) : totalTimeout;
        Duration perCallReadTimeout = Duration.ofSeconds(Math.max(12, Math.min(25, effectiveTotal.toSeconds())));
        String primaryModel = aiTextService.resolvePrimaryModel();
        boolean useFast = aiTextService.shouldTryFastModel(primaryModel);
        String targetModel = useFast ? aiTextService.fastModel() : primaryModel;
        String routeTier = useFast ? "fast" : "primary";
        return invokeAgent(
            targetModel, agentName, instruction, userPrompt, threadId,
            0.2, perCallReadTimeout, effectiveTotal, true, routeTier, methodTools
        );
    }

    private Optional<String> invokeAgent(
        String model,
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout,
        String routeTier,
        Object... methodTools
    ) {
        return invokeAgent(
            model, agentName, instruction, userPrompt, threadId,
            temperature, readTimeout, null, temperature != null, routeTier, methodTools
        );
    }

    private Optional<String> invokeAgent(
        String model,
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout,
        Duration totalTimeout,
        boolean disableThinking,
        String routeTier,
        Object... methodTools
    ) {
        if (runtimeAdapter == null || !runtimeAdapter.isAvailable()) {
            log.info("[AI-AGENT] Agent 运行时不可用，跳过调用 agent={}", agentName);
            return Optional.empty();
        }
        long startedAt = System.currentTimeMillis();
        String safeThreadId = threadId == null || threadId.isBlank() ? agentName : threadId;
        String content = "";
        boolean callRecorded = false;
        Observation obs = observationRegistry != ObservationRegistry.NOOP
            ? Observation.createNotStarted("tripstar.ai.call", observationRegistry)
                .lowCardinalityKeyValue("agent", agentName)
                .lowCardinalityKeyValue("model", model == null ? AiTextService.DEFAULT_MODEL : model)
                .lowCardinalityKeyValue("route_tier", routeTier)
                .start()
            : null;
        Observation.Scope scope = obs != null ? obs.openScope() : null;

        try {
            log.info("[AI-AGENT] 开始调用 Agent agent={} model={} threadId={} instructionLength={} promptLength={} toolCount={} tools={} timeoutSec={}",
                agentName, model, safeThreadId,
                length(instruction), length(userPrompt),
                methodTools == null ? 0 : methodTools.length,
                toolNames(methodTools),
                totalTimeout == null ? -1 : totalTimeout.toSeconds());

            AgentRequest request = new AgentRequest(
                agentName, model, instruction, userPrompt, safeThreadId,
                temperature, readTimeout, totalTimeout, disableThinking,
                methodTools == null ? new Object[0] : methodTools
            );
            Optional<AgentResponse> responseOpt = runtimeAdapter.execute(request);
            long elapsedMs = System.currentTimeMillis() - startedAt;
            if (responseOpt.isEmpty()) {
                tripstarMetrics.recordAiCall(agentName, model, routeTier, "empty", elapsedMs);
                callRecorded = true;
                return Optional.empty();
            }
            AgentResponse resp = responseOpt.get();
            String effectiveModel = (resp.model() == null || resp.model().isBlank()) ? model : resp.model();
            if (resp.promptTokens() > 0 || resp.completionTokens() > 0 || resp.cachedTokens() > 0) {
                tripstarMetrics.recordAiTokensAndCost(
                    agentName, effectiveModel, resp.promptTokens(), resp.completionTokens(), resp.cachedTokens());
            }
            content = resp.text();
            if (content == null || content.isBlank()) {
                tripstarMetrics.recordAiCall(agentName, effectiveModel, routeTier, "empty", elapsedMs);
                callRecorded = true;
                throw new IllegalStateException("Agent 返回空内容");
            }
            tripstarMetrics.recordAiCall(agentName, effectiveModel, routeTier, "success", elapsedMs);
            callRecorded = true;
            if (obs != null) {
                obs.lowCardinalityKeyValue("outcome", "success");
            }
            promptTraceService.writeSuccess(
                agentName, safeThreadId, instruction, userPrompt,
                toolNames(methodTools), content, elapsedMs
            );
            log.info("[AI-AGENT] Agent 调用成功 agent={} model={} threadId={} responseLength={} elapsedMs={} cachedTokens={}",
                agentName, effectiveModel, safeThreadId, content.length(), elapsedMs, resp.cachedTokens());
            return Optional.of(content.trim());
        } catch (Exception ex) {
            long elapsedMs = System.currentTimeMillis() - startedAt;
            if (!callRecorded) {
                tripstarMetrics.recordAiCall(agentName, model, routeTier, "error", elapsedMs);
            }
            if (obs != null) {
                obs.lowCardinalityKeyValue("outcome", "error");
                obs.error(ex);
            }
            promptTraceService.writeFailure(
                agentName, safeThreadId, instruction, userPrompt,
                toolNames(methodTools), content, ex.getMessage(), elapsedMs
            );
            log.warn("[AI-AGENT] Agent 调用失败 agent={} threadId={} elapsedMs={} reason={}",
                agentName, safeThreadId, elapsedMs, ex.getMessage(), ex);
            throw new IllegalStateException("Agent 调用失败：" + ex.getMessage(), ex);
        } finally {
            if (scope != null) {
                scope.close();
            }
            if (obs != null) {
                obs.stop();
            }
        }
    }

    private int length(String value) {
        return value == null ? 0 : value.length();
    }

    private String toolNames(Object[] methodTools) {
        if (methodTools == null || methodTools.length == 0) {
            return "[]";
        }
        return Arrays.stream(methodTools)
            .map(tool -> tool == null ? "null" : tool.getClass().getSimpleName())
            .toList()
            .toString();
    }
}
