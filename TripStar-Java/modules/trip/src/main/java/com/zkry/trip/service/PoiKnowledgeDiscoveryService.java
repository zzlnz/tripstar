package com.zkry.trip.service;

import com.zkry.ai.service.AiTextService;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.poi.domain.PoiEntity;
import com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert;
import com.zkry.poi.service.PoiService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * 活水知识库发现、高德实体核验与异步沉淀服务（Read-Through + Write-Back）。
 *
 * <p>核心闭环：
 * 1. 先查本地 MySQL 活水库（未过期 + 高口碑）；命中充足直接秒级返回；
 * 2. 未命中时，在 Redis/本地 6h 防重保护下，调用千问联网搜索（DashScope enable_search=true）
 *    挖掘小红书/本地高口碑推荐的真实店名、氛围标签、亮点与避坑贴士；
 * 3. 逐条用高德 API 做精准分类实体核验（补坐标/营业时间/人均/图片，剔除幻觉与歇业店）；
 * 4. 核验通过的实体异步 UPSERT 回写本地 {@code t_poi}（按业态分层 TTL），越用越丰富、越准越快；
 * 5. 支持后台静默复核已过期记录，核验已歇业则自动下架。
 */
@Service
public class PoiKnowledgeDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(PoiKnowledgeDiscoveryService.class);
    private static final Duration WEB_SEARCH_TIMEOUT = Duration.ofSeconds(18);
    private static final Duration REDIS_DEDUP_TTL = Duration.ofHours(6);
    private static final String REDIS_DEDUP_PREFIX = "tripstar:knowledge:discover:v1:";

    private static final String DISCOVERY_SYSTEM_PROMPT = """
        你是中国本地生活与旅行口碑研究员，已开启联网搜索（可检索小红书、大众点评、本地攻略与官方信息）。
        请根据给定的「城市」与「细分主题/业态」，精选 4~6 家目前仍在正常营业、口碑真实可靠的代表性地点或店铺。
        严格要求：
        1. 必须是真实存在的具体店名或景点名，严禁编造或使用“某清吧/网红店”等泛称；
        2. 禁止用酒店名字冒充酒吧、餐厅或景点；
        3. vibe_tags 填 2~4 个逗号分隔的氛围词（如“微醺,爵士,适合聊天”或“文艺,出片,人少”）；
        4. audience_tags 填 1~3 个适宜人群（如“情侣,年轻人”或“亲子,长辈友好”）；
        5. best_time_slots 从 morning/afternoon/evening/late_night 中选 1~2 个逗号分隔；
        6. highlights 写 1 句 28 字以内的核心亮点或必点推荐；avoid_tips 写 1 句 24 字以内的避坑提醒（无可填 ""）。
        只输出严格 JSON 数组，不要 markdown 代码块，不要解释：
        [
          {
            "name": "真实店铺/地点全称",
            "vibe_tags": "微醺,爵士,复古",
            "audience_tags": "情侣,年轻人",
            "best_time_slots": "late_night",
            "highlights": "西湖边隐藏式威士忌清吧，特调鸡尾酒口碑极佳",
            "avoid_tips": "周末21点后建议提前订座"
          }
        ]
        """;

    private final AmapMapContextService amapMapContextService;
    private final PoiService poiService;
    private final AiTextService aiTextService;
    private final RedisUtils redisUtils;
    private final ConcurrentHashMap<String, Long> localCooldown = new ConcurrentHashMap<>();
    private final ExecutorService writeBackExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public PoiKnowledgeDiscoveryService(
        AmapMapContextService amapMapContextService,
        @Autowired(required = false) PoiService poiService,
        @Autowired(required = false) AiTextService aiTextService,
        @Autowired(required = false) RedisUtils redisUtils
    ) {
        this.amapMapContextService = amapMapContextService;
        this.poiService = poiService;
        this.aiTextService = aiTextService;
        this.redisUtils = redisUtils;
    }

    /**
     * 按城市 + 意图/细分业态执行 Read-Through 召回与联网发现核验。
     *
     * @param city        城市名
     * @param mainCategory 主分类：ATTRACTION / HOTEL / RESTAURANT
     * @param subCategory  细分业态：nightlife / cafe / experience / scenic / museum / local_food / snack / hotel_chain
     * @param intentQuery  自然语言意图或主题词（如「清吧 威士忌 酒吧」）
     * @param amapTypes    高德核验分类码（如 080304|080306）
     * @param vibeHints    氛围偏好提示
     * @param limit        最多返回条数
     */
    public List<MapPoi> discoverAndVerify(
        String city,
        String mainCategory,
        String subCategory,
        String intentQuery,
        String amapTypes,
        List<String> vibeHints,
        int limit
    ) {
        return discoverAndVerify(city, mainCategory, subCategory, intentQuery, amapTypes, vibeHints, limit, false);
    }

    /**
     * 同 {@link #discoverAndVerify}，可选择 {@code forceRefresh=true}（供城市孵化器强制联网刷新）。
     */
    public List<MapPoi> discoverAndVerify(
        String city,
        String mainCategory,
        String subCategory,
        String intentQuery,
        String amapTypes,
        List<String> vibeHints,
        int limit,
        boolean forceRefresh
    ) {
        if (city == null || city.isBlank()) {
            return List.of();
        }
        String safeCity = city.trim();
        String safeSub = subCategory == null ? "" : subCategory.trim().toLowerCase(Locale.ROOT);
        int safeLimit = Math.max(1, Math.min(limit, 12));

        // 1. 先查本地活水知识库（未过期的高口碑 POI）
        List<MapPoi> localHits = queryLocalKnowledgeAsMapPois(safeCity, mainCategory, safeSub, vibeHints, safeLimit);
        if (!forceRefresh && localHits.size() >= Math.min(3, safeLimit)) {
            log.info("[Knowledge] 活水库直击命中 city={} sub={} hits={}", safeCity, safeSub, localHits.size());
            return localHits;
        }

        // 2. Redis / 内存 6h 防重：同一 (city, subCategory, query) 短期不重复消耗联网搜索配额
        String dedupKey = buildDedupKey(safeCity, safeSub, intentQuery);
        if (!forceRefresh && isRecentlyDiscovered(dedupKey)) {
            return localHits;
        }

        // 3. 千问联网口碑发现（若 AI 未配置或超时，直接返回已有结果，由上游高德兜底）
        List<DiscoveredItem> discovered = discoverViaWebSearch(safeCity, safeSub, intentQuery, vibeHints);
        if (discovered.isEmpty()) {
            return localHits;
        }
        markDiscovered(dedupKey);

        // 4. 高德实体精准核验（过滤幻觉/不存在/无坐标/错误酒店名）
        List<VerifiedCandidate> verified = verifyWithAmap(safeCity, mainCategory, safeSub, amapTypes, discovered);
        if (verified.isEmpty()) {
            return localHits;
        }

        // 5. 异步 Write-Back 沉淀到 MySQL 活水库（不阻塞本次响应）
        List<MapPoi> verifiedMapPois = new ArrayList<>(verified.size());
        for (VerifiedCandidate v : verified) {
            verifiedMapPois.add(v.mapPoi());
        }
        asyncWriteBack(verified, "web_search");

        // 合并本地命中与新核验结果（去重保序）
        Map<String, MapPoi> merged = new LinkedHashMap<>();
        for (MapPoi p : verifiedMapPois) {
            merged.putIfAbsent(p.name(), p);
        }
        for (MapPoi p : localHits) {
            merged.putIfAbsent(p.name(), p);
        }
        log.info("[Knowledge] 联网发现+高德核验完成 city={} sub={} discovered={} verified={} total={}",
            safeCity, safeSub, discovered.size(), verified.size(), merged.size());
        return merged.values().stream().limit(safeLimit).toList();
    }

    /**
     * 核验一批外部候选店名（如用户粘贴的小红书攻略抽取出的地点），验证通过后写入活水库并返回真实 MapPoi。
     */
    public List<MapPoi> verifyAndIngestNames(
        String city,
        String mainCategory,
        String subCategory,
        String amapTypes,
        List<DiscoveredItem> items,
        String sourceType
    ) {
        if (city == null || city.isBlank() || items == null || items.isEmpty()) {
            return List.of();
        }
        List<VerifiedCandidate> verified = verifyWithAmap(city.trim(), mainCategory, subCategory, amapTypes, items);
        if (verified.isEmpty()) {
            return List.of();
        }
        asyncWriteBack(verified, sourceType == null || sourceType.isBlank() ? "user_import" : sourceType);
        return verified.stream().map(VerifiedCandidate::mapPoi).toList();
    }

    /** 查询本地活水库并转换为带 {@link MapPoi.KnowledgeMeta} 的 {@link MapPoi} 列表。 */
    public List<MapPoi> queryLocalKnowledgeAsMapPois(
        String city,
        String mainCategory,
        String subCategory,
        List<String> vibeHints,
        int limit
    ) {
        if (poiService == null) {
            return List.of();
        }
        try {
            List<PoiEntity> entities = poiService.queryKnowledgePois(
                city, mainCategory, subCategory, vibeHints, List.of(), limit);
            List<MapPoi> out = new ArrayList<>(entities.size());
            for (PoiEntity e : entities) {
                MapPoi poi = entityToMapPoi(e);
                if (poi != null) {
                    out.add(poi);
                }
            }
            return out;
        } catch (Exception ex) {
            log.debug("[Knowledge] 本地活水库查询跳过 city={} sub={} reason={}", city, subCategory, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 后台静默复核已过期 POI：高德核验仍存在则续期 TTL，核验不到则自动下架（status=0）。
     */
    public int refreshExpiredBatch(int batchLimit) {
        if (poiService == null || amapMapContextService == null) {
            return 0;
        }
        List<PoiEntity> expired = poiService.listExpiredKnowledgePois(batchLimit);
        int refreshed = 0;
        for (PoiEntity e : expired) {
            try {
                List<MapPoi> hits = amapMapContextService.searchPois(e.getCity(), e.getName(), "", 2);
                MapPoi matched = findBestAmapMatch(e.getName(), e.getSubCategory(), hits);
                if (matched == null) {
                    poiService.deactivatePoi(e.getId());
                    log.info("[Knowledge][Reverify] 过期 POI 高德已无记录，静默下架 city={} name={}", e.getCity(), e.getName());
                } else {
                    poiService.upsertKnowledgePoi(new KnowledgePoiUpsert(
                        matched.amapId(), e.getCity(), matched.name(), e.getCategory(), e.getSubCategory(),
                        matched.address(), toDec(matched.location().longitude()), toDec(matched.location().latitude()),
                        parseRating(matched.rating()), resolveOpen(matched), e.getIsIndoor(), e.getSuggestedDuration(),
                        matched.hasRealCost() ? BigDecimal.valueOf(matched.cost()) : e.getRefPrice(),
                        e.getTags(), matched.photoUrl(), e.getDescription(),
                        e.getVibeTags(), e.getAudienceTags(), e.getBestTimeSlots(),
                        e.getHighlights(), e.getAvoidTips(), e.getPopularityScore(), e.getSourceType()
                    ));
                    refreshed++;
                }
            } catch (Exception ex) {
                log.debug("[Knowledge][Reverify] 复核单条异常 name={} reason={}", e.getName(), ex.getMessage());
            }
        }
        return refreshed;
    }

    List<DiscoveredItem> discoverViaWebSearch(
        String city,
        String subCategory,
        String intentQuery,
        List<String> vibeHints
    ) {
        if (aiTextService == null || !aiTextService.isAvailable()) {
            return List.of();
        }
        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("城市：").append(city).append('\n');
        userPrompt.append("细分业态：").append(subCategoryLabel(subCategory)).append('\n');
        if (intentQuery != null && !intentQuery.isBlank()) {
            userPrompt.append("用户具体诉求：").append(intentQuery.trim()).append('\n');
        }
        if (vibeHints != null && !vibeHints.isEmpty()) {
            userPrompt.append("氛围/风格偏好：").append(String.join("、", vibeHints)).append('\n');
        }
        userPrompt.append("请返回 4~6 家目前营业中、小红书与本地口碑真实突出的推荐名单（严格 JSON 数组）。");
        try {
            Optional<String> rawOpt = aiTextService.generateWithWebSearchFast(
                DISCOVERY_SYSTEM_PROMPT, userPrompt.toString(), 0.2, WEB_SEARCH_TIMEOUT);
            if (rawOpt.isEmpty()) {
                return List.of();
            }
            return parseDiscoveredJson(rawOpt.get());
        } catch (Exception ex) {
            log.warn("[Knowledge] 千问联网发现失败 city={} sub={} reason={}", city, subCategory, ex.getMessage());
            return List.of();
        }
    }

    static List<DiscoveredItem> parseDiscoveredJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String cleaned = raw.trim()
            .replaceAll("^```(?:json)?\\s*", "")
            .replaceAll("\\s*```$", "")
            .trim();
        int start = cleaned.indexOf('[');
        int end = cleaned.lastIndexOf(']');
        if (start < 0 || end <= start) {
            return List.of();
        }
        try {
            JsonNode array = JsonUtils.parseTree(cleaned.substring(start, end + 1));
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<DiscoveredItem> out = new ArrayList<>();
            for (JsonNode n : array) {
                String name = n.path("name").asText("").trim();
                if (name.length() < 2 || name.length() > 40) {
                    continue;
                }
                out.add(new DiscoveredItem(
                    name,
                    n.path("vibe_tags").asText("").trim(),
                    n.path("audience_tags").asText("").trim(),
                    n.path("best_time_slots").asText("").trim(),
                    n.path("highlights").asText("").trim(),
                    n.path("avoid_tips").asText("").trim()
                ));
                if (out.size() >= 8) {
                    break;
                }
            }
            return List.copyOf(out);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<VerifiedCandidate> verifyWithAmap(
        String city,
        String mainCategory,
        String subCategory,
        String amapTypes,
        List<DiscoveredItem> discovered
    ) {
        if (amapMapContextService == null || discovered.isEmpty()) {
            return List.of();
        }
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<VerifiedCandidate>> futures = discovered.stream()
                .map(item -> CompletableFuture.supplyAsync(
                    TripstarContextPropagation.wrap(() -> verifySingle(city, mainCategory, subCategory, amapTypes, item)),
                    vt
                ).orTimeout(6, TimeUnit.SECONDS).exceptionally(ex -> null))
                .toList();
            Map<String, VerifiedCandidate> dedup = new LinkedHashMap<>();
            for (CompletableFuture<VerifiedCandidate> f : futures) {
                VerifiedCandidate vc = f.join();
                if (vc != null) {
                    dedup.putIfAbsent(vc.mapPoi().name(), vc);
                }
            }
            return List.copyOf(dedup.values());
        }
    }

    private VerifiedCandidate verifySingle(
        String city,
        String mainCategory,
        String subCategory,
        String amapTypes,
        DiscoveredItem item
    ) {
        List<MapPoi> hits = safeAmapSearch(city, item.name(), amapTypes);
        if (hits.isEmpty() && amapTypes != null && !amapTypes.isBlank()) {
            hits = safeAmapSearch(city, item.name(), "");
        }
        MapPoi matched = findBestAmapMatch(item.name(), subCategory, hits);
        if (matched == null) {
            return null;
        }
        MapPoi.KnowledgeMeta meta = new MapPoi.KnowledgeMeta(
            subCategory,
            item.vibeTags(),
            item.audienceTags(),
            item.bestTimeSlots(),
            item.highlights(),
            item.avoidTips(),
            75.0,
            0,
            0,
            "web_search",
            LocalDateTime.now()
        );
        MapPoi enriched = matched.withKnowledge(meta);
        return new VerifiedCandidate(city, mainCategory, subCategory, enriched, item);
    }

    private List<MapPoi> safeAmapSearch(String city, String keyword, String types) {
        try {
            return amapMapContextService.searchPois(city, keyword, types == null ? "" : types, 3);
        } catch (Exception ex) {
            return List.of();
        }
    }

    public static MapPoi findBestAmapMatch(String targetName, String subCategory, List<MapPoi> hits) {
        if (hits == null || hits.isEmpty() || targetName == null || targetName.isBlank()) {
            return null;
        }
        String normTarget = normalizeName(targetName);
        for (MapPoi poi : hits) {
            if (poi == null || poi.name() == null || poi.location() == null || !poi.location().available()) {
                continue;
            }
            if ("nightlife".equalsIgnoreCase(subCategory)
                && poi.name().contains("酒店")
                && !poi.name().contains("酒吧")
                && !poi.name().contains("清吧")
                && !poi.name().contains("酒馆")) {
                continue;
            }
            String normPoi = normalizeName(poi.name());
            if (normPoi.contains(normTarget) || normTarget.contains(normPoi) || overlapChars(normTarget, normPoi) >= 2) {
                return poi;
            }
        }
        return null;
    }

    private void asyncWriteBack(List<VerifiedCandidate> verified, String sourceType) {
        if (poiService == null || verified == null || verified.isEmpty()) {
            return;
        }
        writeBackExecutor.submit(TripstarContextPropagation.wrap(() -> {
            for (VerifiedCandidate vc : verified) {
                try {
                    MapPoi p = vc.mapPoi();
                    DiscoveredItem item = vc.item();
                    poiService.upsertKnowledgePoi(new KnowledgePoiUpsert(
                        p.amapId(),
                        vc.city(),
                        p.name(),
                        vc.mainCategory(),
                        vc.subCategory(),
                        p.address(),
                        toDec(p.location().longitude()),
                        toDec(p.location().latitude()),
                        parseRating(p.rating()),
                        resolveOpen(p),
                        "nightlife".equals(vc.subCategory()) || "cafe".equals(vc.subCategory()) || "museum".equals(vc.subCategory()) ? 1 : 0,
                        "nightlife".equals(vc.subCategory()) ? 105 : ("cafe".equals(vc.subCategory()) ? 60 : 90),
                        p.hasRealCost() ? BigDecimal.valueOf(p.cost()) : null,
                        p.tag(),
                        p.photoUrl(),
                        item.highlights(),
                        item.vibeTags(),
                        item.audienceTags(),
                        item.bestTimeSlots(),
                        item.highlights(),
                        item.avoidTips(),
                        BigDecimal.valueOf(75.0),
                        sourceType
                    ));
                } catch (Exception ex) {
                    log.debug("[Knowledge][WriteBack] 写回单条 POI 跳过 name={} reason={}",
                        vc.mapPoi().name(), ex.getMessage());
                }
            }
        }));
    }

    public static MapPoi entityToMapPoi(PoiEntity e) {
        if (e == null || e.getLongitude() == null || e.getLatitude() == null) {
            return null;
        }
        String typeLabel = switch (e.getSubCategory() == null ? "" : e.getSubCategory()) {
            case "nightlife" -> "休闲娱乐;酒吧;清吧";
            case "cafe" -> "餐饮服务;咖啡厅;茶馆";
            case "experience" -> "休闲娱乐;特色体验";
            case "museum" -> "科教文化服务;博物馆";
            case "hotel_chain", "hotel_boutique" -> "住宿服务;宾馆酒店";
            case "local_food", "snack" -> "餐饮服务;特色餐厅";
            default -> PoiService.CAT_HOTEL.equals(e.getCategory())
                ? "住宿服务;宾馆酒店"
                : (PoiService.CAT_RESTAURANT.equals(e.getCategory()) ? "餐饮服务;特色餐厅" : "风景名胜;精选景点");
        };
        MapPoi.KnowledgeMeta meta = new MapPoi.KnowledgeMeta(
            e.getSubCategory(),
            e.getVibeTags(),
            e.getAudienceTags(),
            e.getBestTimeSlots(),
            e.getHighlights(),
            e.getAvoidTips(),
            e.getPopularityScore() == null ? 55.0 : e.getPopularityScore().doubleValue(),
            e.getFeedbackAccept(),
            e.getFeedbackReject(),
            e.getSourceType(),
            e.getVerifiedAt()
        );
        return new MapPoi(
            e.getName(),
            e.getAddress() == null ? "" : e.getAddress(),
            new MapPoint(e.getLongitude().doubleValue(), e.getLatitude().doubleValue()),
            typeLabel,
            e.getRating() == null ? "4.6" : e.getRating().toPlainString(),
            "",
            e.getImageUrl() == null ? "" : e.getImageUrl(),
            e.getOpenTime() == null ? "" : e.getOpenTime(),
            e.getOpenTime() == null ? "" : e.getOpenTime(),
            e.getOpenTime() != null && !e.getOpenTime().isBlank(),
            e.getAmapPoiId() == null ? "" : e.getAmapPoiId(),
            e.getRefPrice() == null ? null : e.getRefPrice().doubleValue(),
            "",
            e.getTags() == null ? "" : e.getTags(),
            meta
        );
    }

    private boolean isRecentlyDiscovered(String key) {
        Long ts = localCooldown.get(key);
        if (ts != null && System.currentTimeMillis() - ts < REDIS_DEDUP_TTL.toMillis()) {
            return true;
        }
        if (redisUtils != null) {
            try {
                return Boolean.TRUE.equals(redisUtils.hasKey(key));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return false;
    }

    private void markDiscovered(String key) {
        localCooldown.put(key, System.currentTimeMillis());
        if (redisUtils != null) {
            try {
                redisUtils.setObject(key, "1", REDIS_DEDUP_TTL);
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private String buildDedupKey(String city, String subCategory, String intentQuery) {
        String normQ = intentQuery == null ? "" : intentQuery.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "_");
        return REDIS_DEDUP_PREFIX + city + ":" + subCategory + ":" + normQ;
    }

    private static String subCategoryLabel(String sub) {
        return switch (sub == null ? "" : sub) {
            case "nightlife" -> "酒吧 / 清吧 / 精酿小酒馆 / Livehouse（晚间微醺）";
            case "cafe" -> "精品咖啡馆 / 特色茶馆 / 下午茶";
            case "experience" -> "特色体验（SPA温泉/汉服旅拍/手作/相声剧场等）";
            case "museum" -> "室内博物馆 / 美术馆 / 展览馆";
            case "local_food" -> "地道本地正餐 / 老字号必吃餐厅";
            case "snack" -> "特色小吃 / 夜市烟火美食";
            case "hotel_chain" -> "核心商圈口碑连锁酒店";
            default -> "必去经典地标与热门景点";
        };
    }

    private static String normalizeName(String raw) {
        return raw.replaceAll("[（(].*?[)）]", "")
            .replaceAll("[\\s·\\-_/]+", "")
            .toLowerCase(Locale.ROOT);
    }

    private static int overlapChars(String a, String b) {
        int count = 0;
        for (int i = 0; i < a.length(); i++) {
            if (b.indexOf(a.charAt(i)) >= 0) {
                count++;
            }
        }
        return count;
    }

    private static BigDecimal toDec(double val) {
        return BigDecimal.valueOf(val);
    }

    private static BigDecimal parseRating(String rating) {
        if (rating == null || rating.isBlank()) return BigDecimal.valueOf(4.6);
        try {
            return new BigDecimal(rating.trim());
        } catch (Exception ex) {
            return BigDecimal.valueOf(4.6);
        }
    }

    private static String resolveOpen(MapPoi p) {
        if (p.openTimeToday() != null && !p.openTimeToday().isBlank()) return p.openTimeToday();
        if (p.openTimeWeek() != null && !p.openTimeWeek().isBlank()) return p.openTimeWeek();
        return "";
    }

    public record DiscoveredItem(
        String name,
        String vibeTags,
        String audienceTags,
        String bestTimeSlots,
        String highlights,
        String avoidTips
    ) {}

    private record VerifiedCandidate(
        String city,
        String mainCategory,
        String subCategory,
        MapPoi mapPoi,
        DiscoveredItem item
    ) {}
}
