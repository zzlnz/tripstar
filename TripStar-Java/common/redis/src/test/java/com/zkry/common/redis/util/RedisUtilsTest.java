package com.zkry.common.redis.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * 验证 RedisUtils 的轻量分布式锁加锁与 Lua 原子比对释放逻辑。
 */
class RedisUtilsTest {

    @Test
    @SuppressWarnings("unchecked")
    void tryLockShouldUseStringRedisTemplateSetIfAbsentWithToken() {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent("lock:order:1", "uuid-token-1", Duration.ofSeconds(15))).thenReturn(true);

        RedisUtils utils = new RedisUtils(redisTemplate, stringRedisTemplate);
        assertTrue(utils.tryLock("lock:order:1", "uuid-token-1", Duration.ofSeconds(15)));
        verify(valueOps).setIfAbsent("lock:order:1", "uuid-token-1", Duration.ofSeconds(15));
    }

    @Test
    @SuppressWarnings("unchecked")
    void releaseLockShouldExecuteCompareAndDeleteLuaScript() {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("lock:order:1")), eq("uuid-token-1")))
            .thenReturn(1L);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("lock:order:1")), eq("stale-token")))
            .thenReturn(0L);

        RedisUtils utils = new RedisUtils(redisTemplate, stringRedisTemplate);

        assertTrue(utils.releaseLock("lock:order:1", "uuid-token-1"), "持有者令牌匹配时应返回 true");
        assertFalse(utils.releaseLock("lock:order:1", "stale-token"), "令牌不匹配（已被他人持有）时不得删除并返回 false");

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(scriptCaptor.capture(), eq(List.of("lock:order:1")), eq("uuid-token-1"));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("redis.call('get', KEYS[1]) == ARGV[1]"), "Lua 脚本必须原子校验 value");
        assertTrue(lua.contains("redis.call('del', KEYS[1])"), "Lua 脚本仅在校验通过后执行删除");
        assertEquals(Long.class, scriptCaptor.getValue().getResultType());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getAndDeleteStringShouldExecuteAtomicLuaGetAndDel() {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("tripstar:sse:ticket:abc"))))
            .thenReturn("100:job-1");

        RedisUtils utils = new RedisUtils(redisTemplate, stringRedisTemplate);
        assertEquals("100:job-1", utils.getAndDeleteString("tripstar:sse:ticket:abc"));

        ArgumentCaptor<RedisScript<String>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(scriptCaptor.capture(), eq(List.of("tripstar:sse:ticket:abc")));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertTrue(lua.contains("redis.call('get', KEYS[1])"));
        assertTrue(lua.contains("redis.call('del', KEYS[1])"));
        assertEquals(String.class, scriptCaptor.getValue().getResultType());
    }
}
