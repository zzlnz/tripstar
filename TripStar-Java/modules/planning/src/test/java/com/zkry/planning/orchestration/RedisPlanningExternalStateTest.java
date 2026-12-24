package com.zkry.planning.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.dto.MapPoi;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.PlanningEvent;
import com.zkry.planning.domain.PlanningJob;
import com.zkry.planning.domain.PlanningStage;
import com.zkry.planning.domain.QualityReview;
import com.zkry.planning.domain.RequirementDelta;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.RequirementsMerger;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.DeterministicRouteRepairer;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningStrategy;
import com.zkry.planning.planning.PlanningStrategySelector;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.planning.RouteQualityScorer;
import com.zkry.planning.planning.RouteSkeletonBuilder;
import com.zkry.planning.review.PlanQualityReviewService;
import com.zkry.planning.review.PlanRepairService;
import com.zkry.planning.review.ReviewGate;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.TripResearchService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * 验证任务状态外置（Redis Hash 快照 + Redis Stream 事件流）、跨实例读取、断点续传与服务重启恢复。
 */
class RedisPlanningExternalStateTest {

    private final RequirementsMerger merger = new RequirementsMerger();

    private TripRequirements sampleRequirements() {
        return merger.merge(
            merger.empty(),
            new RequirementDelta(
                List.of(new CityStay("北京", 2)),
                "2027-01-01", 3500, null, null, null, null, null,
                List.of(), List.of(), List.of(), null
            )
        );
    }

    @Test
    void redisHashStoreShouldPersistAndRestoreFullSnapshotAcrossInstances() {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningJobStore nodeA = new RedisPlanningJobStore(backend.template(), "node-a");
        RedisPlanningJobStore nodeB = new RedisPlanningJobStore(backend.template(), "node-b");

        PlanningJob job = new PlanningJob("job-hash-1", "sess-1", 1001L, sampleRequirements());
        job.advance(PlanningStage.PLANNING, 45, "AI 正在编排路线");
        job.record(PlanningStage.RESEARCHING, "done", "高德召回完成", 320L);
        nodeA.save(job);

        // 活跃任务尚未终态，应在 active-jobs 索引中
        assertThat(backend.sets.get(RedisPlanningJobStore.ACTIVE_JOBS_KEY)).contains("job-hash-1");

        // 另一实例 node-b 从 Redis Hash 加载
        PlanningJob midLoaded = nodeB.load("job-hash-1").orElseThrow();
        assertThat(midLoaded.id()).isEqualTo("job-hash-1");
        assertThat(midLoaded.ownerUserId()).isEqualTo(1001L);
        assertThat(midLoaded.stage()).isEqualTo(PlanningStage.PLANNING);
        assertThat(midLoaded.progress()).isEqualTo(45);
        assertThat(midLoaded.trace()).hasSize(1);

        // node-a 完成任务并写回终态快照
        TripPlan plan = new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-02",
            List.of(), List.of(), "建议", null, "transit");
        QualityReview review = new QualityReview(91, Map.of("feasibility", 92), List.of(), "pass", "很合理", List.of("注意保暖"), "ai");
        job.complete(plan, "job-hash-1", review, "hybrid-ai", List.of("注意保暖"));
        nodeA.save(job);

        // 终态后自动移出 active-jobs，且 node-b 可完整读取最终行程与审核报告
        assertThat(backend.sets.getOrDefault(RedisPlanningJobStore.ACTIVE_JOBS_KEY, Set.of())).doesNotContain("job-hash-1");
        PlanningJob doneLoaded = nodeB.load("job-hash-1").orElseThrow();
        assertThat(doneLoaded.isTerminal()).isTrue();
        assertThat(doneLoaded.status()).isEqualTo("completed");
        assertThat(doneLoaded.plan()).isNotNull();
        assertThat(doneLoaded.plan().city()).isEqualTo("北京");
        assertThat(doneLoaded.review()).isNotNull();
        assertThat(doneLoaded.review().score()).isEqualTo(91);
        assertThat(doneLoaded.riskNotes()).containsExactly("注意保暖");
    }

    @Test
    void orphanedDetectionShouldSkipHealthyNodesAndClaimRecoveryAtomically() {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningJobStore deadNode = new RedisPlanningJobStore(backend.template(), "node-dead");
        RedisPlanningJobStore liveNode = new RedisPlanningJobStore(backend.template(), "node-live");
        RedisPlanningJobStore starterNodeA = new RedisPlanningJobStore(backend.template(), "node-start-a");
        RedisPlanningJobStore starterNodeB = new RedisPlanningJobStore(backend.template(), "node-start-b");

        liveNode.heartbeatNode();
        PlanningJob orphanJob = new PlanningJob("job-orphan", "", 1L, sampleRequirements());
        PlanningJob liveJob = new PlanningJob("job-live", "", 2L, sampleRequirements());
        deadNode.save(orphanJob);
        liveNode.save(liveJob);

        List<PlanningJob> orphaned = starterNodeA.findOrphanedActiveJobs();
        assertThat(orphaned).extracting(PlanningJob::id).containsExactly("job-orphan");

        // 多实例同时重启时只有一个节点能抢占到恢复锁
        assertThat(starterNodeA.tryClaimRecovery("job-orphan")).isTrue();
        assertThat(starterNodeB.tryClaimRecovery("job-orphan")).isFalse();
    }

    @Test
    void redisStreamShouldSupportCrossInstanceReplaySeqContinuationAndTerminalMarker() {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningEventStore storeA = new RedisPlanningEventStore(backend.template());
        RedisPlanningEventStore storeB = new RedisPlanningEventStore(backend.template());

        PlanningEventPublisher publisherA = new PlanningEventPublisher(storeA);
        PlanningEventPublisher publisherB = new PlanningEventPublisher(storeB);

        PlanningJob job = new PlanningJob("job-stream-1", "", 10L, sampleRequirements());
        publisherA.publish(job, PlanningStage.QUEUED, "running", "入队", 5, Map.of());
        publisherA.publish(job, PlanningStage.RESEARCHING, "running", "召回中", 20, Map.of());
        publisherA.publish(job, PlanningStage.PLANNING, "running", "编排中", 55, Map.of());

        // 实例 B 本地 L1 为空，从 Redis Stream 按 Last-Event-ID=1 精准续传 seq=2,3
        List<PlanningEvent> resumed = publisherB.eventsSince("job-stream-1", 1L);
        assertThat(resumed).extracting(PlanningEvent::seq).containsExactly(2L, 3L);

        // 若实例 B 接管恢复续跑，新发事件 seq 必须从 4 延续而非从 1 重置
        publisherB.publish(job, PlanningStage.REVIEWING, "running", "恢复后续审", 72, Map.of("recovered", true));
        List<PlanningEvent> after3 = publisherA.eventsSince("job-stream-1", 3L);
        assertThat(after3).extracting(PlanningEvent::seq).containsExactly(4L);

        // 终态写入 done 标记，对端立即可感知
        publisherB.finish("job-stream-1");
        assertThat(publisherA.externalTerminalMarker("job-stream-1")).isPresent();

        // 增量游标读取：首次拿到全部事件 + terminalMarker + 新游标，再次用新游标拉取返回空集
        PlanningEventStore.StreamBatch firstBatch = publisherA.pollExternalStream("job-stream-1", null, 0L);
        assertThat(firstBatch.events()).hasSize(4);
        assertThat(firstBatch.terminalMarker()).isNotNull();
        assertThat(firstBatch.lastRecordId()).isNotBlank();
        PlanningEventStore.StreamBatch secondBatch = publisherA.pollExternalStream("job-stream-1", firstBatch.lastRecordId(), 4L);
        assertThat(secondBatch.events()).isEmpty();
    }

    @Test
    void unregisterNodeShouldAllowImmediateOrphanRecoveryOnFastRestart() {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningJobStore oldNode = new RedisPlanningJobStore(backend.template(), "node-old");
        RedisPlanningJobStore newNode = new RedisPlanningJobStore(backend.template(), "node-new");

        oldNode.heartbeatNode();
        PlanningJob active = new PlanningJob("job-fast-restart", "", 7L, sampleRequirements());
        oldNode.save(active);

        // 旧节点心跳未删除前，新节点视为健康节点不接管
        assertThat(newNode.findOrphanedActiveJobs()).isEmpty();

        // 优雅停机主动注销心跳后，新节点无需等待 35s TTL 即可立即识别孤儿任务
        oldNode.unregisterNode();
        assertThat(newNode.findOrphanedActiveJobs()).extracting(PlanningJob::id).containsExactly("job-fast-restart");
    }

    @Test
    void persistShouldNotClobberCrossInstanceCancellation() {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningJobStore nodeA = new RedisPlanningJobStore(backend.template(), "node-a");
        RedisPlanningJobStore nodeB = new RedisPlanningJobStore(backend.template(), "node-b");

        PlanningEventPublisher publisher = new PlanningEventPublisher(new RedisPlanningEventStore(backend.template()));
        PlanningOrchestrator orchA = buildStubOrchestrator(publisher);
        orchA.setJobStore(nodeA);
        try {
            PlanningJob localOnA = new PlanningJob("job-cancel-race", "", 9L, sampleRequirements());
            nodeA.save(localOnA);

            // 节点 B 取消任务并写入 Redis
            PlanningJob loadedOnB = nodeB.load("job-cancel-race").orElseThrow();
            loadedOnB.cancel("用户取消");
            nodeB.save(loadedOnB);

            // 此时节点 A 仍持有一个 cancelled=false 的旧对象，尝试保存时不应覆盖节点 B 的取消
            assertThat(nodeA.isCancelled("job-cancel-race")).isTrue();
            PlanningJob after = orchA.find("job-cancel-race").orElseThrow();
            assertThat(after.isCancelled()).isTrue();
        } finally {
            orchA.shutdown();
        }
    }

    @Test
    void planningJobOwnershipCheckShouldRejectNonNullUserWhenOwnerIsNull() {
        PlanningJob unowned = new PlanningJob("job-unowned", "", null, sampleRequirements());
        assertThat(unowned.isOwnedBy(999L)).isFalse();
        assertThat(unowned.isOwnedBy(null)).isTrue();
    }

    @Test
    void orchestratorShouldRecoverOrphanedJobOnStartupAndSupportCrossInstanceLookup() throws Exception {
        InMemoryRedisBackend backend = new InMemoryRedisBackend();
        RedisPlanningJobStore deadStore = new RedisPlanningJobStore(backend.template(), "node-crashed");
        RedisPlanningJobStore recoveredStore = new RedisPlanningJobStore(backend.template(), "node-recovered");
        RedisPlanningEventStore eventStore = new RedisPlanningEventStore(backend.template());

        // 模拟宕机节点留下 1 个有效期内未完成任务 + 1 个已超恢复窗口的旧任务
        PlanningJob freshOrphan = new PlanningJob("job-rec-ok", "", 88L, sampleRequirements());
        freshOrphan.advance(PlanningStage.RESEARCHING, 12, "上次重启前正在研究");
        deadStore.save(freshOrphan);

        PlanningJob staleOrphan = PlanningJob.restore(
            "job-rec-stale", "", 88L, sampleRequirements(),
            System.currentTimeMillis() - 30 * 60 * 1000L,
            PlanningStage.RESEARCHING, "running", 10, "过期的中断任务",
            null, null, null, "", List.of(), "", false, List.of()
        );
        deadStore.save(staleOrphan);

        PlanningEventPublisher publisher = new PlanningEventPublisher(eventStore);
        PlanningOrchestrator orchestrator = buildStubOrchestrator(publisher);
        orchestrator.setJobStore(recoveredStore);

        try {
            int handled = orchestrator.recoverOrphanedJobs();
            assertThat(handled).isEqualTo(2);

            // 过期孤儿立即收敛为 failed
            PlanningJob staleResult = recoveredStore.load("job-rec-stale").orElseThrow();
            assertThat(staleResult.status()).isEqualTo("failed");
            assertThat(staleResult.error()).contains("重启中断");

            // 有效期内孤儿被重新拉起直至 completed
            long deadline = System.currentTimeMillis() + 6000;
            PlanningJob recovered = freshOrphan;
            while (System.currentTimeMillis() < deadline) {
                recovered = orchestrator.requireOwned("job-rec-ok", 88L);
                if (recovered.isTerminal()) {
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(recovered.status()).isEqualTo("completed");
            assertThat(recovered.plan()).isNotNull();

            // 另一台 L1 全空的实例可以直接通过 find() 回源 Redis Hash 查到该任务
            PlanningOrchestrator emptyInstance = buildStubOrchestrator(new PlanningEventPublisher(eventStore));
            emptyInstance.setJobStore(new RedisPlanningJobStore(backend.template(), "node-reader"));
            try {
                PlanningJob crossRead = emptyInstance.requireOwned("job-rec-ok", 88L);
                assertThat(crossRead.status()).isEqualTo("completed");
                assertThat(crossRead.plan().city()).isEqualTo("北京");
            } finally {
                emptyInstance.shutdown();
            }
        } finally {
            orchestrator.shutdown();
        }
    }

    private PlanningOrchestrator buildStubOrchestrator(PlanningEventPublisher publisher) {
        TripResearchService research = mock(TripResearchService.class);
        PlanningStrategySelector selector = mock(PlanningStrategySelector.class);
        PlanningStrategy strategy = mock(PlanningStrategy.class);
        PlanQualityReviewService reviewService = mock(PlanQualityReviewService.class);
        PlanRepairService repairService = mock(PlanRepairService.class);
        PlanAssembler assembler = mock(PlanAssembler.class);

        MapPoint center = new MapPoint(116.4, 39.9);
        MapPoi p1 = new MapPoi("故宫", "地址", center, "风景名胜", "4.8", "", "");
        MapPoi p2 = new MapPoi("景山公园", "地址", center, "风景名胜", "4.6", "", "");
        MapPoi p3 = new MapPoi("天坛", "地址", center, "风景名胜", "4.7", "", "");
        MapPoi p4 = new MapPoi("北海公园", "地址", center, "风景名胜", "4.5", "", "");
        MapPlanningContext mapContext = new MapPlanningContext(
            List.of(new MapCityContext(
                "北京", center, List.of(p1, p2, p3, p4),
                List.of(new MapPoi("北京饭店", "地址", center, "酒店", "4.6", "", "")),
                List.of(new MapPoi("午餐铺", "地址", center, "餐饮", "4.5", "", ""),
                    new MapPoi("晚餐铺", "地址", center, "餐饮", "4.5", "", "")),
                List.of()
            )),
            true, "amap", "test"
        );
        when(research.research(anyString(), any())).thenReturn(new TripResearchService.ResearchContext(mapContext));
        when(selector.select(any())).thenReturn(strategy);
        when(strategy.id()).thenReturn("hybrid");
        when(strategy.plan(any())).thenReturn(new PlannedRoute(
            List.of(new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "主题")),
            "hybrid-ai"
        ));
        when(reviewService.review(any(), any(), any())).thenReturn(
            new QualityReview(89, Map.of("feasibility", 90), List.of(), "pass", "合理", List.of(), "ai")
        );
        when(assembler.assemble(any(), any(), any(), any())).thenReturn(
            new TripPlan("北京", List.of("北京"), "2027-01-01", "2027-01-02",
                List.of(), List.of(), "建议", null, "transit")
        );

        return new PlanningOrchestrator(
            research,
            new CandidatePoolBuilder(),
            selector,
            new RoutePostProcessor(),
            new PlanConsistencyChecker(),
            new DeterministicRouteRepairer(new RouteSkeletonBuilder(new RouteQualityScorer())),
            reviewService,
            repairService,
            new ReviewGate(),
            assembler,
            publisher
        );
    }

    /**
     * 轻量内存 Redis 模拟器：真实模拟 Hash / Set / String / Stream 操作，验证序列化与多实例协作逻辑。
     */
    @SuppressWarnings("unchecked")
    private static final class InMemoryRedisBackend {
        final Map<String, Map<Object, Object>> hashes = new ConcurrentHashMap<>();
        final Map<String, Set<String>> sets = new ConcurrentHashMap<>();
        final Map<String, String> values = new ConcurrentHashMap<>();
        final Map<String, List<MapRecord<String, Object, Object>>> streams = new ConcurrentHashMap<>();
        final AtomicLong streamSeq = new AtomicLong();

        StringRedisTemplate template() {
            StringRedisTemplate tpl = mock(StringRedisTemplate.class);
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            SetOperations<String, String> setOps = mock(SetOperations.class);
            ValueOperations<String, String> valueOps = mock(ValueOperations.class);
            StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);

            when(tpl.opsForHash()).thenReturn(hashOps);
            when(tpl.opsForSet()).thenReturn(setOps);
            when(tpl.opsForValue()).thenReturn(valueOps);
            when(tpl.opsForStream()).thenReturn(streamOps);
            when(tpl.expire(anyString(), any(Duration.class))).thenReturn(true);
            when(tpl.hasKey(anyString())).thenAnswer(inv -> {
                String k = inv.getArgument(0);
                return values.containsKey(k) || hashes.containsKey(k) || sets.containsKey(k) || streams.containsKey(k);
            });
            when(tpl.delete(anyString())).thenAnswer(inv -> {
                String k = inv.getArgument(0);
                boolean removed = values.remove(k) != null
                    | hashes.remove(k) != null
                    | sets.remove(k) != null
                    | streams.remove(k) != null;
                return removed;
            });

            doAnswer(inv -> {
                String key = inv.getArgument(0);
                Map<Object, Object> m = inv.getArgument(1);
                hashes.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).putAll(m);
                return null;
            }).when(hashOps).putAll(anyString(), anyMap());
            when(hashOps.entries(anyString())).thenAnswer(inv -> {
                Map<Object, Object> m = hashes.get(inv.getArgument(0));
                return m == null ? Collections.emptyMap() : new LinkedHashMap<>(m);
            });
            when(hashOps.get(anyString(), any())).thenAnswer(inv -> {
                Map<Object, Object> m = hashes.get(inv.getArgument(0));
                return m == null ? null : m.get(inv.getArgument(1));
            });

            when(setOps.add(anyString(), any(String[].class))).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                Set<String> s = sets.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
                long added = 0;
                for (String member : extractVarargs(inv.getArguments())) {
                    if (s.add(member)) {
                        added++;
                    }
                }
                return added;
            });
            when(setOps.remove(anyString(), any(Object[].class))).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                Set<String> s = sets.get(key);
                if (s == null) {
                    return 0L;
                }
                long removed = 0;
                for (String member : extractVarargs(inv.getArguments())) {
                    if (s.remove(member)) {
                        removed++;
                    }
                }
                return removed;
            });
            when(setOps.members(anyString())).thenAnswer(inv -> {
                Set<String> s = sets.get(inv.getArgument(0));
                return s == null ? Set.of() : new HashSet<>(s);
            });

            doAnswer(inv -> {
                values.put(inv.getArgument(0), inv.getArgument(1));
                return null;
            }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
            when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv ->
                values.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null
            );

            when(streamOps.add(any(StringRecord.class))).thenAnswer(inv -> {
                StringRecord record = inv.getArgument(0);
                String key = record.getStream();
                RecordId id = RecordId.of(System.currentTimeMillis(), streamSeq.incrementAndGet());
                Map<Object, Object> body = new HashMap<>(record.getValue());
                MapRecord<String, Object, Object> stored = StreamRecords.newRecord()
                    .in(key)
                    .withId(id)
                    .ofMap(body);
                streams.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(stored);
                return id;
            });
            when(streamOps.trim(anyString(), anyLong(), anyBoolean())).thenReturn(0L);
            when(streamOps.range(anyString(), any(Range.class))).thenAnswer(inv -> {
                List<MapRecord<String, Object, Object>> list = streams.get(inv.getArgument(0));
                if (list == null) {
                    return List.of();
                }
                Range<String> range = inv.getArgument(1);
                if (range == null || range.getLowerBound() == null || !range.getLowerBound().isBounded()) {
                    return new ArrayList<>(list);
                }
                String lower = range.getLowerBound().getValue().orElse("");
                boolean pastLower = false;
                List<MapRecord<String, Object, Object>> sliced = new ArrayList<>();
                for (MapRecord<String, Object, Object> r : list) {
                    if (pastLower) {
                        sliced.add(r);
                    } else if (r.getId() != null && r.getId().getValue().equals(lower)) {
                        pastLower = true;
                        if (range.getLowerBound().isInclusive()) {
                            sliced.add(r);
                        }
                    }
                }
                return sliced;
            });

            return tpl;
        }

        private static List<String> extractVarargs(Object[] args) {
            List<String> out = new ArrayList<>();
            for (int i = 1; i < args.length; i++) {
                Object arg = args[i];
                if (arg instanceof Object[] arr) {
                    for (Object item : arr) {
                        if (item != null) {
                            out.add(String.valueOf(item));
                        }
                    }
                } else if (arg != null) {
                    out.add(String.valueOf(arg));
                }
            }
            return out;
        }
    }
}
