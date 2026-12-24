package com.zkry.ai.service;

import com.zkry.ai.adapter.springai.SpringAiBeanOutputAdapter;
import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.spi.StructuredSchemaAdapter;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;

/**
 * 统一结构化输出门面（底层 Schema 生成与 JSON 转换通过 {@link StructuredSchemaAdapter} 隔离）。
 */
@Service
public class AiStructuredOutputService {

    private static final Logger log = LoggerFactory.getLogger(AiStructuredOutputService.class);
    private static final Pattern THINK_BLOCK = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```", Pattern.CASE_INSENSITIVE);

    private final AiAgentService aiAgentService;
    private final AiTextService aiTextService;
    private final AiPromptTraceService promptTraceService;
    private final StructuredSchemaAdapter schemaAdapter;

    public AiStructuredOutputService(
        AiAgentService aiAgentService,
        AiTextService aiTextService,
        AiPromptTraceService promptTraceService
    ) {
        this(aiAgentService, aiTextService, promptTraceService, new SpringAiBeanOutputAdapter());
    }

    @Autowired
    public AiStructuredOutputService(
        AiAgentService aiAgentService,
        AiTextService aiTextService,
        AiPromptTraceService promptTraceService,
        StructuredSchemaAdapter schemaAdapter
    ) {
        this.aiAgentService = aiAgentService;
        this.aiTextService = aiTextService;
        this.promptTraceService = promptTraceService;
        this.schemaAdapter = schemaAdapter != null ? schemaAdapter : new SpringAiBeanOutputAdapter();
    }

    public <T> String format(Class<T> type) {
        String format = schemaAdapter.format(type);
        log.debug("[AI-STRUCTURED] 生成结构化输出格式 type={} formatLength={}", type.getSimpleName(), format.length());
        return format;
    }

    public static String composeStableSystemPrompt(String baseSystemPrompt, String formatSpec) {
        String base = baseSystemPrompt == null ? "" : baseSystemPrompt.trim();
        String spec = formatSpec == null ? "" : formatSpec.trim();
        if (spec.isEmpty()) {
            return base;
        }
        return base + "\n\n【严格输出格式（仅输出合法 JSON，勿附加解释）】\n" + spec;
    }

    public boolean isSmartRoutingEnabled() {
        return aiTextService == null || aiTextService.isSmartRoutingEnabled();
    }

    public <T> String format(ParameterizedTypeReference<T> type) {
        String format = schemaAdapter.format(type);
        log.debug("[AI-STRUCTURED] 生成结构化输出格式 type={} formatLength={}", type.getType(), format.length());
        return format;
    }

    public <T> Optional<T> callForObject(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return callAndConvert(agent, json -> schemaAdapter.convert(json, type), instruction, userPrompt, threadId, methodTools);
    }

    public <T> Optional<T> callForType(
        TripstarAgent agent,
        ParameterizedTypeReference<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return callAndConvert(agent, json -> schemaAdapter.convert(json, type), instruction, userPrompt, threadId, methodTools);
    }

    public <T> Optional<T> callDirectForObject(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout
    ) {
        return callDirectInternal(agent, type, instruction, userPrompt, threadId, temperature, readTimeout, false);
    }

    public <T> Optional<T> callDirectForObjectFast(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout
    ) {
        return callDirectInternal(agent, type, instruction, userPrompt, threadId, temperature, readTimeout, true);
    }

    public <T> Optional<T> callDirectRouted(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout,
        boolean preferFast
    ) {
        boolean useFast = preferFast && isSmartRoutingEnabled();
        return callDirectInternal(agent, type, instruction, userPrompt, threadId, temperature, readTimeout, useFast);
    }

    private <T> Optional<T> callDirectInternal(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Double temperature,
        Duration readTimeout,
        boolean fast
    ) {
        long startedAt = System.currentTimeMillis();
        // 透传真实 agent.id()，避免规划/审核/修复/意图解析的指标全部糊成 "text_generate"。
        Optional<String> response = fast
            ? aiTextService.generateFastForAgent(agent.id(), instruction, userPrompt, temperature, readTimeout)
            : aiTextService.generateForAgent(agent.id(), instruction, userPrompt, temperature, readTimeout);
        long elapsedMs = System.currentTimeMillis() - startedAt;
        if (response.isEmpty()) {
            promptTraceService.writeFailure(agent.id(), threadId, instruction, userPrompt, "[]", "", "empty response", elapsedMs);
            return Optional.empty();
        }
        String raw = response.get();
        promptTraceService.writeSuccess(agent.id(), threadId, instruction, userPrompt, "[]", raw, elapsedMs);
        return parseJsonObject(agent.id(), threadId, raw, json -> schemaAdapter.convert(json, type), startedAt);
    }

    @FunctionalInterface
    private interface JsonConverter<T> {
        T convert(String json);
    }

    private <T> Optional<T> parseJsonObject(
        String agentId,
        String threadId,
        String raw,
        JsonConverter<T> converter,
        long startedAt
    ) {
        String cleaned = extractJsonPayload(raw);
        try {
            T converted = converter.convert(cleaned);
            log.info("[AI-STRUCTURED] 结构化输出解析成功 agent={} threadId={} responseLength={} elapsedMs={}",
                agentId, threadId, raw.length(), System.currentTimeMillis() - startedAt);
            return Optional.ofNullable(converted);
        } catch (Exception ex) {
            Optional<T> repaired = tryRepaired(converter, cleaned);
            if (repaired.isPresent()) {
                log.warn("[AI-STRUCTURED] JSON 缺括号已修复 agent={} threadId={} responseLength={} elapsedMs={}",
                    agentId, threadId, raw.length(), System.currentTimeMillis() - startedAt);
                return repaired;
            }
            log.warn("[AI-STRUCTURED] 结构化输出解析失败 agent={} threadId={} responseLength={} elapsedMs={} reason={}",
                agentId, threadId, raw.length(), System.currentTimeMillis() - startedAt, ex.getMessage());
            log.debug("[AI-STRUCTURED] 解析失败片段 agent={} threadId={} cleaned={}",
                agentId, threadId, snippet(cleaned));
            return Optional.empty();
        }
    }

    private <T> Optional<T> tryRepaired(JsonConverter<T> converter, String cleaned) {
        String repaired = repairJsonPayload(cleaned);
        if (repaired.equals(cleaned)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(converter.convert(repaired));
        } catch (Exception ignore) {
            return Optional.empty();
        }
    }

    static String repairJsonPayload(String json) {
        if (json == null || json.isBlank()) {
            return json == null ? "" : json;
        }
        StringBuilder out = new StringBuilder(json.length() + 8);
        java.util.Deque<Character> stack = new java.util.ArrayDeque<>();
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == '{' || c == '[') {
                stack.push(c == '{' ? '}' : ']');
                out.append(c);
                continue;
            }
            if (c == '}' || c == ']') {
                while (!stack.isEmpty() && stack.peek() != c) {
                    out.append(stack.pop());
                }
                if (!stack.isEmpty()) {
                    stack.pop();
                }
                out.append(c);
                continue;
            }
            out.append(c);
        }
        if (inString) {
            out.append('"');
        }
        while (!stack.isEmpty()) {
            out.append(stack.pop());
        }
        return out.toString();
    }

    static String extractJsonPayload(String raw) {
        if (raw == null) {
            return "";
        }
        String text = THINK_BLOCK.matcher(raw).replaceAll("").trim();
        Matcher fence = CODE_FENCE.matcher(text);
        if (fence.find()) {
            text = fence.group(1).trim();
        }
        int firstBrace = text.indexOf('{');
        int firstBracket = text.indexOf('[');
        int start;
        char closeChar;
        if (firstBrace >= 0 && (firstBracket < 0 || firstBrace < firstBracket)) {
            start = firstBrace;
            closeChar = '}';
        } else if (firstBracket >= 0) {
            start = firstBracket;
            closeChar = ']';
        } else {
            return text;
        }
        int end = text.lastIndexOf(closeChar);
        if (end > start) {
            return text.substring(start, end + 1).trim();
        }
        return text.substring(start).trim();
    }

    private <T> Optional<T> callAndConvert(
        TripstarAgent agent,
        JsonConverter<T> converter,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        long startedAt = System.currentTimeMillis();
        log.info("[AI-STRUCTURED] 开始结构化 Agent 调用 agent={} threadId={} promptLength={} toolCount={}",
            agent.id(), threadId,
            userPrompt == null ? 0 : userPrompt.length(),
            methodTools == null ? 0 : methodTools.length);
        Optional<String> response = aiAgentService.call(agent, instruction, userPrompt, threadId, methodTools);
        if (response.isEmpty()) {
            log.warn("[AI-STRUCTURED] Agent 未返回可解析文本 agent={} threadId={} elapsedMs={}",
                agent.id(), threadId, System.currentTimeMillis() - startedAt);
            return Optional.empty();
        }
        return parseJsonObject(agent.id(), threadId, response.get(), converter, startedAt);
    }

    private String snippet(String text) {
        if (text == null || text.length() <= 1000) {
            return text;
        }
        return text.substring(0, 1000) + "...";
    }
}
