package com.zkry.config;

import java.util.Optional;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.redis.spring.RedisLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * 分布式定时任务互斥锁配置（ShedLock + Redis）。
 *
 * <p>复用项目现有的 {@link RedisConnectionFactory}，确保多实例部署下同一调度周期内
 * 定时任务（如超时关单）仅由单个实例执行，并配合业务层数据库 CAS 状态条件更新形成双保险。
 *
 * <p>注意：不要在用户 {@code @Configuration} 上使用 {@code @ConditionalOnBean(RedisConnectionFactory.class)}，
 * 否则会在 Spring Boot {@code RedisAutoConfiguration} 之前求值导致 Bean 未注册。
 * 改为注入 {@link ObjectProvider} 在 Bean 实例化阶段延迟解析连接工厂。
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT55S", order = Ordered.HIGHEST_PRECEDENCE)
public class ShedLockConfig {

    private static final Logger log = LoggerFactory.getLogger(ShedLockConfig.class);
    private static final String LOCK_ENVIRONMENT = "tripstar";

    @Bean
    @ConditionalOnMissingBean(LockProvider.class)
    public LockProvider lockProvider(ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider) {
        RedisConnectionFactory factory = redisConnectionFactoryProvider.getIfAvailable();
        if (factory != null) {
            log.info("[ShedLock] 初始化分布式锁提供者 RedisLockProvider (environment={})", LOCK_ENVIRONMENT);
            return new RedisLockProvider(factory, LOCK_ENVIRONMENT);
        }
        log.warn("[ShedLock] 未检测到 RedisConnectionFactory，降级为单机无锁模式");
        return lockConfiguration -> Optional.of(() -> { });
    }
}
