package com.zkry.trip.knowledge;

import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.json.utils.JsonUtils;
import jakarta.annotation.PreDestroy;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

/**
 * 6 城精选非结构化旅游知识库种子初始化器（{@code @Order(25)}）。
 *
 * <p>启动顺序：{@code PoiSchemaMigrator (@Order(10))} → {@code KnowledgeSchemaMigrator (@Order(15))}
 * → {@code TravelKnowledgeSeeder (@Order(25))} → 刷新检索索引并异步回填缺失的 Embedding 向量。
 *
 * <p>职责：
 * <ol>
 *     <li>从 classpath {@code knowledge/travel-knowledge-6cities.json} 读取精选种子；</li>
 *     <li>若数据库连接可用，按 {@code chunk_uid} 幂等检查并补全缺失种子至 {@code t_travel_knowledge_chunk}；</li>
 *     <li>入库后刷新 {@link HybridTravelKnowledgeRetriever} 内存索引，并异步补齐缺失的语义向量；</li>
 *     <li>若无数据源/数据库未启动，优雅记录 warn 日志降级不崩溃，同时保留纯内存种子列表供上层检索器离线加载。</li>
 * </ol>
 */
@Component
@Order(25)
public class TravelKnowledgeSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TravelKnowledgeSeeder.class);

    public static final String SEED_RESOURCE_PATH = "knowledge/travel-knowledge-6cities.json";
    private static final int STARTUP_BACKFILL_LIMIT = 300;

    private final TravelKnowledgeChunkMapper mapper;
    private final ObjectProvider<HybridTravelKnowledgeRetriever> retrieverProvider;
    private final ExecutorService backfillExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tripstar-rag-embedding-backfill");
        t.setDaemon(true);
        return t;
    });

    private volatile List<SeedChunk> cachedSeeds = List.of();

    public TravelKnowledgeSeeder() {
        this(null, null);
    }

    public TravelKnowledgeSeeder(TravelKnowledgeChunkMapper mapper) {
        this(mapper, null);
    }

    @Autowired
    public TravelKnowledgeSeeder(
        @Autowired(required = false) TravelKnowledgeChunkMapper mapper,
        @Autowired(required = false) ObjectProvider<HybridTravelKnowledgeRetriever> retrieverProvider
    ) {
        this.mapper = mapper;
        this.retrieverProvider = retrieverProvider;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedOnStartup();
        syncRetrieverAfterStartup();
    }

    /**
     * 在建表与幂等种子入库完成后显式刷新 RAG 索引，并异步补齐种子缺失的 Embedding 向量。
     */
    void syncRetrieverAfterStartup() {
        HybridTravelKnowledgeRetriever retriever = retrieverProvider == null ? null : retrieverProvider.getIfAvailable();
        if (retriever == null) {
            return;
        }
        try {
            retriever.refreshIndex();
        } catch (Exception ex) {
            log.warn("[TravelKnowledgeSeeder] 启动后刷新 RAG 索引失败 reason={}", ex.getMessage());
            return;
        }
        if (!retriever.isEnabled()) {
            return;
        }
        backfillExecutor.submit(TripstarContextPropagation.wrap(() -> {
            try {
                int updated = retriever.backfillMissingEmbeddings(STARTUP_BACKFILL_LIMIT);
                if (updated > 0) {
                    log.info("[TravelKnowledgeSeeder] 启动异步向量回填完成 updated={}", updated);
                }
            } catch (Exception ex) {
                log.warn("[TravelKnowledgeSeeder] 启动异步向量回填异常 reason={}", ex.getMessage());
            }
        }));
    }

    @PreDestroy
    public void shutdown() {
        backfillExecutor.shutdownNow();
    }

    /**
     * 执行启动期加载与幂等入库（异常全部降级吸收，不阻断 Spring 启动）。
     *
     * @return 本次新写入数据库的条数；若数据库不可用则返回 0
     */
    public int seedOnStartup() {
        List<SeedChunk> seeds;
        try {
            seeds = loadSeedChunksFromClasspath();
            this.cachedSeeds = seeds;
        } catch (Exception ex) {
            log.warn("[TravelKnowledgeSeeder] 读取知识种子文件失败 path={} reason={}",
                SEED_RESOURCE_PATH, ex.getMessage());
            return 0;
        }
        return seedToDatabaseIfAvailable(seeds);
    }

    /**
     * 从 classpath 加载 6 城精选知识种子（100% 纯离线可用）。
     */
    public List<SeedChunk> loadSeedChunksFromClasspath() {
        ClassPathResource resource = new ClassPathResource(SEED_RESOURCE_PATH);
        try (InputStream in = resource.getInputStream()) {
            byte[] bytes = in.readAllBytes();
            List<SeedChunk> parsed = JsonUtils.getObjectMapper()
                .readValue(bytes, new TypeReference<List<SeedChunk>>() {});
            if (parsed == null) {
                return List.of();
            }
            return List.copyOf(parsed);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to load travel knowledge seeds from " + SEED_RESOURCE_PATH, ex);
        }
    }

    /**
     * 获取最近一次加载的种子列表；若尚未加载则即时从 classpath 读取。
     */
    public List<SeedChunk> getSeedChunks() {
        List<SeedChunk> current = this.cachedSeeds;
        if (current == null || current.isEmpty()) {
            current = loadSeedChunksFromClasspath();
            this.cachedSeeds = current;
        }
        return current;
    }

    /**
     * 将种子列表幂等插入 {@code t_travel_knowledge_chunk}（按 {@code chunk_uid} 跳过已存在记录）。
     */
    public int seedToDatabaseIfAvailable(List<SeedChunk> seeds) {
        if (mapper == null || seeds == null || seeds.isEmpty()) {
            return 0;
        }
        try {
            Set<String> existingUids = new LinkedHashSet<>(mapper.selectAllChunkUids());
            List<TravelKnowledgeChunkEntity> missing = new ArrayList<>();
            for (SeedChunk seed : seeds) {
                if (seed == null || seed.chunkUid() == null || seed.chunkUid().isBlank()) {
                    continue;
                }
                if (existingUids.contains(seed.chunkUid().trim())) {
                    continue;
                }
                missing.add(seed.toEntity());
                existingUids.add(seed.chunkUid().trim());
            }
            if (missing.isEmpty()) {
                log.info("[TravelKnowledgeSeeder] 知识库种子已全部就绪 total={} inserted=0", seeds.size());
                return 0;
            }
            int inserted = 0;
            for (TravelKnowledgeChunkEntity entity : missing) {
                try {
                    inserted += mapper.insert(entity);
                } catch (Exception singleEx) {
                    // 并发或重复键场景幂等跳过
                    log.debug("[TravelKnowledgeSeeder] 跳过单条插入 uid={} reason={}",
                        entity.getChunkUid(), singleEx.getMessage());
                }
            }
            log.info("[TravelKnowledgeSeeder] 知识库种子幂等入库完成 total={} inserted={}", seeds.size(), inserted);
            return inserted;
        } catch (Exception ex) {
            log.warn("[TravelKnowledgeSeeder] 数据库不可用或表未就绪，已降级仅内存模式 reason={}", ex.getMessage());
            return 0;
        }
    }

    /**
     * 标准化城市名称（去空白与末尾“市”）。
     */
    public static String normalizeCityName(String city) {
        if (city == null) {
            return "";
        }
        String trimmed = city.trim();
        if (trimmed.endsWith("市") && trimmed.length() > 1) {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * 计算城市+正文的 SHA-256 摘要（64 位小写 hex），供种子与用户攻略沉淀统一幂等判重。
     */
    public static String computeContentHash(String city, String content) {
        String normalizedCity = normalizeCityName(city);
        String normalizedContent = content == null ? "" : content.trim().replaceAll("\\s+", " ");
        String payload = normalizedCity + "|" + normalizedContent;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * 种子 JSON 结构（蛇形字段直接与 {@code travel-knowledge-6cities.json} 对齐）。
     */
    public record SeedChunk(
        String chunk_uid,
        String city,
        String topic,
        List<String> related_pois,
        String season,
        String content,
        Double trust_score,
        String source_type
    ) {
        public String chunkUid() {
            return chunk_uid == null ? "" : chunk_uid.trim();
        }

        public String normalizedCity() {
            return normalizeCityName(city);
        }

        public String safeTopic() {
            return topic == null ? "" : topic.trim();
        }

        public List<String> relatedPois() {
            return related_pois == null ? List.of() : related_pois;
        }

        public String safeSeason() {
            return (season == null || season.isBlank()) ? "all" : season.trim();
        }

        public String safeContent() {
            return content == null ? "" : content.trim();
        }

        public double trustScoreValue() {
            if (trust_score == null) {
                return 0.85d;
            }
            return Math.max(0.0d, Math.min(1.0d, trust_score));
        }

        public String sourceType() {
            return (source_type == null || source_type.isBlank()) ? "curated_seed" : source_type.trim();
        }

        public TravelKnowledgeChunkEntity toEntity() {
            TravelKnowledgeChunkEntity entity = new TravelKnowledgeChunkEntity();
            entity.setChunkUid(chunkUid());
            entity.setCity(normalizedCity());
            entity.setTopic(safeTopic());
            entity.setRelatedPoisJson(JsonUtils.toJsonString(relatedPois()));
            entity.setSeason(safeSeason());
            entity.setContent(safeContent());
            entity.setTrustScore(BigDecimal.valueOf(trustScoreValue()).setScale(2, RoundingMode.HALF_UP));
            entity.setSourceType(sourceType());
            entity.setEmbeddingModel("");
            entity.setEmbeddingJson(null);
            entity.setContentHash(computeContentHash(normalizedCity(), safeContent()));
            entity.setStatus(1);
            return entity;
        }
    }
}
