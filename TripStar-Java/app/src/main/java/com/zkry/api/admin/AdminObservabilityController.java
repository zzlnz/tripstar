package com.zkry.api.admin;

import cn.dev33.satoken.annotation.SaCheckRole;
import com.zkry.ai.service.AiTextService;
import com.zkry.common.core.domain.R;
import com.zkry.common.core.observability.ObservabilityOverviewVO;
import com.zkry.common.core.observability.TraceContextSupport;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.redis.util.RedisUtils;
import java.lang.management.ManagementFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员轻量内建可观测性看板接口（无外部 Prometheus/Tempo/Grafana 时独立可用）。
 */
@RestController
public class AdminObservabilityController {

    private final TripstarMetrics tripstarMetrics;
    private final RedisUtils redisUtils;
    private final AiTextService aiTextService;
    private final boolean otelExportEnabled;
    private final boolean ragEnabled;

    @Autowired
    public AdminObservabilityController(
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        ObjectProvider<RedisUtils> redisUtilsProvider,
        ObjectProvider<AiTextService> aiTextServiceProvider,
        @Value("${management.tracing.export.otlp.enabled:false}") boolean otelExportEnabled,
        @Value("${tripstar.rag.enabled:true}") boolean ragEnabled
    ) {
        this(
            tripstarMetricsProvider == null ? null : tripstarMetricsProvider.getIfAvailable(),
            redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(),
            aiTextServiceProvider == null ? null : aiTextServiceProvider.getIfAvailable(),
            otelExportEnabled,
            ragEnabled
        );
    }

    public AdminObservabilityController(
        TripstarMetrics tripstarMetrics,
        RedisUtils redisUtils,
        AiTextService aiTextService,
        boolean otelExportEnabled,
        boolean ragEnabled
    ) {
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.redisUtils = redisUtils;
        this.aiTextService = aiTextService;
        this.otelExportEnabled = otelExportEnabled;
        this.ragEnabled = ragEnabled;
    }

    @SaCheckRole("ADMIN")
    @GetMapping("/api/admin/observability/overview")
    public R<ObservabilityOverviewVO> overview() {
        ObservabilityOverviewVO.RuntimeStatus runtimeStatus = new ObservabilityOverviewVO.RuntimeStatus(
            Math.max(0L, ManagementFactory.getRuntimeMXBean().getUptime() / 1000L),
            otelExportEnabled,
            checkRedisAvailable(),
            checkAiAvailable(),
            ragEnabled
        );
        ObservabilityOverviewVO overview = tripstarMetrics.buildOverview(runtimeStatus);
        return R.ok(overview).traceId(TraceContextSupport.currentTraceId());
    }

    private boolean checkRedisAvailable() {
        if (redisUtils == null) {
            return false;
        }
        try {
            StringRedisTemplate template = redisUtils.getStringRedisTemplate();
            if (template == null) {
                return false;
            }
            RedisConnectionFactory factory = template.getConnectionFactory();
            if (factory == null) {
                return false;
            }
            try (RedisConnection conn = factory.getConnection()) {
                String pong = conn.ping();
                return pong != null && !pong.isBlank();
            }
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean checkAiAvailable() {
        if (aiTextService == null) {
            return false;
        }
        try {
            return aiTextService.isAvailable();
        } catch (Exception ex) {
            return false;
        }
    }
}
