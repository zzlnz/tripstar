package com.zkry.api.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.redis.util.RedisUtils;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 验证 SSE 一次性短期 Ticket 的签发、单次消费、防重放、任务绑定与过期失效逻辑。
 */
class SseTicketServiceTest {

    @Test
    void redisModeShouldStoreWithTtlAndConsumeAtomically() {
        RedisUtils redisUtils = mock(RedisUtils.class);
        SseTicketService service = new SseTicketService(redisUtils, Duration.ofSeconds(30), Clock.systemUTC());

        SseTicketService.IssuedTicket issued = service.issue(42L, "job-redis");
        assertThat(issued.ticket()).hasSizeGreaterThanOrEqualTo(32);
        assertThat(issued.expires_in_seconds()).isEqualTo(30L);

        String expectedKey = "tripstar:sse:ticket:" + issued.ticket();
        verify(redisUtils).setString(eq(expectedKey), eq("42:job-redis"), eq(Duration.ofSeconds(30)));

        when(redisUtils.getAndDeleteString(expectedKey)).thenReturn("42:job-redis", (String) null);
        assertThat(service.consume(issued.ticket(), "job-redis")).isEqualTo(42L);
        assertThatThrownBy(() -> service.consume(issued.ticket(), "job-redis"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);
    }

    @Test
    void fallbackModeShouldEnforceOneTimeUseJobBindingAndExpiration() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-18T10:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        SseTicketService service = new SseTicketService(null, Duration.ofSeconds(30), mutableClock);

        // 1. 正常一次性消费 + 二次重放拒绝
        SseTicketService.IssuedTicket t1 = service.issue(100L, "job-a");
        assertThat(service.consume(t1.ticket(), "job-a")).isEqualTo(100L);
        assertThatThrownBy(() -> service.consume(t1.ticket(), "job-a"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);

        // 2. 跨 jobId 使用拒绝
        SseTicketService.IssuedTicket t2 = service.issue(100L, "job-a");
        assertThatThrownBy(() -> service.consume(t2.ticket(), "job-b"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);

        // 3. 过期拒绝
        SseTicketService.IssuedTicket t3 = service.issue(100L, "job-exp");
        now.set(now.get().plusSeconds(31));
        assertThatThrownBy(() -> service.consume(t3.ticket(), "job-exp"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);
    }

    @Test
    void missingTicketShouldAlwaysRejectWithUnauthorized() {
        SseTicketService service = new SseTicketService(null, Duration.ofSeconds(30), Clock.systemUTC());
        assertThatThrownBy(() -> service.consume(null, "job-1"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> service.consume("  ", "job-1"))
            .isInstanceOf(BizException.class)
            .extracting(ex -> ((BizException) ex).getErrorCode())
            .isEqualTo(CommonErrorCode.UNAUTHORIZED);
        verify(mock(RedisUtils.class), org.mockito.Mockito.never()).setString(startsWith("tripstar:"), eq(""), eq(Duration.ZERO));
    }
}
