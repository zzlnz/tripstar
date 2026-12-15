package com.zkry.planning.robustness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zkry.map.dto.MapCityContext;
import com.zkry.map.dto.MapPlanningContext;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.planning.domain.Companions;
import com.zkry.planning.domain.PlanDefect;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.TripRequirements;
import com.zkry.planning.extraction.IntentCompiler;
import com.zkry.planning.planning.CandidateCatalog;
import com.zkry.planning.planning.CandidatePoolBuilder;
import com.zkry.planning.planning.PlanAssembler;
import com.zkry.planning.planning.PlanningContext;
import com.zkry.planning.planning.RoutePostProcessor;
import com.zkry.planning.planning.TicketPriceCatalog;
import com.zkry.planning.validation.ConstraintVerifier;
import com.zkry.planning.validation.PlanConsistencyChecker;
import com.zkry.planning.validation.TimelineJudge;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.CityStay;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.Meal;
import com.zkry.trip.dto.RequirementHighlight;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.UserConstraints;
import com.zkry.trip.service.PoiKnowledgeDiscoveryService;
import com.zkry.trip.service.TripPlanValidator;
import com.zkry.trip.service.TripRequirementHighlightSupport;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 20 组鲁棒性与活水知识库自动化回归评测集（M4 Golden Eval Suite）。
 *
 * <p>覆盖 5 大高频痛点场景 + 活水知识库与约束闭环：
 * - Case 01~04：夜生活（酒吧/清吧）+ 晚睡/跨午夜作息 + 高亮不误删词尾“吧”
 * - Case 05~07：晚起睡懒觉 + 带爸妈少走路 + 特种兵高强度
 * - Case 08~10：忌口保护（不吃辣 / 不吃海鲜 / 清真不吃猪肉）
 * - Case 11~14：多业态槽位（咖啡/SPA旅拍）+ 活水库场景精排（热度/氛围/人群/采纳率）
 * - Case 15~20：ConstraintVerifier 自动补救酒吧与忌口、避雷 0 违规、活水库幻觉过滤、分层 TTL、端到端组装动态回酒店时间
 */
class PlanningRobustnessEvalTest {

    private final IntentCompiler compiler = new IntentCompiler();
    private final CandidatePoolBuilder poolBuilder = new CandidatePoolBuilder();
    private final RoutePostProcessor postProcessor = new RoutePostProcessor();
    private final PlanConsistencyChecker consistencyChecker = new PlanConsistencyChecker();
    private final ConstraintVerifier constraintVerifier = new ConstraintVerifier();

    // ==================== 夜生活 + 晚睡类（Case 01 ~ 04） ====================

    @Test
    @DisplayName("Case 01: 晚上去酒吧喝酒 + 晚上11点再回酒店睡觉 -> 精准编译 nightlife + 23:00")
    void case01_nightlifeBarAndReturnAt23() {
        UserConstraints c = compiler.compileDeterministic("晚上想去酒吧喝酒，晚上11:00再回酒店睡觉");
        assertThat(c.safePreferredDayEnd()).isEqualTo("23:00");
        assertThat(c.allow_late_night()).isTrue();
        assertThat(c.safeCustomActivities()).anyMatch(a ->
            "nightlife".equals(a.safeKind()) && "late_night".equals(a.safeTimeSlot())
                && a.safeAmapTypes().contains("080304"));
    }

    @Test
    @DisplayName("Case 02: 仅说想找个清吧微醺未写几点回 -> 自动放宽晚间门禁到 23:00")
    void case02_barImplicitLateReturn() {
        UserConstraints c = compiler.compileDeterministic("成都2天，晚上想找个氛围好的清吧微醺");
        assertThat(c.allow_late_night()).isTrue();
        assertThat(c.safePreferredDayEnd()).isEqualTo("23:00");
        assertThat(c.safeVibePreferences()).contains("微醺");
    }

    @Test
    @DisplayName("Case 03: 凌晨 00:30 回酒店跨午夜作息解析与 TimelineJudge 动态门禁不误报超长")
    void case03_midnightReturnNotFlaggedAsOverrun() {
        UserConstraints c = compiler.compileDeterministic("晚上去 Livehouse 听歌，凌晨00:30再回酒店");
        assertThat(c.safePreferredDayEnd()).isEqualTo("00:30");
        assertThat(c.preferredDayEndMinute()).isEqualTo(24 * 60 + 30);

        PlanningContext ctx = buildHangzhouContextWithBar(c);
        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A3")),
                List.of("R1", "R2"), "H1", "西湖微醺", "白天游西湖，晚上去清吧")
        ), "ai-free", "杭州夜生活");
        PlannedRoute scheduled = TimelineJudge.schedule(ctx, route, null);
        List<PlanDefect> defects = TimelineJudge.check(ctx, scheduled);
        assertThat(defects).noneMatch(d -> "DAY_OVERRUN".equals(d.code()));
        int returnMin = TimelineJudge.computeHotelReturnMinute(ctx, scheduled.safeDays().getFirst(), null);
        assertThat(returnMin).isGreaterThanOrEqualTo(22 * 60);
    }

    @Test
    @DisplayName("Case 04: RequirementHighlight 不误删酒吧/清吧词尾“吧”，且精准高亮 nightlife 卡片而非酒店餐厅")
    void case04_highlightPreservesBarAndMatchesNightlifeCard() {
        Attraction bar = new Attraction(
            "西湖边精酿清吧", "南山路88号", new Location(120.16, 30.24),
            105, "晚间微醺", "酒吧", 4.7, "", 0, "20:30", "22:30",
            null, "18:00-02:00", "", "free_rule", false, "", "", "", "", "", "",
            "nightlife", "晚间微醺"
        );
        Hotel hotel = new Hotel("亚朵酒店", "武林广场", new Location(120.16, 30.27), "¥420", "4.8", "", "中端", 420, "", "亚朵", "中端舒适");
        Meal dinner = new Meal("dinner", "某酒店餐厅", "西湖边", new Location(120.16, 30.25), "杭帮菜", 95, "");
        DayPlan day = new DayPlan("2026-12-20", 0, "杭州", false, "", "游西湖", "公共交通", "中端舒适",
            hotel, List.of(bar), List.of(dinner), List.of(), "", "23:00");

        List<RequirementHighlight> highlights = TripRequirementHighlightSupport.buildHighlights(
            List.of(), "晚上去酒吧喝酒，晚上11点回酒店睡觉", List.of(day));
        assertThat(highlights).hasSize(2);
        assertThat(highlights.get(0).matched()).isTrue();
        assertThat(highlights.get(0).target_type()).isEqualTo("attraction");
        assertThat(highlights.get(0).target_name()).contains("清吧");
        assertThat(highlights.get(1).matched()).isTrue();
        assertThat(highlights.get(1).target_type()).isEqualTo("hotel");
        assertThat(highlights.get(1).target_name()).contains("23:00");
    }

    // ==================== 晚起 + 慢节奏类（Case 05 ~ 07） ====================

    @Test
    @DisplayName("Case 05: 睡懒觉 / 10:30 出发 -> TimelineJudge 首站绝不 09:00 起步")
    void case05_lateStartHonoredByTimeline() {
        UserConstraints c = compiler.compileDeterministic("每天睡懒觉，10点半再出发，不要早起");
        assertThat(c.safePreferredDayStart()).isEqualTo("10:30");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        assertThat(ctx.transferStartMinute(0)).isEqualTo(10 * 60 + 30);

        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "慢游", "")
        ), "ai-free", "慢游");
        PlannedRoute scheduled = TimelineJudge.schedule(ctx, route, null);
        assertThat(scheduled.safeDays().getFirst().safeStops().getFirst().startMinute())
            .isGreaterThanOrEqualTo(10 * 60 + 30);
    }

    @Test
    @DisplayName("Case 06: 带爸妈少走路 + 住地铁站附近 -> 自动编译 relaxed 步速、步行上限 5km 与位置偏好")
    void case06_elderlyLowWalkingAndSubwayHotel() {
        UserConstraints c = compiler.compileDeterministic("带爸妈，少走路，晚上住地铁站附近，早点回酒店");
        assertThat(c.safePaceOverride()).isEqualTo("relaxed");
        assertThat(c.max_walking_km_per_day()).isEqualTo(5);
        assertThat(c.safeAccommodationLocationPref()).contains("地铁站附近");
        assertThat(c.safePreferredDayEnd()).isEqualTo("20:00");
    }

    @Test
    @DisplayName("Case 07: 特种兵高强度模式 -> 识别 intense 节奏并允许高负载")
    void case07_intensePaceCompiled() {
        UserConstraints c = compiler.compileDeterministic("年轻人特种兵暴走打卡，早上8点出发，晚上10点半回酒店");
        assertThat(c.safePaceOverride()).isEqualTo("intense");
        assertThat(c.safePreferredDayStart()).isEqualTo("08:00");
        assertThat(c.safePreferredDayEnd()).isEqualTo("22:30");
    }

    // ==================== 忌口 + 特色饮食类（Case 08 ~ 10） ====================

    @Test
    @DisplayName("Case 08: 不吃辣忌口识别并精准拦截川菜/麻辣火锅")
    void case08_noSpicyDietaryDetection() {
        UserConstraints c = compiler.compileDeterministic("带老人，不吃辣，口味清淡一点");
        assertThat(c.safeDietaryRestrictions()).contains("不吃辣", "清淡");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        MapPoi spicyPot = poi("重庆老灶麻辣火锅", "餐饮服务;川菜;火锅", 120.16, 30.25, "4.8");
        MapPoi hangzhouFood = poi("知味观杭帮菜", "餐饮服务;江浙菜", 120.16, 30.25, "4.7");
        assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, spicyPot)).isTrue();
        assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, hangzhouFood)).isFalse();
    }

    @Test
    @DisplayName("Case 09: 不吃海鲜忌口精准拦截海鲜大排档与刺身")
    void case09_noSeafoodDietaryDetection() {
        UserConstraints c = compiler.compileDeterministic("同行有人海鲜过敏，千万不吃海鲜");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        MapPoi seafood = poi("阿强海鲜大排档", "餐饮服务;海鲜酒楼", 120.16, 30.25, "4.7");
        assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, seafood)).isTrue();
    }

    @Test
    @DisplayName("Case 10: 清真/不吃猪肉忌口精准拦截东坡肉/红烧肉等菜馆")
    void case10_halalNoPorkDietaryDetection() {
        UserConstraints c = compiler.compileDeterministic("清真饮食，不吃猪肉");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        MapPoi porkShop = poi("楼外楼东坡肉老店", "餐饮服务;杭帮菜", 120.16, 30.25, "4.7");
        assertThat(RoutePostProcessor.violatesDietaryRestrictions(ctx, porkShop)).isTrue();
    }

    // ==================== 跨业态 + 场景精排类（Case 11 ~ 14） ====================

    @Test
    @DisplayName("Case 11: 下午茶咖啡与茶馆编译为 cafe 业态且分类准确")
    void case11_cafeActivityIntentAndClassification() {
        UserConstraints c = compiler.compileDeterministic("下午想去法喜寺附近找家安静的咖啡馆喝咖啡");
        assertThat(c.safeCustomActivities()).anyMatch(a -> "cafe".equals(a.safeKind()) && "afternoon".equals(a.safeTimeSlot()));
        MapPoi cafePoi = poi("山谷手冲咖啡馆", "餐饮服务;咖啡厅", 120.10, 30.23, "4.7");
        assertThat(PlanningContext.classifyActivityKind(cafePoi)).isEqualTo("cafe");
        assertThat(PlanningContext.slotLabelFor(cafePoi, "cafe")).isEqualTo("午后茶歇");
    }

    @Test
    @DisplayName("Case 12: SPA/温泉/汉服旅拍编译为 experience 业态并进入候选池保送")
    void case12_experienceActivityIntentAndPoolBoost() {
        UserConstraints c = compiler.compileDeterministic("想体验一次汉服旅拍，晚上泡温泉放松");
        assertThat(c.safeCustomActivities()).anyMatch(a -> "experience".equals(a.safeKind()));
        MapPoi spaPoi = poi("云栖山居温泉汤泉", "休闲娱乐;洗浴推拿;温泉", 120.12, 30.22, "4.5");
        assertThat(PlanningContext.classifyActivityKind(spaPoi)).isEqualTo("experience");
    }

    @Test
    @DisplayName("Case 13: 活水库场景化精排 —— 高热度+氛围匹配+高采纳率 POI 胜过被频繁换掉的高分商业点")
    void case13_knowledgeSceneRankingBeatsRejectedPoi() {
        UserConstraints c = compiler.compileDeterministic("情侣出行，想要小众、出片、微醺的地方");
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 2)), "2026-12-20", 3000, "total",
            "公共交通", "中端舒适", new Companions("情侣", 2), "normal",
            List.of("休闲"), List.of(), List.of(), "情侣小众出片微醺", 0.95, c
        );
        MapPoi curated = poi("法喜寺后山秘境茶舍", "风景名胜;休闲", 120.15, 30.24, "4.6")
            .withKnowledge(new MapPoi.KnowledgeMeta(
                "cafe", "小众,出片,安静,微醺", "情侣,年轻人", "afternoon",
                "本地人私藏露台，拍照极其出片", "", 92.0, 25, 1, "web_search", LocalDateTime.now()));
        MapPoi noisy = poi("商业步行街网红打卡店", "风景名胜;商业街", 120.15, 30.24, "4.6")
            .withKnowledge(new MapPoi.KnowledgeMeta(
                "scenic", "商业", "游客", "any", "", "人多排长队", 35.0, 1, 18, "amap", LocalDateTime.now().minusDays(50)));

        double curatedBonus = CandidatePoolBuilder.knowledgeSceneBonus(curated, req);
        double noisyBonus = CandidatePoolBuilder.knowledgeSceneBonus(noisy, req);
        assertThat(curatedBonus).isGreaterThan(noisyBonus + 1.0);
    }

    @Test
    @DisplayName("Case 14: 含酒吧自定义活动当天允许 +1 体验槽位，不被 PlanConsistencyChecker 误报 TOO_MANY_STOPS")
    void case14_customActivityAllowedExtraSlot() {
        UserConstraints c = compiler.compileDeterministic("带爸妈慢游，但晚上我自己想去酒吧喝酒，23点回酒店");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        // relaxed 常规上限是 2 站，安排 2 个日间景点 + 1 个晚间酒吧 = 3 站，应被豁免不报 TOO_MANY_STOPS
        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A2"), new PlannedStop("A3")),
                List.of("R1", "R2"), "H1", "休闲微醺", "")
        ), "ai-free", "杭州");
        List<PlanDefect> defects = consistencyChecker.check(ctx, route);
        assertThat(defects).noneMatch(d -> "TOO_MANY_STOPS".equals(d.code()));
    }

    // ==================== 约束硬验收 + 自动补救 + 活水库与端到端组装（Case 15 ~ 20） ====================

    @Test
    @DisplayName("Case 15: ConstraintVerifier 硬验收 —— AI 漏排酒吧时自动从候选池补入已核验清吧并排到晚餐后")
    void case15_constraintVerifierRemediatesMissingBar() {
        UserConstraints c = compiler.compileDeterministic("晚上去酒吧喝酒，晚上11点回酒店睡觉");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        // 模拟 AI 漏掉了酒吧 A_BAR，只排了 A1
        PlannedRoute draftMissingBar = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "西湖", "")
        ), "ai-free", "杭州1日");

        ConstraintVerifier.VerificationResult res = constraintVerifier.verifyAndRemediate(ctx, draftMissingBar, null);
        assertThat(res.remediations()).isNotEmpty();
        assertThat(res.defects()).isEmpty();
        List<PlannedStop> stops = res.route().safeDays().getFirst().safeStops();
        assertThat(stops).extracting(PlannedStop::poiId).contains("A3");
        // 补入的酒吧应在末位，且开始时间 >= 20:00（晚餐后）
        PlannedStop barStop = stops.getLast();
        assertThat(barStop.poiId()).isEqualTo("A3");
        assertThat(barStop.startMinute()).isGreaterThanOrEqualTo(20 * 60);
    }

    @Test
    @DisplayName("Case 16: ConstraintVerifier 忌口自动补救 —— 发现川菜辣锅自动替换为合口味杭帮菜")
    void case16_constraintVerifierReplacesDietaryViolatingMeal() {
        UserConstraints c = compiler.compileDeterministic("不吃辣，清淡饮食");
        PlanningContext ctx = buildHangzhouContextWithSpicyAndMildMeals(c);
        PlannedRoute draftWithSpicy = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "西湖", "")
        ), "ai-free", "杭州");

        ConstraintVerifier.VerificationResult res = constraintVerifier.verifyAndRemediate(ctx, draftWithSpicy, null);
        assertThat(res.remediations()).anyMatch(s -> s.contains("忌口保护"));
        assertThat(res.route().safeDays().getFirst().safeMealPoiIds()).doesNotContain("R1");
    }

    @Test
    @DisplayName("Case 17: 避雷关键词 0 违规校验与否定句不误触发活动")
    void case17_negatedAndAvoidConstraintsRespected() {
        UserConstraints c = compiler.compileDeterministic("不去雷峰塔，避开河坊街，晚上不要去酒吧");
        assertThat(c.safeAvoidKeywords()).contains("雷峰塔", "河坊街");
        assertThat(c.safeCustomActivities()).noneMatch(a -> "nightlife".equals(a.safeKind()));
    }

    @Test
    @DisplayName("Case 18: 活水库实体核验过滤掉用酒店冒充酒吧的幻觉 POI")
    void case18_knowledgeDiscoveryRejectsHotelDisguisedAsBar() {
        MapPoi fakeHotel = poi("杭州西湖维也纳大酒店", "住宿服务;宾馆酒店", 120.16, 30.25, "4.6");
        MapPoi realBar = poi("西湖精酿小酒馆", "休闲娱乐;酒吧", 120.16, 30.25, "4.7");
        MapPoi matched1 = PoiKnowledgeDiscoveryService.findBestAmapMatch("西湖维也纳", "nightlife", List.of(fakeHotel));
        assertThat(matched1).isNull();
        MapPoi matched2 = PoiKnowledgeDiscoveryService.findBestAmapMatch("西湖精酿", "nightlife", List.of(fakeHotel, realBar));
        assertThat(matched2).isNotNull();
        assertThat(matched2.name()).isEqualTo("西湖精酿小酒馆");
    }

    @Test
    @DisplayName("Case 19: 活水库分层 TTL 策略验证（景点 60d / 酒店 45d / 餐厅酒吧咖啡 21d）")
    void case19_tieredTtlPolicy() {
        assertThat(PoiService.ttlDaysFor(PoiService.CAT_ATTRACTION, "scenic")).isEqualTo(60);
        assertThat(PoiService.ttlDaysFor(PoiService.CAT_HOTEL, "hotel_chain")).isEqualTo(45);
        assertThat(PoiService.ttlDaysFor(PoiService.CAT_RESTAURANT, "local_food")).isEqualTo(21);
        assertThat(PoiService.ttlDaysFor(PoiService.CAT_ATTRACTION, "nightlife")).isEqualTo(21);
        assertThat(PoiService.ttlDaysFor(PoiService.CAT_ATTRACTION, "cafe")).isEqualTo(21);
    }

    @Test
    @DisplayName("Case 20: 端到端 PlanAssembler 装配 —— 酒吧带 activity_kind=nightlife、slot_label=晚间微醺、DayPlan 带动态 23:00 回酒店时间")
    void case20_endToEndAssembleNightlifeAndDynamicReturnTime() {
        UserConstraints c = compiler.compileDeterministic("晚上想去酒吧喝酒，晚上11:00再回酒店睡觉");
        PlanningContext ctx = buildHangzhouContextWithBar(c);
        PlannedRoute route = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A3")),
                List.of("R1", "R2"), "H1", "西湖微醺", "白天西湖，夜晚微醺")
        ), "ai-free", "杭州西湖微醺2日");
        PlannedRoute processed = postProcessor.process(ctx, route);
        PlannedRoute scheduled = TimelineJudge.schedule(ctx, processed, null);

        PlanAssembler assembler = new PlanAssembler(new TripPlanValidator(), new TicketPriceCatalog());
        TripPlan plan = assembler.assemble(ctx, scheduled, null, List.of());

        assertThat(plan.days()).hasSize(1);
        DayPlan day = plan.days().getFirst();
        assertThat(day.hotel_return_time()).isNotBlank();
        Integer returnMin = UserConstraints.parseMinuteOfDay(day.hotel_return_time(), true);
        assertThat(returnMin).isNotNull().isBetween(22 * 60 + 30, 23 * 60 + 30);

        Attraction lastAttr = day.attractions().getLast();
        assertThat(lastAttr.name()).contains("清吧");
        assertThat(lastAttr.activity_kind()).isEqualTo("nightlife");
        assertThat(lastAttr.slot_label()).isEqualTo("晚间微醺");
    }

    @Test
    @DisplayName("Case 21(需求12): 深圳 KK ONE、卓悦汇、壹方城多个商场点名 -> 逐个识别为 shopping 一等活动并独立保留")
    void case21_namedMallsCompiledIndividually() {
        UserConstraints c = compiler.compileDeterministic("深圳2天，想去kkone、卓悦汇和壹方城逛街购物");
        assertThat(c.safeCustomActivities())
            .filteredOn(a -> "shopping".equals(a.safeKind()))
            .extracting(a -> a.safeKeyword())
            .contains("KK ONE", "卓悦汇", "壹方城");

        MapPoi kkone = poi("KK ONE京基百纳时代", "购物服务;购物中心", 114.027, 22.528, "4.7");
        assertThat(PlanningContext.classifyActivityKind(kkone)).isEqualTo("shopping");
        assertThat(PlanningContext.slotLabelFor(kkone, "shopping")).isEqualTo("逛街购物");
        assertThat(TimelineJudge.estimateVisitMinutes(kkone)).isEqualTo(120);
    }

    @Test
    @DisplayName("Case 22(需求11): 想去清单高优先级必去(must_see)若被漏排，ConstraintVerifier 确定性自动补入")
    void case22_wishlistMustSeeAutoRemediated() {
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 1)), "2026-12-20", 2500, "total",
            "公共交通", "中端舒适", Companions.unknown(), "normal",
            List.of("休闲"), List.of("灵隐寺"), List.of(), "", 0.95, UserConstraints.empty()
        );
        MapPoi westLake = poi("西湖风景名胜区", "风景名胜;公园广场", 120.150, 30.245, "4.9");
        MapPoi lingyin = poi("灵隐寺", "风景名胜;寺庙道观", 120.101, 30.241, "4.8");
        MapPoi hotel = poi("亚朵酒店", "住宿服务", 120.163, 30.256, "4.8");
        MapPoi r1 = poi("外婆家", "餐饮服务", 120.161, 30.254, "4.6");
        MapPoi r2 = poi("知味观", "餐饮服务", 120.155, 30.244, "4.7");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.155, 30.250));
        catalog.addAttraction("杭州", westLake); // A1
        catalog.addAttraction("杭州", lingyin);  // A2
        catalog.addHotel("杭州", hotel);
        catalog.addRestaurant("杭州", r1);
        catalog.addRestaurant("杭州", r2);

        PlanningContext ctx = PlanningContext.of(req,
            new MapPlanningContext(List.of(new MapCityContext("杭州", new MapPoint(120.155, 30.250),
                List.of(westLake, lingyin), List.of(hotel), List.of(r1, r2), List.of())), true, "amap", "test"),
            catalog);

        PlannedRoute draftMissingMustSee = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R1", "R2"), "H1", "西湖", "")
        ), "ai-free", "杭州");
        var verified = constraintVerifier.verifyAndRemediate(ctx, draftMissingMustSee, null);
        assertThat(verified.route().safeDays().getFirst().safeStops())
            .extracting(PlannedStop::poiId).contains("A2");
        assertThat(verified.remediations()).anyMatch(s -> s.contains("灵隐寺"));
    }

    @Test
    @DisplayName("Case 23(需求9&12回归): 想去香蜜湖的银勺喝咖啡 + KK ONE + 卓悦汇 -> 精准锁定银勺与KK ONE，不拿无关咖啡凑数")
    void case23_specificCafeAndMultipleMallsLocked() {
        UserConstraints c = compiler.compileDeterministic("想去香蜜湖的银勺喝咖啡，还想去深圳的 KK ONE 和卓悦汇逛街购物");
        assertThat(c.safeCustomActivities())
            .filteredOn(a -> "cafe".equals(a.safeKind()))
            .anyMatch(a -> a.safeKeyword().contains("银勺") && a.safeSearchKeywords().contains("银勺"));
        assertThat(c.safeCustomActivities())
            .filteredOn(a -> "shopping".equals(a.safeKind()))
            .extracting(a -> a.safeKeyword())
            .contains("KK ONE", "卓悦汇");

        TripRequirements req = new TripRequirements(
            List.of(new CityStay("深圳", 2)), "2026-12-20", 3000, "total",
            "自驾", "中端舒适", Companions.unknown(), "normal",
            List.of("购物", "美食"), List.of(), List.of(),
            "想去香蜜湖的银勺喝咖啡，还想去深圳的 KK ONE 和卓悦汇逛街购物", 0.95, c
        );
        MapPoi otherCafe = poi("blend咖啡部落", "餐饮服务;咖啡厅", 114.05, 22.53, "4.8");
        MapPoi yinshao = poi("Silver spoon 银勺", "餐饮服务;咖啡厅", 114.02, 22.54, "4.5");
        MapPoi zhuoyue = poi("卓悦汇购物中心", "购物服务;购物中心", 114.06, 22.56, "4.8");
        MapPoi kkone = poi("KK one时尚潮流购物中心", "购物服务;购物中心", 114.027, 22.528, "4.7");
        MapPoi hotel = poi("亚朵酒店", "住宿服务", 114.05, 22.54, "4.8");
        MapPoi r1 = poi("润园四季椰子鸡", "餐饮服务;粤菜", 114.05, 22.54, "4.7");
        MapPoi r2 = poi("鲜潭蒸汽石锅鱼", "餐饮服务;火锅", 114.06, 22.56, "4.7");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("深圳", new MapPoint(114.05, 22.54));
        catalog.addAttraction("深圳", otherCafe); // A1
        catalog.addAttraction("深圳", yinshao);   // A2
        catalog.addAttraction("深圳", zhuoyue);   // A3
        catalog.addAttraction("深圳", kkone);     // A4
        catalog.addHotel("深圳", hotel);
        catalog.addRestaurant("深圳", r1);
        catalog.addRestaurant("深圳", r2);

        PlanningContext ctx = PlanningContext.of(req,
            new MapPlanningContext(List.of(new MapCityContext("深圳", new MapPoint(114.05, 22.54),
                List.of(otherCafe, yinshao, zhuoyue, kkone), List.of(hotel), List.of(r1, r2), List.of())), true, "amap", "test"),
            catalog);

        // 模拟 AI 偷懒只排了 blend咖啡部落 + 卓悦汇，漏掉了银勺与 KK ONE
        PlannedRoute lazyDraft = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1"), new PlannedStop("A3")), List.of("R1", "R2"), "H1", "购物", ""),
            new PlannedDay(1, List.of(), List.of("R1", "R2"), "H1", "漫步", "")
        ), "ai-free", "深圳2日");

        var verified = constraintVerifier.verifyAndRemediate(ctx, lazyDraft, null);
        List<String> allIds = verified.route().safeDays().stream()
            .flatMap(d -> d.safeStops().stream().map(PlannedStop::poiId))
            .toList();
        assertThat(allIds).contains("A2", "A4");
    }

    // ==================== 构造测试夹具 ====================

    private PlanningContext buildHangzhouContextWithBar(UserConstraints constraints) {
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 1)), "2026-12-20", 2500, "total",
            "公共交通", "中端舒适", Companions.unknown(), "normal",
            List.of("休闲", "美食"), List.of(), List.of(),
            "晚上想去酒吧喝酒，晚上11:00再回酒店睡觉", 0.95, constraints
        );
        MapPoi westLake = poi("西湖风景名胜区", "风景名胜;公园广场", 120.150, 30.245, "4.9");
        MapPoi lingyin = poi("灵隐寺", "风景名胜;寺庙道观", 120.101, 30.241, "4.8");
        MapPoi bar = new MapPoi(
            "南山路威士忌清吧", "西湖区南山路188号", new MapPoint(120.158, 30.242),
            "休闲娱乐;酒吧;清吧", "4.7", "", "", "18:00-02:00", "18:00-02:00", true,
            "B_BAR_1", 110.0, "", "精酿,鸡尾酒,微醺"
        );
        MapPoi hotel = poi("亚朵酒店(杭州西湖湖滨店)", "上城区延安路", 120.163, 30.256, "4.8");
        MapPoi r1 = poi("外婆家(湖滨店)", "餐饮服务;江浙菜", 120.161, 30.254, "4.6");
        MapPoi r2 = poi("茶人村·西湖餐厅", "餐饮服务;江浙菜", 120.155, 30.244, "4.7");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.155, 30.250));
        catalog.addAttraction("杭州", westLake); // A1
        catalog.addAttraction("杭州", lingyin);  // A2
        catalog.addAttraction("杭州", bar);      // A3
        catalog.addHotel("杭州", hotel);         // H1
        catalog.addRestaurant("杭州", r1);       // R1
        catalog.addRestaurant("杭州", r2);       // R2

        MapCityContext cityCtx = new MapCityContext("杭州", new MapPoint(120.155, 30.250),
            List.of(westLake, lingyin, bar), List.of(hotel), List.of(r1, r2), List.of());
        MapPlanningContext mapCtx = new MapPlanningContext(List.of(cityCtx), true, "amap", "test");
        return PlanningContext.of(req, mapCtx, catalog);
    }

    private PlanningContext buildHangzhouContextWithSpicyAndMildMeals(UserConstraints constraints) {
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 1)), "2026-12-20", 2500, "total",
            "公共交通", "中端舒适", Companions.unknown(), "normal",
            List.of("美食"), List.of(), List.of(), "不吃辣", 0.95, constraints
        );
        MapPoi westLake = poi("西湖风景名胜区", "风景名胜;公园广场", 120.150, 30.245, "4.9");
        MapPoi hotel = poi("亚朵酒店(杭州西湖湖滨店)", "上城区延安路", 120.163, 30.256, "4.8");
        MapPoi spicy = poi("蜀大侠重庆麻辣火锅", "餐饮服务;川菜;火锅", 120.160, 30.252, "4.8");
        MapPoi mild1 = poi("知味观(仁和路店)", "餐饮服务;江浙菜", 120.161, 30.254, "4.7");
        MapPoi mild2 = poi("杭帮清淡素斋馆", "餐饮服务;江浙菜", 120.155, 30.244, "4.6");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.155, 30.250));
        catalog.addAttraction("杭州", westLake); // A1
        catalog.addHotel("杭州", hotel);         // H1
        catalog.addRestaurant("杭州", spicy);    // R1
        catalog.addRestaurant("杭州", mild1);    // R2
        catalog.addRestaurant("杭州", mild2);    // R3

        MapCityContext cityCtx = new MapCityContext("杭州", new MapPoint(120.155, 30.250),
            List.of(westLake), List.of(hotel), List.of(spicy, mild1, mild2), List.of());
        MapPlanningContext mapCtx = new MapPlanningContext(List.of(cityCtx), true, "amap", "test");
        return PlanningContext.of(req, mapCtx, catalog);
    }

    @Test
    @DisplayName("Case 24: 酒店旁早餐全链路保留（排除酒吧/烧烤、优先酒店楼下、TimelineJudge.schedule不清空、无实价不编造价格）")
    void case24_breakfastNearHotelPreservedAcrossTimelineAndAssembler() {
        UserConstraints constraints = UserConstraints.empty();
        TripRequirements req = new TripRequirements(
            List.of(new CityStay("杭州", 1)), "2026-12-20", 2500, "total",
            "公共交通", "中端舒适", Companions.unknown(), "normal",
            List.of("美食"), List.of(), List.of(), "", 0.95, constraints
        );
        MapPoi westLake = poi("西湖风景名胜区", "风景名胜;公园广场", 120.150, 30.245, "4.9");
        MapPoi hotel = poi("亚朵酒店(杭州西湖湖滨店)", "住宿服务;宾馆酒店", 120.1630, 30.2560, "4.8");
        MapPoi hotelBar = poi("湖滨深夜烧烤清吧", "餐饮服务;烧烤;酒吧", 120.1631, 30.2561, "4.9");
        MapPoi nearBreakfast = poi("知味观·湖滨早点豆浆铺", "餐饮服务;中餐厅;早餐", 120.1642, 30.2564, "4.7");
        MapPoi farLunch = poi("茶人村·龙井菜馆", "餐饮服务;江浙菜", 120.1490, 30.2440, "4.8");
        MapPoi farDinner = poi("外婆家(西湖边店)", "餐饮服务;江浙菜", 120.1520, 30.2460, "4.6");

        CandidateCatalog catalog = new CandidateCatalog();
        catalog.center("杭州", new MapPoint(120.155, 30.250));
        catalog.addAttraction("杭州", westLake);
        catalog.addHotel("杭州", hotel);
        catalog.addRestaurant("杭州", hotelBar);
        catalog.addRestaurant("杭州", nearBreakfast);
        catalog.addRestaurant("杭州", farLunch);
        catalog.addRestaurant("杭州", farDinner);

        MapCityContext cityCtx = new MapCityContext("杭州", new MapPoint(120.155, 30.250),
            List.of(westLake), List.of(hotel), List.of(hotelBar, nearBreakfast, farLunch, farDinner), List.of());
        PlanningContext ctx = PlanningContext.of(req, new MapPlanningContext(List.of(cityCtx), true, "amap", "test"), catalog);

        PlannedRoute raw = new PlannedRoute(List.of(
            new PlannedDay(0, List.of(new PlannedStop("A1")), List.of("R3", "R4"), "H1", "西湖休闲游")
        ), "ai-free");

        RoutePostProcessor postProcessor = new RoutePostProcessor();
        PlannedRoute refined = postProcessor.process(ctx, raw);
        assertThat(refined.safeDays().getFirst().safeBreakfastPoiId()).isNotBlank();

        // 关键回归验证：TimelineJudge.schedule 回填时间后不得清空 breakfastPoiId
        PlannedRoute scheduled = TimelineJudge.schedule(ctx, refined, null);
        assertThat(scheduled.safeDays().getFirst().safeBreakfastPoiId())
            .isEqualTo(refined.safeDays().getFirst().safeBreakfastPoiId());

        TicketPriceCatalog ticketCatalog = mock(TicketPriceCatalog.class);
        when(ticketCatalog.lookup(any(), any(), any())).thenReturn(new TicketPriceCatalog.Price(null, "unknown"));
        PlanAssembler assembler = new PlanAssembler(new TripPlanValidator(), ticketCatalog);
        TripPlan plan = assembler.assemble(ctx, scheduled, null, List.of());

        DayPlan day = plan.days().getFirst();
        Meal breakfast = day.meals().stream().filter(m -> "breakfast".equals(m.type())).findFirst().orElse(null);
        assertThat(breakfast).isNotNull();
        assertThat(breakfast.name()).contains("早点豆浆铺");
        assertThat(breakfast.description()).contains("距酒店约");
        assertThat(breakfast.estimated_cost()).isNull();
    }

    private MapPoi poi(String name, String type, double lng, double lat, String rating) {
        return new MapPoi(name, "杭州市西湖区", new MapPoint(lng, lat), type, rating, "", "");
    }
}
