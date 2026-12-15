package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.map.dto.MapPoint;
import com.zkry.map.service.HotelBrandCatalog;
import com.zkry.planning.domain.DaySkeleton;
import com.zkry.planning.domain.PlannedDay;
import com.zkry.planning.domain.PlannedRoute;
import com.zkry.planning.domain.PlannedStop;
import com.zkry.planning.domain.RouteScore;
import com.zkry.planning.domain.RouteSkeleton;
import com.zkry.planning.support.GeoUtils;
import com.zkry.planning.support.PlanningGeoPolicy;
import com.zkry.planning.support.PlanningSignalSupport;
import com.zkry.planning.support.PreferenceMatcher;
import com.zkry.planning.support.SeasonalPoiFilter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 算法骨架生成（确定性）：城市/天数、片区聚类、每日配额、必去锁定、酒店、餐食与短名单。
 *
 * <p>先用两种聚类种子（评分优先 / 中心优先）各生成一版骨架，再用 {@link RouteQualityScorer}
 * 给对应的贪心路线打分，取高分者，保证同一需求每次生成的结构一致。
 */
@Component
public class RouteSkeletonBuilder {

    private static final Logger log = LoggerFactory.getLogger(RouteSkeletonBuilder.class);
    private static final int SHORTLIST_SIZE = 8;

    private final RouteQualityScorer scorer;

    public RouteSkeletonBuilder(RouteQualityScorer scorer) {
        this.scorer = scorer;
    }

    public RouteSkeleton build(PlanningContext context) {
        RouteSkeleton ratingFirst = buildVariant(context, true);
        RouteSkeleton centerFirst = buildVariant(context, false);
        RouteScore ratingScore = scorer.score(context, greedyRoute(ratingFirst));
        RouteScore centerScore = scorer.score(context, greedyRoute(centerFirst));
        boolean centerBetter = centerScore.total() > ratingScore.total();
        RouteSkeleton chosen = centerBetter ? centerFirst : ratingFirst;
        int best = Math.max(ratingScore.total(), centerScore.total());
        String note = "算法骨架：" + chosen.strategyNote() + "；变体择优="
            + (centerBetter ? "中心优先" : "评分优先")
            + "（评分优先 " + ratingScore.total() + " / 中心优先 " + centerScore.total() + "）";
        log.info("[PlanV2][Skeleton] 生成完成 days={} score={} note={}",
            chosen.safeDays().size(), best, note);
        return new RouteSkeleton(chosen.safeDays(), note, best);
    }

    /** 骨架 → 贪心路线：每天按「锁定必去 → 短名单顺序」取 min~max 个，酒店/餐食直接用骨架结果。 */
    public PlannedRoute greedyRoute(RouteSkeleton skeleton) {
        Set<String> used = new HashSet<>();
        List<PlannedDay> days = new ArrayList<>();
        for (DaySkeleton day : skeleton.safeDays()) {
            LinkedHashSet<String> ordered = new LinkedHashSet<>(day.safeLocked());
            ordered.addAll(day.safeShortlist());
            List<PlannedStop> stops = new ArrayList<>();
            int target = day.minStops();
            if (ordered.size() >= day.minStops() * 2) {
                target = Math.min(day.maxStops(), target + 1);
            }
            for (String id : ordered) {
                if (stops.size() >= target) {
                    break;
                }
                if (!used.add(id)) {
                    continue;
                }
                stops.add(new PlannedStop(id));
            }
            days.add(new PlannedDay(day.dayIndex(), List.copyOf(stops), day.safeMealPoiIds(),
                day.hotelId(), day.safeThemeHint()));
        }
        return new PlannedRoute(List.copyOf(days), "hybrid-algo");
    }

    private RouteSkeleton buildVariant(PlanningContext context, boolean ratingFirst) {
        List<String> dayCities = context.dayCities();
        List<DaySkeleton> days = new ArrayList<>();
        Set<String> reserved = new HashSet<>();
        int index = 0;
        while (index < dayCities.size()) {
            String city = dayCities.get(index);
            int end = index;
            while (end < dayCities.size() && dayCities.get(end).equals(city)) {
                end++;
            }
            days.addAll(buildCityBlock(context, city, index, end - index, ratingFirst, reserved));
            index = end;
        }
        return new RouteSkeleton(List.copyOf(days),
            ratingFirst ? "评分优先聚类" : "中心优先聚类", 0);
    }

    private List<DaySkeleton> buildCityBlock(
        PlanningContext context,
        String city,
        int startIndex,
        int blockDays,
        boolean ratingFirst,
        Set<String> reserved
    ) {
        MapPoint center = context.catalog().center(city);
        List<String> candidates = context.catalog().attractionIds(city).stream()
            .filter(id -> !reserved.contains(id))
            .filter(id -> context.catalog().attraction(id).isPresent())
            .filter(id -> !avoided(context, context.catalog().attraction(id).orElseThrow()))
            .toList();
        List<String> sorted = sortByBase(context, candidates, center);
        Set<String> mustSeeNames = context.requirements().safeMustSee().stream()
            .filter(item -> item != null && !item.isBlank())
            .map(String::trim)
            .collect(Collectors.toCollection(LinkedHashSet::new));

        List<String> remoteCandidates = new ArrayList<>();
        List<String> urbanCandidates = new ArrayList<>();
        List<String> remoteMust = new ArrayList<>();
        List<String> urbanMust = new ArrayList<>();
        for (String id : sorted) {
            MapPoi poi = context.catalog().attraction(id).orElseThrow();
            boolean remote = PlanningGeoPolicy.remote(context.drive(), center, poi.location());
            boolean must = mustSeeNames.stream().anyMatch(item -> poi.name() != null && poi.name().contains(item));
            if (remote) {
                remoteCandidates.add(id);
                if (must) {
                    remoteMust.add(id);
                }
            } else {
                urbanCandidates.add(id);
                if (must) {
                    urbanMust.add(id);
                }
            }
        }

        int remoteSlots = Math.min(remoteMust.size(), blockDays);
        // 仅在用户点名了远郊必去，或市区景点不足以支撑全部天数时才分配远郊日，避免无故把游客拉去往返 3 小时的远郊。
        if (remoteSlots == 0 && urbanCandidates.size() < blockDays * 2 && !remoteCandidates.isEmpty()
            && PlanningGeoPolicy.maxRemoteDays(context.dayCities().size()) >= 1) {
            remoteSlots = 1;
        }
        // 候选全部是远郊点时整段按远郊日安排，避免出现空簇导致取不到片区。
        if (urbanCandidates.isEmpty() && !remoteCandidates.isEmpty()) {
            remoteSlots = blockDays;
        }
        int urbanSlots = blockDays - remoteSlots;

        List<List<String>> clusters = orderClusters(
            context,
            cluster(context, urbanCandidates, urbanSlots, center, ratingFirst, urbanMust),
            center
        );
        clusters = alignClustersWithWeather(context, clusters, startIndex);
        Set<String> blockCores = new HashSet<>();
        clusters.forEach(blockCores::addAll);
        List<MapPoint> anchors = new ArrayList<>();
        for (List<String> cluster : clusters) {
            anchors.add(anchorOf(context, cluster, center));
        }
        String hotelId = bestHotel(context, city, anchors);
        MapPoint hotelPoint = hotelId == null ? null : context.catalog().hotel(hotelId).map(MapPoi::location).orElse(null);

        Set<String> usedMeals = new HashSet<>();
        Set<String> usedBrands = new HashSet<>();
        Map<String, Integer> tripBucketCounts = new HashMap<>();
        int travelMonth = SeasonalPoiFilter.parseMonth(context.requirements().safeStartDate());
        List<DaySkeleton> result = new ArrayList<>();
        int baseMax = context.requirements().maxStopsPerDay();
        int baseMin = "intense".equals(context.requirements().safePace()) && baseMax >= 3 ? 3 : 2;

        for (int offset = 0; offset < blockDays; offset++) {
            int dayIndex = startIndex + offset;
            boolean transferDay = startIndex > 0 && offset == 0;
            boolean remoteDay = offset >= urbanSlots;
            int minStops = baseMin;
            int maxStops = Math.min(baseMax, context.maxStopsForDay(dayIndex));
            if (transferDay) {
                minStops = 1;
            }
            if (context.isStatutoryHoliday(dayIndex)) {
                minStops = Math.min(minStops, maxStops);
            }
            if (remoteDay) {
                minStops = 1;
                maxStops = 1;
            }
            List<String> core;
            List<String> shortlist;
            List<String> locked;
            MapPoint anchor;
            String zoneName;
            if (remoteDay) {
                int remoteOffset = offset - urbanSlots;
                List<String> pool = new ArrayList<>(remoteCandidates);
                // 必去远郊点优先固定到对应远郊日。
                String lockedId = remoteOffset < remoteMust.size() ? remoteMust.get(remoteOffset) : null;
                if (lockedId != null) {
                    pool.remove(lockedId);
                    pool.add(0, lockedId);
                }
                locked = lockedId == null ? List.of() : List.of(lockedId);
                shortlist = pool.stream().limit(SHORTLIST_SIZE).toList();
                core = lockedId == null ? shortlist.stream().limit(1).toList() : locked;
                anchor = core.isEmpty() ? center
                    : anchorOf(context, core, center);
                zoneName = zoneName(context, core, city, true);
            } else {
                core = clusters.get(offset);
                locked = core.stream().filter(urbanMust::contains).toList();
                MapPoint zoneAnchor = anchors.get(offset);
                shortlist = shortlist(context, city, dayIndex, core, locked, candidates, blockCores, center, zoneAnchor,
                    tripBucketCounts, travelMonth);
                // 若某天片区在紧密半径内只有 1 个独立大景点（如仙湖植物园），不强行跨区拉 20km 外的点凑 2 站。
                if (shortlist.size() == 1) {
                    minStops = 1;
                    maxStops = 1;
                } else {
                    maxStops = Math.min(maxStops, shortlist.size());
                    minStops = Math.min(minStops, maxStops);
                }
                // 更新已排主题桶计数，让后续天数的短名单排序自动分散品类（MMR 跨天防撞车）。
                int expectedPicks = Math.min(minStops, shortlist.size());
                for (int p = 0; p < expectedPicks; p++) {
                    context.catalog().attraction(shortlist.get(p)).ifPresent(poi -> {
                        String bucket = SeasonalPoiFilter.categoryBucket(poi);
                        tripBucketCounts.merge(bucket, 1, Integer::sum);
                    });
                }
                anchor = zoneAnchor;
                zoneName = zoneName(context, core, city, false);
            }
            MapPoint lunchAnchor = core.isEmpty()
                ? anchor
                : context.catalog().attraction(core.getFirst()).map(MapPoi::location).orElse(anchor);
            MapPoint dinnerAnchor = core.size() >= 2
                ? context.catalog().attraction(core.getLast()).map(MapPoi::location).orElse(anchor)
                : (hotelPoint != null ? hotelPoint : anchor);
            List<String> meals = meals(context, city, lunchAnchor, dinnerAnchor, usedMeals, usedBrands);
            result.add(new DaySkeleton(
                dayIndex,
                city,
                zoneName,
                anchor,
                shortlist,
                locked,
                Math.min(minStops, maxStops),
                Math.max(minStops, maxStops),
                remoteDay,
                transferDay,
                hotelId,
                meals,
                themeHint(context, zoneName, core)
            ));
        }
        clusters.forEach(cluster -> reserved.addAll(cluster));
        remoteMust.stream().limit(remoteSlots).forEach(reserved::add);
        return result;
    }

    /**
     * 密度加权片区聚类（Density-Weighted Medoids）：
     * 避免纯最远点选种专门把偏远孤岛或过季点选成某天核心，优先选择「周边景点密集 + 高分 + 应季」的热门片区，
     * 同时保证未覆盖的市区必去点优先获得独立片区种子。
     */
    private List<List<String>> cluster(
        PlanningContext context,
        List<String> candidates,
        int slots,
        MapPoint center,
        boolean ratingFirst,
        List<String> urbanMust
    ) {
        int k = Math.max(1, Math.min(slots, Math.max(1, candidates.size())));
        List<List<String>> clusters = new ArrayList<>();
        if (slots <= 0) {
            return clusters;
        }
        // 即使候选为空也要返回 slots 个空簇，保证上层按天取片区时不会越界。
        for (int i = 0; i < slots; i++) {
            clusters.add(new ArrayList<>());
        }
        if (candidates.isEmpty()) {
            return clusters;
        }
        double tightKm = PlanningGeoPolicy.tightClusterKm(context.drive());
        int travelMonth = SeasonalPoiFilter.parseMonth(context.requirements().safeStartDate());
        List<String> preferences = context.requirements().safePreferences();
        Set<String> mustSet = new HashSet<>(urbanMust == null ? List.of() : urbanMust);

        List<String> seeds = new ArrayList<>();
        List<String> inSeasonCandidates = candidates.stream()
            .filter(id -> mustSet.contains(id)
                || context.catalog().attraction(id)
                    .map(poi -> !SeasonalPoiFilter.isOffSeason(poi, travelMonth))
                    .orElse(true))
            .toList();
        List<String> firstPool = inSeasonCandidates.isEmpty() ? candidates : inSeasonCandidates;
        String first = ratingFirst ? highestRated(context, firstPool) : nearestTo(context, firstPool, center);
        if (first != null) {
            seeds.add(first);
        }
        double neighborRadius = tightKm * 0.75;
        while (seeds.size() < k && seeds.size() < candidates.size()) {
            String bestSeed = null;
            double bestScore = -Double.MAX_VALUE;
            for (String id : candidates) {
                if (seeds.contains(id)) {
                    continue;
                }
                MapPoi poi = context.catalog().attraction(id).orElse(null);
                MapPoint point = poi == null ? null : poi.location();
                double minKm = Double.MAX_VALUE;
                for (String seed : seeds) {
                    MapPoint seedPoint = context.catalog().attraction(seed).map(MapPoi::location).orElse(null);
                    minKm = Math.min(minKm, GeoUtils.km(seedPoint, point));
                }
                // 距离分离度设上限（1.1 * tightKm），避免 18km 孤岛压倒 7km 热门商圈。
                double separation = Math.min(minKm, tightKm * 1.1);
                int neighbors = 0;
                if (point != null && point.available()) {
                    for (String other : candidates) {
                        if (other.equals(id) || seeds.contains(other)) {
                            continue;
                        }
                        MapPoint otherPt = context.catalog().attraction(other).map(MapPoi::location).orElse(null);
                        if (otherPt != null && GeoUtils.km(point, otherPt) <= neighborRadius) {
                            neighbors++;
                        }
                    }
                }
                double densityBonus = Math.min(4, neighbors) * 2.2;
                double mustBonus = (mustSet.contains(id) && minKm > tightKm * 0.8) ? 20.0 : 0.0;
                double prefBonus = (poi != null && PreferenceMatcher.matchesAny(poi, preferences)) ? 1.2 : 0.0;
                double seasonPenalty = (poi == null || mustSet.contains(id))
                    ? 0.0
                    : SeasonalPoiFilter.penalty(poi, travelMonth) * 4.0;
                double centerPenalty = (center == null || point == null) ? 0.0 : GeoUtils.km(center, point) * 0.18;
                double seedScore = separation + densityBonus + mustBonus + prefBonus
                    + rating(context, id) * 0.6 - seasonPenalty - centerPenalty;
                if (seedScore > bestScore + 1e-9) {
                    bestScore = seedScore;
                    bestSeed = id;
                }
            }
            if (bestSeed == null) {
                break;
            }
            seeds.add(bestSeed);
        }
        int capacity = Math.max(1, context.requirements().maxStopsPerDay());
        for (int i = 0; i < seeds.size(); i++) {
            clusters.get(i).add(seeds.get(i));
        }
        for (String id : candidates) {
            if (seeds.contains(id)) {
                continue;
            }
            int bestSlot = -1;
            double bestKm = Double.MAX_VALUE;
            MapPoint point = context.catalog().attraction(id).map(MapPoi::location).orElse(null);
            for (int i = 0; i < seeds.size(); i++) {
                if (clusters.get(i).size() >= capacity) {
                    continue;
                }
                MapPoint seedPoint = context.catalog().attraction(seeds.get(i)).map(MapPoi::location).orElse(null);
                double km = GeoUtils.km(seedPoint, point);
                if (km < bestKm) {
                    bestKm = km;
                    bestSlot = i;
                }
            }
            // 超出片区紧密半径的离群点不再硬塞进远簇核心，杜绝单日内出现 20~30km 跨城折返。
            if (bestSlot >= 0 && bestKm <= tightKm) {
                clusters.get(bestSlot).add(id);
            }
        }
        refineClusters(context, clusters, capacity, center);
        return clusters;
    }

    /** 质心迭代收敛（最多 3 轮）：通过点迁移与跨簇交换把误分到远簇的景点拉回最近片区。 */
    private void refineClusters(
        PlanningContext context,
        List<List<String>> clusters,
        int capacity,
        MapPoint fallback
    ) {
        if (clusters.size() <= 1) {
            return;
        }
        for (int round = 0; round < 3; round++) {
            boolean improved = false;
            List<MapPoint> centroids = clusters.stream()
                .map(c -> anchorOf(context, c, fallback))
                .toList();

            // 1. 若某点离另一个未满簇质心更近，直接迁移（不清空原簇）。
            for (int i = 0; i < clusters.size(); i++) {
                List<String> from = clusters.get(i);
                if (from.size() <= 1) {
                    continue;
                }
                for (int idx = from.size() - 1; idx >= 0; idx--) {
                    String id = from.get(idx);
                    MapPoint pt = context.catalog().attraction(id).map(MapPoi::location).orElse(null);
                    if (pt == null || !pt.available()) {
                        continue;
                    }
                    double curKm = GeoUtils.km(centroids.get(i), pt);
                    int bestTarget = -1;
                    double bestKm = curKm - 0.5;
                    for (int j = 0; j < clusters.size(); j++) {
                        if (j == i || clusters.get(j).size() >= capacity || clusters.get(j).isEmpty()) {
                            continue;
                        }
                        double km = GeoUtils.km(centroids.get(j), pt);
                        if (km < bestKm) {
                            bestKm = km;
                            bestTarget = j;
                        }
                    }
                    if (bestTarget >= 0) {
                        from.remove(idx);
                        clusters.get(bestTarget).add(id);
                        improved = true;
                    }
                }
            }

            // 2. 两两交换：若交换后两点到各自新质心距离之和明显缩短，则交换。
            centroids = clusters.stream().map(c -> anchorOf(context, c, fallback)).toList();
            for (int i = 0; i < clusters.size(); i++) {
                for (int j = i + 1; j < clusters.size(); j++) {
                    List<String> ci = clusters.get(i);
                    List<String> cj = clusters.get(j);
                    for (int a = 0; a < ci.size(); a++) {
                        for (int b = 0; b < cj.size(); b++) {
                            String idA = ci.get(a);
                            String idB = cj.get(b);
                            MapPoint ptA = context.catalog().attraction(idA).map(MapPoi::location).orElse(null);
                            MapPoint ptB = context.catalog().attraction(idB).map(MapPoi::location).orElse(null);
                            if (ptA == null || ptB == null) {
                                continue;
                            }
                            double before = GeoUtils.km(centroids.get(i), ptA) + GeoUtils.km(centroids.get(j), ptB);
                            double after = GeoUtils.km(centroids.get(i), ptB) + GeoUtils.km(centroids.get(j), ptA);
                            if (after + 0.5 < before) {
                                ci.set(a, idB);
                                cj.set(b, idA);
                                improved = true;
                            }
                        }
                    }
                }
            }
            if (!improved) {
                break;
            }
        }
    }

    /** 跨天片区顺路排序：从离市中心最近的片区出发，逐天按最近片区衔接，减少跨城折返。 */
    private List<List<String>> orderClusters(
        PlanningContext context,
        List<List<String>> clusters,
        MapPoint center
    ) {
        if (clusters.size() <= 2) {
            return clusters;
        }
        List<List<String>> remaining = new ArrayList<>(clusters);
        List<List<String>> ordered = new ArrayList<>(clusters.size());
        MapPoint current = center;
        while (!remaining.isEmpty()) {
            int bestIdx = 0;
            double bestKm = Double.MAX_VALUE;
            for (int i = 0; i < remaining.size(); i++) {
                List<String> c = remaining.get(i);
                if (c.isEmpty()) {
                    continue;
                }
                MapPoint centroid = anchorOf(context, c, center);
                double km = current == null ? 0 : GeoUtils.km(current, centroid);
                if (km < bestKm) {
                    bestKm = km;
                    bestIdx = i;
                }
            }
            List<String> picked = remaining.remove(bestIdx);
            ordered.add(picked);
            if (!picked.isEmpty()) {
                current = anchorOf(context, picked, current);
            }
        }
        return ordered;
    }

    /** 若某城同时存在雨天与晴天，优先把含室内场馆最多的片区对齐到雨天。 */
    private List<List<String>> alignClustersWithWeather(
        PlanningContext context,
        List<List<String>> clusters,
        int startIndex
    ) {
        if (clusters.size() <= 1) {
            return clusters;
        }
        List<Integer> rainyOffsets = new ArrayList<>();
        List<Integer> dryOffsets = new ArrayList<>();
        for (int offset = 0; offset < clusters.size(); offset++) {
            if (context.isRainyDay(startIndex + offset)) {
                rainyOffsets.add(offset);
            } else {
                dryOffsets.add(offset);
            }
        }
        if (rainyOffsets.isEmpty() || dryOffsets.isEmpty()) {
            return clusters;
        }
        List<List<String>> adjusted = new ArrayList<>(clusters);
        for (int r : rainyOffsets) {
            int indoorR = countIndoorInCluster(context, adjusted.get(r));
            int bestD = -1;
            int bestIndoor = indoorR;
            for (int d : dryOffsets) {
                int indoorD = countIndoorInCluster(context, adjusted.get(d));
                if (indoorD > bestIndoor) {
                    bestIndoor = indoorD;
                    bestD = d;
                }
            }
            if (bestD >= 0) {
                List<String> tmp = adjusted.get(r);
                adjusted.set(r, adjusted.get(bestD));
                adjusted.set(bestD, tmp);
            }
        }
        return adjusted;
    }

    private int countIndoorInCluster(PlanningContext context, List<String> cluster) {
        int count = 0;
        for (String id : cluster) {
            MapPoi poi = context.catalog().attraction(id).orElse(null);
            if (PlanningSignalSupport.isIndoorFriendly(poi)) {
                count++;
            }
        }
        return count;
    }

    private List<String> shortlist(
        PlanningContext context,
        String city,
        int dayIndex,
        List<String> core,
        List<String> locked,
        List<String> candidates,
        Set<String> blockCores,
        MapPoint center,
        MapPoint anchor,
        Map<String, Integer> tripBucketCounts,
        int travelMonth
    ) {
        LinkedHashSet<String> result = new LinkedHashSet<>(locked);
        Set<String> coreSet = new HashSet<>(core);
        List<String> preferences = context.requirements().safePreferences();
        boolean rainyDay = context.isRainyDay(dayIndex);
        List<String> pool = new ArrayList<>();
        for (String id : core) {
            if (!result.contains(id)) {
                pool.add(id);
            }
        }
        double tightKm = PlanningGeoPolicy.tightClusterKm(context.drive());
        for (String id : candidates) {
            if (!blockCores.contains(id) && !result.contains(id) && !coreSet.contains(id)) {
                double km = GeoUtils.km(anchor, context.catalog().attraction(id)
                    .map(MapPoi::location).orElse(center));
                if (km <= tightKm) {
                    pool.add(id);
                }
            }
        }
        // 雨天时若当前紧密半径内没有室内场馆，允许适度放宽半径吸纳附近室内场馆作为雨天备选锚点。
        if (rainyDay && pool.stream().noneMatch(id ->
            PlanningSignalSupport.isIndoorFriendly(context.catalog().attraction(id).orElse(null)))) {
            double rainRadius = tightKm * 1.6;
            for (String id : candidates) {
                if (!result.contains(id) && !pool.contains(id)) {
                    MapPoi poi = context.catalog().attraction(id).orElse(null);
                    if (PlanningSignalSupport.isIndoorFriendly(poi)
                        && !context.isClosedOnDay(dayIndex, city, poi)
                        && GeoUtils.km(anchor, poi.location() != null ? poi.location() : center) <= rainRadius) {
                        pool.add(id);
                    }
                }
            }
        }
        // MMR 排序：兼顾片区核心归属、评分、偏好匹配、应季性、雨天室内适配、闭馆规避与跨天品类多样性。
        pool.sort(Comparator.comparingDouble((String id) -> -shortlistCandidateScore(
            context, city, dayIndex, id, coreSet.contains(id), anchor, center, preferences,
            tripBucketCounts, travelMonth, rainyDay)));
        for (String id : pool) {
            if (result.size() >= SHORTLIST_SIZE) {
                break;
            }
            result.add(id);
        }
        // 仅当整个短名单为空时才放宽距离兜底。
        if (result.isEmpty()) {
            List<String> fallback = new ArrayList<>();
            for (String id : candidates) {
                if (!blockCores.contains(id)) {
                    fallback.add(id);
                }
            }
            fallback.sort(Comparator.comparingDouble(id -> GeoUtils.km(anchor,
                context.catalog().attraction(id).map(MapPoi::location).orElse(center))));
            for (String id : fallback) {
                result.add(id);
                if (result.size() >= 2) {
                    break;
                }
            }
        }
        return result.stream().limit(SHORTLIST_SIZE).toList();
    }

    private double shortlistCandidateScore(
        PlanningContext context,
        String city,
        int dayIndex,
        String id,
        boolean isCore,
        MapPoint anchor,
        MapPoint center,
        List<String> preferences,
        Map<String, Integer> tripBucketCounts,
        int travelMonth,
        boolean rainyDay
    ) {
        MapPoi poi = context.catalog().attraction(id).orElse(null);
        if (poi == null) {
            return -100.0;
        }
        double score = isCore ? 1.0 : 0.0;
        score += rating(context, id) * 0.45;
        double km = GeoUtils.km(anchor, poi.location() != null ? poi.location() : center);
        score -= km * 0.12;
        if (preferences != null && !preferences.isEmpty() && PreferenceMatcher.matchesAny(poi, preferences)) {
            score += 0.65;
        }
        score -= SeasonalPoiFilter.penalty(poi, travelMonth);
        if (rainyDay) {
            if (PlanningSignalSupport.isIndoorFriendly(poi)) {
                score += 1.15;
            } else if (PlanningSignalSupport.isPureOutdoor(poi)) {
                score -= 0.55;
            }
        }
        if (context.isClosedOnDay(dayIndex, city, poi)) {
            score -= 2.8;
        }
        String bucket = SeasonalPoiFilter.categoryBucket(poi);
        score -= tripBucketCounts.getOrDefault(bucket, 0) * 0.55;
        return score;
    }

    private List<String> meals(
        PlanningContext context,
        String city,
        MapPoint lunchAnchor,
        MapPoint dinnerAnchor,
        Set<String> usedMeals,
        Set<String> usedBrands
    ) {
        List<String> restaurants = context.catalog().restaurantIds(city);
        if (restaurants.isEmpty()) {
            return List.of();
        }
        List<String> meals = new ArrayList<>();
        String lunch = pickMeal(context, restaurants, lunchAnchor, usedMeals, usedBrands, null);
        if (lunch != null) {
            meals.add(lunch);
        }
        String dinner = pickMeal(context, restaurants, dinnerAnchor == null ? lunchAnchor : dinnerAnchor,
            usedMeals, usedBrands, lunch);
        if (dinner != null) {
            meals.add(dinner);
        }
        return List.copyOf(meals);
    }

    private String pickMeal(
        PlanningContext context,
        List<String> restaurants,
        MapPoint anchor,
        Set<String> usedMeals,
        Set<String> usedBrands,
        String excludeId
    ) {
        String best = null;
        double bestKm = Double.MAX_VALUE;
        for (String id : restaurants) {
            MapPoi poi = context.catalog().restaurant(id).orElse(null);
            if (poi == null || usedMeals.contains(id) || id.equals(excludeId)) {
                continue;
            }
            String brand = stripBranch(poi.name());
            if (usedBrands.contains(brand)) {
                continue;
            }
            double km = GeoUtils.km(anchor, poi.location());
            if (km < bestKm) {
                bestKm = km;
                best = id;
            }
        }
        // 候选耗尽时允许复用已有餐厅，保证每天午晚餐不缺失。
        if (best == null) {
            for (String id : restaurants) {
                if (id.equals(excludeId)) {
                    continue;
                }
                MapPoi poi = context.catalog().restaurant(id).orElse(null);
                if (poi == null) {
                    continue;
                }
                double km = GeoUtils.km(anchor, poi.location());
                if (km < bestKm) {
                    bestKm = km;
                    best = id;
                }
            }
        }
        if (best != null) {
            usedMeals.add(best);
            context.catalog().restaurant(best).ifPresent(poi -> usedBrands.add(stripBranch(poi.name())));
        }
        return best;
    }

    private String bestHotel(PlanningContext context, String city, List<MapPoint> anchors) {
        HotelBrandCatalog.Tier targetTier = HotelBrandCatalog.resolveEffectiveTier(
            context.requirements().safeAccommodation(),
            context.requirements().safeBudget(),
            context.totalDays()
        );
        String best = null;
        double bestScore = Double.MAX_VALUE;
        double bestRating = -1;
        int anchorCount = Math.max(1, anchors == null ? 0 : anchors.size());
        for (String id : context.catalog().hotelIds(city)) {
            MapPoi poi = context.catalog().hotel(id).orElse(null);
            if (poi == null) {
                continue;
            }
            double totalKm = 0;
            if (anchors != null) {
                for (MapPoint anchor : anchors) {
                    totalKm += GeoUtils.km(anchor, poi.location());
                }
            }
            double avgKm = totalKm / anchorCount;
            double rating = rating(context, id);
            double effectiveScore = avgKm + HotelBrandCatalog.centroidDistancePenaltyKm(poi, targetTier)
                - Math.max(0.0, rating - 4.2) * 0.4;
            if (effectiveScore < bestScore - 1e-9
                || (Math.abs(effectiveScore - bestScore) < 1e-9 && rating > bestRating)) {
                bestScore = effectiveScore;
                bestRating = rating;
                best = id;
            }
        }
        return best;
    }

    private List<String> sortByBase(PlanningContext context, List<String> ids, MapPoint center) {
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort(Comparator
            .comparingDouble((String id) -> -rating(context, id))
            .thenComparingDouble(id -> GeoUtils.km(center, context.catalog().attraction(id)
                .map(MapPoi::location).orElse(center)))
            .thenComparing(id -> id, Comparator.naturalOrder()));
        return sorted;
    }

    private String highestRated(PlanningContext context, List<String> ids) {
        return ids.stream()
            .max(Comparator.comparingDouble(id -> rating(context, id)))
            .orElse(null);
    }

    private String nearestTo(PlanningContext context, List<String> ids, MapPoint anchor) {
        return ids.stream()
            .min(Comparator.comparingDouble(id -> GeoUtils.km(anchor, context.catalog().attraction(id)
                .map(MapPoi::location).orElse(anchor))))
            .orElse(null);
    }

    private MapPoint anchorOf(PlanningContext context, List<String> ids, MapPoint fallback) {
        double lng = 0;
        double lat = 0;
        int count = 0;
        for (String id : ids) {
            MapPoint point = context.catalog().attraction(id).map(MapPoi::location).orElse(null);
            if (point != null && point.available()) {
                lng += point.longitude();
                lat += point.latitude();
                count++;
            }
        }
        if (count == 0) {
            return fallback;
        }
        return new MapPoint(lng / count, lat / count);
    }

    private String zoneName(PlanningContext context, List<String> core, String city, boolean remote) {
        List<String> names = core.stream()
            .map(id -> context.catalog().attraction(id).map(MapPoi::name).orElse(""))
            .filter(name -> !name.isBlank())
            .limit(2)
            .map(this::shortName)
            .toList();
        if (names.isEmpty()) {
            return remote ? city + "远郊" : city + "市区";
        }
        String zone = String.join("·", names);
        return zone.length() <= 10 ? zone : zone.substring(0, 10);
    }

    private String themeHint(PlanningContext context, String zoneName, List<String> core) {
        String theme = zoneName;
        if (theme.length() < 6) {
            String top = core.stream()
                .map(id -> context.catalog().attraction(id).map(MapPoi::name).orElse(""))
                .filter(name -> !name.isBlank())
                .findFirst()
                .map(this::shortName)
                .orElse("");
            if (!top.isBlank()) {
                theme = theme + top;
            }
        }
        return theme.length() <= 10 ? theme : theme.substring(0, 10);
    }

    private String shortName(String name) {
        if (name == null) {
            return "";
        }
        String cleaned = stripBranch(name)
            .replace("博物院", "")
            .replace("博物馆", "")
            .replace("风景区", "")
            .replace("景区", "")
            .replace("公园", "")
            .trim();
        if (cleaned.isBlank()) {
            cleaned = stripBranch(name);
        }
        return cleaned.length() <= 5 ? cleaned : cleaned.substring(0, 5);
    }

    private String stripBranch(String name) {
        return name == null ? "" : name.replaceAll("[（(].*?[)）]", "").trim();
    }

    /** 候选池理论上已过滤避开项，这里再兜一层，避免手工构造的目录混入。 */
    private boolean avoided(PlanningContext context, MapPoi poi) {
        if (context.requirements().safeAvoid().isEmpty()) {
            return false;
        }
        String text = (poi.name() == null ? "" : poi.name()) + (poi.type() == null ? "" : poi.type());
        return context.requirements().safeAvoid().stream()
            .anyMatch(item -> item != null && !item.isBlank() && text.contains(item.trim()));
    }

    private double rating(PlanningContext context, String id) {
        MapPoi poi = context.catalog().attraction(id).orElse(null);
        if (poi != null) {
            return parseRating(poi.rating());
        }
        MapPoi hotel = context.catalog().hotel(id).orElse(null);
        return hotel == null ? 0 : parseRating(hotel.rating());
    }

    private double parseRating(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
