package com.zkry.planning.planning;

import com.zkry.map.dto.MapPoi;
import com.zkry.planning.support.GeoUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 父子景区合并：同城候选里的「西湖」与「西湖-太子湾」只保留一个。
 *
 * <p>调用方按城市分批传入；本类不感知城市，跨城同名景区不会互相影响。
 * 选择顺序：必去 > 评分高 > 名称短 > 字典序，被压掉的一方直接移出候选。
 */
public final class PoiParentChildMerger {

    private static final double MAX_DISTANCE_KM = 2.0;
    private static final double UMBRELLA_ZONE_MAX_KM = 4.5;
    private static final double ULTRA_NEAR_KM = 0.35;
    private static final double BRANCH_MAX_KM = 30.0;
    private static final int MIN_NAME_LENGTH_DIFF = 2;
    private static final int MIN_SHORT_NAME_LENGTH = 2;
    private static final java.util.regex.Pattern BRANCH_SUFFIX_PATTERN = java.util.regex.Pattern.compile(
        "(?:[东南西北中]|新|老|旧|主|总|分|历史民俗|[^\\s]{1,4}(?:路|街|区|岛|湖|山|江))?(?:分馆|馆区|主馆|新馆|老馆|旧馆|东馆|西馆|南馆|北馆|院区|分院|馆)$");

    /** 同机构分馆核心后缀：如「深圳博物馆金田路馆」vs「深圳博物馆新馆」。 */
    private static final List<String> INSTITUTION_ANCHORS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "图书馆", "艺术馆",
        "展览馆", "规划馆", "天文馆", "大剧院", "海洋馆", "动物园", "植物园");

    /** 泛称不参与父子判定，避免「公园」把「人民公园」整片吞掉。 */
    private static final Set<String> GENERIC_SHORT_NAMES = Set.of(
        "公园", "景区", "景点", "博物馆", "纪念馆", "展览馆", "美术馆", "寺庙", "古镇",
        "广场", "园林", "湿地", "寺", "山", "湖", "岛", "宫", "园");

    /** 城市常见泛前缀：同前缀但不同场所（如「人民公园」vs「人民广场」）不得按近邻合并。 */
    private static final Set<String> GENERIC_PREFIXES = Set.of(
        "人民", "中山", "市民", "中心", "城市", "国际", "中央", "和平", "新华",
        "解放", "文化", "体育", "滨海", "生态", "深圳", "杭州", "北京", "上海", "广州");

    /** 大范围总称景区后缀：与带连接符的子景点在 4.5km 内合并。 */
    private static final List<String> UMBRELLA_SUFFIXES = List.of(
        "风景名胜区", "旅游度假区", "风景区", "旅游区");

    /** 这些高德类型统一视为景区族，博物馆与风景名胜可以互为父子。 */
    private static final List<String> SCENIC_KEYWORDS = List.of(
        "风景名胜", "公园", "旅游景点", "寺庙", "古迹", "园林", "博物馆", "展览馆",
        "美术馆", "纪念馆", "科技馆", "图书馆", "艺术馆", "海洋馆", "动物园", "植物园",
        "规划馆", "天文馆", "大剧院", "教堂", "古镇", "湿地", "广场", "观景");

    private PoiParentChildMerger() {
    }

    public static List<MapPoi> merge(List<MapPoi> pois) {
        return merge(pois, Set.of());
    }

    /**
     * @param pois           同一城市的景点候选
     * @param protectedNames 必去名单：命中的景点优先保留
     */
    public static List<MapPoi> merge(List<MapPoi> pois, Set<String> protectedNames) {
        if (pois == null || pois.size() < 2) {
            return pois == null ? List.of() : List.copyOf(pois);
        }
        List<MapPoi> ordered = new ArrayList<>(pois.stream().filter(Objects::nonNull).toList());
        ordered.sort(Comparator
            .comparingInt((MapPoi poi) -> protectedName(poi, protectedNames) ? 0 : 1)
            .thenComparingDouble(poi -> -rating(poi))
            .thenComparingInt(poi -> normalizeName(poi.name()).length())
            .thenComparing(poi -> normalizeName(poi.name())));

        List<MapPoi> kept = new ArrayList<>();
        for (MapPoi poi : ordered) {
            boolean parentChild = kept.stream().anyMatch(existing ->
                sameFamily(existing, poi) && isDuplicateSite(existing, poi));
            if (!parentChild) {
                kept.add(poi);
            }
        }
        return kept;
    }

    /**
     * 三层同地/父子去重判定：
     * 1) 2km 内名称嵌套或同词缀变体（「西湖」vs「西湖-太子湾」、「故宫」vs「故宫博物院」）；
     * 2) 4.5km 内大范围总称景区与带连字符子景点（「西湖风景名胜区」vs「杭州西湖风景名胜区-太子湾公园」）；
     * 3) 350m 内超近同景区共享非泛化核心前缀（「灵隐寺」vs「灵隐飞来峰景区」）。
     */
    static boolean isDuplicateSite(MapPoi a, MapPoi b) {
        if (a.location() == null || !a.location().available()
            || b.location() == null || !b.location().available()) {
            return false;
        }
        double km = GeoUtils.km(a.location(), b.location());
        if (km <= MAX_DISTANCE_KM && relatedNames(a.name(), b.name())) {
            return true;
        }
        if (km <= UMBRELLA_ZONE_MAX_KM && isUmbrellaSubSite(a.name(), b.name())) {
            return true;
        }
        if (km <= BRANCH_MAX_KM && sameInstitutionBranch(a.name(), b.name())) {
            return true;
        }
        return km <= ULTRA_NEAR_KM && sharesScenicPrefix(a.name(), b.name());
    }

    /** 识别同一场馆不同分馆（如「深圳博物馆金田路馆」与「深圳博物馆新馆」），避免同城重复逛两家分馆。 */
    static boolean sameInstitutionBranch(String nameA, String nameB) {
        String a = normalizeName(nameA);
        String b = normalizeName(nameB);
        if (a.length() < 4 || b.length() < 4) {
            return false;
        }
        String rootA = extractInstitutionRoot(a);
        String rootB = extractInstitutionRoot(b);
        if (!rootA.isBlank() && rootA.equals(rootB)) {
            return true;
        }
        String strippedA = stripBranchSuffix(a);
        String strippedB = stripBranchSuffix(b);
        if (strippedA.length() >= 4 && strippedA.equals(strippedB)) {
            return (!rootA.isBlank() || !rootB.isBlank())
                || INSTITUTION_ANCHORS.stream().anyMatch(anchor -> a.contains(anchor) && b.contains(anchor));
        }
        return false;
    }

    private static String stripBranchSuffix(String normalized) {
        String stripped = BRANCH_SUFFIX_PATTERN.matcher(normalized).replaceFirst("");
        return stripped.isBlank() ? normalized : stripped;
    }

    private static String extractInstitutionRoot(String normalized) {
        for (String anchor : INSTITUTION_ANCHORS) {
            int idx = normalized.indexOf(anchor);
            if (idx >= 2) {
                return normalized.substring(0, idx + anchor.length());
            }
        }
        return "";
    }

    private static boolean isUmbrellaSubSite(String nameA, String nameB) {
        if (nameA == null || nameB == null) {
            return false;
        }
        String normA = normalizeName(nameA);
        String normB = normalizeName(nameB);
        boolean aUmbrella = UMBRELLA_SUFFIXES.stream().anyMatch(normA::endsWith);
        boolean bUmbrella = UMBRELLA_SUFFIXES.stream().anyMatch(normB::endsWith);
        if (aUmbrella && nameB.contains("-") && normB.contains(normA)) {
            return true;
        }
        return bUmbrella && nameA.contains("-") && normA.contains(normB);
    }

    /** 350m 内共享 2 字非泛化核心前缀（如「灵隐寺」与「灵隐飞来峰景区」），避免同一景区占两站。 */
    private static boolean sharesScenicPrefix(String nameA, String nameB) {
        String a = normalizeName(nameA);
        String b = normalizeName(nameB);
        if (a.length() < 3 || b.length() < 3) {
            return false;
        }
        String prefix = a.substring(0, 2);
        if (!prefix.equals(b.substring(0, 2)) || GENERIC_PREFIXES.contains(prefix)) {
            return false;
        }
        // 明确不同市政设施后缀（如公园 vs 广场）不合并，避免误杀相邻独立场所。
        boolean distinctCivic = (a.endsWith("公园") && b.endsWith("广场"))
            || (a.endsWith("广场") && b.endsWith("公园"));
        return !distinctCivic;
    }

    /** 名称去括号分店与空白/连接符后，短名是长名子串且长度差 ≥2；或同词缀的语义变体。 */
    static boolean relatedNames(String nameA, String nameB) {
        String a = normalizeName(nameA);
        String b = normalizeName(nameB);
        String shortName = a.length() <= b.length() ? a : b;
        String longName = a.length() <= b.length() ? b : a;
        if (shortName.length() < MIN_SHORT_NAME_LENGTH || GENERIC_SHORT_NAMES.contains(shortName)) {
            return false;
        }
        if (longName.contains(shortName) && longName.length() - shortName.length() >= MIN_NAME_LENGTH_DIFF) {
            return true;
        }
        // 语义变体：长度接近、首尾词缀一致，且字符二元组向量足够相似。
        if (Math.abs(a.length() - b.length()) > 2 || a.length() < 3 || b.length() < 3) {
            return false;
        }
        boolean sameAffix = a.substring(0, 2).equals(b.substring(0, 2))
            && a.substring(a.length() - 2).equals(b.substring(b.length() - 2));
        return sameAffix && PoiNameSimilarity.cosine(a, b) >= 0.5;
    }

    /** 去掉括号内容（分店/别名）与常见连接符，仅用于父子判定。 */
    static String normalizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String noBranch = raw.replaceAll("[（(].*?[)）]", "");
        return noBranch.replaceAll("[\\s\\-－—_·•,，.。:：;；/、'\"“”‘’]", "").trim();
    }

    private static boolean sameFamily(MapPoi a, MapPoi b) {
        return Objects.equals(family(a), family(b));
    }

    private static String family(MapPoi poi) {
        String type = poi.type() == null ? "" : poi.type();
        for (String keyword : SCENIC_KEYWORDS) {
            if (type.contains(keyword)) {
                return "scenic";
            }
        }
        String[] parts = type.split(";");
        for (int i = parts.length - 1; i >= 0; i--) {
            if (!parts[i].isBlank()) {
                return parts[i].trim();
            }
        }
        return "";
    }

    private static boolean withinDistance(MapPoi a, MapPoi b) {
        if (a.location() == null || !a.location().available()
            || b.location() == null || !b.location().available()) {
            return false;
        }
        return GeoUtils.km(a.location(), b.location()) <= MAX_DISTANCE_KM;
    }

    private static boolean protectedName(MapPoi poi, Set<String> names) {
        if (names == null || names.isEmpty() || poi.name() == null || poi.name().isBlank()) {
            return false;
        }
        return names.stream().anyMatch(item -> {
            if (item == null || item.isBlank()) {
                return false;
            }
            String target = item.trim();
            // 只认「景点名包含必去词」或完全同名，避免短名「故宫」反向命中「故宫博物院」而抢占保护位。
            return poi.name().contains(target)
                || normalizeName(poi.name()).equals(normalizeName(target));
        });
    }

    private static double rating(MapPoi poi) {
        if (poi.rating() == null || poi.rating().isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(poi.rating().trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
