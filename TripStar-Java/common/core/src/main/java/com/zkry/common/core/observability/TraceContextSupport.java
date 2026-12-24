package com.zkry.common.core.observability;

import java.util.UUID;
import org.slf4j.MDC;

/**
 * 全链路 TraceID 读取与 MDC 安全作用域工具。
 *
 * <p>供 {@code common/web}、{@code modules/ai}、{@code modules/planning} 统一读取与设置 {@code traceId}。
 */
public final class TraceContextSupport {

    public static final String TRACE_ID_MDC_KEY = "traceId";
    public static final String SPAN_ID_MDC_KEY = "spanId";
    private static final int MAX_TRACE_ID_LENGTH = 64;

    private TraceContextSupport() {
    }

    /**
     * 读取当前线程 MDC 中的 traceId；不存在或空白时返回 {@code null}。
     */
    public static String currentTraceId() {
        String traceId = MDC.get(TRACE_ID_MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            return null;
        }
        return traceId.trim();
    }

    /**
     * 读取当前线程 MDC 中的 traceId；不存在或空白时返回空字符串 {@code ""}。
     */
    public static String currentTraceIdOrEmpty() {
        String traceId = currentTraceId();
        return traceId == null ? "" : traceId;
    }

    /**
     * 读取当前线程 MDC 中的 traceId；不存在或空白时返回指定兜底值。
     */
    public static String currentTraceIdOrDefault(String fallback) {
        String traceId = currentTraceId();
        return traceId == null ? fallback : traceId;
    }

    /**
     * 读取当前线程 MDC 中的 spanId；不存在或空白时返回 {@code null}。
     */
    public static String currentSpanId() {
        String spanId = MDC.get(SPAN_ID_MDC_KEY);
        if (spanId == null || spanId.isBlank()) {
            return null;
        }
        return spanId.trim();
    }

    /**
     * 生成 32 位小写十六进制 TraceID。
     */
    public static String generateTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 清洗外部传入的 TraceID（去除控制字符并限制最大长度为 64）。
     */
    public static String sanitizeTraceId(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch >= 0x20 && ch != 0x7F) {
                sb.append(ch);
            }
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.length() > MAX_TRACE_ID_LENGTH) {
            return cleaned.substring(0, MAX_TRACE_ID_LENGTH);
        }
        return cleaned;
    }

    /**
     * 临时写入 traceId 至 MDC（如果传入值有效），退出作用域时严格还原外层值。
     */
    public static Scope withTraceId(String traceId) {
        String prev = MDC.get(TRACE_ID_MDC_KEY);
        String sanitized = sanitizeTraceId(traceId);
        if (sanitized != null) {
            MDC.put(TRACE_ID_MDC_KEY, sanitized);
        }
        return () -> {
            if (prev == null) {
                MDC.remove(TRACE_ID_MDC_KEY);
            } else {
                MDC.put(TRACE_ID_MDC_KEY, prev);
            }
        };
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
