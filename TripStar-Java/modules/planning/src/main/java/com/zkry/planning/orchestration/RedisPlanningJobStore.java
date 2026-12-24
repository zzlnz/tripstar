package com.zkry.planning.orchestration;

import com.zkry.common.json.utils.JsonUtils;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.PlanningTraceEntry;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.TripPlan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

/**
 * 基于 Redis Hash 的规划任务状态外置存储。
 *
 * <p>Redis 结构设计：
 * <ul>
 *   <li>{@code tripstar:planning:job:{jobId}}（Hash，TTL 2 小时）：存储任务完整状态快照、需求 JSON、结果 JSON 与宿主实例 ID；</li>
 *   <li>{@code tripstar:planning:active-jobs}（Set）：记录尚未终态的活跃任务 ID，供应用启动时快速扫描恢复；</li>
 *   <li>{@code tripstar:planning:node:{instanceId}}（String，TTL 35 秒）：节点存活心跳，用于区分“其他健康节点在跑”与“原节点已重启/宕机”；</li>
 *   <li>{@code tripstar:planning:recover-lock:{jobId}}（String NX EX 60 秒）：多实例同时重启时的恢复防重锁。</li>
 * </ul>
 */
@Component
public class RedisPlanningJobStore implements PlanningJobStore {

    private static final Logger log = LoggerFactory.getLogger(RedisPlanningJobStore.class);

    static final String JOB_KEY_PREFIX = "tripstar:planning:job:";
    static final String ACTIVE_JOBS_KEY = "tripstar:planning:active-jobs";
    static final String NODE_HEARTBEAT_PREFIX = "tripstar:planning:node:";
    static final String RECOVERY_LOCK_PREFIX = "tripstar:planning:recover-lock:";
    static final Duration JOB_TTL = Duration.ofHours(2);
    static final Duration NODE_HEARTBEAT_TTL = Duration.ofSeconds(35);
    static final Duration RECOVERY_LOCK_TTL = Duration.ofSeconds(60);

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<PlanningTraceEntry>> TRACE_LIST_TYPE = new TypeReference<>() {};

    private final StringRedisTemplate redis;
    private final String instanceId;

    @Autowired
    public RedisPlanningJobStore(ObjectProvider<StringRedisTemplate> redisProvider) {
        this(redisProvider == null ? null : redisProvider.getIfAvailable(),
            "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    }

    RedisPlanningJobStore(StringRedisTemplate redis, String instanceId) {
        this.redis = redis;
        this.instanceId = instanceId == null || instanceId.isBlank()
            ? "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            : instanceId;
    }

    @Override
    public String instanceId() {
        return instanceId;
    }

    @Override
    public void save(PlanningJob job) {
        if (redis == null || job == null || job.id() == null || job.id().isBlank()) {
            return;
        }
        try {
            String key = jobKey(job.id());
            Map<String, String> fields = serializeJob(job);
            redis.opsForHash().putAll(key, fields);
            redis.expire(key, JOB_TTL);
            if (job.isTerminal()) {
                redis.opsForSet().remove(ACTIVE_JOBS_KEY, job.id());
            } else {
                redis.opsForSet().add(ACTIVE_JOBS_KEY, job.id());
            }
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 保存任务快照失败，保留本地 L1 jobId={} reason={}",
                job.id(), ex.getMessage());
        }
    }

    @Override
    public Optional<PlanningJob> load(String jobId) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        try {
            HashOperations<String, Object, Object> hashOps = redis.opsForHash();
            Map<Object, Object> entries = hashOps.entries(jobKey(jobId));
            if (entries == null || entries.isEmpty()) {
                return Optional.empty();
            }
            return Optional.ofNullable(deserializeJob(entries));
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 读取任务快照失败 jobId={} reason={}", jobId, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public boolean isCancelled(String jobId) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return false;
        }
        try {
            Object raw = redis.opsForHash().get(jobKey(jobId), "cancelled");
            return raw != null && Boolean.parseBoolean(String.valueOf(raw));
        } catch (Exception ex) {
            return false;
        }
    }

    @Override
    public void heartbeatNode() {
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().set(
                NODE_HEARTBEAT_PREFIX + instanceId,
                String.valueOf(System.currentTimeMillis()),
                NODE_HEARTBEAT_TTL
            );
        } catch (Exception ex) {
            log.debug("[PlanV2][RedisJobStore] 节点心跳续期失败 instance={} reason={}", instanceId, ex.getMessage());
        }
    }

    @Override
    public void unregisterNode() {
        if (redis == null) {
            return;
        }
        try {
            redis.delete(NODE_HEARTBEAT_PREFIX + instanceId);
        } catch (Exception ex) {
            log.debug("[PlanV2][RedisJobStore] 注销节点心跳失败 instance={} reason={}", instanceId, ex.getMessage());
        }
    }

    @Override
    public List<PlanningJob> findOrphanedActiveJobs() {
        if (redis == null) {
            return List.of();
        }
        List<PlanningJob> orphaned = new ArrayList<>();
        try {
            Set<String> activeIds = redis.opsForSet().members(ACTIVE_JOBS_KEY);
            if (activeIds == null || activeIds.isEmpty()) {
                return List.of();
            }
            for (String jobId : activeIds) {
                Map<Object, Object> entries = redis.opsForHash().entries(jobKey(jobId));
                if (entries == null || entries.isEmpty()) {
                    redis.opsForSet().remove(ACTIVE_JOBS_KEY, jobId);
                    continue;
                }
                PlanningJob job = deserializeJob(entries);
                if (job == null || job.isTerminal()) {
                    redis.opsForSet().remove(ACTIVE_JOBS_KEY, jobId);
                    continue;
                }
                String ownerInstance = str(entries.get("ownerInstance"));
                boolean ownerAlive = !ownerInstance.isBlank()
                    && !ownerInstance.equals(instanceId)
                    && Boolean.TRUE.equals(redis.hasKey(NODE_HEARTBEAT_PREFIX + ownerInstance));
                if (!ownerAlive) {
                    orphaned.add(job);
                }
            }
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 扫描待恢复任务异常 reason={}", ex.getMessage());
        }
        return orphaned;
    }

    @Override
    public boolean tryClaimRecovery(String jobId) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return false;
        }
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(
                RECOVERY_LOCK_PREFIX + jobId, instanceId, RECOVERY_LOCK_TTL
            );
            return Boolean.TRUE.equals(ok);
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 抢占恢复锁失败 jobId={} reason={}", jobId, ex.getMessage());
            return false;
        }
    }

    private Map<String, String> serializeJob(PlanningJob job) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("id", job.id());
        map.put("sessionId", job.sessionId() == null ? "" : job.sessionId());
        map.put("ownerUserId", job.ownerUserId() == null ? "" : String.valueOf(job.ownerUserId()));
        map.put("ownerInstance", instanceId);
        map.put("createdAt", String.valueOf(job.createdAt()));
        map.put("updatedAt", String.valueOf(System.currentTimeMillis()));
        map.put("stage", job.stage() == null ? PlanningStage.QUEUED.name() : job.stage().name());
        map.put("status", job.status() == null ? "running" : job.status());
        map.put("progress", String.valueOf(job.progress()));
        map.put("message", job.message() == null ? "" : job.message());
        map.put("strategyUsed", job.strategyUsed() == null ? "" : job.strategyUsed());
        map.put("planId", job.planId() == null ? "" : job.planId());
        map.put("error", job.error() == null ? "" : job.error());
        map.put("cancelled", String.valueOf(job.isCancelled()));
        map.put("requirementsJson", toJsonSafe(job.requirements()));
        map.put("planJson", toJsonSafe(job.plan()));
        map.put("reviewJson", toJsonSafe(job.review()));
        map.put("riskNotesJson", toJsonSafe(job.riskNotes()));
        map.put("traceJson", toJsonSafe(job.trace()));
        return map;
    }

    private PlanningJob deserializeJob(Map<Object, Object> entries) {
        String id = str(entries.get("id"));
        if (id.isBlank()) {
            return null;
        }
        String sessionId = str(entries.get("sessionId"));
        Long ownerUserId = parseLongNullable(str(entries.get("ownerUserId")));
        long createdAt = parseLongOrDefault(str(entries.get("createdAt")), System.currentTimeMillis());
        PlanningStage stage = parseStage(str(entries.get("stage")));
        String status = str(entries.get("status"));
        int progress = (int) parseLongOrDefault(str(entries.get("progress")), 0L);
        String message = str(entries.get("message"));
        String strategyUsed = str(entries.get("strategyUsed"));
        String planIdRaw = str(entries.get("planId"));
        String planId = planIdRaw.isBlank() ? null : planIdRaw;
        String error = str(entries.get("error"));
        boolean cancelled = Boolean.parseBoolean(str(entries.get("cancelled")));

        TripRequirements requirements = fromJsonSafe(str(entries.get("requirementsJson")), TripRequirements.class);
        TripPlan plan = fromJsonSafe(str(entries.get("planJson")), TripPlan.class);
        QualityReview review = fromJsonSafe(str(entries.get("reviewJson")), QualityReview.class);
        List<String> riskNotes = fromJsonTypeSafe(str(entries.get("riskNotesJson")), STRING_LIST_TYPE);
        List<PlanningTraceEntry> trace = fromJsonTypeSafe(str(entries.get("traceJson")), TRACE_LIST_TYPE);

        return PlanningJob.restore(
            id, sessionId, ownerUserId, requirements, createdAt,
            stage, status, progress, message,
            plan, planId, review, strategyUsed, riskNotes, error, cancelled, trace
        );
    }

    private static String jobKey(String jobId) {
        return JOB_KEY_PREFIX + jobId;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Long parseLongNullable(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static long parseLongOrDefault(String text, long fallback) {
        Long parsed = parseLongNullable(text);
        return parsed == null ? fallback : parsed;
    }

    private static PlanningStage parseStage(String text) {
        if (text == null || text.isBlank()) {
            return PlanningStage.QUEUED;
        }
        try {
            return PlanningStage.valueOf(text.trim());
        } catch (IllegalArgumentException ex) {
            return PlanningStage.QUEUED;
        }
    }

    private static String toJsonSafe(Object value) {
        if (value == null) {
            return "";
        }
        try {
            String json = JsonUtils.toJsonString(value);
            return json == null ? "" : json;
        } catch (Exception ex) {
            return "";
        }
    }

    private static <T> T fromJsonSafe(String json, Class<T> clazz) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonUtils.parseObject(json, clazz);
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 任务快照字段反序列化失败 type={} reason={}",
                clazz.getSimpleName(), ex.getMessage());
            return null;
        }
    }

    private static <T> T fromJsonTypeSafe(String json, TypeReference<T> typeRef) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonUtils.parseObject(json, typeRef);
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisJobStore] 任务快照列表字段反序列化失败 type={} reason={}",
                typeRef.getType(), ex.getMessage());
            return null;
        }
    }
}
