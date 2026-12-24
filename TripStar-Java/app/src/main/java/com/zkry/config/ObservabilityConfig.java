package com.zkry.config;

import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.core.observability.TripstarMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 可观测性统一装配配置：
 * <ol>
 *   <li>确保虚拟线程上下文传播所需的 {@code ThreadLocalAccessor} 已注册至 Micrometer {@code ContextRegistry}；</li>
 *   <li>在全部单例 Bean（含各服务自注册的 Caffeine 缓存与 {@link MeterRegistry} 定制器）就绪后，
 *       将 {@link MeterRegistry} 绑定到 {@link TripstarMetrics}。</li>
 * </ol>
 */
@Configuration
public class ObservabilityConfig {

    public ObservabilityConfig() {
        TripstarContextPropagation.ensureAccessorsRegistered();
    }

    @Bean
    public SmartInitializingSingleton tripstarMetricsRegistryBinder(
        ObjectProvider<TripstarMetrics> tripstarMetricsProvider,
        ObjectProvider<MeterRegistry> meterRegistryProvider
    ) {
        return () -> {
            TripstarContextPropagation.ensureAccessorsRegistered();
            TripstarMetrics metrics = tripstarMetricsProvider.getIfAvailable();
            MeterRegistry registry = meterRegistryProvider.getIfAvailable();
            if (metrics != null && registry != null) {
                metrics.bindMeterRegistry(registry);
            }
        };
    }
}
