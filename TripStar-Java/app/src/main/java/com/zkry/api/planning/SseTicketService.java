package com.zkry.api.planning;

import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.redis.util.RedisUtils;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * SSE 一次性短期订阅凭证（Ticket）服务。
 *
 * <p>浏览器原生 {@code EventSource} 无法携带自定义认证请求头，若直接放行 SSE 接口仅靠 {@code jobId}
 * 不可猜无法防范泄露或越权访问。本服务在已登录接口签发 256-bit 随机短期一次性 ticket：
 * <ol>
 *   <li>优先写入 Redis（TTL 30s），消费时通过 Lua 脚本原子读删，天然支持多实例跨节点校验与防重放；</li>
 *   <li>强绑定 {@code (userId, jobId)}，杜绝拿任务 A 的 ticket 去订阅任务 B；</li>
 *   <li>Redis 不可用或单测无 Redis 时，自动降级至有界内存存储（同样保证短期过期与单次消费）。</li>
 * </ol>
 */
@Service
public class SseTicketService {

    private static final Logger log = LoggerFactory.getLogger(SseTicketService.class);
    private static final String REDIS_KEY_PREFIX = "tripstar:sse:ticket:";
    private static final int TICKET_BYTES = 32;
    private static final int MAX_FALLBACK_ENTRIES = 1024;
    static final Duration DEFAULT_TTL = Duration.ofSeconds(30);

    private final SecureRandom secureRandom = new SecureRandom();
    private final RedisUtils redisUtils;
    private final Duration ticketTtl;
    private final Clock clock;
    private final Map<String, LocalTicket> fallbackStore = new ConcurrentHashMap<>();

    @Autowired
    public SseTicketService(ObjectProvider<RedisUtils> redisUtilsProvider) {
        this(redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable(), DEFAULT_TTL, Clock.systemUTC());
    }

    SseTicketService(RedisUtils redisUtils, Duration ticketTtl, Clock clock) {
        this.redisUtils = redisUtils;
        this.ticketTtl = ticketTtl == null ? DEFAULT_TTL : ticketTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 为已鉴权用户签发绑定指定 {@code jobId} 的一次性短期 SSE ticket。
     */
    public IssuedTicket issue(Long userId, String jobId) {
        if (userId == null) {
            throw new BizException(CommonErrorCode.UNAUTHORIZED, "请先登录后再订阅规划进度");
        }
        if (jobId == null || jobId.isBlank()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "缺少规划任务 ID");
        }
        String ticket = generateTicket();
        String payload = encodePayload(userId, jobId.trim());

        boolean storedInRedis = false;
        if (redisUtils != null) {
            try {
                redisUtils.setString(REDIS_KEY_PREFIX + ticket, payload, ticketTtl);
                storedInRedis = true;
            } catch (Exception ex) {
                log.warn("[PlanV2][SSE-Auth] Redis 写入 ticket 失败，降级本地内存 reason={}", ex.getMessage());
            }
        }
        if (!storedInRedis) {
            cleanupExpiredFallback();
            if (fallbackStore.size() >= MAX_FALLBACK_ENTRIES) {
                fallbackStore.clear();
            }
            fallbackStore.put(ticket, new LocalTicket(userId, jobId.trim(), clock.millis() + ticketTtl.toMillis()));
        }
        return new IssuedTicket(ticket, ticketTtl.toSeconds());
    }

    /**
     * 原子消费并校验 SSE ticket，返回签发该 ticket 的 {@code userId}。
     *
     * <p>缺失、过期、重复使用或与目标 {@code jobId} 不匹配时，一律抛出 401 {@code UNAUTHORIZED}。
     */
    public Long consume(String ticket, String expectedJobId) {
        if (ticket == null || ticket.isBlank() || expectedJobId == null || expectedJobId.isBlank()) {
            throw new BizException(CommonErrorCode.UNAUTHORIZED, "缺少有效的 SSE 订阅凭证");
        }
        String trimmedTicket = ticket.trim();
        String trimmedJobId = expectedJobId.trim();

        ParsedTicket parsed = consumeFromRedis(trimmedTicket);
        if (parsed == null) {
            parsed = consumeFromFallback(trimmedTicket);
        }
        if (parsed == null || !trimmedJobId.equals(parsed.jobId())) {
            throw new BizException(CommonErrorCode.UNAUTHORIZED, "SSE 订阅凭证无效、已过期或与当前任务不匹配");
        }
        return parsed.userId();
    }

    private ParsedTicket consumeFromRedis(String ticket) {
        if (redisUtils == null) {
            return null;
        }
        try {
            String raw = redisUtils.getAndDeleteString(REDIS_KEY_PREFIX + ticket);
            return decodePayload(raw);
        } catch (Exception ex) {
            log.warn("[PlanV2][SSE-Auth] Redis 消费 ticket 异常，尝试本地降级存储 reason={}", ex.getMessage());
            return null;
        }
    }

    private ParsedTicket consumeFromFallback(String ticket) {
        LocalTicket entry = fallbackStore.remove(ticket);
        if (entry == null) {
            return null;
        }
        if (clock.millis() > entry.expiresAtMillis()) {
            return null;
        }
        return new ParsedTicket(entry.userId(), entry.jobId());
    }

    private void cleanupExpiredFallback() {
        long now = clock.millis();
        fallbackStore.entrySet().removeIf(entry -> now > entry.getValue().expiresAtMillis());
    }

    private String generateTicket() {
        byte[] bytes = new byte[TICKET_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String encodePayload(Long userId, String jobId) {
        return userId + ":" + jobId;
    }

    private static ParsedTicket decodePayload(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int sep = raw.indexOf(':');
        if (sep <= 0 || sep >= raw.length() - 1) {
            return null;
        }
        try {
            long userId = Long.parseLong(raw.substring(0, sep));
            String jobId = raw.substring(sep + 1);
            return new ParsedTicket(userId, jobId);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public record IssuedTicket(String ticket, long expires_in_seconds) {
    }

    private record LocalTicket(Long userId, String jobId, long expiresAtMillis) {
    }

    private record ParsedTicket(Long userId, String jobId) {
    }
}
