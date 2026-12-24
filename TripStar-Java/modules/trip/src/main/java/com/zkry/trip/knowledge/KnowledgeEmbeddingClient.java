package com.zkry.trip.knowledge;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zkry.common.core.concurrency.SingleFlightGroup;
import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import com.zkry.common.core.observability.TripstarMetrics;
import com.zkry.common.json.utils.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * 轻量 DashScope Text Embedding 客户端（OpenAI 兼容端点）。
 *
 * <p>特性：
 * <ul>
 *   <li>复用 {@code TripstarRuntimeSettingsService} 中的 {@code openai_api_key}，零额外配置；</li>
 *   <li>无 API Key、关闭向量开关或网络超时时平滑返回 {@link Optional#empty()}，不阻塞规划与离线单测；</li>
 *   <li>查询向量启用 Caffeine 缓存（30 分钟 / 512 条）+ Singleflight 并发合并，并注册进 {@link TripstarMetrics}；</li>
 *   <li>批量调用严格按每批最多 10 条切分，兼容 DashScope {@code text-embedding-v3} 上限。</li>
 * </ul>
 */
@Component
public class KnowledgeEmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeEmbeddingClient.class);
    private static final String DEFAULT_COMPATIBLE_EMBEDDINGS_URL =
        "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings";
    public static final String DEFAULT_EMBEDDING_MODEL = "text-embedding-v3";
    private static final int DEFAULT_DIMENSIONS = 1024;
    private static final int MAX_BATCH_SIZE = 10;

    private final TripstarRuntimeSettingsService runtimeSettingsService;
    private final TripstarMetrics tripstarMetrics;
    private final boolean embeddingEnabled;
    private final String modelName;
    private final int dimensions;
    private final RestClient restClient;
    private final Cache<String, float[]> queryVectorCache;
    private final SingleFlightGroup querySingleFlight = new SingleFlightGroup();

    public KnowledgeEmbeddingClient() {
        this(null, null, false, DEFAULT_EMBEDDING_MODEL, DEFAULT_DIMENSIONS, null);
    }

    public KnowledgeEmbeddingClient(
        TripstarRuntimeSettingsService runtimeSettingsService,
        TripstarMetrics tripstarMetrics,
        boolean embeddingEnabled,
        String modelName,
        int dimensions
    ) {
        this(runtimeSettingsService, tripstarMetrics, embeddingEnabled, modelName, dimensions, null);
    }

    @Autowired
    public KnowledgeEmbeddingClient(
        @Autowired(required = false) TripstarRuntimeSettingsService runtimeSettingsService,
        @Autowired(required = false) TripstarMetrics tripstarMetrics,
        @Value("${tripstar.rag.embedding.enabled:true}") boolean embeddingEnabled,
        @Value("${tripstar.rag.embedding.model:" + DEFAULT_EMBEDDING_MODEL + "}") String modelName,
        @Value("${tripstar.rag.embedding.dimensions:" + DEFAULT_DIMENSIONS + "}") int dimensions,
        @Autowired(required = false) ObjectProvider<RestClient.Builder> restClientBuilderProvider
    ) {
        this.runtimeSettingsService = runtimeSettingsService;
        this.tripstarMetrics = tripstarMetrics != null ? tripstarMetrics : new TripstarMetrics();
        this.embeddingEnabled = embeddingEnabled;
        this.modelName = (modelName == null || modelName.isBlank()) ? DEFAULT_EMBEDDING_MODEL : modelName.trim();
        this.dimensions = dimensions <= 0 ? DEFAULT_DIMENSIONS : dimensions;

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(6));
        RestClient.Builder baseBuilder = restClientBuilderProvider == null
            ? null : restClientBuilderProvider.getIfAvailable();
        this.restClient = (baseBuilder != null ? baseBuilder.clone() : RestClient.builder())
            .requestFactory(factory)
            .build();

        this.queryVectorCache = Caffeine.newBuilder()
            .maximumSize(512)
            .expireAfterAccess(Duration.ofMinutes(30))
            .recordStats()
            .build();
        this.tripstarMetrics.registerCaffeineCache("rag_query_embedding", this.queryVectorCache);
    }

    public String modelName() {
        return modelName;
    }

    public boolean isAvailable() {
        return embeddingEnabled
            && runtimeSettingsService != null
            && runtimeSettingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY);
    }

    /**
     * 对单条查询文本生成 L2 归一化向量（Caffeine 热缓存 + Singleflight 防击穿）。
     */
    public Optional<float[]> embedQuery(String text) {
        if (!isAvailable() || text == null || text.isBlank()) {
            return Optional.empty();
        }
        String normalized = text.trim();
        if (normalized.length() > 512) {
            normalized = normalized.substring(0, 512);
        }
        final String queryText = normalized;
        String cacheKey = modelName + "|" + queryText;
        float[] cached = queryVectorCache.getIfPresent(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }
        float[] resolved = querySingleFlight.executeUnchecked(cacheKey, () -> {
            float[] hit = queryVectorCache.getIfPresent(cacheKey);
            if (hit != null) {
                return hit;
            }
            Map<Integer, float[]> batch = embedBatch(List.of(queryText));
            float[] vec = batch.get(0);
            if (vec == null || vec.length == 0) {
                return null;
            }
            queryVectorCache.put(cacheKey, vec);
            return vec;
        });
        return Optional.ofNullable(resolved);
    }

    /**
     * 批量生成 L2 归一化向量，自动按每批最多 10 条拆分。
     *
     * @return key 为原列表下标，value 为归一化浮点向量
     */
    public Map<Integer, float[]> embedBatch(List<String> texts) {
        Map<Integer, float[]> result = new LinkedHashMap<>();
        if (!isAvailable() || texts == null || texts.isEmpty()) {
            return result;
        }
        String apiKey = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_API_KEY).orElse("");
        if (apiKey.isBlank()) {
            return result;
        }
        String endpoint = resolveEmbeddingsEndpoint();

        for (int offset = 0; offset < texts.size(); offset += MAX_BATCH_SIZE) {
            int end = Math.min(texts.size(), offset + MAX_BATCH_SIZE);
            List<String> slice = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                String t = texts.get(i);
                String safe = t == null ? "" : t.trim();
                if (safe.length() > 1000) {
                    safe = safe.substring(0, 1000);
                }
                slice.add(safe.isEmpty() ? "旅行攻略" : safe);
            }
            long start = System.currentTimeMillis();
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", modelName);
                body.put("input", slice);
                body.put("dimensions", dimensions);
                body.put("encoding_format", "float");

                String raw = restClient.post()
                    .uri(endpoint)
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JsonUtils.toJsonString(body))
                    .retrieve()
                    .body(String.class);

                JsonNode root = JsonUtils.getObjectMapper().readTree(raw);
                JsonNode data = root.path("data");
                if (data.isArray()) {
                    for (int idx = 0; idx < data.size(); idx++) {
                        JsonNode item = data.get(idx);
                        int itemIndex = item.has("index") ? item.path("index").asInt(idx) : idx;
                        JsonNode embNode = item.path("embedding");
                        if (embNode.isArray() && !embNode.isEmpty()) {
                            float[] vec = new float[embNode.size()];
                            for (int j = 0; j < embNode.size(); j++) {
                                vec[j] = (float) embNode.get(j).asDouble();
                            }
                            result.put(offset + itemIndex, normalizeL2(vec));
                        }
                    }
                }
                long tokens = root.path("usage").path("total_tokens").asLong(0L);
                tripstarMetrics.recordToolCall("rag_embedding", "ok", System.currentTimeMillis() - start);
                if (tokens > 0) {
                    tripstarMetrics.recordAiTokensAndCost("rag-embedding", modelName, tokens, 0L);
                }
            } catch (Exception ex) {
                tripstarMetrics.recordToolCall("rag_embedding", "error", System.currentTimeMillis() - start);
                log.warn("[RAG][Embedding] 向量生成失败，已降级纯词法检索 model={} batchSize={} reason={}",
                    modelName, slice.size(), ex.getMessage());
            }
        }
        return result;
    }

    private String resolveEmbeddingsEndpoint() {
        if (runtimeSettingsService == null) {
            return DEFAULT_COMPATIBLE_EMBEDDINGS_URL;
        }
        String baseUrl = runtimeSettingsService.stringValue(TripstarSettingKeys.OPENAI_BASE_URL).orElse("").trim();
        if (baseUrl.isBlank() || baseUrl.contains("dashscope.aliyuncs.com/api/v1")) {
            return DEFAULT_COMPATIBLE_EMBEDDINGS_URL;
        }
        String clean = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (clean.endsWith("/embeddings")) {
            return clean;
        }
        if (clean.endsWith("/v1")) {
            return clean + "/embeddings";
        }
        if (clean.contains("dashscope.aliyuncs.com")) {
            return DEFAULT_COMPATIBLE_EMBEDDINGS_URL;
        }
        return clean + "/v1/embeddings";
    }

    public static float[] normalizeL2(float[] vec) {
        if (vec == null || vec.length == 0) {
            return new float[0];
        }
        double normSq = 0.0;
        for (float v : vec) {
            normSq += (double) v * v;
        }
        if (normSq <= 1e-12) {
            return vec;
        }
        float inv = (float) (1.0 / Math.sqrt(normSq));
        float[] normalized = new float[vec.length];
        for (int i = 0; i < vec.length; i++) {
            normalized[i] = vec[i] * inv;
        }
        return normalized;
    }

    public static double dotProduct(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    public static float[] parseEmbeddingJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JsonUtils.getObjectMapper().readTree(json);
            if (!node.isArray() || node.isEmpty()) {
                return null;
            }
            float[] vec = new float[node.size()];
            for (int i = 0; i < node.size(); i++) {
                vec[i] = (float) node.get(i).asDouble();
            }
            return normalizeL2(vec);
        } catch (Exception ex) {
            return null;
        }
    }

    public static String toEmbeddingJson(float[] vec) {
        if (vec == null || vec.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(vec.length * 9);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(java.util.Locale.ROOT, "%.6f", vec[i]));
        }
        sb.append(']');
        return sb.toString();
    }
}
