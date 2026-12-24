package com.zkry.common.web.filter;

import com.zkry.common.core.observability.TraceContextSupport;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class TraceIdFilter extends OncePerRequestFilter implements Ordered {

    private static final Logger log = LoggerFactory.getLogger(TraceIdFilter.class);

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String TRACEPARENT_HEADER = "traceparent";
    public static final String TRACE_ID_MDC_KEY = TraceContextSupport.TRACE_ID_MDC_KEY;

    private final ObjectProvider<Tracer> tracerProvider;

    public TraceIdFilter() {
        this((ObjectProvider<Tracer>) null);
    }

    @Autowired
    public TraceIdFilter(ObjectProvider<Tracer> tracerProvider) {
        this.tracerProvider = tracerProvider;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {
        String traceId = resolveTraceId(request);
        String prevTraceId = MDC.get(TRACE_ID_MDC_KEY);

        MDC.put(TRACE_ID_MDC_KEY, traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);
        long startTime = System.currentTimeMillis();
        Throwable error = null;
        try {
            filterChain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException ex) {
            error = ex;
            throw ex;
        } finally {
            logRequest(request, response, startTime, error);
            if (prevTraceId == null) {
                MDC.remove(TRACE_ID_MDC_KEY);
            } else {
                MDC.put(TRACE_ID_MDC_KEY, prevTraceId);
            }
        }
    }

    private String resolveTraceId(HttpServletRequest request) {
        String otelTraceId = currentOtelTraceId();
        String traceParent = request.getHeader(TRACEPARENT_HEADER);
        if (StringUtils.hasText(traceParent) && otelTraceId != null) {
            return otelTraceId;
        }
        String upstreamHeader = TraceContextSupport.sanitizeTraceId(request.getHeader(TRACE_ID_HEADER));
        if (upstreamHeader != null) {
            return upstreamHeader;
        }
        if (otelTraceId != null) {
            return otelTraceId;
        }
        return TraceContextSupport.generateTraceId();
    }

    private String currentOtelTraceId() {
        if (tracerProvider == null) {
            return null;
        }
        Tracer tracer = tracerProvider.getIfAvailable();
        if (tracer == null) {
            return null;
        }
        Span currentSpan = tracer.currentSpan();
        if (currentSpan == null) {
            return null;
        }
        TraceContext context = currentSpan.context();
        if (context == null) {
            return null;
        }
        return TraceContextSupport.sanitizeTraceId(context.traceId());
    }

    private void logRequest(
        HttpServletRequest request,
        HttpServletResponse response,
        long startTime,
        Throwable error
    ) {
        long elapsed = System.currentTimeMillis() - startTime;
        int status = response.getStatus();
        if (error != null && status < 400) {
            status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        }

        String query = request.getQueryString();
        String uri = request.getRequestURI() + (StringUtils.hasText(query) ? "?" + query : "");
        String userAgent = request.getHeader("User-Agent");
        String remoteIp = remoteIp(request);

        if (error == null) {
            log.info("HTTP {} {} -> {} {}ms ip={} ua={}",
                request.getMethod(), uri, status, elapsed, remoteIp, safe(userAgent));
        } else {
            log.warn("HTTP {} {} -> {} {}ms ip={} error={}: {}",
                request.getMethod(), uri, status, elapsed, remoteIp,
                error.getClass().getSimpleName(), error.getMessage());
        }
    }

    private String remoteIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(forwardedFor)) {
            return forwardedFor.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        return StringUtils.hasText(realIp) ? realIp : request.getRemoteAddr();
    }

    private String safe(String value) {
        return StringUtils.hasText(value) ? value : "-";
    }
}
