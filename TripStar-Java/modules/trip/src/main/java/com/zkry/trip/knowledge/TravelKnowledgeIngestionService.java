package com.zkry.trip.knowledge;

import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.common.json.utils.JsonUtils;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 游记导入非结构化玩法知识异步沉淀服务。
 *
 * <p>配合 {@code TextGuideImportService}：在提取结构化地点之外，同步从净化后的游记正文中提炼
 * 错峰/动线/预约/雨天/亲子长辈/美食避坑等高价值非结构化经验片段，过滤掉疑似价格与纯流水账后，
 * 按 {@code city + "|" + content} SHA-256 幂等去重入库并刷新混合检索索引。
 */
@Service
public class TravelKnowledgeIngestionService {

    private static final Logger log = LoggerFactory.getLogger(TravelKnowledgeIngestionService.class);
    private static final int MAX_CHUNKS_PER_GUIDE = 3;
    private static final int MIN_CHUNK_LEN = 32;
    private static final int MAX_CHUNK_LEN = 180;

    /** 严禁将游记中未核验的价格数字沉淀进 RAG 知识库，防止后续引发价格幻觉。 */
    private static final List<Pattern> PRICE_PATTERNS = List.of(
        Pattern.compile("[¥￥]\\s*\\d+"),
        Pattern.compile("\\d+(?:\\.\\d+)?\\s*[元块]"),
        Pattern.compile("人均\\s*\\d+"),
        Pattern.compile("门票\\s*\\d+"),
        Pattern.compile("票价\\s*\\d+"),
        Pattern.compile("房价\\s*\\d+")
    );

    private static final List<String> TIP_SIGNAL_KEYWORDS = List.of(
        "建议", "避坑", "踩雷", "闭馆", "预约", "放票", "错峰", "排队", "早去", "几点",
        "灯光秀", "亮灯", "夜景", "下雨", "雨天", "室内", "老人", "爸妈", "带娃", "亲子",
        "推车", "少走路", "顺路", "不走回头路", "入口", "出口", "索道", "缆车", "本地人"
    );

    private final TravelKnowledgeChunkMapper mapper;
    private final HybridTravelKnowledgeRetriever retriever;
    private final KnowledgeEmbeddingClient embeddingClient;
    private final ExecutorService asyncExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public TravelKnowledgeIngestionService() {
        this(null, null, null);
    }

    @Autowired
    public TravelKnowledgeIngestionService(
        @Autowired(required = false) TravelKnowledgeChunkMapper mapper,
        @Autowired(required = false) HybridTravelKnowledgeRetriever retriever,
        @Autowired(required = false) KnowledgeEmbeddingClient embeddingClient
    ) {
        this.mapper = mapper;
        this.retriever = retriever;
        this.embeddingClient = embeddingClient;
    }

    @PreDestroy
    public void shutdown() {
        asyncExecutor.shutdownNow();
    }

    /**
     * 异步触发游记非结构化玩法知识沉淀（绝不阻塞或影响 {@code TextGuideImportService} 主响应）。
     */
    public void ingestGuideAsync(String city, String rawText, List<String> verifiedPoiNames) {
        if (city == null || city.isBlank() || rawText == null || rawText.isBlank()) {
            return;
        }
        List<String> safePois = verifiedPoiNames == null ? List.of() : List.copyOf(verifiedPoiNames);
        asyncExecutor.submit(() -> {
            try {
                int saved = ingestGuideSync(city, rawText, safePois);
                if (saved > 0) {
                    log.info("[RAG][Ingest] 游记导入异步沉淀玩法知识 city={} saved={}", city, saved);
                }
            } catch (Exception ex) {
                log.debug("[RAG][Ingest] 游记异步沉淀跳过 city={} reason={}", city, ex.getMessage());
            }
        });
    }

    /**
     * 同步提炼并沉淀游记中的高密度玩法/避坑片段（供异步线程与单元测试直接验证）。
     *
     * @return 实际新沉淀条数
     */
    public int ingestGuideSync(String city, String rawText, List<String> verifiedPoiNames) {
        String normalizedCity = TravelKnowledgeSeeder.normalizeCityName(city);
        if (normalizedCity.isBlank() || rawText == null || rawText.isBlank()) {
            return 0;
        }
        String sanitized = PromptSecurityGuard.sanitizeIndirectContent(
            "rag_guide_ingest", rawText, PromptSecurityGuard.DEFAULT_MAX_GUIDE_LENGTH);
        List<TravelKnowledgeChunkEntity> candidates = extractPlaybookChunks(normalizedCity, sanitized, verifiedPoiNames);
        if (candidates.isEmpty()) {
            return 0;
        }

        int saved = 0;
        for (TravelKnowledgeChunkEntity entity : candidates) {
            if (embeddingClient != null && embeddingClient.isAvailable()) {
                embeddingClient.embedQuery(normalizedCity + " " + entity.getContent()).ifPresent(vec -> {
                    entity.setEmbeddingModel(embeddingClient.modelName());
                    entity.setEmbeddingJson(KnowledgeEmbeddingClient.toEmbeddingJson(vec));
                });
            }
            if (mapper != null) {
                try {
                    TravelKnowledgeChunkEntity existing =
                        mapper.selectByCityAndContentHash(normalizedCity, entity.getContentHash());
                    if (existing != null) {
                        continue;
                    }
                    saved += mapper.insert(entity);
                } catch (Exception ex) {
                    log.debug("[RAG][Ingest] 写库失败，降级内存沉淀 reason={}", ex.getMessage());
                    if (retriever != null) {
                        retriever.addRuntimeChunk(entity);
                        saved++;
                    }
                }
            } else if (retriever != null) {
                retriever.addRuntimeChunk(entity);
                saved++;
            } else {
                saved++;
            }
        }
        if (saved > 0 && mapper != null && retriever != null) {
            retriever.refreshIndex();
        }
        return saved;
    }

    /**
     * 从净化后的游记文本中提炼高密度、零价格幻觉、带结构化主题标签的玩法片段。
     */
    public List<TravelKnowledgeChunkEntity> extractPlaybookChunks(
        String city,
        String sanitizedText,
        List<String> verifiedPoiNames
    ) {
        String normalizedCity = TravelKnowledgeSeeder.normalizeCityName(city);
        if (normalizedCity.isBlank() || sanitizedText == null || sanitizedText.isBlank()) {
            return List.of();
        }
        List<String> pois = verifiedPoiNames == null ? List.of() : verifiedPoiNames;
        String[] blocks = sanitizedText.split("[\\r\\n]+|(?<=[。！？；])");
        List<TravelKnowledgeChunkEntity> result = new ArrayList<>();
        Set<String> seenHashes = new LinkedHashSet<>();

        StringBuilder buffer = new StringBuilder();
        for (String rawBlock : blocks) {
            String piece = rawBlock == null ? "" : rawBlock.trim()
                .replaceAll("^[•\\-*\\d.、\\s]+", "")
                .replaceAll("\\s+", " ");
            if (piece.length() < 12) {
                continue;
            }
            if (containsFabricatedPrice(piece)) {
                continue;
            }
            // 将连续短句合并至合理语义块长度，遇到完整有价值片段立即收口
            if (buffer.isEmpty()) {
                buffer.append(piece);
            } else if (buffer.length() + piece.length() + 1 <= MAX_CHUNK_LEN && buffer.length() < 85) {
                buffer.append(' ').append(piece);
            } else {
                maybeCollect(normalizedCity, buffer.toString(), pois, seenHashes, result);
                buffer.setLength(0);
                buffer.append(piece);
                if (result.size() >= MAX_CHUNKS_PER_GUIDE) {
                    break;
                }
            }
            if (buffer.length() >= 75) {
                maybeCollect(normalizedCity, buffer.toString(), pois, seenHashes, result);
                buffer.setLength(0);
                if (result.size() >= MAX_CHUNKS_PER_GUIDE) {
                    break;
                }
            }
        }
        if (result.size() < MAX_CHUNKS_PER_GUIDE && !buffer.isEmpty()) {
            maybeCollect(normalizedCity, buffer.toString(), pois, seenHashes, result);
        }
        return result;
    }

    private void maybeCollect(
        String city,
        String rawChunk,
        List<String> verifiedPois,
        Set<String> seenHashes,
        List<TravelKnowledgeChunkEntity> out
    ) {
        String text = rawChunk == null ? "" : rawChunk.trim();
        if (text.length() > MAX_CHUNK_LEN) {
            text = text.substring(0, MAX_CHUNK_LEN - 1) + "。";
        }
        if (text.length() < MIN_CHUNK_LEN || containsFabricatedPrice(text)) {
            return;
        }
        if (!hasPlaybookSignal(text)) {
            return;
        }
        String hash = TravelKnowledgeSeeder.computeContentHash(city, text);
        if (!seenHashes.add(hash)) {
            return;
        }

        List<String> matchedPois = new ArrayList<>();
        for (String poi : verifiedPois) {
            if (poi != null && poi.length() >= 2 && text.contains(poi.trim())) {
                matchedPois.add(poi.trim());
            }
        }
        if (matchedPois.isEmpty() && !verifiedPois.isEmpty()) {
            matchedPois.add(verifiedPois.getFirst());
        }

        TravelKnowledgeChunkEntity entity = new TravelKnowledgeChunkEntity();
        entity.setChunkUid("tkc-imp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        entity.setCity(city);
        entity.setTopic(classifyTopic(text));
        entity.setRelatedPoisJson(JsonUtils.toJsonString(matchedPois));
        entity.setSeason(classifySeason(text));
        entity.setContent(text);
        entity.setTrustScore(new BigDecimal("0.72"));
        entity.setSourceType("user_guide_import");
        entity.setContentHash(hash);
        entity.setStatus(1);
        out.add(entity);
    }

    private static boolean containsFabricatedPrice(String text) {
        for (Pattern p : PRICE_PATTERNS) {
            if (p.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPlaybookSignal(String text) {
        int hits = 0;
        for (String kw : TIP_SIGNAL_KEYWORDS) {
            if (text.contains(kw)) {
                hits++;
            }
        }
        return hits >= 1;
    }

    private static String classifyTopic(String text) {
        if (containsAny(text, "灯光秀", "亮灯", "夜景", "夜游")) {
            return "night_show";
        }
        if (containsAny(text, "闭馆", "周一", "预约", "放票", "实名")) {
            return "booking_rule";
        }
        if (containsAny(text, "下雨", "雨天", "暴雨", "室内", "避雨")) {
            return "weather_rain";
        }
        if (containsAny(text, "老人", "爸妈", "长辈", "带娃", "亲子", "推车", "少走路")) {
            return "crowd_elder_kid";
        }
        if (containsAny(text, "避坑", "踩雷", "小吃", "餐厅", "美食", "早茶", "火锅", "本地人")) {
            return "food_pitfall";
        }
        if (containsAny(text, "错峰", "排队", "早去", "早场", "几点", "人少")) {
            return "timing_crowd";
        }
        return "route_flow";
    }

    private static String classifySeason(String text) {
        if (containsAny(text, "下雨", "雨天", "暴雨", "梅雨")) {
            return "rainy";
        }
        if (containsAny(text, "春季", "赏花", "樱花", "桃花")) {
            return "spring";
        }
        if (containsAny(text, "夏季", "防晒", "酷暑", "避暑")) {
            return "summer";
        }
        if (containsAny(text, "秋季", "红叶", "银杏", "桂花")) {
            return "autumn";
        }
        if (containsAny(text, "冬季", "下雪", "雪景", "防风")) {
            return "winter";
        }
        return "all";
    }

    private static boolean containsAny(String text, String... words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }
}
