package com.zkry.config;

import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.SaTokenDaoDefaultImpl;
import cn.dev33.satoken.dao.auto.SaTokenDaoBySessionFollowObject;
import cn.dev33.satoken.util.SaFoxUtil;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Sa-Token Redis 分布式会话存储（无额外依赖，复用现有 {@link StringRedisTemplate}）。
 *
 * <p>使多实例部署时登录 Token 与 SaSession 跨节点共享，避免规划/领票请求打到另一实例返回 401；
 * 当 Redis 不可用（如本地单测/离线启动）时平滑降级至 {@link SaTokenDaoDefaultImpl} 内存实现。
 */
@Component
public class RedisSaTokenDao implements SaTokenDaoBySessionFollowObject {

    private static final Logger log = LoggerFactory.getLogger(RedisSaTokenDao.class);
    private static final String KEY_PREFIX = "tripstar:satoken:";

    private final StringRedisTemplate redis;
    private final SaTokenDaoDefaultImpl fallback = new SaTokenDaoDefaultImpl();

    public RedisSaTokenDao(ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (this.redis != null) {
            log.info("[Sa-Token] 已启用 Redis 分布式会话 DAO (prefix={})", KEY_PREFIX);
        } else {
            log.warn("[Sa-Token] 未检测到 StringRedisTemplate，降级为本地内存会话 DAO");
        }
    }

    @Override
    public String get(String key) {
        if (redis == null) {
            return fallback.get(key);
        }
        try {
            return redis.opsForValue().get(wrap(key));
        } catch (Exception ex) {
            log.debug("[Sa-Token] Redis get 失败，降级本地 key={} reason={}", key, ex.getMessage());
            return fallback.get(key);
        }
    }

    @Override
    public void set(String key, String value, long timeout) {
        if (timeout == 0 || timeout <= SaTokenDao.NOT_VALUE_EXPIRE) {
            return;
        }
        if (redis == null) {
            fallback.set(key, value, timeout);
            return;
        }
        try {
            if (timeout == SaTokenDao.NEVER_EXPIRE) {
                redis.opsForValue().set(wrap(key), value);
            } else {
                redis.opsForValue().set(wrap(key), value, Duration.ofSeconds(timeout));
            }
        } catch (Exception ex) {
            log.warn("[Sa-Token] Redis set 失败，降级本地 key={} reason={}", key, ex.getMessage());
            fallback.set(key, value, timeout);
        }
    }

    @Override
    public void update(String key, String value) {
        long expire = getTimeout(key);
        if (expire == SaTokenDao.NOT_VALUE_EXPIRE) {
            return;
        }
        set(key, value, expire);
    }

    @Override
    public void delete(String key) {
        if (redis == null) {
            fallback.delete(key);
            return;
        }
        try {
            redis.delete(wrap(key));
        } catch (Exception ex) {
            fallback.delete(key);
        }
    }

    @Override
    public long getTimeout(String key) {
        if (redis == null) {
            return fallback.getTimeout(key);
        }
        try {
            Long ttl = redis.getExpire(wrap(key), TimeUnit.SECONDS);
            return ttl == null ? SaTokenDao.NOT_VALUE_EXPIRE : ttl;
        } catch (Exception ex) {
            return fallback.getTimeout(key);
        }
    }

    @Override
    public void updateTimeout(String key, long timeout) {
        if (timeout == SaTokenDao.NEVER_EXPIRE) {
            long expire = getTimeout(key);
            if (expire != SaTokenDao.NEVER_EXPIRE && expire != SaTokenDao.NOT_VALUE_EXPIRE) {
                set(key, get(key), timeout);
            }
            return;
        }
        if (redis == null) {
            fallback.updateTimeout(key, timeout);
            return;
        }
        try {
            redis.expire(wrap(key), Duration.ofSeconds(timeout));
        } catch (Exception ex) {
            fallback.updateTimeout(key, timeout);
        }
    }

    @Override
    public Object getObject(String key) {
        String encoded = get(key);
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
                return ois.readObject();
            }
        } catch (Exception ex) {
            log.warn("[Sa-Token] 会话对象反序列化失败 key={} reason={}", key, ex.getMessage());
            return null;
        }
    }

    @Override
    public <T> T getObject(String key, Class<T> classType) {
        Object obj = getObject(key);
        return classType.isInstance(obj) ? classType.cast(obj) : null;
    }

    @Override
    public void setObject(String key, Object object, long timeout) {
        if (object == null || timeout == 0 || timeout <= SaTokenDao.NOT_VALUE_EXPIRE) {
            return;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
                oos.writeObject(object);
            }
            set(key, Base64.getEncoder().encodeToString(baos.toByteArray()), timeout);
        } catch (Exception ex) {
            log.warn("[Sa-Token] 会话对象序列化失败，降级本地 key={} reason={}", key, ex.getMessage());
            fallback.setObject(key, object, timeout);
        }
    }

    @Override
    public void updateObject(String key, Object object) {
        long expire = getObjectTimeout(key);
        if (expire == SaTokenDao.NOT_VALUE_EXPIRE) {
            return;
        }
        setObject(key, object, expire);
    }

    @Override
    public void deleteObject(String key) {
        delete(key);
    }

    @Override
    public long getObjectTimeout(String key) {
        return getTimeout(key);
    }

    @Override
    public void updateObjectTimeout(String key, long timeout) {
        updateTimeout(key, timeout);
    }

    @Override
    public List<String> searchData(String prefix, String keyword, int start, int size, boolean sortType) {
        if (redis == null) {
            return fallback.searchData(prefix, keyword, start, size, sortType);
        }
        List<String> keys = new ArrayList<>();
        String pattern = wrap((prefix == null ? "" : prefix) + "*" + (keyword == null ? "" : keyword) + "*");
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(100).build())) {
            while (cursor.hasNext()) {
                String fullKey = cursor.next();
                if (fullKey != null && fullKey.startsWith(KEY_PREFIX)) {
                    keys.add(fullKey.substring(KEY_PREFIX.length()));
                }
            }
        } catch (Exception ex) {
            return fallback.searchData(prefix, keyword, start, size, sortType);
        }
        return SaFoxUtil.searchList(keys, start, size, sortType);
    }

    private static String wrap(String key) {
        return KEY_PREFIX + key;
    }
}
