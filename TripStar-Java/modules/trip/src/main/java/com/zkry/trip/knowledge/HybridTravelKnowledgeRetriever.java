package com.zkry.trip.knowledge;

import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.trip.knowledge.TravelKnowledgeSeeder.SeedChunk;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;

/**
 * 轻量高精混合检索引擎（按城市强隔离分片 + BM25 中文词法 + DashScope Embedding 向量 + RRF 融合 + 拒答阈值门控）。
 *
 * <p>核心设计原则：
 * <ol>
 *   <li><strong>零重型中间件</strong>：向量与正文持久化在现有 MySQL {@code t_travel_knowledge_chunk}，
 *       进程内按城市维护归一化向量分片与 BM25 倒排索引，热态检索毫秒级；无数据库时无缝回退 classpath 种子；</li>
 *   <li><strong>跨城 0% 污染</strong>：强制按标准化城市名路由至对应 {@code CityShard}，物理杜绝跨城串味；</li>
 *   <li><strong>宁缺毋滥</strong>：施加最小有效相关信号与最终分数双阈值门控，无答案查询直接返回空列表，绝不向 Prompt 注入垃圾文本；</li>
 *   <li><strong>零 AI 可运行</strong>：无 DashScope API Key 或关闭向量时自动降级为 BM25 + 旅游语义同义词扩展 + 实体匹配。</li>
 * </ol>
 */
@Service
public class HybridTravelKnowledgeRetriever implements TravelKnowledgeRetriever {

    private static final Logger log = LoggerFactory.getLogger(HybridTravelKnowledgeRetriever.class);

    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;
    private static final double RRF_K = 30.0;
    private static final double MIN_BM25_SIGNAL = 3.2;
    private static final double MIN_VECTOR_SIGNAL = 0.58;
    private static final double MIN_ENTITY_SIGNAL = 0.45;

    private static final Pattern ALNUM_TOKEN = Pattern.compile("[a-z0-9]+(?:[:.-][a-z0-9]+)*");
    private static final Pattern CJK_RUN = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");

    /** 通用虚词与城市泛词：不参与词法打分，避免无答案负样本因城市名/连接词产生虚假召回。 */
    private static final Set<String> STOPWORDS = Set.of(
        "建议", "可以", "如果", "需要", "一般", "非常", "比较", "以及", "或者", "并且",
        "适合", "提前", "尽量", "避免", "注意", "一定", "不要", "推荐", "攻略", "游玩",
        "旅游", "景点", "地方", "哪里", "怎么", "什么", "请问", "附近", "周边", "安排",
        "杭州", "成都", "北京", "西安", "苏州", "深圳", "上海", "广州", "南京", "重庆",
        "行程", "出行", "路线", "小时", "分钟", "时间", "游客", "大家", "这里", "那里", "体验",
        "打卡", "拍照", "一下", "一些", "一个", "我们", "你们", "他们", "还是", "但是",
        "因为", "所以", "虽然", "不过", "同时", "另外", "此外", "通常", "基本"
    );

    /** 旅游领域轻量同义词扩展（仅用于 Query 侧语义补强，保证无向量离线模式也能高召回）。 */
    private static final List<Map.Entry<List<String>, List<String>>> QUERY_SYNONYMS = List.of(
        Map.entry(List.of("下雨", "暴雨", "阴雨", "阵雨", "雷雨", "雨天", "淋雨"),
            List.of("雨天", "暴雨", "室内", "避雨", "博物馆", "展馆", "连廊")),
        Map.entry(List.of("爸妈", "老人", "长辈", "父母", "爷爷", "奶奶", "轮椅", "少走路", "腿脚"),
            List.of("老人", "长辈", "少走路", "观光车", "电梯", "缆车", "平路", "歇脚")),
        Map.entry(List.of("带娃", "亲子", "小孩", "儿童", "宝宝", "推车", "婴儿车"),
            List.of("亲子", "带娃", "推车", "儿童", "科普", "互动", "室内")),
        Map.entry(List.of("灯光秀", "夜景", "夜游", "亮灯", "晚上看", "几点亮"),
            List.of("灯光秀", "夜间", "亮灯", "夜景", "傍晚", "城市阳台")),
        Map.entry(List.of("闭馆", "周一", "预约", "抢票", "放票", "实名", "公众号"),
            List.of("闭馆", "周一", "预约", "放票", "实名", "提前")),
        Map.entry(List.of("人少", "错峰", "排队", "早去", "几点去", "拥挤", "避开人流"),
            List.of("错峰", "早场", "排队", "入园", "避开", "人流")),
        Map.entry(List.of("避坑", "踩雷", "本地人", "小吃", "吃什么", "美食", "餐厅", "早茶", "火锅"),
            List.of("避坑", "踩雷", "本地", "老字号", "正餐", "小吃", "商业街")),
        Map.entry(List.of("顺路", "动线", "不走回头路", "怎么串联", "哪个门"),
            List.of("顺路", "动线", "入口", "出口", "串联", "逆时针", "不走回头路"))
    );

    private final TravelKnowledgeChunkMapper mapper;
    private final TravelKnowledgeSeeder seeder;
    private final KnowledgeEmbeddingClient embeddingClient;
    private final TripstarMetrics tripstarMetrics;
    private volatile boolean enabled;

    /** 按标准化城市名强隔离的只读内存分片索引。 */
    private volatile Map<String, CityShard> cityShards = Map.of();
    /** 无数据库模式下的运行时增量知识片段（供游记导入沉淀与单测验证）。 */
    private final List<IndexedDoc> runtimeExtraDocs = java.util.Collections.synchronizedList(new ArrayList<>());

    public HybridTravelKnowledgeRetriever(
        TravelKnowledgeSeeder seeder,
        KnowledgeEmbeddingClient embeddingClient,
        TripstarMetrics tripstarMetrics,
        boolean enabled
    ) {
        this(null, seeder, embeddingClient, tripstarMetrics, enabled);
    }

    @Autowired
    public HybridTravelKnowledgeRetriever(
        @Autowired(required = false) TravelKnowledgeChunkMapper mapper,
        @Autowired(required = false) TravelKnowledgeSeeder seeder,
        @Autowired(required = false) KnowledgeEmbeddingClient embeddingClient,
        @Autowired(required = false) TripstarMetrics tripstarMetrics,
        @Value("${tripstar.rag.enabled:true}") boolean enabled
    ) {
        this.mapper = mapper;
        this.seeder = seeder != null ? seeder : new TravelKnowledgeSeeder();
        this.embeddingClient = embeddingClient;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.enabled = enabled;
    }

    @PostConstruct
    public void init() {
        refreshIndex();
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** 供无数据库降级模式或测试直接追加内存片段并重建索引。 */
    public void addRuntimeChunk(TravelKnowledgeChunkEntity entity) {
        if (entity == null || entity.getContent() == null || entity.getContent().isBlank()) {
            return;
        }
        runtimeExtraDocs.add(toIndexedDoc(entity));
        refreshIndex();
    }

    public int totalIndexedCount() {
        int sum = 0;
        for (CityShard shard : cityShards.values()) {
            sum += shard.docs.size();
        }
        return sum;
    }

    public Set<String> indexedCities() {
        return Set.copyOf(cityShards.keySet());
    }

    @Override
    public synchronized void refreshIndex() {
        List<IndexedDoc> allDocs = new ArrayList<>();
        Set<String> seenUids = new HashSet<>();

        boolean loadedFromDb = false;
        if (mapper != null) {
            try {
                List<TravelKnowledgeChunkEntity> rows = mapper.selectAllActive();
                if (rows != null && !rows.isEmpty()) {
                    for (TravelKnowledgeChunkEntity row : rows) {
                        IndexedDoc doc = toIndexedDoc(row);
                        if (!doc.city.isBlank() && !doc.content.isBlank() && seenUids.add(doc.chunkUid)) {
                            allDocs.add(doc);
                        }
                    }
                    loadedFromDb = true;
                }
            } catch (Exception ex) {
                log.warn("[RAG][Index] 读取 MySQL 知识库失败，回退 classpath 种子 reason={}", ex.getMessage());
            }
        }

        if (!loadedFromDb) {
            for (SeedChunk seed : seeder.getSeedChunks()) {
                IndexedDoc doc = toIndexedDoc(seed.toEntity());
                if (!doc.city.isBlank() && !doc.content.isBlank() && seenUids.add(doc.chunkUid)) {
                    allDocs.add(doc);
                }
            }
        }

        synchronized (runtimeExtraDocs) {
            for (IndexedDoc extra : runtimeExtraDocs) {
                if (!extra.city.isBlank() && !extra.content.isBlank() && seenUids.add(extra.chunkUid)) {
                    allDocs.add(extra);
                }
            }
        }

        Map<String, List<IndexedDoc>> grouped = new LinkedHashMap<>();
        for (IndexedDoc doc : allDocs) {
            grouped.computeIfAbsent(doc.city, k -> new ArrayList<>()).add(doc);
        }

        Map<String, CityShard> rebuilt = new ConcurrentHashMap<>();
        for (Map.Entry<String, List<IndexedDoc>> entry : grouped.entrySet()) {
            rebuilt.put(entry.getKey(), CityShard.build(entry.getKey(), entry.getValue()));
        }
        this.cityShards = rebuilt;
        log.info("[RAG][Index] 混合检索索引就绪 source={} cities={} totalChunks={}",
            loadedFromDb ? "mysql" : "classpath_seed", rebuilt.size(), allDocs.size());
    }

    /**
     * 为数据库中缺失向量的知识片段批量补齐 Embedding 并回写 MySQL，完成后刷新内存索引。
     *
     * @param maxCount 单次最多补齐条数
     * @return 实际补齐条数
     */
    public int backfillMissingEmbeddings(int maxCount) {
        if (mapper == null || embeddingClient == null || !embeddingClient.isAvailable() || maxCount <= 0) {
            return 0;
        }
        List<TravelKnowledgeChunkEntity> missing;
        try {
            missing = mapper.selectMissingEmbedding(maxCount);
        } catch (Exception ex) {
            log.warn("[RAG][Embedding] 查询待补齐向量记录失败 reason={}", ex.getMessage());
            return 0;
        }
        if (missing == null || missing.isEmpty()) {
            return 0;
        }
        List<String> inputs = new ArrayList<>(missing.size());
        for (TravelKnowledgeChunkEntity entity : missing) {
            inputs.add(buildEmbeddingText(entity));
        }
        Map<Integer, float[]> vectors = embeddingClient.embedBatch(inputs);
        int updated = 0;
        for (Map.Entry<Integer, float[]> entry : vectors.entrySet()) {
            int idx = entry.getKey();
            if (idx < 0 || idx >= missing.size()) {
                continue;
            }
            TravelKnowledgeChunkEntity entity = missing.get(idx);
            entity.setEmbeddingModel(embeddingClient.modelName());
            entity.setEmbeddingJson(KnowledgeEmbeddingClient.toEmbeddingJson(entry.getValue()));
            try {
                updated += mapper.updateById(entity);
            } catch (Exception ex) {
                log.debug("[RAG][Embedding] 回写单条向量失败 uid={} reason={}", entity.getChunkUid(), ex.getMessage());
            }
        }
        if (updated > 0) {
            refreshIndex();
            log.info("[RAG][Embedding] 已补齐知识库向量 updated={}/{} model={}",
                updated, missing.size(), embeddingClient.modelName());
        }
        return updated;
    }

    /**
     * 纯内存批量注入向量（用于离线/实测验证混合向量模式而无需写入 MySQL）。
     */
    public int warmupInMemoryEmbeddings(String cityFilter) {
        if (embeddingClient == null || !embeddingClient.isAvailable()) {
            return 0;
        }
        if (cityShards.isEmpty()) {
            refreshIndex();
        }
        String normFilter = cityFilter == null ? "" : TravelKnowledgeSeeder.normalizeCityName(cityFilter);
        List<IndexedDoc> targets = new ArrayList<>();
        for (Map.Entry<String, CityShard> entry : cityShards.entrySet()) {
            if (!normFilter.isBlank() && !normFilter.equals(entry.getKey())) {
                continue;
            }
            for (IndexedDoc doc : entry.getValue().docs) {
                if (doc.embedding == null || doc.embedding.length == 0) {
                    targets.add(doc);
                }
            }
        }
        if (targets.isEmpty()) {
            return 0;
        }
        List<String> texts = targets.stream()
            .map(d -> d.city + " " + String.join(" ", d.relatedPois) + " " + d.content)
            .toList();
        Map<Integer, float[]> vectors = embeddingClient.embedBatch(texts);
        int count = 0;
        for (Map.Entry<Integer, float[]> entry : vectors.entrySet()) {
            int idx = entry.getKey();
            if (idx >= 0 && idx < targets.size()) {
                targets.get(idx).setEmbedding(entry.getValue());
                count++;
            }
        }
        return count;
    }

    @Override
    public List<TravelKnowledgeHit> retrieve(TravelKnowledgeQuery query) {
        if (!enabled || query == null || query.city().isBlank()) {
            return List.of();
        }
        if (cityShards.isEmpty()) {
            refreshIndex();
        }
        long start = System.currentTimeMillis();
        CityShard shard = cityShards.get(query.city());
        if (shard == null || shard.docs.isEmpty()) {
            tripstarMetrics.recordToolCall("rag_retrieve", "miss_city", System.currentTimeMillis() - start);
            return List.of();
        }

        // 1. 构造词法查询词袋（拆分为原始词与低权同义词扩展，避免纯同义词凭空召回）
        List<String> primaryTerms = tokenizePrimaryQuery(query);
        List<String> synonymTerms = tokenizeSynonyms(query);
        Set<String> normalizedQueryPois = normalizePois(query.poiNames());
        String fullQueryText = buildFullQueryText(query);

        if (primaryTerms.isEmpty() && normalizedQueryPois.isEmpty()) {
            tripstarMetrics.recordToolCall("rag_retrieve", "empty_query", System.currentTimeMillis() - start);
            return List.of();
        }

        // 2. 路 1：BM25 词法打分（原始词 1.0 权重 + 同义词 0.35 权重）
        Bm25Result primaryBm25 = shard.scoreBm25WithMatches(primaryTerms);
        double[] synBm25 = shard.scoreBm25(synonymTerms);
        double[] bm25Scores = new double[shard.docs.size()];
        for (int i = 0; i < shard.docs.size(); i++) {
            bm25Scores[i] = primaryBm25.scores[i] + 0.35 * synBm25[i];
        }

        // 3. 路 2：可选 Dense Vector 语义打分（仅在分片内存在预计算向量且客户端可用时触发）
        float[] queryVec = null;
        if (shard.hasAnyEmbedding() && embeddingClient != null && embeddingClient.isAvailable() && !fullQueryText.isBlank()) {
            queryVec = embeddingClient.embedQuery(fullQueryText).orElse(null);
        }
        double[] vecScores = new double[shard.docs.size()];
        boolean hasVectorRank = false;
        if (queryVec != null && queryVec.length > 0) {
            for (int i = 0; i < shard.docs.size(); i++) {
                float[] docVec = shard.docs.get(i).embedding;
                if (docVec != null && docVec.length == queryVec.length) {
                    vecScores[i] = Math.max(0.0, KnowledgeEmbeddingClient.dotProduct(queryVec, docVec));
                    hasVectorRank = true;
                }
            }
        }

        // 4. 构造 BM25 与 Vector 排名表，准备 RRF 融合
        int n = shard.docs.size();
        int[] bm25Ranks = computeRanks(bm25Scores);
        int[] vecRanks = hasVectorRank ? computeRanks(vecScores) : null;

        List<TravelKnowledgeHit> candidates = new ArrayList<>();
        Set<String> inferredTopics = inferTopics(query);

        for (int i = 0; i < n; i++) {
            IndexedDoc doc = shard.docs.get(i);
            double bm25 = bm25Scores[i];
            double rawBm25 = primaryBm25.scores[i];
            int rawMatchedTerms = primaryBm25.matchedTerms[i];
            double vec = vecScores[i];
            double entityBoost = computeEntityBoost(doc, normalizedQueryPois, fullQueryText);

            // 硬信号门控：词法路径要求原始查询词至少有实质命中（防止单字/单 bigram 巧合或同义词凭空误召回）
            boolean lexicalPass = (rawMatchedTerms >= 2 && bm25 >= MIN_BM25_SIGNAL)
                || (rawBm25 >= 5.2);
            boolean passesSignalGate = lexicalPass
                || entityBoost >= MIN_ENTITY_SIGNAL
                || (hasVectorRank && vec >= MIN_VECTOR_SIGNAL);
            if (!passesSignalGate) {
                continue;
            }

            // 逐文档判断是否存在向量：防止分片内仅个别用户攻略有向量时，270 条未向量化种子被 vec=0 压分降权。
            boolean docHasVector = hasVectorRank
                && queryVec != null
                && doc.embedding != null
                && doc.embedding.length == queryVec.length;

            // 归一化词法分（用饱和函数防止短分片内噪声被拉满到 1.0）
            double bm25Norm = bm25 / (bm25 + 6.5);
            double rrfNorm;
            if (docHasVector) {
                double rrf = (bm25 > 0 ? 1.0 / (RRF_K + bm25Ranks[i]) : 0.0)
                    + (vec >= 0.40 ? 1.0 / (RRF_K + vecRanks[i]) : 0.0);
                double maxPossibleRrf = 2.0 / (RRF_K + 1.0);
                rrfNorm = rrf / maxPossibleRrf;
            } else {
                rrfNorm = bm25 > 0 ? (1.0 / (RRF_K + bm25Ranks[i])) / (1.0 / (RRF_K + 1.0)) : 0.0;
            }

            double topicBonus = 0.0;
            if (query.preferredTopics().contains(doc.topic)) {
                topicBonus += 0.12;
            } else if (inferredTopics.contains(doc.topic)) {
                topicBonus += 0.08;
            }

            double seasonBonus = 0.0;
            if (!query.season().isBlank() && query.season().equals(doc.season)) {
                seasonBonus = 0.08;
            }

            double baseScore;
            if (docHasVector) {
                baseScore = 0.34 * bm25Norm + 0.28 * Math.max(0.0, vec) + 0.20 * rrfNorm + 0.35 * entityBoost;
            } else {
                baseScore = 0.50 * bm25Norm + 0.18 * rrfNorm + 0.42 * entityBoost;
            }

            double finalScore = (baseScore + topicBonus + seasonBonus) * (0.85 + 0.15 * doc.trustScore);
            if (finalScore < query.minScoreThreshold()) {
                continue;
            }

            candidates.add(new TravelKnowledgeHit(
                doc.chunkUid,
                doc.city,
                doc.topic,
                doc.relatedPois,
                doc.season,
                doc.content,
                doc.sourceType,
                doc.trustScore,
                round4(finalScore),
                round4(bm25),
                round4(vec),
                round4(entityBoost)
            ));
        }

        candidates.sort(Comparator.comparingDouble(TravelKnowledgeHit::finalScore)
            .thenComparingDouble(TravelKnowledgeHit::entityBoost)
            .reversed()
            .thenComparing(TravelKnowledgeHit::chunkUid));

        List<TravelKnowledgeHit> topHits = candidates.size() <= query.topK()
            ? candidates
            : new ArrayList<>(candidates.subList(0, query.topK()));

        String outcome = topHits.isEmpty() ? "rejected_low_rel" : (hasVectorRank ? "ok_hybrid" : "ok_bm25");
        tripstarMetrics.recordToolCall("rag_retrieve", outcome, System.currentTimeMillis() - start);
        return topHits;
    }

    @Override
    public String formatForPrompt(List<TravelKnowledgeHit> hits, int maxTotalChars) {
        if (hits == null || hits.isEmpty() || maxTotalChars <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (TravelKnowledgeHit hit : hits) {
            if (hit == null || hit.content().isBlank()) {
                continue;
            }
            int remaining = maxTotalChars - sb.length();
            if (remaining < 36) {
                break;
            }
            int perLineBudget = Math.min(remaining - 2, Math.max(72, maxTotalChars / Math.max(1, hits.size()) + 16));
            String line = "- " + hit.toCitedLine(perLineBudget);
            if (sb.length() + line.length() + (sb.isEmpty() ? 0 : 1) > maxTotalChars) {
                if (count == 0) {
                    sb.append(line, 0, Math.min(line.length(), maxTotalChars));
                }
                break;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(line);
            count++;
        }
        return sb.toString();
    }

    private static int[] computeRanks(double[] scores) {
        Integer[] order = new Integer[scores.length];
        for (int i = 0; i < scores.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
        int[] ranks = new int[scores.length];
        for (int rank = 0; rank < order.length; rank++) {
            ranks[order[rank]] = rank + 1;
        }
        return ranks;
    }

    private static double computeEntityBoost(IndexedDoc doc, Set<String> queryPois, String fullQueryText) {
        if (doc.relatedPois.isEmpty()) {
            return 0.0;
        }
        String lowerQuery = fullQueryText == null ? "" : fullQueryText.toLowerCase(Locale.ROOT);
        double best = 0.0;
        int matchCount = 0;
        for (String poi : doc.relatedPois) {
            if (poi == null || poi.length() < 2) {
                continue;
            }
            String cleanPoi = cleanEntityName(poi);
            if (cleanPoi.length() < 2) {
                continue;
            }
            boolean exact = false;
            boolean partial = false;
            for (String qp : queryPois) {
                if (qp.equals(cleanPoi)) {
                    exact = true;
                    break;
                }
                if (qp.length() >= 2 && (qp.contains(cleanPoi) || cleanPoi.contains(qp))) {
                    partial = true;
                }
            }
            if (!exact && !lowerQuery.isBlank() && lowerQuery.contains(cleanPoi.toLowerCase(Locale.ROOT))) {
                exact = true;
            } else if (!exact && !partial && cleanPoi.length() >= 4 && !lowerQuery.isBlank()) {
                // 景点核心简称匹配（如“杭州西湖风景名胜区”与“西湖”、“大熊猫繁育研究基地”与“大熊猫基地”）
                String core = stripGenericSuffix(cleanPoi);
                if (core.length() >= 2 && lowerQuery.contains(core.toLowerCase(Locale.ROOT))) {
                    partial = true;
                }
            }
            if (exact) {
                matchCount++;
                best = Math.max(best, 0.78);
            } else if (partial) {
                matchCount++;
                best = Math.max(best, 0.52);
            }
        }
        if (matchCount >= 2) {
            best = Math.min(1.0, best + 0.18);
        }
        return best;
    }

    private static String stripGenericSuffix(String name) {
        return name.replaceAll("(?:风景名胜区|风景区|博物院|博物馆|旅游区|文化区|历史文化街区|历史街区|景区|公园|旧居|故居|古镇|古街)$", "");
    }

    private static String cleanEntityName(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim()
            .replaceAll("[（(][^）)]*[）)]", "")
            .replaceAll("\\s+", "");
    }

    private static Set<String> normalizePois(List<String> poiNames) {
        Set<String> set = new LinkedHashSet<>();
        if (poiNames == null) {
            return set;
        }
        for (String p : poiNames) {
            String cleaned = cleanEntityName(p);
            if (cleaned.length() >= 2) {
                set.add(cleaned);
                String core = stripGenericSuffix(cleaned);
                if (core.length() >= 2 && !core.equals(cleaned)) {
                    set.add(core);
                }
            }
        }
        return set;
    }

    private static String buildFullQueryText(TravelKnowledgeQuery query) {
        StringBuilder sb = new StringBuilder();
        if (!query.queryText().isBlank()) {
            sb.append(query.queryText());
        }
        if (!query.poiNames().isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(String.join(" ", query.poiNames()));
        }
        return sb.toString().trim();
    }

    private static Set<String> inferTopics(TravelKnowledgeQuery query) {
        Set<String> inferred = new HashSet<>();
        String q = query.queryText();
        if (q == null || q.isBlank()) {
            return inferred;
        }
        if (containsAny(q, "下雨", "暴雨", "雨天", "阴雨", "避雨", "室内")) {
            inferred.add("weather_rain");
        }
        if (containsAny(q, "老人", "爸妈", "长辈", "带娃", "亲子", "小孩", "推车", "少走路")) {
            inferred.add("crowd_elder_kid");
        }
        if (containsAny(q, "灯光秀", "夜景", "夜游", "亮灯", "晚上")) {
            inferred.add("night_show");
        }
        if (containsAny(q, "闭馆", "周一", "预约", "抢票", "放票", "实名")) {
            inferred.add("booking_rule");
        }
        if (containsAny(q, "避坑", "踩雷", "小吃", "吃什么", "餐厅", "美食", "火锅", "早茶")) {
            inferred.add("food_pitfall");
        }
        if (containsAny(q, "错峰", "人少", "排队", "早去", "几点去")) {
            inferred.add("timing_crowd");
        }
        if (containsAny(q, "顺路", "动线", "怎么走", "串联", "哪个门", "不走回头路")) {
            inferred.add("route_flow");
        }
        return inferred;
    }

    private static boolean containsAny(String text, String... words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> tokenizePrimaryQuery(TravelKnowledgeQuery query) {
        List<String> tokens = new ArrayList<>();
        if (!query.queryText().isBlank()) {
            tokens.addAll(tokenizeText(query.queryText()));
        }
        for (String poi : query.poiNames()) {
            String clean = cleanEntityName(poi);
            if (clean.length() >= 2) {
                tokens.add(clean);
                tokens.addAll(tokenizeText(clean));
            }
        }
        return tokens;
    }

    private static List<String> tokenizeSynonyms(TravelKnowledgeQuery query) {
        List<String> tokens = new ArrayList<>();
        String text = query.queryText();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        for (Map.Entry<List<String>, List<String>> rule : QUERY_SYNONYMS) {
            boolean matched = false;
            for (String trigger : rule.getKey()) {
                if (text.contains(trigger)) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                for (String syn : rule.getValue()) {
                    tokens.addAll(tokenizeText(syn));
                }
            }
        }
        return tokens;
    }

    static List<String> tokenizeText(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Matcher alnum = ALNUM_TOKEN.matcher(lower);
        while (alnum.find()) {
            String t = alnum.group();
            if (t.length() >= 2) {
                out.add(t);
            }
        }
        Matcher cjk = CJK_RUN.matcher(text);
        while (cjk.find()) {
            String run = cjk.group();
            int len = run.length();
            if (len == 2) {
                if (!STOPWORDS.contains(run)) {
                    out.add(run);
                }
                continue;
            }
            for (int i = 0; i <= len - 2; i++) {
                String bi = run.substring(i, i + 2);
                if (!STOPWORDS.contains(bi)) {
                    out.add(bi);
                }
            }
            for (int i = 0; i <= len - 3; i++) {
                String tri = run.substring(i, i + 3);
                if (!STOPWORDS.contains(tri)) {
                    out.add(tri);
                }
            }
        }
        return out;
    }

    private static IndexedDoc toIndexedDoc(TravelKnowledgeChunkEntity entity) {
        String uid = entity.getChunkUid() == null ? "" : entity.getChunkUid().trim();
        String city = TravelKnowledgeSeeder.normalizeCityName(entity.getCity());
        String topic = entity.getTopic() == null ? "route_flow" : entity.getTopic().trim();
        String season = entity.getSeason() == null || entity.getSeason().isBlank() ? "all" : entity.getSeason().trim().toLowerCase(Locale.ROOT);
        String content = entity.getContent() == null ? "" : entity.getContent().trim();
        String sourceType = entity.getSourceType() == null || entity.getSourceType().isBlank() ? "curated_seed" : entity.getSourceType().trim();
        double trustScore = entity.getTrustScore() == null ? 0.85 : Math.max(0.1, Math.min(1.0, entity.getTrustScore().doubleValue()));

        List<String> relatedPois = parseRelatedPois(entity.getRelatedPoisJson());
        float[] embedding = KnowledgeEmbeddingClient.parseEmbeddingJson(entity.getEmbeddingJson());

        List<String> docTokens = new ArrayList<>();
        for (String poi : relatedPois) {
            String clean = cleanEntityName(poi);
            if (clean.length() >= 2) {
                docTokens.add(clean);
                docTokens.add(clean); // 关联 POI 适度提权
                docTokens.addAll(tokenizeText(clean));
            }
        }
        docTokens.addAll(tokenizeText(content));

        Map<String, Integer> tf = new HashMap<>();
        for (String token : docTokens) {
            tf.merge(token, 1, Integer::sum);
        }
        return new IndexedDoc(uid, city, topic, relatedPois, season, content, sourceType, trustScore, tf, docTokens.size(), embedding);
    }

    private static List<String> parseRelatedPois(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> list = JsonUtils.getObjectMapper().readValue(json, new TypeReference<List<String>>() {});
            return list == null ? List.of() : list.stream().filter(s -> s != null && !s.isBlank()).toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static String buildEmbeddingText(TravelKnowledgeChunkEntity entity) {
        List<String> pois = parseRelatedPois(entity.getRelatedPoisJson());
        return TravelKnowledgeSeeder.normalizeCityName(entity.getCity())
            + " " + String.join(" ", pois)
            + " " + (entity.getContent() == null ? "" : entity.getContent());
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static final class IndexedDoc {
        final String chunkUid;
        final String city;
        final String topic;
        final List<String> relatedPois;
        final String season;
        final String content;
        final String sourceType;
        final double trustScore;
        final Map<String, Integer> termFreq;
        final int docLen;
        volatile float[] embedding;

        IndexedDoc(
            String chunkUid,
            String city,
            String topic,
            List<String> relatedPois,
            String season,
            String content,
            String sourceType,
            double trustScore,
            Map<String, Integer> termFreq,
            int docLen,
            float[] embedding
        ) {
            this.chunkUid = chunkUid;
            this.city = city;
            this.topic = topic;
            this.relatedPois = relatedPois;
            this.season = season;
            this.content = content;
            this.sourceType = sourceType;
            this.trustScore = trustScore;
            this.termFreq = termFreq;
            this.docLen = Math.max(1, docLen);
            this.embedding = embedding;
        }

        void setEmbedding(float[] embedding) {
            this.embedding = embedding;
        }
    }

    private static final class CityShard {
        final String city;
        final List<IndexedDoc> docs;
        final Map<String, Integer> docFreq;
        final double avgDocLen;

        private CityShard(String city, List<IndexedDoc> docs, Map<String, Integer> docFreq, double avgDocLen) {
            this.city = city;
            this.docs = docs;
            this.docFreq = docFreq;
            this.avgDocLen = Math.max(1.0, avgDocLen);
        }

        static CityShard build(String city, List<IndexedDoc> docs) {
            Map<String, Integer> df = new HashMap<>();
            long totalLen = 0;
            for (IndexedDoc doc : docs) {
                totalLen += doc.docLen;
                for (String term : doc.termFreq.keySet()) {
                    df.merge(term, 1, Integer::sum);
                }
            }
            double avg = docs.isEmpty() ? 1.0 : (double) totalLen / docs.size();
            return new CityShard(city, List.copyOf(docs), df, avg);
        }

        boolean hasAnyEmbedding() {
            for (IndexedDoc doc : docs) {
                if (doc.embedding != null && doc.embedding.length > 0) {
                    return true;
                }
            }
            return false;
        }

        Bm25Result scoreBm25WithMatches(List<String> queryTerms) {
            double[] scores = new double[docs.size()];
            int[] matches = new int[docs.size()];
            if (queryTerms == null || queryTerms.isEmpty() || docs.isEmpty()) {
                return new Bm25Result(scores, matches);
            }
            Set<String> uniqueTerms = new LinkedHashSet<>(queryTerms);
            int n = docs.size();
            for (String term : uniqueTerms) {
                Integer dfObj = docFreq.get(term);
                if (dfObj == null || dfObj <= 0) {
                    continue;
                }
                int df = dfObj;
                double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
                if (idf <= 0.0) {
                    continue;
                }
                for (int i = 0; i < n; i++) {
                    IndexedDoc doc = docs.get(i);
                    Integer tfObj = doc.termFreq.get(term);
                    if (tfObj == null || tfObj <= 0) {
                        continue;
                    }
                    double tf = tfObj;
                    double denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (doc.docLen / avgDocLen));
                    scores[i] += idf * ((tf * (BM25_K1 + 1.0)) / denom);
                    matches[i]++;
                }
            }
            return new Bm25Result(scores, matches);
        }

        double[] scoreBm25(List<String> queryTerms) {
            return scoreBm25WithMatches(queryTerms).scores;
        }
    }

    private record Bm25Result(double[] scores, int[] matchedTerms) {}
}
