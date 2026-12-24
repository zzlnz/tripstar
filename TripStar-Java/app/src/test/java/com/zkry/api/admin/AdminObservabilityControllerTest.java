package com.zkry.api.admin;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.dev33.satoken.filter.SaTokenContextFilterForJakartaServlet;
import cn.dev33.satoken.spring.SaBeanInject;
import cn.dev33.satoken.spring.SaBeanRegister;
import cn.dev33.satoken.spring.SaTokenContextRegister;
import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zkry.common.core.observability.RunMetricsAccumulator;
import com.zkry.common.core.observability.RunMetricsRegistry;
import com.zkry.common.core.observability.RunTraceScope;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.satoken.config.SaTokenConfig;
import com.zkry.common.satoken.exception.SaTokenExceptionHandler;
import com.zkry.common.web.exception.GlobalExceptionHandler;
import com.zkry.config.ObservabilityConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * {@link AdminObservabilityController} 鉴权与聚合看板契约测试（无外部 MySQL / Redis / OTLP 依赖）。
 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = AdminObservabilityControllerTest.TestConfig.class)
class AdminObservabilityControllerTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private TripstarMetrics tripstarMetrics;

    @Autowired
    private RunMetricsRegistry runMetricsRegistry;

    @Autowired
    private TestRoleRegistry testRoleRegistry;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
            .addFilters(new SaTokenContextFilterForJakartaServlet())
            .build();
        testRoleRegistry.rolesByUser.clear();
        testRoleRegistry.rolesByUser.put("1001", List.of("USER"));
        testRoleRegistry.rolesByUser.put("9001", List.of("ADMIN", "USER"));
        runMetricsRegistry.clear();
    }

    @AfterEach
    void tearDown() {
        RunTraceScope.clear();
        runMetricsRegistry.clear();
    }

    @Test
    void rejectsAnonymousAccessWith401() throws Exception {
        mockMvc.perform(get("/api/admin/observability/overview"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void rejectsNonAdminUserWith403() throws Exception {
        String userToken = StpUtil.createLoginSession(1001L);

        try {
            mockMvc.perform(get("/api/admin/observability/overview")
                    .header("Authorization", userToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        } finally {
            StpUtil.logout(1001L);
        }
    }

    @Test
    void returnsAggregatedOverviewForAdminUser() throws Exception {
        RunMetricsAccumulator acc = RunMetricsAccumulator.start("job-obs-1", "trace-obs-001");
        try (RunTraceScope.Scope ignored = RunTraceScope.open(acc)) {
            tripstarMetrics.recordPlanningStage("RESEARCHING", "hybrid", "ok", 120L);
            tripstarMetrics.recordAiCall("planner", "qwen4-max", "primary", "success", 340L);
            tripstarMetrics.recordAiTokensAndCost("planner", "qwen4-max", 1000L, 500L);
            tripstarMetrics.recordToolCall("amap_poi", "ok", 85L);
            tripstarMetrics.recordL2CacheRequest("route_time", "hit");
            tripstarMetrics.recordReviewScore("hybrid", "pass", "ai", 91);
            tripstarMetrics.recordReviewVerdict("pass", "ai");
            tripstarMetrics.recordPlanningCompleted("hybrid", "ok", 560L);
            runMetricsRegistry.record(acc.toSnapshot());
        }

        String adminToken = StpUtil.createLoginSession(9001L);
        try {
            mockMvc.perform(get("/api/admin/observability/overview")
                    .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.generatedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.runtime.otelExportEnabled").value(false))
                .andExpect(jsonPath("$.data.runtime.redisAvailable").value(false))
                .andExpect(jsonPath("$.data.runtime.aiAvailable").value(false))
                .andExpect(jsonPath("$.data.runtime.ragEnabled").value(true))
                .andExpect(jsonPath("$.data.planning.totalRuns").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.planning.successRuns").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.planning.stageAvgMs.RESEARCHING").isNumber())
                .andExpect(jsonPath("$.data.ai.totalCalls").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.ai.totalPromptTokens").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1000)))
                .andExpect(jsonPath("$.data.ai.byModel[0].model").value("qwen4-max"))
                .andExpect(jsonPath("$.data.cache.caffeine", hasSize(1)))
                .andExpect(jsonPath("$.data.cache.caffeine[0].name").value("route_time_l1"))
                .andExpect(jsonPath("$.data.cache.redisL2[0].name").value("route_time"))
                .andExpect(jsonPath("$.data.tools[0].tool").value("amap_poi"))
                .andExpect(jsonPath("$.data.recentRuns", hasSize(1)))
                .andExpect(jsonPath("$.data.recentRuns[0].runId").value("job-obs-1"))
                .andExpect(jsonPath("$.data.recentRuns[0].traceId").value("trace-obs-001"));
        } finally {
            StpUtil.logout(9001L);
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({
        SaBeanRegister.class,
        SaBeanInject.class,
        SaTokenContextRegister.class,
        SaTokenConfig.class,
        GlobalExceptionHandler.class,
        SaTokenExceptionHandler.class,
        ObservabilityConfig.class
    })
    static class TestConfig {

        @Bean
        @Primary
        cn.dev33.satoken.config.SaTokenConfig testSaTokenCoreConfig() {
            return new cn.dev33.satoken.config.SaTokenConfig()
                .setTokenName("Authorization")
                .setIsLog(false);
        }

        @Bean
        RunMetricsRegistry runMetricsRegistry() {
            return new RunMetricsRegistry();
        }

        @Bean
        SimpleMeterRegistry simpleMeterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        TripstarMetrics tripstarMetrics(SimpleMeterRegistry registry, RunMetricsRegistry runMetricsRegistry) {
            TripstarMetrics metrics = new TripstarMetrics(registry, runMetricsRegistry);
            Cache<String, String> cache = Caffeine.newBuilder().maximumSize(16).recordStats().build();
            cache.put("k", "v");
            cache.getIfPresent("k");
            metrics.registerCaffeineCache("route_time_l1", cache);
            return metrics;
        }

        @Bean
        AdminObservabilityController adminObservabilityController(TripstarMetrics metrics) {
            return new AdminObservabilityController(metrics, null, null, false, true);
        }

        @Bean
        TestRoleRegistry testRoleRegistry() {
            return new TestRoleRegistry();
        }

        @Bean
        StpInterface stpInterface(TestRoleRegistry registry) {
            return new StpInterface() {
                @Override
                public List<String> getPermissionList(Object loginId, String loginType) {
                    return List.of();
                }

                @Override
                public List<String> getRoleList(Object loginId, String loginType) {
                    return registry.rolesByUser.getOrDefault(String.valueOf(loginId), List.of());
                }
            };
        }
    }

    static class TestRoleRegistry {
        final Map<String, List<String>> rolesByUser = new ConcurrentHashMap<>();
    }
}
