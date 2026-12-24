package com.zkry.planning.orchestration;

import com.zkry.common.json.utils.JsonUtils;
import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningStage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis Stream 的规划阶段事件外置存储。
 *
 * <p>每个规划任务独占一个有界 Stream：{@code tripstar:planning:events:{jobId}}（近似裁剪至 128 条、TTL 2 小时）。
 * 写入事件包含两类记录：
 * <ul>
 *   <li>{@code type=stage}：携带 {@code seq} 与 {@link PlanningEvent} JSON 载荷；</li>
 *   <li>{@code type=done}：携带终态 {@code stage} 与 {@code status}，供跨实例 SSE 订阅端感知并优雅关闭连接。</li>
 * </ul>
 */
@Component
public class RedisPlanningEventStore implements PlanningEventStore {

    private static final Logger log = LoggerFactory.getLogger(RedisPlanningEventStore.class);

    static final String STREAM_KEY_PREFIX = "tripstar:planning:events:";
    static final long MAX_STREAM_LENGTH = 128L;
    static final Duration STREAM_TTL = Duration.ofHours(2);

    private static final String TYPE_STAGE = "stage";
    private static final String TYPE_DONE = "done";

    private final StringRedisTemplate redis;

    @Autowired
    public RedisPlanningEventStore(ObjectProvider<StringRedisTemplate> redisProvider) {
        this(redisProvider == null ? null : redisProvider.getIfAvailable());
    }

    RedisPlanningEventStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean isEnabled() {
        return redis != null;
    }

    @Override
    public void append(PlanningEvent event) {
        if (redis == null || event == null || event.jobId() == null || event.jobId().isBlank()) {
            return;
        }
        try {
            String key = streamKey(event.jobId());
            Map<String, String> body = new LinkedHashMap<>();
            body.put("type", TYPE_STAGE);
            body.put("seq", String.valueOf(event.seq()));
            body.put("payload", JsonUtils.toJsonString(event));
            redis.opsForStream().add(StreamRecords.string(body).withStreamKey(key));
            redis.opsForStream().trim(key, MAX_STREAM_LENGTH, true);
            redis.expire(key, STREAM_TTL);
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisEventStore] 写入阶段事件到 Stream 失败 jobId={} seq={} reason={}",
                event.jobId(), event.seq(), ex.getMessage());
        }
    }

    @Override
    public void appendFinish(String jobId, String finalStage, String finalStatus) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return;
        }
        try {
            String key = streamKey(jobId);
            Map<String, String> body = new LinkedHashMap<>();
            body.put("type", TYPE_DONE);
            body.put("stage", finalStage == null || finalStage.isBlank() ? PlanningStage.COMPLETED.name() : finalStage);
            body.put("status", finalStatus == null || finalStatus.isBlank() ? "completed" : finalStatus);
            redis.opsForStream().add(StreamRecords.string(body).withStreamKey(key));
            redis.opsForStream().trim(key, MAX_STREAM_LENGTH, true);
            redis.expire(key, STREAM_TTL);
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisEventStore] 写入终态标记到 Stream 失败 jobId={} reason={}",
                jobId, ex.getMessage());
        }
    }

    @Override
    public Optional<List<PlanningEvent>> readSince(String jobId, long lastEventSeq) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        try {
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().range(streamKey(jobId), Range.unbounded());
            if (records == null || records.isEmpty()) {
                return Optional.of(List.of());
            }
            List<PlanningEvent> events = new ArrayList<>();
            for (MapRecord<String, Object, Object> record : records) {
                Map<Object, Object> value = record.getValue();
                if (value == null || !TYPE_STAGE.equals(str(value.get("type")))) {
                    continue;
                }
                String payload = str(value.get("payload"));
                if (payload.isBlank()) {
                    continue;
                }
                PlanningEvent event = parseEventSafe(payload);
                if (event != null && event.seq() > lastEventSeq) {
                    events.add(event);
                }
            }
            events.sort(Comparator.comparingLong(PlanningEvent::seq));
            return Optional.of(List.copyOf(events));
        } catch (Exception ex) {
            log.warn("[PlanV2][RedisEventStore] 读取 Stream 历史事件失败，降级本地 L1 jobId={} reason={}",
                jobId, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<PlanningEvent> lastEvent(String jobId) {
        return readSince(jobId, 0L)
            .filter(list -> !list.isEmpty())
            .map(list -> list.get(list.size() - 1));
    }

    @Override
    public Optional<TerminalMarker> readTerminalMarker(String jobId) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        try {
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().range(streamKey(jobId), Range.unbounded());
            if (records == null || records.isEmpty()) {
                return Optional.empty();
            }
            TerminalMarker found = null;
            for (MapRecord<String, Object, Object> record : records) {
                Map<Object, Object> value = record.getValue();
                if (value != null && TYPE_DONE.equals(str(value.get("type")))) {
                    String stage = str(value.get("stage"));
                    String status = str(value.get("status"));
                    found = new TerminalMarker(
                        stage.isBlank() ? PlanningStage.COMPLETED.name() : stage,
                        status.isBlank() ? "completed" : status
                    );
                }
            }
            return Optional.ofNullable(found);
        } catch (Exception ex) {
            log.debug("[PlanV2][RedisEventStore] 读取 Stream 终态标记失败 jobId={} reason={}", jobId, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public StreamBatch readIncremental(String jobId, String lastRecordId, long lastEventSeq) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return new StreamBatch(List.of(), null, lastRecordId);
        }
        try {
            Range<String> range = (lastRecordId == null || lastRecordId.isBlank())
                ? Range.unbounded()
                : Range.rightOpen(lastRecordId, "+");
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().range(streamKey(jobId), range);
            if (records == null || records.isEmpty()) {
                return new StreamBatch(List.of(), null, lastRecordId);
            }
            List<PlanningEvent> events = new ArrayList<>();
            TerminalMarker terminal = null;
            String nextCursor = lastRecordId;
            for (MapRecord<String, Object, Object> record : records) {
                String recId = record.getId() != null ? record.getId().getValue() : null;
                if (recId != null && !recId.isBlank()) {
                    // Range.rightOpen in Spring Data Redis uses exclusive lower bound if supported,
                    // guard against inclusive fallback implementations such as mocks or older drivers.
                    if (recId.equals(lastRecordId)) {
                        continue;
                    }
                    nextCursor = recId;
                }
                Map<Object, Object> value = record.getValue();
                if (value == null) {
                    continue;
                }
                String type = str(value.get("type"));
                if (TYPE_STAGE.equals(type)) {
                    String payload = str(value.get("payload"));
                    if (!payload.isBlank()) {
                        PlanningEvent event = parseEventSafe(payload);
                        if (event != null && event.seq() > lastEventSeq) {
                            events.add(event);
                        }
                    }
                } else if (TYPE_DONE.equals(type)) {
                    String stage = str(value.get("stage"));
                    String status = str(value.get("status"));
                    terminal = new TerminalMarker(
                        stage.isBlank() ? PlanningStage.COMPLETED.name() : stage,
                        status.isBlank() ? "completed" : status
                    );
                }
            }
            events.sort(Comparator.comparingLong(PlanningEvent::seq));
            return new StreamBatch(List.copyOf(events), terminal, nextCursor);
        } catch (Exception ex) {
            log.debug("[PlanV2][RedisEventStore] 增量读取 Stream 失败 jobId={} cursor={} reason={}",
                jobId, lastRecordId, ex.getMessage());
            return new StreamBatch(List.of(), null, lastRecordId);
        }
    }

    private static String streamKey(String jobId) {
        return STREAM_KEY_PREFIX + jobId;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static PlanningEvent parseEventSafe(String json) {
        try {
            return JsonUtils.parseObject(json, PlanningEvent.class);
        } catch (Exception ex) {
            return null;
        }
    }
}
