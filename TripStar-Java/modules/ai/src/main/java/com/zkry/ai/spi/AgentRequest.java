package com.zkry.ai.spi;

import java.time.Duration;

/**
 * 框架无关的 ReAct Agent 调用请求。
 */
public record AgentRequest(
    String agentName,
    String model,
    String instruction,
    String userPrompt,
    String threadId,
    Double temperature,
    Duration readTimeout,
    Duration totalTimeout,
    boolean disableThinking,
    Object[] toolObjects
) {
}
