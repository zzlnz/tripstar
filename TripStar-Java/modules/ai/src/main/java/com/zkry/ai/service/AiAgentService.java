package com.zkry.ai.service;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.zkry.ai.agent.TripstarAgent;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Service;

@Service
public class AiAgentService {

    private static final Logger log = LoggerFactory.getLogger(AiAgentService.class);
    private static final String AGENT_EXCEPTION_PREFIX = "Exception: ";

    private final AiTextService aiTextService;
    private final AiPromptTraceService promptTraceService;

    public AiAgentService(AiTextService aiTextService, AiPromptTraceService promptTraceService) {
        this.aiTextService = aiTextService;
        this.promptTraceService = promptTraceService;
    }

    public boolean isAvailable() {
        return aiTextService.isAvailable();
    }

    /**
     * 调用一个不带工具的 ReactAgent。
     *
     * <p>适合 Planner/Review 这类只根据上下文生成结构化结果的 Agent。
     */
    public Optional<String> call(TripstarAgent agent, String instruction, String userPrompt, String threadId) {
        return call(agent, instruction, userPrompt, threadId, new Object[0]);
    }

    /**
     * 调用一个可带 methodTools 的 ReactAgent。
     *
     * <p>工具对象来自 Spring Bean，例如 {@code AmapGeoPoiTools}、
     * {@code XhsSearchTools}。ReactAgent 会根据提示词和用户需求自行决定调用哪个
     * {@code @Tool} 方法。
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

    /**
     * 兼容字符串 Agent 名称的入口。业务代码优先使用 {@link TripstarAgent}。
     */
    public Optional<String> call(String agentName, String instruction, String userPrompt, String threadId) {
        return call(agentName, instruction, userPrompt, threadId, new Object[0]);
    }

    /**
     * ReactAgent 底层调用入口。
     *
     * <p>这个方法只负责“把模型、系统指令、用户提示词和工具拼成 Agent 并调用”。
     * 返回值仍是原始文本；如果需要 DTO，请走 {@link AiStructuredOutputService}。
     */
    public Optional<String> call(
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return invokeAgent(aiTextService.chatModel(), agentName, instruction, userPrompt, threadId, null, methodTools);
    }

    /**
     * 快速 ReAct 调用入口：关闭深度思考模式并施加总执行超时上限，防止多轮思考与工具调用卡死。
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
        Optional<ChatModel> fastModel = aiTextService.fastChatModel(0.2, perCallReadTimeout);
        if (fastModel.isEmpty()) {
            fastModel = aiTextService.chatModel(0.2, perCallReadTimeout);
        }
        return invokeAgent(fastModel, agentName, instruction, userPrompt, threadId, effectiveTotal, methodTools);
    }

    private Optional<String> invokeAgent(
        Optional<ChatModel> chatModel,
        String agentName,
        String instruction,
        String userPrompt,
        String threadId,
        Duration totalTimeout,
        Object... methodTools
    ) {
        if (chatModel.isEmpty()) {
            log.info("[AI-AGENT] ChatModel 不可用，跳过 Agent 调用 agent={}", agentName);
            return Optional.empty();
        }
        long startedAt = System.currentTimeMillis();
        String safeThreadId = threadId == null || threadId.isBlank() ? agentName : threadId;
        String content = "";
        try {
            ReactAgent agent = ReactAgent.builder()
                .name(agentName)
                .model(chatModel.get())
                .instruction(instruction)
                .enableLogging(true)
                .methodTools(methodTools == null ? new Object[0] : methodTools)
                .build();
            RunnableConfig config = RunnableConfig.builder()
                .threadId(safeThreadId)
                .build();
            log.info("[AI-AGENT] 开始调用 ReactAgent agent={} threadId={} instructionLength={} promptLength={} toolCount={} tools={} timeoutSec={}",
                agentName,
                safeThreadId,
                length(instruction),
                length(userPrompt),
                methodTools == null ? 0 : methodTools.length,
                toolNames(methodTools),
                totalTimeout == null ? -1 : totalTimeout.toSeconds());
            AssistantMessage message;
            if (totalTimeout != null && totalTimeout.toMillis() > 0) {
                try (var vt = Executors.newVirtualThreadPerTaskExecutor()) {
                    message = CompletableFuture.supplyAsync(() -> {
                        try {
                            return agent.call(userPrompt, config);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, vt).orTimeout(totalTimeout.toMillis(), TimeUnit.MILLISECONDS).join();
                }
            } else {
                message = agent.call(userPrompt, config);
            }
            content = message == null ? "" : message.getText();
            if (content == null || content.isBlank()) {
                throw new IllegalStateException("ReactAgent 返回空内容");
            }
            // 当前 Agent Framework 会把模型调用异常包装成“Exception: ...”文本返回。
            // 这种文本不是模型答案，必须立即按失败抛出，不能继续交给结构化输出解析器。
            if (content.startsWith(AGENT_EXCEPTION_PREFIX)) {
                throw new IllegalStateException(content.substring(AGENT_EXCEPTION_PREFIX.length()).trim());
            }
            promptTraceService.writeSuccess(
                agentName,
                safeThreadId,
                instruction,
                userPrompt,
                toolNames(methodTools),
                content,
                System.currentTimeMillis() - startedAt
            );
            log.info("[AI-AGENT] ReactAgent 调用成功 agent={} threadId={} responseLength={} elapsedMs={}",
                agentName, safeThreadId, content.length(), System.currentTimeMillis() - startedAt);
            return Optional.of(content.trim());
        } catch (Exception ex) {
            promptTraceService.writeFailure(
                agentName,
                safeThreadId,
                instruction,
                userPrompt,
                toolNames(methodTools),
                content,
                ex.getMessage(),
                System.currentTimeMillis() - startedAt
            );
            log.warn("[AI-AGENT] ReactAgent 调用失败 agent={} threadId={} elapsedMs={} reason={}",
                agentName,
                safeThreadId,
                System.currentTimeMillis() - startedAt,
                ex.getMessage(),
                ex);
            throw new IllegalStateException("ReactAgent 调用失败：" + ex.getMessage(), ex);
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
