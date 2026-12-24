package com.zkry.ai.spi;

import java.util.Optional;

/**
 * 底层 LLM 客户端适配 SPI（隔离 Spring AI / DashScope / 其他模型 SDK）。
 */
public interface LlmClientAdapter {

    boolean isAvailable();

    Optional<LlmResponse> generate(LlmRequest request);
}
