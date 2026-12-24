package com.zkry.ai.adapter.springai;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.zkry.ai.spi.AgentRequest;
import com.zkry.ai.spi.AgentResponse;
import com.zkry.ai.spi.AgentRuntimeAdapter;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Spring AI Alibaba {@link ReactAgent} 运行时适配器。
 *
 * <p>集中隔离 {@code ReactAgent}、{@code RunnableConfig}、{@code ModelInterceptor} 与 {@code ToolCallback}，
 * 屏蔽 M1/2.x 运行时把异常包装为 {@code "Exception: ..."} 文本返回的差异。
 */
@Component
public class SpringAiAlibabaAgentAdapter implements AgentRuntimeAdapter {

    private static final String AGENT_EXCEPTION_PREFIX = "Exception: ";

    private final DashScopeSpringAiClientAdapter clientAdapter;

    @Autowired
    public SpringAiAlibabaAgentAdapter(DashScopeSpringAiClientAdapter clientAdapter) {
        this.clientAdapter = clientAdapter;
    }

    @Override
    public boolean isAvailable() {
        return clientAdapter != null && clientAdapter.isAvailable();
    }

    @Override
    public Optional<AgentResponse> execute(AgentRequest request) {
        Optional<ChatModel> modelOpt = clientAdapter.resolveChatModel(
            request.model(),
            request.temperature(),
            request.readTimeout(),
            false,
            request.disableThinking(),
            request.temperature() != null ? 2048 : null
        );
        if (modelOpt.isEmpty()) {
            return Optional.empty();
        }
        ChatModel chatModel = modelOpt.get();
        String fallbackModel = DashScopeSpringAiClientAdapter.resolveModelName(chatModel, request.model());

        AtomicLong promptSum = new AtomicLong();
        AtomicLong completionSum = new AtomicLong();
        AtomicLong totalSum = new AtomicLong();
        AtomicLong cachedSum = new AtomicLong();
        AtomicReference<String> lastModel = new AtomicReference<>(fallbackModel);

        ModelInterceptor usageInterceptor = new ModelInterceptor() {
            @Override
            public String getName() {
                return "tripstar-usage-metrics";
            }

            @Override
            public ModelResponse interceptModel(ModelRequest req, ModelCallHandler handler) {
                ModelResponse resp = handler.call(req);
                if (resp != null) {
                    ChatResponse chatResponse = resp.getChatResponse();
                    if (chatResponse != null && chatResponse.getMetadata() != null) {
                        String metaModel = chatResponse.getMetadata().getModel();
                        if (metaModel != null && !metaModel.isBlank()) {
                            lastModel.set(metaModel.trim());
                        }
                        Usage usage = chatResponse.getMetadata().getUsage();
                        if (usage != null) {
                            long p = usage.getPromptTokens() != null ? usage.getPromptTokens().longValue() : 0L;
                            long c = usage.getCompletionTokens() != null ? usage.getCompletionTokens().longValue() : 0L;
                            long t = usage.getTotalTokens() != null ? usage.getTotalTokens().longValue() : (p + c);
                            promptSum.addAndGet(p);
                            completionSum.addAndGet(c);
                            totalSum.addAndGet(t);
                            cachedSum.addAndGet(DashScopeSpringAiClientAdapter.extractCachedTokens(usage));
                        }
                    }
                }
                return resp;
            }
        };

        List<ToolCallback> callbacks = AiToolCallbackBridge.toCallbacks(request.toolObjects());
        var builder = ReactAgent.builder()
            .name(request.agentName())
            .model(chatModel)
            .instruction(request.instruction())
            .enableLogging(true)
            .interceptors(usageInterceptor);
        if (!callbacks.isEmpty()) {
            builder.tools(callbacks);
        }
        ReactAgent agent = builder.build();
        String safeThreadId = (request.threadId() == null || request.threadId().isBlank())
            ? request.agentName() : request.threadId();
        RunnableConfig config = RunnableConfig.builder().threadId(safeThreadId).build();

        Duration totalTimeout = request.totalTimeout();
        AssistantMessage message;
        if (totalTimeout != null && totalTimeout.toMillis() > 0) {
            try (var vt = Executors.newVirtualThreadPerTaskExecutor()) {
                Supplier<AssistantMessage> wrappedCall = TripstarContextPropagation.wrap(() -> {
                    try {
                        return agent.call(request.userPrompt(), config);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                message = CompletableFuture.supplyAsync(wrappedCall, vt)
                    .orTimeout(totalTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .join();
            }
        } else {
            try {
                message = agent.call(request.userPrompt(), config);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        String text = message == null ? "" : message.getText();
        if (text != null && text.startsWith(AGENT_EXCEPTION_PREFIX)) {
            throw new IllegalStateException(text.substring(AGENT_EXCEPTION_PREFIX.length()).trim());
        }
        return Optional.of(new AgentResponse(
            text == null ? "" : text,
            lastModel.get(),
            promptSum.get(),
            completionSum.get(),
            totalSum.get(),
            cachedSum.get()
        ));
    }
}
