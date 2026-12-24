package com.zkry.ai.spi;

import java.util.Optional;

/**
 * Agent 运行时适配 SPI（隔离 Spring AI Alibaba {@code ReactAgent} 等编排框架）。
 */
public interface AgentRuntimeAdapter {

    boolean isAvailable();

    Optional<AgentResponse> execute(AgentRequest request);
}
