package com.zkry.ai.spi;

import java.time.Duration;

/**
 * 框架无关的单轮 LLM 文本生成请求。
 */
public record LlmRequest(
    String agentName,
    String model,
    String systemPrompt,
    String userPrompt,
    Double temperature,
    Duration readTimeout,
    boolean enableWebSearch,
    boolean disableThinking,
    Integer maxTokens
) {
}
