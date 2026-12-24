package com.zkry.common.satoken.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.router.SaRouter;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Sa-Token Web 层路由与注解鉴权配置。
 *
 * <p>采用 SaRouter 精确拦截业务受保护路径，同时对全部 /api/** 开启注解鉴权（@SaCheckLogin / @SaCheckRole）：
 * - /api/trips/**       ：行程持久化管理（需登录）
 * - /api/orders/**      ：订单预订与支付取消（需登录）
 * - /api/v2/planning/** ：AI 行程规划建任务、查询、取消与 SSE ticket 签发（需登录）；
 *                         其中 /api/v2/planning/jobs/{jobId}/events 因浏览器 EventSource 无法携带自定义请求头，
 *                         交由接口内一次性短期 ticket 严格鉴权与任务归属校验。
 * - /api/admin/**       ：后台管理接口（需 ADMIN 角色）
 * 公开浏览接口（如 GET /api/pois、登录注册、健康检查）保持开放。
 *
 * <p>注意：SSE/异步响应（{@code SseEmitter}）在 {@code complete()} 时会触发 Servlet {@link DispatcherType#ASYNC}
 * 二次分发，而 Sa-Token Filter 仅在 {@code REQUEST} 阶段初始化 {@code SaTokenContext}，
 * 因此 {@code ASYNC} 分发阶段需直接放行，避免触发 {@code SaTokenContextException}。
 */
@Configuration
public class SaTokenConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        SaInterceptor saInterceptor = new SaInterceptor(handle -> {
            SaRouter.match("/api/trips/**", r -> StpUtil.checkLogin());
            SaRouter.match("/api/orders/**", r -> StpUtil.checkLogin());
            SaRouter.match("/api/v2/planning/**")
                .notMatch("/api/v2/planning/jobs/*/events")
                .check(r -> StpUtil.checkLogin());
            SaRouter.match("/api/admin/**", r -> {
                StpUtil.checkLogin();
                StpUtil.checkRole("ADMIN");
            });
        }) {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                throws Exception {
                if (request.getDispatcherType() == DispatcherType.ASYNC) {
                    return true;
                }
                return super.preHandle(request, response, handler);
            }
        };

        registry.addInterceptor(saInterceptor)
            .addPathPatterns("/api/**")
            .excludePathPatterns("/api/v2/planning/jobs/*/events");
    }
}
