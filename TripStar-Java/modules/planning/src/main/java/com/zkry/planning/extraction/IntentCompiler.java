package com.zkry.planning.extraction;

import com.zkry.ai.agent.TripstarAgent;
import com.zkry.ai.security.PromptSecurityGuard;
import com.zkry.ai.service.AiStructuredOutputService;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.trip.dto.CustomActivityIntent;
import com.zkry.trip.dto.UserConstraints;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 意图编译器：把用户自由文本（notes / must_see / avoid）编译为机器可执行的结构化 {@link UserConstraints}。
 *
 * <p>采用「确定性高覆盖解析 + 可选轻量快速模型语义补齐」双层机制：
 * 1. 确定性规则毫秒级提取作息时间（起床/回酒店）、多业态活动（酒吧/清吧/咖啡/SPA/旅拍/夜市等及高德分类码）、
 *    忌口、步速、住宿位置偏好与氛围词；
 * 2. 若输入文本含未覆盖的复杂长句且 AI 可用，可选调轻量模型补齐隐式约束（≤4.5s 超时，失败静默降级）。
 */
@Component
public class IntentCompiler {

    private static final Logger log = LoggerFactory.getLogger(IntentCompiler.class);
    private static final Duration LLM_TIMEOUT = Duration.ofMillis(4500);

    // 匹配「晚上11点回/睡/回酒店」「23:00回去」「23点半睡」「凌晨1点回」
    private static final Pattern END_TIME_PATTERN = Pattern.compile(
        "(?:晚上|晚间|夜里|夜间|半夜|凌晨|最晚|大概|约|直到|玩到|到)?\\s*(凌晨|晚上|晚)?\\s*"
            + "(\\d{1,2}|十[一二]?|九|十|八|七|十二|十一|一|二)"
            + "(?:\\s*[:：点时]\\s*(\\d{1,2}|半|一刻|三刻)?)?"
            + "\\s*(?:左右|之前|前|再|才)?\\s*(?:回酒店|回去|回住处|回房|回|睡觉|睡|休息|结束)"
    );

    // 匹配「10点出发/出门/起床」「上午10:30开始」「不早起」
    private static final Pattern START_TIME_PATTERN = Pattern.compile(
        "(?:早上|上午|每天|大概|约|最早)?\\s*"
            + "(\\d{1,2}|十[一二]?|九|十|八|七|十一|十二)"
            + "(?:\\s*[:：点时]\\s*(\\d{1,2}|半)?)?"
            + "\\s*(?:左右|以后|之后|再|才)?\\s*(?:出发|出门|起床|开始|起)"
    );

    // 提取「去/到/打卡 + 具体店名 + 喝咖啡/喝酒/吃饭/逛街」中的具名店铺（如「想去香蜜湖的银勺喝咖啡」->「香蜜湖银勺」「银勺」）
    private static final Pattern NAMED_VENUE_BEFORE_ACTION = Pattern.compile(
        "(?:想去|要去|去|到|打卡)([\\u4e00-\\u9fa5A-Za-z0-9·]{2,14}?)(?:喝咖啡|喝下午茶|喝茶|喝酒|微醺|逛街|购物|吃|逛)"
    );
    private static final Pattern DAY_INDEX_PATTERN = Pattern.compile(
        "(?:第\\s*([1-9一二三四五六七八九])\\s*[天日]|Day\\s*([1-9]))", Pattern.CASE_INSENSITIVE
    );

    private static final List<ActivityRule> ACTIVITY_RULES = List.of(
        new ActivityRule(
            "nightlife",
            "late_night",
            "080304|080306",
            List.of("酒吧", "清吧", "小酒馆", "酒馆", "微醺", "喝酒", "精酿", "鸡尾酒", "Livehouse", "livehouse", "爵士吧", "威士忌", "夜生活", "夜店"),
            List.of("清吧", "酒吧", "小酒馆", "精酿酒吧")
        ),
        new ActivityRule(
            "cafe",
            "afternoon",
            "050500|050600",
            List.of("咖啡", "喝咖啡", "下午茶", "茶馆", "茶室", "围炉煮茶", "手冲", "甜品店", "饮茶"),
            List.of("咖啡馆", "精品咖啡", "茶馆")
        ),
        new ActivityRule(
            "experience",
            "any",
            "080300|080600|071400|080100",
            List.of("SPA", "spa", "按摩", "足疗", "温泉", "泡汤", "汤泉", "洗浴", "汗蒸", "汉服", "旅拍", "写真", "手作", "陶艺", "DIY", "密室", "剧本杀", "相声", "脱口秀", "话剧", "音乐会", "演唱会", "戏剧", "采耳"),
            List.of()
        ),
        new ActivityRule(
            "food_special",
            "evening",
            "050000|050100|050400",
            List.of("夜市", "大排档", "宵夜", "夜宵", "早茶", "火锅", "串串", "烧烤", "小龙虾", "海鲜", "本帮菜", "杭帮菜", "粤菜", "私房菜", "老字号"),
            List.of()
        ),
        new ActivityRule(
            "shopping",
            "afternoon",
            "060100|060101|060102|060400|061000",
            List.of("商场", "逛商场", "购物中心", "逛街", "购物", "血拼", "买手店", "市集", "创意园",
                "奥莱", "奥特莱斯", "免税店", "潮牌", "中古", "文创店", "书店", "百货",
                "kkone", "kk one", "kkmall", "kk mall", "卓悦汇", "卓悦中心", "壹方城", "壹方天地",
                "万象城", "万象天地", "万象汇", "海岸城", "cocopark", "coco park", "益田假日",
                "大悦城", "太古里", "太古汇", "合生汇", "skp", "ifs", "国金中心", "银泰", "in77",
                "来福士", "龙湖天街", "万达广场", "吾悦广场", "正佳广场", "k11", "恒隆广场", "apm", "荟聚"),
            List.of("购物中心", "热门商场", "步行街")
        )
    );

    private static final List<String> NAMED_MALL_KEYWORDS = List.of(
        "kkone", "kk one", "kkmall", "kk mall", "卓悦汇", "卓悦中心", "壹方城", "壹方天地",
        "万象城", "万象天地", "万象汇", "海岸城", "cocopark", "coco park", "益田假日",
        "大悦城", "太古里", "太古汇", "合生汇", "skp", "ifs", "国金中心", "银泰", "in77",
        "来福士", "龙湖天街", "万达广场", "吾悦广场", "正佳广场", "k11", "恒隆广场", "apm", "荟聚"
    );

    private static final List<String> DIETARY_PATTERNS = List.of(
        "不吃辣", "不能吃辣", "少辣", "微辣", "清淡", "不吃海鲜", "海鲜过敏",
        "清真", "素食", "不吃素", "不吃香菜", "不吃葱姜蒜", "不吃牛羊肉", "不吃猪肉", "忌口"
    );

    private static final List<String> VIBE_PATTERNS = List.of(
        "小众", "出片", "拍照", "网红", "地道", "本地人", "人少", "安静", "浪漫", "情侣",
        "微醺", "烟火气", "文艺", "复古", "二次元", "慢节奏", "松弛", "深度游"
    );

    private static final Pattern LOCATION_PREF_PATTERN = Pattern.compile(
        "(?:住|住宿|酒店)(?:在|选在|靠近|安排在)?([\\u4e00-\\u9fa5A-Za-z0-9]{2,10}(?:附近|周边|旁边|边上|边|站|商圈|景区|江边|湖边|海边))"
    );

    private final AiStructuredOutputService structuredOutputService;

    public IntentCompiler() {
        this(null);
    }

    @Autowired
    public IntentCompiler(@Autowired(required = false) AiStructuredOutputService structuredOutputService) {
        this.structuredOutputService = structuredOutputService;
    }

    /** 编译需求中的自然语言，返回带结构化约束的新 {@link TripRequirements}。 */
    public TripRequirements compileAndAttach(TripRequirements requirements) {
        if (requirements == null) {
            return null;
        }
        UserConstraints compiled = compile(requirements);
        return requirements.withConstraints(compiled);
    }

    public UserConstraints compile(TripRequirements requirements) {
        if (requirements == null) {
            return UserConstraints.empty();
        }
        String rawText = buildInputText(requirements);
        UserConstraints ruleBased = compileDeterministic(rawText, requirements.safeAvoid());
        if (rawText.isBlank()) {
            return ruleBased;
        }
        // 当存在较长自然语言且 AI 可用时，若规则未覆盖自定义活动或时间，可选调快速模型补充语义约束
        boolean needLlmEnrich = structuredOutputService != null
            && rawText.length() >= 14
            && shouldInvokeLlm(rawText, ruleBased);
        if (!needLlmEnrich) {
            return ruleBased;
        }
        Optional<UserConstraints> llmResult = callLlmCompiler(rawText);
        if (llmResult.isEmpty()) {
            return ruleBased;
        }
        return mergeConstraints(ruleBased, llmResult.get());
    }

    /** 纯确定性编译器（毫秒级、零外部依赖，单测直接验证）。 */
    public UserConstraints compileDeterministic(String rawText) {
        return compileDeterministic(rawText, List.of());
    }

    public UserConstraints compileDeterministic(String rawText, List<String> existingAvoid) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.isBlank() && (existingAvoid == null || existingAvoid.isEmpty())) {
            return UserConstraints.empty();
        }

        String dayStart = extractDayStart(text);
        String dayEnd = extractDayEnd(text);
        List<CustomActivityIntent> activities = extractCustomActivities(text);
        List<String> dietary = extractMatches(text, DIETARY_PATTERNS);
        List<String> vibes = extractMatches(text, VIBE_PATTERNS);

        boolean allowLateNight = activities.stream().anyMatch(CustomActivityIntent::isLateNight)
            || text.contains("夜猫子") || text.contains("晚睡") || text.contains("夜生活") || text.contains("宵夜");
        Integer parsedEnd = UserConstraints.parseMinuteOfDay(dayEnd, true);
        if (parsedEnd != null && parsedEnd >= 22 * 60) {
            allowLateNight = true;
        }
        if (dayEnd.isBlank() && allowLateNight) {
            // 用户明确要夜生活/酒吧但未写具体回酒店时间，放宽默认门禁至 23:00
            dayEnd = "23:00";
        }

        String paceOverride = "";
        Integer maxWalkKm = null;
        if (containsAny(text, "少走路", "不想走太多", "少走点", "慢节奏", "轻松", "躺平", "睡懒觉", "不赶路", "带爸妈", "带老人", "带娃", "带小孩", "行动不便")) {
            paceOverride = "relaxed";
            if (containsAny(text, "少走路", "不想走太多", "少走点", "带爸妈", "带老人", "行动不便")) {
                maxWalkKm = 5;
            }
        } else if (containsAny(text, "特种兵", "紧凑", "暴走", "多打卡", "高强度", "行程满一点")) {
            paceOverride = "intense";
        }

        String locPref = extractLocationPref(text);

        LinkedHashSet<String> avoids = new LinkedHashSet<>();
        if (existingAvoid != null) {
            existingAvoid.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).forEach(avoids::add);
        }
        extractAvoidClauses(text, avoids);

        return new UserConstraints(
            dayStart,
            dayEnd,
            allowLateNight,
            List.copyOf(activities),
            List.copyOf(dietary),
            paceOverride,
            maxWalkKm,
            locPref,
            List.copyOf(vibes),
            List.copyOf(avoids)
        );
    }

    private String extractDayStart(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = START_TIME_PATTERN.matcher(text);
        if (m.find()) {
            Integer hour = parseHourToken(m.group(1));
            if (hour != null && hour >= 6 && hour <= 14) {
                int min = parseMinuteToken(m.group(2));
                return String.format("%02d:%02d", hour, min);
            }
        }
        if (containsAny(text, "睡懒觉", "自然醒", "不早起", "晚起", "晚点出发")) {
            return "10:30";
        }
        if (containsAny(text, "早起", "早点出发", "看日出")) {
            return "08:00";
        }
        return "";
    }

    private String extractDayEnd(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = END_TIME_PATTERN.matcher(text);
        if (m.find()) {
            String period = m.group(1) == null ? "" : m.group(1);
            Integer hour = parseHourToken(m.group(2));
            if (hour != null) {
                int min = parseMinuteToken(m.group(3));
                int resolvedHour = resolveEveningHour(hour, period);
                if (resolvedHour >= 18 && resolvedHour <= 26) {
                    int normHour = resolvedHour % 24;
                    return String.format("%02d:%02d", normHour, min);
                }
            }
        }
        if (containsAny(text, "早点回酒店", "早睡", "晚上早回")) {
            return "20:00";
        }
        return "";
    }

    private List<CustomActivityIntent> extractCustomActivities(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] clauses = text.split("[,，。；;\\n\\r!！?？]+");
        Map<String, CustomActivityIntent> byKey = new LinkedHashMap<>();

        for (String clause : clauses) {
            String trimmed = clause.trim();
            if (trimmed.isBlank() || isNegatedClause(trimmed)) {
                continue;
            }
            Integer dayIdx = extractDayIndex(trimmed);
            String lowerClause = trimmed.toLowerCase();

            // 需求 12：支持一句话里同时点名多个具体商场（如「深圳的 kkone、卓悦汇、壹方城」），逐个保留避免被去重吞并
            boolean matchedNamedMall = false;
            for (String mall : NAMED_MALL_KEYWORDS) {
                if (lowerClause.contains(mall)) {
                    String canonical = canonicalMallName(mall);
                    String slot = inferTimeSlot(trimmed, "afternoon");
                    String dedupKey = "shopping:mall:" + canonical.toLowerCase();
                    byKey.putIfAbsent(dedupKey, new CustomActivityIntent(
                        "shopping",
                        canonical,
                        slot,
                        dayIdx,
                        true,
                        "060100|060101|060102|060400",
                        List.of(canonical)
                    ));
                    matchedNamedMall = true;
                }
            }

            for (ActivityRule rule : ACTIVITY_RULES) {
                if ("shopping".equals(rule.kind()) && matchedNamedMall) {
                    continue;
                }
                for (String trigger : rule.triggers()) {
                    if (lowerClause.contains(trigger.toLowerCase())) {
                        String slot = inferTimeSlot(trimmed, rule.defaultSlot());
                        List<String> searchKws = buildSearchKeywords(trigger, rule);
                        String keyword = trigger;
                        // 若同一分句里明确指出了具体店名（如「想去香蜜湖的银勺喝咖啡」），把具体店名提升为首要检索词与强验收目标
                        String specificVenue = extractSpecificVenue(trimmed);
                        if (!specificVenue.isBlank()) {
                            keyword = specificVenue;
                            LinkedHashSet<String> prioritized = new LinkedHashSet<>();
                            prioritized.add(specificVenue);
                            String shortName = stripRegionPrefix(specificVenue);
                            if (!shortName.isBlank() && !shortName.equals(specificVenue)) {
                                prioritized.add(shortName);
                            }
                            prioritized.addAll(searchKws);
                            searchKws = List.copyOf(prioritized);
                        }
                        String dedupKey = rule.kind() + ":" + (dayIdx == null ? "any" : dayIdx)
                            + (specificVenue.isBlank() ? "" : ":" + specificVenue);
                        byKey.putIfAbsent(dedupKey, new CustomActivityIntent(
                            rule.kind(),
                            keyword,
                            slot,
                            dayIdx,
                            true,
                            rule.amapTypes(),
                            searchKws
                        ));
                        break;
                    }
                }
            }
        }
        return List.copyOf(byKey.values());
    }

    private static String extractSpecificVenue(String clause) {
        if (clause == null || clause.isBlank()) return "";
        Matcher m = NAMED_VENUE_BEFORE_ACTION.matcher(clause);
        if (!m.find()) return "";
        String raw = m.group(1)
            .replaceAll("^(一下|一个|一家|那家|这家|附近的|旁边的|市中心的|深圳的|杭州的|北京的|上海的|成都的|西安的|南京的)", "")
            .replace("的", " ")
            .trim();
        if (raw.length() < 2) return "";
        if (List.of("酒吧", "清吧", "咖啡", "咖啡馆", "商场", "购物中心", "夜市", "海边", "附近", "那里", "这里").contains(raw)) {
            return "";
        }
        return raw;
    }

    private static String stripRegionPrefix(String venue) {
        if (venue == null) return "";
        String[] parts = venue.trim().split("\\s+");
        if (parts.length >= 2 && parts[parts.length - 1].length() >= 2) {
            return parts[parts.length - 1];
        }
        return venue.trim();
    }

    private static String canonicalMallName(String lowerMall) {
        return switch (lowerMall) {
            case "kkone", "kk one" -> "KK ONE";
            case "kkmall", "kk mall" -> "KK MALL";
            case "cocopark", "coco park" -> "COCO Park";
            case "skp" -> "SKP";
            case "ifs" -> "IFS";
            case "k11" -> "K11";
            case "apm" -> "APM";
            default -> lowerMall;
        };
    }

    private boolean isNegatedClause(String clause) {
        return clause.contains("不去") || clause.contains("不要去") || clause.contains("不想去")
            || clause.contains("避开") || clause.contains("不要安排") || clause.contains("别去")
            || clause.contains("别安排") || clause.contains("不喝") || clause.contains("不逛");
    }

    private String inferTimeSlot(String clause, String defaultSlot) {
        if (containsAny(clause, "深夜", "半夜", "宵夜", "夜宵", "微醺", "酒吧", "清吧", "小酒馆", "Livehouse", "livehouse")) {
            return "late_night";
        }
        if (containsAny(clause, "晚上", "晚间", "夜晚", "夜景", "夜市")) {
            return "nightlife".equals(defaultSlot) ? "late_night" : "evening";
        }
        if (containsAny(clause, "下午", "午后", "下午茶")) {
            return "afternoon";
        }
        if (containsAny(clause, "上午", "早上", "早晨", "早茶")) {
            return "morning";
        }
        return defaultSlot;
    }

    private List<String> buildSearchKeywords(String matchedTrigger, ActivityRule rule) {
        LinkedHashSet<String> kws = new LinkedHashSet<>();
        if (!"喝酒".equals(matchedTrigger) && !"微醺".equals(matchedTrigger) && !"夜生活".equals(matchedTrigger)) {
            kws.add(matchedTrigger);
        }
        kws.addAll(rule.defaultSearchKeywords());
        if (kws.isEmpty()) {
            kws.add(matchedTrigger);
        }
        return List.copyOf(kws);
    }

    private Integer extractDayIndex(String clause) {
        Matcher m = DAY_INDEX_PATTERN.matcher(clause);
        if (!m.find()) {
            return null;
        }
        String token = m.group(1) != null ? m.group(1) : m.group(2);
        Integer num = parseHourToken(token);
        return num != null && num >= 1 && num <= 15 ? num - 1 : null;
    }

    private String extractLocationPref(String text) {
        Matcher m = LOCATION_PREF_PATTERN.matcher(text);
        if (m.find()) {
            return m.group(1).trim();
        }
        if (text.contains("地铁站附近") || text.contains("近地铁") || text.contains("地铁口")) {
            return "地铁站附近";
        }
        return "";
    }

    private void extractAvoidClauses(String text, LinkedHashSet<String> out) {
        Pattern avoidPat = Pattern.compile("(?:避开|不去|不要去|不想去|别安排)([\\u4e00-\\u9fa5A-Za-z0-9]{2,10})");
        Matcher m = avoidPat.matcher(text);
        while (m.find()) {
            String target = m.group(1).trim();
            if (!target.isBlank() && !target.startsWith("太") && !target.equals("早起")) {
                out.add(target);
            }
        }
    }

    private List<String> extractMatches(String text, List<String> patterns) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (String p : patterns) {
            if (text.contains(p)) {
                found.add(p);
            }
        }
        return List.copyOf(found);
    }

    private boolean shouldInvokeLlm(String rawText, UserConstraints ruleBased) {
        // 如果规则已经提取出作息或自定义活动，仅在文本仍很长（含多重复杂偏好）时补充调用
        if (!ruleBased.isEmpty() && rawText.length() < 45) {
            return false;
        }
        return true;
    }

    private Optional<UserConstraints> callLlmCompiler(String rawText) {
        try {
            String baseSystem = """
                你是旅行需求意图编译器。请把用户的自然语言旅行要求精准翻译为 JSON 结构化约束。
                规则：
                1. 只提取用户明确表达的约束，不要臆造。
                2. preferred_day_start / preferred_day_end 必须为 HH:mm 格式（例如 "10:30"、"23:00"），未提及填空字符串 ""。
                3. 若用户提到酒吧/清吧/喝酒/Livehouse，必须填入 custom_activities，kind="nightlife"，time_slot="late_night"，amap_types="080304|080306"，must_include=true，不要误判成酒店或正餐。
                4. 若用户提到咖啡/下午茶/茶室，kind="cafe"，time_slot="afternoon"，amap_types="050500|050600"。
                5. 若用户提到 SPA/温泉/旅拍/汉服/手作/相声/话剧等，kind="experience"。
                6. 仅输出符合 schema 的纯 JSON。
                """ + "\n" + PromptSecurityGuard.DATA_ISOLATION_POLICY;
            String system = AiStructuredOutputService.composeStableSystemPrompt(
                baseSystem, structuredOutputService.format(UserConstraints.class));
            String user = "用户要求：\n"
                + PromptSecurityGuard.wrapUntrustedUserInput("user_notes", rawText);
            return structuredOutputService.callDirectForObjectFast(
                TripstarAgent.GUIDE_EXTRACTION,
                UserConstraints.class,
                system,
                user,
                "intent-compiler",
                0.1,
                LLM_TIMEOUT
            );
        } catch (Exception ex) {
            log.debug("[IntentCompiler] 轻量模型补齐跳过，沿用确定性解析 reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    private UserConstraints mergeConstraints(UserConstraints rule, UserConstraints llm) {
        if (llm == null || llm.isEmpty()) {
            return rule;
        }
        String dayStart = !rule.safePreferredDayStart().isBlank()
            ? rule.safePreferredDayStart()
            : (llm.preferredDayStartMinute() != null ? llm.safePreferredDayStart() : "");
        String dayEnd = !rule.safePreferredDayEnd().isBlank()
            ? rule.safePreferredDayEnd()
            : (llm.preferredDayEndMinute() != null ? llm.safePreferredDayEnd() : "");
        boolean allowLateNight = rule.allow_late_night() || llm.allow_late_night();

        Map<String, CustomActivityIntent> mergedActivities = new LinkedHashMap<>();
        for (CustomActivityIntent a : rule.safeCustomActivities()) {
            mergedActivities.put(a.safeKind() + ":" + a.safeKeyword(), a);
        }
        for (CustomActivityIntent a : llm.safeCustomActivities()) {
            if (a == null || a.safeKeyword().isBlank()) continue;
            boolean sameKindPresent = mergedActivities.values().stream()
                .anyMatch(existing -> existing.safeKind().equals(a.safeKind()));
            if (!sameKindPresent) {
                String amapTypes = a.safeAmapTypes().isBlank() ? defaultAmapTypesForKind(a.safeKind()) : a.safeAmapTypes();
                List<String> kws = a.safeSearchKeywords().isEmpty() ? List.of(a.safeKeyword()) : a.safeSearchKeywords();
                mergedActivities.put(a.safeKind() + ":" + a.safeKeyword(), new CustomActivityIntent(
                    a.safeKind(), a.safeKeyword(), a.safeTimeSlot(), a.day_index(), a.must_include(), amapTypes, kws
                ));
            }
        }
        if (dayEnd.isBlank() && (allowLateNight || mergedActivities.values().stream().anyMatch(CustomActivityIntent::isLateNight))) {
            dayEnd = "23:00";
            allowLateNight = true;
        }
        String pace = !rule.safePaceOverride().isBlank() ? rule.safePaceOverride() : llm.safePaceOverride();
        Integer walkKm = rule.max_walking_km_per_day() != null ? rule.max_walking_km_per_day() : llm.max_walking_km_per_day();
        String locPref = !rule.safeAccommodationLocationPref().isBlank()
            ? rule.safeAccommodationLocationPref()
            : llm.safeAccommodationLocationPref();

        return new UserConstraints(
            dayStart,
            dayEnd,
            allowLateNight,
            List.copyOf(mergedActivities.values()),
            mergeLists(rule.safeDietaryRestrictions(), llm.safeDietaryRestrictions()),
            pace,
            walkKm,
            locPref,
            mergeLists(rule.safeVibePreferences(), llm.safeVibePreferences()),
            mergeLists(rule.safeAvoidKeywords(), llm.safeAvoidKeywords())
        );
    }

    private String defaultAmapTypesForKind(String kind) {
        return switch (kind) {
            case "nightlife" -> "080304|080306";
            case "cafe" -> "050500|050600";
            case "experience" -> "080300|080600|071400";
            case "food_special" -> "050000";
            case "shopping" -> "060100|060400";
            default -> "110000";
        };
    }

    private List<String> mergeLists(List<String> a, List<String> b) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (a != null) a.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).forEach(out::add);
        if (b != null) b.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).forEach(out::add);
        return List.copyOf(out);
    }

    private String buildInputText(TripRequirements requirements) {
        StringBuilder sb = new StringBuilder();
        if (!requirements.safeNotes().isBlank()) {
            sb.append(requirements.safeNotes());
        }
        if (!requirements.safeMustSee().isEmpty()) {
            if (!sb.isEmpty()) sb.append("；");
            sb.append(String.join("，", requirements.safeMustSee()));
        }
        return sb.toString().trim();
    }

    private static int resolveEveningHour(int hour, String period) {
        if (period.contains("凌晨")) {
            return hour <= 3 ? 24 + hour : hour;
        }
        if (hour == 0) {
            return 24;
        }
        if (hour >= 1 && hour <= 3) {
            return 24 + hour;
        }
        if (hour >= 7 && hour <= 12) {
            return hour + 12;
        }
        return hour;
    }

    private static Integer parseHourToken(String token) {
        if (token == null || token.isBlank()) return null;
        return switch (token.trim()) {
            case "一" -> 1;
            case "二" -> 2;
            case "三" -> 3;
            case "四" -> 4;
            case "五" -> 5;
            case "六" -> 6;
            case "七" -> 7;
            case "八" -> 8;
            case "九" -> 9;
            case "十" -> 10;
            case "十一" -> 11;
            case "十二" -> 12;
            default -> {
                try {
                    yield Integer.parseInt(token.trim());
                } catch (NumberFormatException ex) {
                    yield null;
                }
            }
        };
    }

    private static int parseMinuteToken(String token) {
        if (token == null || token.isBlank()) return 0;
        return switch (token.trim()) {
            case "半" -> 30;
            case "一刻" -> 15;
            case "三刻" -> 45;
            default -> {
                try {
                    int m = Integer.parseInt(token.trim());
                    yield (m >= 0 && m < 60) ? m : 0;
                } catch (NumberFormatException ex) {
                    yield 0;
                }
            }
        };
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private record ActivityRule(
        String kind,
        String defaultSlot,
        String amapTypes,
        List<String> triggers,
        List<String> defaultSearchKeywords
    ) {}
}
