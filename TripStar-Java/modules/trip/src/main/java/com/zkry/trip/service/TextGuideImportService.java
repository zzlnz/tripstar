package com.zkry.trip.service;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.poi.domain.PoiEntity;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.Budget;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.GuideImportDtos.ExtractedPlaceVO;
import com.zkry.trip.dto.GuideImportDtos.GuideImportRequest;
import com.zkry.trip.dto.GuideImportDtos.GuideImportResponse;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripQualityReview;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 攻略文本一键提取服务：支持粘贴小红书/知乎/微信旅游攻略，AI 提取城市/天数/地点清单（无 LLM 时自动降级规则解析），
 * 再用 Java 21 虚拟线程并发调高德 v5 校准坐标、实景图与参考价，并自动沉淀至本地 POI 库供直接排程与预订。
 */
@Service
public class TextGuideImportService {

    private static final Logger log = LoggerFactory.getLogger(TextGuideImportService.class);
    private static final int MAX_EXTRACTED_PLACES = 12;

    private static final List<String> KNOWN_CITIES = List.of(
        "北京", "上海", "广州", "深圳", "杭州", "成都", "重庆", "西安", "南京", "苏州",
        "武汉", "长沙", "厦门", "青岛", "大理", "丽江", "昆明", "三亚", "海口", "哈尔滨",
        "天津", "济南", "郑州", "合肥", "福州", "南昌", "贵阳", "桂林", "拉萨", "乌鲁木齐",
        "沈阳", "大连", "长春", "宁波", "无锡", "扬州", "绍兴", "洛阳", "泉州", "珠海",
        "汕头", "潮州", "佛山", "威海", "烟台", "敦煌", "西宁", "银川", "呼和浩特", "太原"
    );

    private static final Pattern DAY_COUNT_PATTERN = Pattern.compile("(\\d+)\\s*[天日]");
    private static final Pattern DAY_HEADER_PATTERN = Pattern.compile("(?i)(?:day|d)\\s*(\\d+)|第\\s*(\\d+)\\s*天");
    private static final Pattern BRACKET_PLACE_PATTERN = Pattern.compile("[【「《]([^】」》]{2,18})[】」》]");
    private static final Pattern ROUTE_SPLIT_PATTERN = Pattern.compile("\\s*(?:->|→|—>|-->|、|/|，|,|；|;|\\+)\\s*");

    private final AiStructuredOutputService aiStructuredOutputService;
    private final AmapMapContextService amapMapContextService;
    private final PoiService poiService;

    @Autowired(required = false)
    private TripPlanQualityEvaluator qualityEvaluator;

    @Autowired(required = false)
    private LiveTravelFactService liveTravelFactService;

    @Autowired(required = false)
    private com.zkry.trip.knowledge.TravelKnowledgeIngestionService travelKnowledgeIngestionService;

    @Autowired
    public TextGuideImportService(
        @Autowired(required = false) AiStructuredOutputService aiStructuredOutputService,
        AmapMapContextService amapMapContextService,
        @Autowired(required = false) PoiService poiService
    ) {
        this.aiStructuredOutputService = aiStructuredOutputService;
        this.amapMapContextService = amapMapContextService;
        this.poiService = poiService;
    }

    public GuideImportResponse importFromText(GuideImportRequest request) {
        if (request == null || request.rawText() == null || request.rawText().isBlank()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请先粘贴一段旅游攻略或路线文本");
        }
        final String rawText = PromptSecurityGuard.sanitizeIndirectContent(
            "guide_import",
            request.rawText(),
            PromptSecurityGuard.DEFAULT_MAX_GUIDE_LENGTH
        );
        final String cityHint = request.cityHint() == null || request.cityHint().isBlank()
            ? ""
            : PromptSecurityGuard.assertSafeUserInput("guide_city_hint", request.cityHint(), 64);

        ExtractionDraft draft = extractWithAi(cityHint, rawText)
            .filter(d -> d.places() != null && !d.places().isEmpty())
            .orElseGet(() -> extractDeterministically(cityHint, rawText));

        String detectedCity = !isBlank(draft.city()) ? cleanCity(draft.city())
            : (!cityHint.isBlank() ? cleanCity(cityHint) : detectCityFromText(rawText));
        if (detectedCity.isBlank()) {
            detectedCity = "北京";
        }
        int suggestedDays = draft.suggestedDays() != null && draft.suggestedDays() >= 1
            ? Math.min(draft.suggestedDays(), 14)
            : inferDaysFromText(rawText, draft.places() == null ? 0 : draft.places().size());

        List<CandidatePlace> deduped = deduplicateCandidates(draft.places());
        List<ExtractedPlaceVO> amapResolved = resolveWithAmapInParallel(detectedCity, deduped);
        List<ExtractedPlaceVO> resolved = enrichAttractionTickets(detectedCity, amapResolved);

        int verifiedCount = (int) resolved.stream().filter(ExtractedPlaceVO::verified).count();
        int persistedCount = (int) resolved.stream().filter(p -> p.localPoiId() != null).count();
        String summary = !isBlank(draft.summary())
            ? draft.summary().trim()
            : String.format("已识别 %s %d 日攻略，共提取 %d 个地点，高德实景坐标校准成功 %d 个。",
                detectedCity, suggestedDays, resolved.size(), verifiedCount);

        TripQualityReview review = evaluateImportedGuide(detectedCity, suggestedDays, deduped, resolved);

        if (travelKnowledgeIngestionService != null) {
            List<String> verifiedNames = resolved.stream()
                .filter(ExtractedPlaceVO::verified)
                .map(ExtractedPlaceVO::name)
                .filter(n -> n != null && !n.isBlank())
                .toList();
            travelKnowledgeIngestionService.ingestGuideAsync(detectedCity, rawText, verifiedNames);
        }

        return new GuideImportResponse(
            detectedCity,
            suggestedDays,
            summary,
            verifiedCount,
            persistedCount,
            resolved,
            review
        );
    }

    private Optional<ExtractionDraft> extractWithAi(String cityHint, String rawText) {
        if (aiStructuredOutputService == null) {
            return Optional.empty();
        }
        try {
            String baseInstruction = """
                你是专业的中文旅游攻略地点提取专家。请从用户粘贴的旅游攻略（小红书/知乎/游记/路线清单）中提取：
                1. city: 主要目的地城市名（不带“市”字，如“西安”“杭州”）
                2. suggestedDays: 建议游玩天数（1-14 的整数）
                3. summary: 一句 25 字以内的攻略核心亮点总结
                4. places: 按游玩顺序列出的具体地点（最多 12 个），每项包含 name（真实具体的景点/餐厅/酒店/街区名称，不要包含“午餐”“休息”“地铁”“出发”等泛词）和 category（ATTRACTION / RESTAURANT / HOTEL 三选一）。
                """ + "\n" + PromptSecurityGuard.DATA_ISOLATION_POLICY;
            String instruction = AiStructuredOutputService.composeStableSystemPrompt(
                baseInstruction, aiStructuredOutputService.format(ExtractionDraft.class));
            String croppedText = cropGuideText(rawText, 3000);
            String userPrompt = (cityHint.isBlank() ? "" : "用户指定城市提示：" + cityHint + "\n")
                + "待解析攻略文本：\n"
                + PromptSecurityGuard.wrapUntrustedUserInput("guide_text", croppedText);

            return aiStructuredOutputService.callDirectForObjectFast(
                TripstarAgent.GUIDE_EXTRACTION,
                ExtractionDraft.class,
                instruction,
                userPrompt,
                "guide-import-" + UUID.randomUUID().toString().substring(0, 8),
                0.1,
                Duration.ofSeconds(14)
            );
        } catch (Exception ex) {
            log.warn("[GuideImport] AI 提取失败，降级为规则解析: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /** 超长攻略头尾保留裁剪，避免万字游记直接撑爆模型上下文。 */
    static String cropGuideText(String raw, int maxChars) {
        if (raw == null || raw.length() <= maxChars) {
            return raw == null ? "" : raw;
        }
        int head = (int) (maxChars * 0.72);
        int tail = maxChars - head;
        return raw.substring(0, head) + "\n...(中间冗余段落已裁剪)...\n" + raw.substring(raw.length() - tail);
    }

    /**
     * 确定性攻略解析兜底：支持 Day1: A → B → C、序号清单、【地名】/「地名」等常见游记格式。
     */
    ExtractionDraft extractDeterministically(String cityHint, String rawText) {
        String city = !cityHint.isBlank() ? cleanCity(cityHint) : detectCityFromText(rawText);
        List<CandidatePlace> places = new ArrayList<>();

        Matcher bracket = BRACKET_PLACE_PATTERN.matcher(rawText);
        while (bracket.find() && places.size() < MAX_EXTRACTED_PLACES) {
            String candidate = cleanPlaceToken(bracket.group(1));
            if (isValidPlaceName(candidate)) {
                places.add(new CandidatePlace(candidate, inferCategory(candidate)));
            }
        }

        String[] lines = rawText.split("\\r?\\n");
        int currentDayIndex = 0;
        for (String line : lines) {
            if (places.size() >= MAX_EXTRACTED_PLACES) {
                break;
            }
            Matcher headerMatch = DAY_HEADER_PATTERN.matcher(line);
            if (headerMatch.find()) {
                String dNum = headerMatch.group(1) != null ? headerMatch.group(1) : headerMatch.group(2);
                if (dNum != null) {
                    currentDayIndex = Math.max(0, Math.min(13, Integer.parseInt(dNum) - 1));
                }
            }
            String cleanedLine = line.trim()
                .replaceAll("^(?i)(?:day\\s*\\d+|d\\s*\\d+|第\\s*\\d+\\s*天|\\d+[.、)）]|[•\\-*·])\\s*[:：]?\\s*", "");
            if (cleanedLine.isBlank()) {
                continue;
            }
            if (cleanedLine.contains("→") || cleanedLine.contains("->") || cleanedLine.contains("、") || cleanedLine.contains("/")) {
                String[] parts = ROUTE_SPLIT_PATTERN.split(cleanedLine);
                for (String part : parts) {
                    if (places.size() >= MAX_EXTRACTED_PLACES) {
                        break;
                    }
                    String token = cleanPlaceToken(part);
                    if (isValidPlaceName(token)) {
                        places.add(new CandidatePlace(token, inferCategory(token), currentDayIndex));
                    }
                }
            } else if (cleanedLine.length() >= 2 && cleanedLine.length() <= 16) {
                String token = cleanPlaceToken(cleanedLine);
                if (isValidPlaceName(token)) {
                    places.add(new CandidatePlace(token, inferCategory(token), currentDayIndex));
                }
            }
        }

        int days = inferDaysFromText(rawText, places.size());
        return new ExtractionDraft(city, days, "", places);
    }

    private List<ExtractedPlaceVO> resolveWithAmapInParallel(String city, List<CandidatePlace> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<ExtractedPlaceVO> results = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ExtractedPlaceVO>> futures = new ArrayList<>();
            for (CandidatePlace candidate : candidates) {
                futures.add(executor.submit(TripstarContextPropagation.wrapCallable(() -> resolveSinglePlace(city, candidate))));
            }
            for (Future<ExtractedPlaceVO> future : futures) {
                try {
                    ExtractedPlaceVO vo = future.get();
                    if (vo != null) {
                        results.add(vo);
                    }
                } catch (Exception ex) {
                    log.debug("[GuideImport] 并发校准单点异常: {}", ex.getMessage());
                }
            }
        }
        return results;
    }

    private ExtractedPlaceVO resolveSinglePlace(String city, CandidatePlace candidate) {
        String rawName = candidate.name().trim();
        String category = normalizeCategory(candidate.category(), rawName);
        MapPoi matched = null;
        try {
            String amapType = PoiService.CAT_HOTEL.equals(category) ? "100000"
                : (PoiService.CAT_RESTAURANT.equals(category) ? "050000" : "");
            List<MapPoi> pois = amapType.isEmpty()
                ? amapMapContextService.searchPois(city, rawName, 1)
                : amapMapContextService.searchPois(city, rawName, amapType, 1);
            if ((pois == null || pois.isEmpty()) && !amapType.isEmpty()) {
                pois = amapMapContextService.searchPois(city, rawName, 1);
            }
            if (pois != null && !pois.isEmpty()) {
                matched = pois.get(0);
            }
        } catch (Exception ex) {
            log.debug("[GuideImport] 高德搜索 {} 失败: {}", rawName, ex.getMessage());
        }

        if (matched == null) {
            Integer fallbackPrice = PoiService.CAT_ATTRACTION.equals(category)
                ? null : estimateNonAttractionPrice(category);
            return new ExtractedPlaceVO(
                city, rawName, rawName, category, "",
                null, null, 4.5, fallbackPrice,
                "09:00-18:00", "", null, "", "", false
            );
        }

        PoiEntity persisted = null;
        if (poiService != null) {
            try {
                // 优先写入活水知识库（带 source_type=user_import、细分业态与分层 TTL）
                if (matched.location() != null && matched.location().available()) {
                    String openTimeVal = !isBlank(matched.openTimeToday()) ? matched.openTimeToday()
                        : (!isBlank(matched.openTimeWeek()) ? matched.openTimeWeek() : "");
                    persisted = poiService.upsertKnowledgePoi(new com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert(
                        matched.amapId(),
                        city,
                        matched.name(),
                        category,
                        "",
                        matched.address(),
                        java.math.BigDecimal.valueOf(matched.location().longitude()),
                        java.math.BigDecimal.valueOf(matched.location().latitude()),
                        java.math.BigDecimal.valueOf(parseRating(matched.rating())),
                        openTimeVal,
                        null,
                        null,
                        matched.hasRealCost() ? java.math.BigDecimal.valueOf(matched.cost()) : null,
                        matched.tag(),
                        matched.photoUrl(),
                        "小红书/用户攻略导入并经高德实体核验",
                        "攻略推荐,小红书种草",
                        "",
                        "",
                        "用户攻略精选推荐",
                        "",
                        java.math.BigDecimal.valueOf(72.0),
                        "user_import"
                    ));
                }
                if (persisted == null) {
                    persisted = poiService.upsertFromAmapPoi(city, category, matched);
                }
            } catch (Exception ex) {
                log.debug("[GuideImport] 自动入库活水知识库 POI {} 跳过: {}", matched.name(), ex.getMessage());
            }
        }

        Double lng = matched.location() != null && matched.location().available() ? matched.location().longitude() : null;
        Double lat = matched.location() != null && matched.location().available() ? matched.location().latitude() : null;
        double rating = parseRating(matched.rating());
        Integer refPrice;
        if (PoiService.CAT_ATTRACTION.equals(category)) {
            refPrice = null;
        } else {
            refPrice = persisted != null && persisted.getRefPrice() != null
                ? persisted.getRefPrice().intValue()
                : matched.safeCostInt(estimateNonAttractionPrice(category));
        }
        String openTime = persisted != null && !isBlank(persisted.getOpenTime())
            ? persisted.getOpenTime()
            : (!isBlank(matched.openTimeToday()) ? matched.openTimeToday() : "09:00-18:00");
        String imageUrl = !isBlank(matched.photoUrl())
            ? matched.photoUrl()
            : (persisted != null && persisted.getImageUrl() != null ? persisted.getImageUrl() : "");
        String tags = persisted != null && persisted.getTags() != null
            ? persisted.getTags()
            : (matched.tag() == null ? "" : matched.tag());

        return new ExtractedPlaceVO(
            city,
            rawName,
            matched.name(),
            persisted != null ? persisted.getCategory() : category,
            matched.address() == null ? "" : matched.address(),
            lng,
            lat,
            rating,
            refPrice,
            openTime,
            imageUrl,
            persisted != null ? persisted.getId() : null,
            matched.amapId() == null ? "" : matched.amapId(),
            tags,
            lng != null && lat != null
        );
    }

    private List<CandidatePlace> deduplicateCandidates(List<CandidatePlace> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        Map<String, CandidatePlace> unique = new LinkedHashMap<>();
        for (CandidatePlace item : list) {
            if (item == null || isBlank(item.name())) {
                continue;
            }
            String clean = cleanPlaceToken(item.name());
            if (!isValidPlaceName(clean)) {
                continue;
            }
            unique.putIfAbsent(clean.toLowerCase(Locale.ROOT),
                new CandidatePlace(clean, normalizeCategory(item.category(), clean), item.dayIndex()));
            if (unique.size() >= MAX_EXTRACTED_PLACES) {
                break;
            }
        }
        return new ArrayList<>(unique.values());
    }

    private String detectCityFromText(String text) {
        for (String city : KNOWN_CITIES) {
            if (text.contains(city)) {
                return city;
            }
        }
        return "";
    }

    private int inferDaysFromText(String text, int placeCount) {
        int maxHeaderDay = 0;
        Matcher header = DAY_HEADER_PATTERN.matcher(text);
        while (header.find()) {
            String num = header.group(1) != null ? header.group(1) : header.group(2);
            if (num != null) {
                maxHeaderDay = Math.max(maxHeaderDay, Integer.parseInt(num));
            }
        }
        if (maxHeaderDay >= 1) {
            return Math.min(maxHeaderDay, 14);
        }
        Matcher count = DAY_COUNT_PATTERN.matcher(text);
        if (count.find()) {
            return Math.max(1, Math.min(Integer.parseInt(count.group(1)), 14));
        }
        return Math.max(1, Math.min(5, (int) Math.ceil(Math.max(1, placeCount) / 3.0)));
    }

    private String cleanPlaceToken(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim()
            .replaceAll("[（(][^）)]{0,24}[）)]", "")
            .replaceAll("^(?:上午|下午|晚上|中午|早餐|午餐|晚餐|夜宵|打卡|推荐|必去|住宿|入住)[:：\\s]*", "")
            .replaceAll("[。！!？?~～]+$", "")
            .trim();
        if (s.length() > 20) {
            s = s.substring(0, 20).trim();
        }
        return s;
    }

    private boolean isValidPlaceName(String token) {
        if (token == null || token.length() < 2 || token.length() > 20) {
            return false;
        }
        if (token.endsWith(":") || token.endsWith("：") || token.contains("！") || token.contains("!")) {
            return false;
        }
        List<String> exactNoise = List.of(
            "攻略", "总结", "行程", "路线", "交通", "预算", "地铁", "公交", "打车",
            "出发", "返程", "休息", "自由活动", "午餐", "晚餐", "早餐", "注意事项", "贴士"
        );
        if (exactNoise.stream().anyMatch(token::equals)) {
            return false;
        }
        List<String> headerHints = List.of("攻略", "路线", "行程", "不绕路", "不走回头路", "保姆级", "照着走");
        return headerHints.stream().noneMatch(token::contains);
    }

    private String inferCategory(String name) {
        if (name.contains("酒店") || name.contains("民宿") || name.contains("宾馆") || name.contains("客栈")) {
            return PoiService.CAT_HOTEL;
        }
        if (name.contains("餐厅") || name.contains("饭店") || name.contains("火锅") || name.contains("小吃")
            || name.contains("面馆") || name.contains("烧烤") || name.contains("烤肉") || name.contains("茶馆")
            || name.contains("泡馍") || name.contains("夜市") || name.contains("美食")) {
            return PoiService.CAT_RESTAURANT;
        }
        return PoiService.CAT_ATTRACTION;
    }

    private String normalizeCategory(String category, String name) {
        if (isBlank(category)) {
            return inferCategory(name);
        }
        String upper = category.trim().toUpperCase(Locale.ROOT);
        if (PoiService.CAT_HOTEL.equals(upper) || PoiService.CAT_RESTAURANT.equals(upper) || PoiService.CAT_ATTRACTION.equals(upper)) {
            return upper;
        }
        return inferCategory(name);
    }

    private String cleanCity(String city) {
        String s = city == null ? "" : city.trim();
        if (s.endsWith("市") && s.length() >= 3) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private List<ExtractedPlaceVO> enrichAttractionTickets(String city, List<ExtractedPlaceVO> resolved) {
        if (resolved == null || resolved.isEmpty()) {
            return List.of();
        }
        List<MapPoi> attractionPois = new ArrayList<>();
        for (ExtractedPlaceVO vo : resolved) {
            if (vo != null && PoiService.CAT_ATTRACTION.equals(vo.category())) {
                attractionPois.add(new MapPoi(vo.name(), vo.address(), null, vo.tags(), "", "", vo.openTime()));
            }
        }
        Map<String, LiveTravelFactService.SpotFact> liveFacts = Map.of();
        if (!attractionPois.isEmpty() && liveTravelFactService != null) {
            try {
                liveFacts = liveTravelFactService.enrichAttractions(city, attractionPois, LocalDate.now());
            } catch (Exception ex) {
                log.warn("[GuideImport] 景点联网核价失败 city={} reason={}", city, ex.getMessage());
            }
        }
        List<ExtractedPlaceVO> out = new ArrayList<>(resolved.size());
        for (ExtractedPlaceVO vo : resolved) {
            if (vo == null || !PoiService.CAT_ATTRACTION.equals(vo.category())) {
                out.add(vo);
                continue;
            }
            LiveTravelFactService.SpotFact resolvedFact = LiveTravelFactService.resolveAttractionPricing(
                vo.name(), vo.tags(), liveFacts.get(vo.name()));
            String openTime = !isBlank(vo.openTime()) ? vo.openTime() : resolvedFact.openHours();
            out.add(new ExtractedPlaceVO(
                vo.city(), vo.rawName(), vo.name(), vo.category(), vo.address(),
                vo.longitude(), vo.latitude(), vo.rating(),
                resolvedFact.ticketPrice(),
                openTime, vo.imageUrl(), vo.localPoiId(), vo.amapId(), vo.tags(), vo.verified(),
                resolvedFact.safePriceType(), resolvedFact.priceNote(),
                resolvedFact.officialChannel(), resolvedFact.verifiedAt()
            ));
        }
        return out;
    }

    private int estimateNonAttractionPrice(String category) {
        if (PoiService.CAT_HOTEL.equals(category)) {
            return 380;
        }
        if (PoiService.CAT_RESTAURANT.equals(category)) {
            return 85;
        }
        return 0;
    }

    private double parseRating(String rating) {
        try {
            double v = Double.parseDouble(rating);
            return v > 0 && v <= 5 ? v : 4.6;
        } catch (Exception ignored) {
            return 4.6;
        }
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private TripQualityReview evaluateImportedGuide(
        String city,
        int suggestedDays,
        List<CandidatePlace> candidates,
        List<ExtractedPlaceVO> resolved
    ) {
        TripPlanQualityEvaluator evaluator = qualityEvaluator != null ? qualityEvaluator : new TripPlanQualityEvaluator();
        int totalDays = Math.max(1, Math.min(14, suggestedDays));
        LocalDate start = LocalDate.now().plusDays(1);
        List<List<ExtractedPlaceVO>> buckets = new ArrayList<>();
        for (int i = 0; i < totalDays; i++) {
            buckets.add(new ArrayList<>());
        }
        for (int i = 0; i < resolved.size(); i++) {
            ExtractedPlaceVO vo = resolved.get(i);
            Integer taggedDay = i < candidates.size() ? candidates.get(i).dayIndex() : null;
            int dayIdx = taggedDay != null && taggedDay >= 0 && taggedDay < totalDays
                ? taggedDay
                : (i * totalDays) / Math.max(1, resolved.size());
            buckets.get(dayIdx).add(vo);
        }

        List<DayPlan> dayPlans = new ArrayList<>();
        int totalTickets = 0;
        int unverifiedTicketCount = 0;
        int totalHotels = 0;
        int totalMeals = 0;
        for (int d = 0; d < totalDays; d++) {
            List<Attraction> attrs = new ArrayList<>();
            List<Meal> meals = new ArrayList<>();
            Hotel hotel = null;
            for (ExtractedPlaceVO vo : buckets.get(d)) {
                Location loc = vo.longitude() != null && vo.latitude() != null
                    ? new Location(vo.longitude(), vo.latitude()) : null;
                if (PoiService.CAT_HOTEL.equals(vo.category()) && hotel == null) {
                    int price = vo.refPrice() == null ? 380 : Math.max(0, vo.refPrice());
                    hotel = new Hotel(vo.name(), vo.address(), loc, "¥" + price + "/晚",
                        String.valueOf(vo.rating() == null ? 4.6 : vo.rating()), "", "中端舒适", price, vo.imageUrl());
                    totalHotels += price;
                } else if (PoiService.CAT_RESTAURANT.equals(vo.category())) {
                    int price = vo.refPrice() == null ? 85 : Math.max(0, vo.refPrice());
                    String mealType = meals.isEmpty() ? "lunch" : "dinner";
                    meals.add(new Meal(mealType, vo.name(), vo.address(), loc, "", price, vo.imageUrl()));
                    totalMeals += price;
                } else {
                    Integer ticketPrice = vo.refPrice();
                    String priceType = vo.priceType() == null || vo.priceType().isBlank()
                        ? (ticketPrice == null ? "unknown" : (ticketPrice == 0 ? "free" : "fixed"))
                        : vo.priceType();
                    String priceSource = "unknown".equals(priceType) || ticketPrice == null
                        ? "unknown"
                        : (vo.verifiedAt() != null && !vo.verifiedAt().isBlank() ? "web_live" : "free_rule");
                    attrs.add(new Attraction(
                        vo.name(), vo.address(), loc, 120, "", "景点",
                        vo.rating() == null ? 4.6 : vo.rating(), vo.imageUrl(), ticketPrice,
                        "", "", null, vo.openTime(), "",
                        priceSource, "free_reservation".equals(priceType) ? Boolean.TRUE : null, "", "",
                        priceType,
                        vo.priceNote() == null ? "" : vo.priceNote(),
                        vo.officialChannel() == null ? "" : vo.officialChannel(),
                        vo.verifiedAt() == null ? "" : vo.verifiedAt()
                    ));
                    if (ticketPrice == null || "unknown".equals(priceType)) {
                        unverifiedTicketCount++;
                    } else {
                        totalTickets += ticketPrice;
                    }
                }
            }
            if (hotel == null) {
                totalHotels += 320;
            }
            dayPlans.add(new DayPlan(
                start.plusDays(d).toString(), d, city, false, "", "攻略提取路线",
                "公共交通", "中端舒适", hotel, attrs, meals
            ));
        }

        int totalTrans = totalDays * 40;
        Budget budget = new Budget(totalTickets, totalHotels, totalMeals, totalTrans, 0,
            totalTickets + totalHotels + totalMeals + totalTrans, unverifiedTicketCount);
        TripPlan preview = new TripPlan(
            city, List.of(city), start.toString(), start.plusDays(totalDays - 1L).toString(),
            dayPlans, List.of(), "", budget, "transit", city + "攻略提取", List.of()
        );
        return evaluator.evaluate(preview, null, "中端舒适");
    }

    public record CandidatePlace(String name, String category, Integer dayIndex) {
        public CandidatePlace(String name, String category) {
            this(name, category, null);
        }
    }

    public record ExtractionDraft(
        String city,
        Integer suggestedDays,
        String summary,
        List<CandidatePlace> places
    ) {
    }
}
