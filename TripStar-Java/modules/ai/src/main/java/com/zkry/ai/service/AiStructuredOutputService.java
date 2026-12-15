package com.zkry.ai.service;

import com.zkry.ai.agent.TripstarAgent;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;

@Service
public class AiStructuredOutputService {

    private static final Logger log = LoggerFactory.getLogger(AiStructuredOutputService.class);
    private static final Pattern THINK_BLOCK = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)\\s*```", Pattern.CASE_INSENSITIVE);

    private final AiAgentService aiAgentService;
    private final AiTextService aiTextService;
    private final AiPromptTraceService promptTraceService;

    public AiStructuredOutputService(
        AiAgentService aiAgentService,
        AiTextService aiTextService,
        AiPromptTraceService promptTraceService
    ) {
        this.aiAgentService = aiAgentService;
        this.aiTextService = aiTextService;
        this.promptTraceService = promptTraceService;
    }

    /**
     * 生成 Spring AI 结构化输出格式说明。
     *
     * <p>调用方把这个字符串填进 prompt 的 {@code {{format}}}，模型就知道应该输出
     * 哪些字段、字段类型是什么。
     */
    public <T> String format(Class<T> type) {
        String format = new BeanOutputConverter<>(type).getFormat();
        log.debug("[AI-STRUCTURED] 生成结构化输出格式 type={} formatLength={}", type.getSimpleName(), format.length());
        return format;
    }

    public <T> String format(ParameterizedTypeReference<T> type) {
        String format = new BeanOutputConverter<>(type).getFormat();
        log.debug("[AI-STRUCTURED] 生成结构化输出格式 type={} formatLength={}", type.getType(), format.length());
        return format;
    }

    /**
     * 调用 Agent 并把返回文本转换成指定 DTO。
     *
     * <p>这是 PlannerAgent、ReviewAgent、ResearchAgent 的推荐入口，避免业务层
     * 自己截取 Markdown code block 或手写 JSON 修复逻辑。
     */
    public <T> Optional<T> callForObject(
        TripstarAgent agent,
        Class<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return callAndConvert(agent, new BeanOutputConverter<>(type), instruction, userPrompt, threadId, methodTools);
    }

    public <T> Optional<T> callForType(
        TripstarAgent agent,
        ParameterizedTypeReference<T> type,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        return callAndConvert(agent, new BeanOutputConverter<>(type), instruction, userPrompt, threadId, methodTools);
    }

    /**
     * 无工具场景的轻量结构化调用：直连 ChatClient（跳过 ReactAgent 图开销），支持低温度与短超时，
     * 并执行 JSON 提取 + 容错反序列化。
     */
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

    /**
     * 轻量快速模型的直连结构化调用：优先使用 fastModel，失败或不可用时自动回退主模型。
     */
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
        Optional<String> response = fast
            ? aiTextService.generateFast(instruction, userPrompt, temperature, readTimeout)
            : aiTextService.generate(instruction, userPrompt, temperature, readTimeout);
        long elapsedMs = System.currentTimeMillis() - startedAt;
        if (response.isEmpty()) {
            promptTraceService.writeFailure(agent.id(), threadId, instruction, userPrompt, "[]", "", "empty response", elapsedMs);
            return Optional.empty();
        }
        String raw = response.get();
        promptTraceService.writeSuccess(agent.id(), threadId, instruction, userPrompt, "[]", raw, elapsedMs);
        return parseJsonObject(agent.id(), threadId, raw, type, new BeanOutputConverter<>(type), startedAt);
    }

    private <T> Optional<T> parseJsonObject(
        String agentId,
        String threadId,
        String raw,
        Class<T> type,
        BeanOutputConverter<T> converter,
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

    /** 模型偶尔漏写 `}` / `]`：按括号栈补齐后再试一次，避免整轮对话退化成「AI 不可用」。 */
    private <T> Optional<T> tryRepaired(BeanOutputConverter<T> converter, String cleaned) {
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

    /**
     * 补齐缺失的结束括号；字符串内部与转义字符原样保留。
     *
     * <p>只处理结构未闭合这一类错误，不猜测字段内容。
     */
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

    /**
     * 剥离思维链标签、Markdown 代码块围栏与多余前后缀，提取最外层 JSON 负载。
     */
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

    /**
     * 统一的“调用 Agent -> 清洗 JSON -> BeanOutputConverter 转对象”流程。
     */
    private <T> Optional<T> callAndConvert(
        TripstarAgent agent,
        BeanOutputConverter<T> converter,
        String instruction,
        String userPrompt,
        String threadId,
        Object... methodTools
    ) {
        long startedAt = System.currentTimeMillis();
        log.info("[AI-STRUCTURED] 开始结构化 Agent 调用 agent={} threadId={} promptLength={} toolCount={}",
            agent.id(),
            threadId,
            userPrompt == null ? 0 : userPrompt.length(),
            methodTools == null ? 0 : methodTools.length);
        Optional<String> response = aiAgentService.call(agent, instruction, userPrompt, threadId, methodTools);
        if (response.isEmpty()) {
            log.warn("[AI-STRUCTURED] Agent 未返回可解析文本 agent={} threadId={} elapsedMs={}",
                agent.id(), threadId, System.currentTimeMillis() - startedAt);
            return Optional.empty();
        }
        String cleaned = extractJsonPayload(response.get());
        try {
            T converted = converter.convert(cleaned);
            log.info("[AI-STRUCTURED] 结构化输出解析成功 agent={} threadId={} responseLength={} elapsedMs={}",
                agent.id(), threadId, response.get().length(), System.currentTimeMillis() - startedAt);
            return Optional.ofNullable(converted);
        } catch (Exception ex) {
            Optional<T> repaired = tryRepaired(converter, cleaned);
            if (repaired.isPresent()) {
                log.warn("[AI-STRUCTURED] Agent JSON 缺括号已修复 agent={} threadId={} responseLength={} elapsedMs={}",
                    agent.id(), threadId, response.get().length(), System.currentTimeMillis() - startedAt);
                return repaired;
            }
            log.warn("[AI-STRUCTURED] 结构化输出解析失败 agent={} threadId={} responseLength={} elapsedMs={} reason={}",
                agent.id(), threadId, response.get().length(), System.currentTimeMillis() - startedAt, ex.getMessage());
            log.debug("[AI-STRUCTURED] 结构化输出解析失败原文片段 agent={} threadId={} response={}",
                agent.id(), threadId, snippet(cleaned));
            return Optional.empty();
        }
    }

    private String snippet(String text) {
        if (text == null || text.length() <= 1000) {
            return text;
        }
        return text.substring(0, 1000) + "...";
    }
}
