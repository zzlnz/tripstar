package com.zkry.ai.spi;

/**
 * 框架无关的 ReAct Agent 响应与累计 Token 计量。
 */
public record AgentResponse(
    String text,
    String model,
    long promptTokens,
    long completionTokens,
    long totalTokens,
    long cachedTokens
) {
}
