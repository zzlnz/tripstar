package com.zkry.ai.spi;

/**
 * 框架无关的单轮 LLM 响应与 Token 计量结果（含前缀缓存命中 {@code cachedTokens}）。
 */
public record LlmResponse(
    String text,
    String model,
    long promptTokens,
    long completionTokens,
    long totalTokens,
    long cachedTokens
) {
}
