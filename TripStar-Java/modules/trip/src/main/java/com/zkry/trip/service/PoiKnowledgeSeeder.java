package com.zkry.trip.service;

import com.zkry.common.core.concurrency.TripstarContextPropagation;
import com.zkry.map.dto.MapPoi;
import com.zkry.poi.service.PoiService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 热门城市活水知识库孵化器（8 大标准业态切片）。
 *
 * <p>按「必去地标、室内博物馆、地道正餐、特色小吃、夜景体验、酒吧清吧、咖啡茶馆、商圈连锁酒店」8 个切片
 * 并发调用「千问联网口碑发现 + 高德精准实体核验 + MySQL 幂等写回」，支持断点续跑与并发限流。
 */
@Service
public class PoiKnowledgeSeeder {

    private static final Logger log = LoggerFactory.getLogger(PoiKnowledgeSeeder.class);

    public static final List<String> DEFAULT_HOT_CITIES = List.of(
        "北京", "上海", "杭州", "成都", "西安", "南京", "重庆", "厦门", "广州", "深圳",
        "苏州", "青岛", "长沙", "武汉", "三亚", "大理", "丽江", "桂林", "洛阳", "泉州"
    );

    public record SeedSlice(
        String id,
        String label,
        String mainCategory,
        String subCategory,
        String intentQuery,
        String amapTypes,
        List<String> vibeHints
    ) {}

    public static final List<SeedSlice> STANDARD_SLICES = List.of(
        new SeedSlice("scenic", "必去地标", PoiService.CAT_ATTRACTION, "scenic",
            "必去经典地标 热门景点", "110000", List.of("经典", "必去")),
        new SeedSlice("museum", "室内博物馆", PoiService.CAT_ATTRACTION, "museum",
            "博物馆 美术馆 室内展馆 文化地标", "140100|140200", List.of("室内", "文化", "雨天")),
        new SeedSlice("local_food", "地道正餐", PoiService.CAT_RESTAURANT, "local_food",
            "本地人推荐 地道必吃正餐 老字号餐厅", "050000|050100", List.of("地道", "本地人")),
        new SeedSlice("snack", "特色小吃", PoiService.CAT_RESTAURANT, "snack",
            "特色小吃 美食街 烟火气夜市小吃", "050400|050000", List.of("烟火气", "小吃")),
        new SeedSlice("nightlife", "酒吧清吧", PoiService.CAT_ATTRACTION, "nightlife",
            "口碑清吧 精酿酒吧 威士忌酒馆 Livehouse 晚间微醺", "080304|080306", List.of("微醺", "晚间")),
        new SeedSlice("cafe", "咖啡茶馆", PoiService.CAT_ATTRACTION, "cafe",
            "精品咖啡馆 特色茶馆 下午茶 复古小店", "050500|050600", List.of("文艺", "出片", "下午茶")),
        new SeedSlice("experience", "夜景与特色体验", PoiService.CAT_ATTRACTION, "experience",
            "夜景街区 游船 特色演艺 温泉SPA 文化体验", "110000|080300|080600", List.of("夜景", "体验")),
        new SeedSlice("hotel_chain", "商圈连锁酒店", PoiService.CAT_HOTEL, "hotel_chain",
            "市中心 地铁旁 亚朵 全季 希尔顿欢朋 橘子水晶 连锁酒店", "100103|100104|100105", List.of("地铁", "舒适"))
    );

    private final PoiKnowledgeDiscoveryService discoveryService;

    public PoiKnowledgeSeeder(PoiKnowledgeDiscoveryService discoveryService) {
        this.discoveryService = discoveryService;
    }

    /** 对单个城市执行 8 切片幂等孵化（支持断点续跑：已有 >=3 条未过期数据时自动跳过，除非 forceRefresh=true）。 */
    public CitySeedReport seedCity(String city, boolean forceRefresh) {
        long start = System.currentTimeMillis();
        if (city == null || city.isBlank()) {
            return new CitySeedReport("", 0, 0, Map.of(), 0L);
        }
        String safeCity = city.trim();
        Semaphore limiter = new Semaphore(3);
        Map<String, Integer> sliceCounts = new LinkedHashMap<>();
        int totalVerified = 0;

        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Map.Entry<String, Integer>>> futures = new ArrayList<>();
            for (SeedSlice slice : STANDARD_SLICES) {
                futures.add(CompletableFuture.supplyAsync(TripstarContextPropagation.wrap(() -> {
                    boolean acquired = false;
                    try {
                        limiter.acquire();
                        acquired = true;
                        List<MapPoi> pois = discoveryService.discoverAndVerify(
                            safeCity,
                            slice.mainCategory(),
                            slice.subCategory(),
                            slice.intentQuery(),
                            slice.amapTypes(),
                            slice.vibeHints(),
                            5,
                            forceRefresh
                        );
                        return Map.entry(slice.id(), pois.size());
                    } catch (Exception ex) {
                        log.warn("[KnowledgeSeeder] 切片孵化异常 city={} slice={} reason={}",
                            safeCity, slice.id(), ex.getMessage());
                        return Map.entry(slice.id(), 0);
                    } finally {
                        if (acquired) {
                            limiter.release();
                        }
                    }
                }), vt).orTimeout(25, TimeUnit.SECONDS).exceptionally(ex -> Map.entry(slice.id(), 0)));
            }
            for (CompletableFuture<Map.Entry<String, Integer>> f : futures) {
                Map.Entry<String, Integer> entry = f.join();
                sliceCounts.put(entry.getKey(), entry.getValue());
                totalVerified += entry.getValue();
            }
        }
        long elapsed = System.currentTimeMillis() - start;
        log.info("[KnowledgeSeeder] 城市活水库孵化完成 city={} slices={} totalPois={} elapsedMs={}",
            safeCity, sliceCounts.size(), totalVerified, elapsed);
        return new CitySeedReport(safeCity, sliceCounts.size(), totalVerified, Map.copyOf(sliceCounts), elapsed);
    }

    /** 批量孵化多个城市（单次最多 10 城，逐城串行、城内并发，防止触发上游 QPS 限流）。 */
    public BatchSeedReport seedCities(List<String> cities, boolean forceRefresh) {
        long start = System.currentTimeMillis();
        List<String> targets = (cities == null || cities.isEmpty())
            ? DEFAULT_HOT_CITIES.subList(0, 5)
            : cities.stream().filter(c -> c != null && !c.isBlank()).map(String::trim).distinct().limit(10).toList();
        List<CitySeedReport> reports = new ArrayList<>(targets.size());
        int total = 0;
        for (String city : targets) {
            CitySeedReport r = seedCity(city, forceRefresh);
            reports.add(r);
            total += r.totalPois();
        }
        return new BatchSeedReport(reports.size(), total, List.copyOf(reports), System.currentTimeMillis() - start);
    }

    public record CitySeedReport(
        String city,
        int slicesAttempted,
        int totalPois,
        Map<String, Integer> sliceCounts,
        long elapsedMs
    ) {}

    public record BatchSeedReport(
        int citiesCount,
        int totalPois,
        List<CitySeedReport> reports,
        long elapsedMs
    ) {}
}
