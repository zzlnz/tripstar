package com.zkry.trip.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zkry.common.json.utils.JsonUtils;
import com.zkry.trip.knowledge.TravelKnowledgeSeeder.SeedChunk;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;

/**
 * 6 城非结构化旅行知识库防造假与数据完整性校验单测（100% 纯离线，不连接 MySQL）。
 */
class TravelKnowledgeIntegrityTest {

    private static final Set<String> TARGET_CITIES = Set.of("杭州", "成都", "北京", "西安", "苏州", "深圳");

    private static final Set<String> ALLOWED_TOPICS = Set.of(
        "timing_crowd", "route_flow", "food_pitfall", "weather_rain",
        "crowd_elder_kid", "night_show", "booking_rule"
    );

    private static final Set<String> ALLOWED_SEASONS = Set.of(
        "all", "spring", "summer", "autumn", "winter", "rainy"
    );

    private static final List<Pattern> PRICE_FORGERY_PATTERNS = List.of(
        Pattern.compile("[¥￥]\\s*\\d+"),
        Pattern.compile("\\d+(?:\\.\\d+)?\\s*[元块]"),
        Pattern.compile("人均\\s*\\d+"),
        Pattern.compile("门票\\s*\\d+"),
        Pattern.compile("票价\\s*\\d+"),
        Pattern.compile("房价\\s*\\d+")
    );

    @Test
    void seedChunksMeetCountCityTopicAndSchemaRequirements() {
        TravelKnowledgeSeeder seeder = new TravelKnowledgeSeeder();
        List<SeedChunk> chunks = seeder.loadSeedChunksFromClasspath();

        assertTrue(chunks.size() >= 250 && chunks.size() <= 300,
            "知识种子总数应在 [250, 300] 范围内，实际: " + chunks.size());

        Set<String> seenUids = new HashSet<>();
        Map<String, Integer> cityCounts = new HashMap<>();

        for (SeedChunk chunk : chunks) {
            assertNotNull(chunk, "chunk 不能为空");
            String uid = chunk.chunkUid();
            assertFalse(uid.isBlank(), "chunk_uid 不能为空");
            assertTrue(seenUids.add(uid), "存在重复 chunk_uid: " + uid);

            String city = chunk.normalizedCity();
            assertTrue(TARGET_CITIES.contains(city), uid + " 城市不在 6 城范围内: " + city);
            cityCounts.merge(city, 1, Integer::sum);

            assertTrue(ALLOWED_TOPICS.contains(chunk.safeTopic()),
                uid + " topic 非法: " + chunk.safeTopic());
            assertTrue(ALLOWED_SEASONS.contains(chunk.safeSeason()),
                uid + " season 非法: " + chunk.safeSeason());

            assertFalse(chunk.relatedPois().isEmpty(), uid + " related_pois 不能为空");
            String content = chunk.safeContent();
            assertTrue(content.length() >= 50 && content.length() <= 200,
                uid + " 正文长度异常(" + content.length() + "): " + content);

            assertTrue(chunk.trustScoreValue() >= 0.80 && chunk.trustScoreValue() <= 1.00,
                uid + " trust_score 越界: " + chunk.trustScoreValue());
            assertEquals("curated_seed", chunk.sourceType(), uid + " source_type 必须为 curated_seed");
        }

        assertEquals(TARGET_CITIES, cityCounts.keySet(), "必须完整覆盖 6 个目标城市");
        for (String city : TARGET_CITIES) {
            int count = cityCounts.getOrDefault(city, 0);
            assertTrue(count >= 40 && count <= 55,
                city + " 条数应在 [40, 55] 范围内，实际: " + count);
        }
    }

    @Test
    void allRelatedPoisStrictlyMatchStaticCityWhitelist() throws Exception {
        Map<String, Set<String>> whitelist = loadPoiWhitelist();
        assertEquals(TARGET_CITIES, whitelist.keySet(), "白名单必须完整覆盖 6 城");

        TravelKnowledgeSeeder seeder = new TravelKnowledgeSeeder();
        List<SeedChunk> chunks = seeder.loadSeedChunksFromClasspath();

        for (SeedChunk chunk : chunks) {
            String city = chunk.normalizedCity();
            Set<String> cityWhitelist = whitelist.get(city);
            assertNotNull(cityWhitelist, "缺少城市白名单: " + city);

            for (String poi : chunk.relatedPois()) {
                assertNotNull(poi);
                assertFalse(poi.isBlank(), chunk.chunkUid() + " 存在空白 POI");
                assertTrue(cityWhitelist.contains(poi),
                    chunk.chunkUid() + " 引用了不在 " + city + " 白名单内的 POI: " + poi);
            }
        }
    }

    @Test
    void contentContainsZeroFabricatedPricesOrCurrencyNumbers() {
        TravelKnowledgeSeeder seeder = new TravelKnowledgeSeeder();
        List<SeedChunk> chunks = seeder.loadSeedChunksFromClasspath();

        for (SeedChunk chunk : chunks) {
            String content = chunk.safeContent();
            for (Pattern pattern : PRICE_FORGERY_PATTERNS) {
                Matcher matcher = pattern.matcher(content);
                assertFalse(matcher.find(),
                    () -> chunk.chunkUid() + " 正文出现疑似价格数字 '" + matcher.group() + "' -> " + content);
            }
        }
    }

    @Test
    void coversEssentialSixCityPitfallScenarios() {
        TravelKnowledgeSeeder seeder = new TravelKnowledgeSeeder();
        List<SeedChunk> chunks = seeder.loadSeedChunksFromClasspath();

        assertTrue(chunks.stream().anyMatch(c ->
            "杭州".equals(c.normalizedCity())
                && c.safeContent().contains("钱江新城灯光秀")
                && c.safeContent().contains("18:30")),
            "应包含杭州钱江新城灯光秀夜间场次提醒");

        assertTrue(chunks.stream().anyMatch(c ->
            "北京".equals(c.normalizedCity())
                && c.safeContent().contains("故宫博物院")
                && c.safeContent().contains("周一")),
            "应包含北京故宫博物院周一闭馆及预约提醒");

        assertTrue(chunks.stream().anyMatch(c ->
            "成都".equals(c.normalizedCity())
                && c.safeContent().contains("大熊猫")
                && c.safeContent().contains("7:30")),
            "应包含成都大熊猫基地早场入园提醒");

        assertTrue(chunks.stream().anyMatch(c ->
            "西安".equals(c.normalizedCity())
                && c.safeContent().contains("陕西历史博物馆")
                && c.safeContent().contains("周一")),
            "应包含西安陕西历史博物馆闭馆与预约提醒");

        assertTrue(chunks.stream().anyMatch(c ->
            "苏州".equals(c.normalizedCity())
                && c.safeContent().contains("苏州博物馆")
                && c.safeContent().contains("周一")),
            "应包含苏州博物馆周一闭馆与预约提醒");

        assertTrue(chunks.stream().anyMatch(c ->
            "深圳".equals(c.normalizedCity())
                && c.safeContent().contains("深圳湾公园")
                && c.safeContent().contains("深圳人才公园")),
            "应包含深圳湾公园与深圳人才公园联动建议");
    }

    @Test
    void entityMappingAndNullDatasourceDegradeGracefully() {
        TravelKnowledgeSeeder seeder = new TravelKnowledgeSeeder();
        List<SeedChunk> chunks = seeder.loadSeedChunksFromClasspath();
        SeedChunk sample = chunks.get(0);

        TravelKnowledgeChunkEntity entity = sample.toEntity();
        assertEquals(sample.chunkUid(), entity.getChunkUid());
        assertEquals(sample.normalizedCity(), entity.getCity());
        assertEquals(sample.safeTopic(), entity.getTopic());
        assertEquals(64, entity.getContentHash().length());
        assertEquals(1, entity.getStatus());

        assertNotEquals(
            TravelKnowledgeSeeder.computeContentHash("杭州", "测试正文"),
            TravelKnowledgeSeeder.computeContentHash("成都", "测试正文")
        );

        KnowledgeSchemaMigrator migrator = new KnowledgeSchemaMigrator(null);
        assertFalse(migrator.ensureSchema());
        assertEquals(0, seeder.seedOnStartup());
    }

    private Map<String, Set<String>> loadPoiWhitelist() throws Exception {
        ClassPathResource resource = new ClassPathResource("knowledge/poi-whitelist-6cities.json");
        try (InputStream in = resource.getInputStream()) {
            JsonNode root = JsonUtils.getObjectMapper().readTree(in.readAllBytes());
            JsonNode citiesNode = root.get("cities");
            Map<String, Set<String>> result = new HashMap<>();
            citiesNode.properties().forEach(entry -> {
                Set<String> names = new HashSet<>();
                entry.getValue().forEach(n -> names.add(n.asString()));
                result.put(entry.getKey(), names);
            });
            return result;
        }
    }
}
