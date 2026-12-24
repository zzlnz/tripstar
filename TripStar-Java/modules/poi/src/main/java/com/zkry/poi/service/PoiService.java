package com.zkry.poi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.poi.domain.PoiEntity;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.AmapSyncResult;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.KnowledgePoiUpsert;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.dto.PoiDtos.PoiSaveRequest;
import com.zkry.poi.dto.PoiDtos.PoiSearchQuery;
import com.zkry.poi.dto.PoiDtos.PoiSkuSaveRequest;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.mapper.PoiMapper;
import com.zkry.poi.mapper.PoiSkuMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * POI 与门票/房型 SKU 业务服务。
 */
@Service
public class PoiService {

    private static final Logger log = LoggerFactory.getLogger(PoiService.class);
    public static final String CAT_ATTRACTION = "ATTRACTION";
    public static final String CAT_HOTEL = "HOTEL";
    public static final String CAT_RESTAURANT = "RESTAURANT";
    public static final String SKU_TICKET = "TICKET";
    public static final String SKU_ROOM = "ROOM";

    private static final Set<String> VALID_CATEGORIES = Set.of(CAT_ATTRACTION, CAT_HOTEL, CAT_RESTAURANT);
    private static final List<String> INDOOR_KEYWORDS = List.of(
        "博物馆", "科技馆", "美术馆", "纪念馆", "展览馆", "海洋馆", "水族馆",
        "艺术中心", "剧院", "书店", "商场", "购物中心", "室内"
    );
    private static final List<String> FREE_KEYWORDS = List.of(
        "公园", "广场", "步行街", "古街", "老街", "博物馆", "纪念馆", "海滩", "西湖", "书店"
    );
    private static final List<String> MONDAY_CLOSED_KEYWORDS = List.of(
        "博物馆", "博物院", "美术馆", "科技馆", "纪念馆", "故宫"
    );
    private static final List<String> NIGHT_SPOT_KEYWORDS = List.of(
        "夜市", "外滩", "洪崖洞", "不夜城", "夫子庙", "锦里", "宽窄巷子", "步行街", "古街", "夜景", "游船"
    );
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> LIVE_FETCH_COOLDOWN =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final long LIVE_FETCH_COOLDOWN_MS = 10 * 60 * 1000L;

    private final PoiMapper poiMapper;
    private final PoiSkuMapper poiSkuMapper;
    private final PoiCacheService cacheService;
    private final AmapMapContextService amapMapContextService;

    public PoiService(
        PoiMapper poiMapper,
        PoiSkuMapper poiSkuMapper,
        PoiCacheService cacheService,
        AmapMapContextService amapMapContextService
    ) {
        this.poiMapper = poiMapper;
        this.poiSkuMapper = poiSkuMapper;
        this.cacheService = cacheService;
        this.amapMapContextService = amapMapContextService;
    }

    public PageResult<PoiSummaryVO> searchPois(PoiSearchQuery query) {
        return searchPois(query, false);
    }

    /**
     * 分页搜索 POI；当 autoFetch=true 且指定城市本地记录不足时，自动实时回源高德 v5 API 并沉淀入库（Read-Through）。
     */
    public PageResult<PoiSummaryVO> searchPois(PoiSearchQuery query, boolean autoFetch) {
        PoiSearchQuery q = query == null ? new PoiSearchQuery() : query;
        int pageNum = Math.max(1, q.getPageNum());
        int pageSize = Math.min(Math.max(1, q.getPageSize()), 100);
        if (q.getCategory() != null && !q.getCategory().isBlank()) {
            q.setCategory(q.getCategory().trim().toUpperCase(Locale.ROOT));
        }
        Page<PoiSummaryVO> page = new Page<>(pageNum, pageSize);
        IPage<PoiSummaryVO> result = poiMapper.selectPoiPage(page, q);

        if (autoFetch && !isBlank(q.getCity()) && pageNum == 1 && result.getTotal() < 4) {
            boolean synced = autoFetchFromAmapIfNeeded(q.getCity().trim(), q.getCategory(), q.getKeyword());
            if (synced) {
                result = poiMapper.selectPoiPage(new Page<>(pageNum, pageSize), q);
            }
        }
        return PageResult.of(result.getRecords(), result.getTotal(), pageNum, pageSize);
    }

    /**
     * 供普通游客按任意城市+关键词实时向高德回源并自动沉淀入库（内置 10 分钟冷却防刷配额）。
     */
    public boolean autoFetchFromAmapIfNeeded(String city, String category, String keyword) {
        if (isBlank(city)) {
            return false;
        }
        String trimmedCity = city.trim();
        String safeCat = isBlank(category) ? "ALL" : category.trim().toUpperCase(Locale.ROOT);
        String safeKw = isBlank(keyword) ? "" : keyword.trim();
        String cooldownKey = trimmedCity + "|" + safeCat + "|" + safeKw;
        long now = System.currentTimeMillis();
        Long lastAt = LIVE_FETCH_COOLDOWN.get(cooldownKey);
        if (lastAt != null && (now - lastAt) < LIVE_FETCH_COOLDOWN_MS) {
            return false;
        }
        LIVE_FETCH_COOLDOWN.put(cooldownKey, now);
        try {
            int inserted = 0;
            if (!safeKw.isBlank()) {
                String amapType = CAT_HOTEL.equals(safeCat) ? "100000"
                    : (CAT_RESTAURANT.equals(safeCat) ? "050000" : (CAT_ATTRACTION.equals(safeCat) ? "110000" : ""));
                List<MapPoi> found = amapMapContextService.searchPois(trimmedCity, safeKw, amapType, 10);
                String targetCat = "ALL".equals(safeCat) ? inferCategoryFromType(found) : safeCat;
                inserted += importBatch(trimmedCity, targetCat, found)[0];
            } else if ("ALL".equals(safeCat)) {
                AmapSyncResult sync = syncFromAmap(trimmedCity, 8);
                inserted += sync.insertedCount();
            } else {
                String amapType = CAT_HOTEL.equals(safeCat) ? "100000"
                    : (CAT_RESTAURANT.equals(safeCat) ? "050000" : "110000");
                String kw = CAT_HOTEL.equals(safeCat) ? "热门酒店"
                    : (CAT_RESTAURANT.equals(safeCat) ? "地道美食 特色餐厅" : "热门景点 风景名胜 博物馆");
                List<MapPoi> found = amapMapContextService.searchPois(trimmedCity, kw, amapType, 10);
                inserted += importBatch(trimmedCity, safeCat, found)[0];
            }
            if (inserted > 0) {
                cacheService.evictAllPoiDetails();
                log.info("[POI-ReadThrough] 自动实时回源高德并入库 city={} category={} keyword={} inserted={}",
                    trimmedCity, safeCat, safeKw, inserted);
                return true;
            }
        } catch (Exception ex) {
            log.warn("[POI-ReadThrough] 自动回源高德失败（静默降级本地库） city={} reason={}", trimmedCity, ex.getMessage());
        }
        return false;
    }

    private String inferCategoryFromType(List<MapPoi> pois) {
        if (pois == null || pois.isEmpty() || pois.getFirst().type() == null) {
            return CAT_ATTRACTION;
        }
        String t = pois.getFirst().type();
        if (t.contains("住宿") || t.contains("酒店") || t.contains("宾馆")) {
            return CAT_HOTEL;
        }
        if (t.contains("餐饮") || t.contains("美食") || t.contains("餐厅")) {
            return CAT_RESTAURANT;
        }
        return CAT_ATTRACTION;
    }

    public List<PoiSummaryVO> listCityPois(
        String city,
        String category,
        Boolean indoorOnly,
        BigDecimal maxPrice,
        String keyword,
        int limit
    ) {
        PoiSearchQuery q = new PoiSearchQuery();
        q.setCity(city);
        q.setCategory(category);
        q.setIndoorOnly(indoorOnly);
        q.setMaxPrice(maxPrice);
        q.setKeyword(keyword);
        q.setIncludeDisabled(false);
        q.setPageNum(1);
        q.setPageSize(Math.min(Math.max(limit, 1), 50));
        return searchPois(q).getRecords();
    }

    public List<CityStatVO> listCityStats() {
        return cacheService.getOrLoadCityStats(poiMapper::selectCityStats);
    }

    public PoiDetailVO getPoiDetail(Long poiId) {
        if (poiId == null) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "POI ID 不能为空");
        }
        PoiDetailVO detail = cacheService.getOrLoadDetail(poiId, () -> {
            PoiEntity entity = poiMapper.selectById(poiId);
            if (entity == null) {
                return null;
            }
            List<PoiSkuEntity> skus = listSkusByPoiId(poiId);
            return toDetail(entity, skus);
        });
        if (detail == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "POI 不存在");
        }
        return detail;
    }

    public List<PoiSkuEntity> listSkusByPoiId(Long poiId) {
        if (poiId == null) {
            return List.of();
        }
        return poiSkuMapper.selectList(new LambdaQueryWrapper<PoiSkuEntity>()
            .eq(PoiSkuEntity::getPoiId, poiId)
            .orderByAsc(PoiSkuEntity::getPrice)
            .orderByAsc(PoiSkuEntity::getId));
    }

    public PoiSkuEntity requireSku(Long skuId) {
        PoiSkuEntity sku = poiSkuMapper.selectById(skuId);
        if (sku == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "所选门票/房型 SKU 不存在");
        }
        return sku;
    }

    public Optional<PoiDetailVO> findByCityAndName(String city, String name) {
        if (isBlank(name)) {
            return Optional.empty();
        }
        String trimmedName = name.trim();
        LambdaQueryWrapper<PoiEntity> exact = new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getStatus, 1)
            .eq(PoiEntity::getName, trimmedName);
        if (!isBlank(city)) {
            exact.eq(PoiEntity::getCity, city.trim());
        }
        PoiEntity entity = poiMapper.selectOne(exact.last("LIMIT 1"));
        if (entity == null && !isBlank(city)) {
            entity = poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getStatus, 1)
                .eq(PoiEntity::getCity, city.trim())
                .like(PoiEntity::getName, trimmedName)
                .orderByDesc(PoiEntity::getRating)
                .last("LIMIT 1"));
        }
        if (entity == null) {
            return Optional.empty();
        }
        return Optional.of(toDetail(entity, listSkusByPoiId(entity.getId())));
    }

    @Transactional(rollbackFor = Exception.class)
    public PoiDetailVO createPoi(PoiSaveRequest request) {
        validatePoiRequest(request);
        String category = normalizeCategory(request.getCategory());
        PoiEntity entity = new PoiEntity();
        applyPoiFields(entity, request, category);
        entity.setStatus(request.getStatus() == null ? 1 : request.getStatus());
        poiMapper.insert(entity);

        if (!CAT_RESTAURANT.equals(category)
            && (request.getDefaultSkuPrice() != null || !isBlank(request.getDefaultSkuName()))) {
            PoiSkuEntity sku = new PoiSkuEntity();
            sku.setPoiId(entity.getId());
            sku.setSkuType(CAT_HOTEL.equals(category) ? SKU_ROOM : SKU_TICKET);
            sku.setSkuName(isBlank(request.getDefaultSkuName())
                ? (CAT_HOTEL.equals(category) ? "标准大床房" : "标准成人票")
                : request.getDefaultSkuName().trim());
            sku.setPrice(request.getDefaultSkuPrice() != null
                ? request.getDefaultSkuPrice()
                : safePrice(entity.getRefPrice()));
            int stock = request.getDefaultSkuStock() == null || request.getDefaultSkuStock() <= 0
                ? (CAT_HOTEL.equals(category) ? 20 : 100)
                : request.getDefaultSkuStock();
            sku.setTotalStock(stock);
            sku.setAvailableStock(stock);
            sku.setVersion(0);
            sku.setStatus(1);
            poiSkuMapper.insert(sku);
        }

        cacheService.evictCityStats();
        return getPoiDetail(entity.getId());
    }

    @Transactional(rollbackFor = Exception.class)
    public PoiDetailVO updatePoi(Long id, PoiSaveRequest request) {
        PoiEntity existing = poiMapper.selectById(id);
        if (existing == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "待修改的 POI 不存在");
        }
        validatePoiRequest(request);
        String category = normalizeCategory(request.getCategory());
        applyPoiFields(existing, request, category);
        if (request.getStatus() != null) {
            existing.setStatus(request.getStatus());
        }
        poiMapper.updateById(existing);
        cacheService.evictDetail(id);
        cacheService.evictCityStats();
        return getPoiDetail(id);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deletePoi(Long id) {
        PoiEntity existing = poiMapper.selectById(id);
        if (existing == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "POI 不存在");
        }
        poiMapper.deleteById(id);
        poiSkuMapper.delete(new LambdaQueryWrapper<PoiSkuEntity>().eq(PoiSkuEntity::getPoiId, id));
        cacheService.evictDetail(id);
        cacheService.evictCityStats();
    }

    @Transactional(rollbackFor = Exception.class)
    public PoiSkuEntity createSku(Long poiId, PoiSkuSaveRequest request) {
        PoiEntity poi = poiMapper.selectById(poiId);
        if (poi == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "所属 POI 不存在");
        }
        if (request == null || isBlank(request.getSkuName())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "门票/房型名称不能为空");
        }
        PoiSkuEntity sku = new PoiSkuEntity();
        sku.setPoiId(poiId);
        sku.setSkuName(request.getSkuName().trim());
        sku.setSkuType(isBlank(request.getSkuType())
            ? (CAT_HOTEL.equals(poi.getCategory()) ? SKU_ROOM : SKU_TICKET)
            : request.getSkuType().trim().toUpperCase(Locale.ROOT));
        sku.setPrice(safePrice(request.getPrice()));
        int totalStock = request.getTotalStock() == null ? 50 : Math.max(0, request.getTotalStock());
        int availableStock = request.getAvailableStock() == null
            ? totalStock
            : Math.min(totalStock, Math.max(0, request.getAvailableStock()));
        sku.setTotalStock(totalStock);
        sku.setAvailableStock(availableStock);
        sku.setVersion(0);
        sku.setStatus(request.getStatus() == null ? 1 : request.getStatus());
        poiSkuMapper.insert(sku);
        cacheService.evictDetail(poiId);
        return sku;
    }

    @Transactional(rollbackFor = Exception.class)
    public PoiSkuEntity updateSku(Long skuId, PoiSkuSaveRequest request) {
        PoiSkuEntity sku = requireSku(skuId);
        if (request == null) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "SKU 修改参数不能为空");
        }
        if (!isBlank(request.getSkuName())) {
            sku.setSkuName(request.getSkuName().trim());
        }
        if (!isBlank(request.getSkuType())) {
            sku.setSkuType(request.getSkuType().trim().toUpperCase(Locale.ROOT));
        }
        if (request.getPrice() != null) {
            sku.setPrice(safePrice(request.getPrice()));
        }
        if (request.getTotalStock() != null) {
            sku.setTotalStock(Math.max(0, request.getTotalStock()));
        }
        if (request.getAvailableStock() != null) {
            sku.setAvailableStock(Math.max(0, Math.min(sku.getTotalStock(), request.getAvailableStock())));
        }
        if (request.getStatus() != null) {
            sku.setStatus(request.getStatus());
        }
        int expectedVersion = sku.getVersion() == null ? 0 : sku.getVersion();
        int updated = poiSkuMapper.updateSkuWithVersion(sku, expectedVersion);
        if (updated != 1) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "SKU 已被并发修改或库存刚发生变动，请刷新后重试");
        }
        sku.setVersion(expectedVersion + 1);
        cacheService.evictDetail(sku.getPoiId());
        return sku;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSku(Long skuId) {
        PoiSkuEntity sku = requireSku(skuId);
        poiSkuMapper.deleteById(skuId);
        cacheService.evictDetail(sku.getPoiId());
    }

    /**
     * 供订单模块调用：乐观锁原子扣减库存，并立即失效 POI 详情缓存。
     */
    public boolean deductStockOptimistic(Long skuId, int quantity, int expectedVersion) {
        int rows = poiSkuMapper.deductStockWithVersion(skuId, quantity, expectedVersion);
        if (rows > 0) {
            PoiSkuEntity sku = poiSkuMapper.selectById(skuId);
            if (sku != null) {
                cacheService.evictDetail(sku.getPoiId());
            }
            return true;
        }
        return false;
    }

    /**
     * 供订单模块调用：取消/退款/超时关单回补库存，并失效 POI 详情缓存。
     */
    public void restoreStock(Long skuId, int quantity) {
        poiSkuMapper.restoreStock(skuId, quantity);
        PoiSkuEntity sku = poiSkuMapper.selectById(skuId);
        if (sku != null) {
            cacheService.evictDetail(sku.getPoiId());
        }
    }

    /**
     * 一键从高德地图 API 同步指定城市的景点、酒店、餐饮入库（幂等去重 + 自动初始化默认 SKU）。
     */
    @Transactional(rollbackFor = Exception.class)
    public AmapSyncResult syncFromAmap(String city, int limitPerCategory) {
        if (isBlank(city)) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请输入要同步的城市名称，例如：上海、西安");
        }
        String trimmedCity = city.trim();
        int limit = Math.min(Math.max(limitPerCategory, 2), 15);
        int fetched = 0;
        int inserted = 0;
        int skipped = 0;
        int createdSkus = 0;

        try {
            List<MapPoi> attractions = amapMapContextService.searchPois(trimmedCity, "景点 风景名胜 博物馆", "110000", limit);
            List<MapPoi> hotels = amapMapContextService.searchPois(trimmedCity, "酒店", "100000", Math.max(3, limit / 2));
            List<MapPoi> restaurants = amapMapContextService.searchPois(trimmedCity, "美食 特色菜", "050000", Math.max(3, limit / 2));

            int[] r1 = importBatch(trimmedCity, CAT_ATTRACTION, attractions);
            int[] r2 = importBatch(trimmedCity, CAT_HOTEL, hotels);
            int[] r3 = importBatch(trimmedCity, CAT_RESTAURANT, restaurants);

            fetched = attractions.size() + hotels.size() + restaurants.size();
            inserted = r1[0] + r2[0] + r3[0];
            skipped = r1[1] + r2[1] + r3[1];
            createdSkus = r1[2] + r2[2] + r3[2];
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException("高德 POI 同步被中断，请重试");
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException("调用高德同步 POI 失败：" + ex.getMessage());
        }

        cacheService.evictAllPoiDetails();
        log.info("[POI-Sync] 高德同步完成 city={} fetched={} inserted={} skipped={} createdSkus={}",
            trimmedCity, fetched, inserted, skipped, createdSkus);
        return new AmapSyncResult(trimmedCity, fetched, inserted, skipped, createdSkus);
    }

    /**
     * 将单条高德实时 POI 沉淀到本地数据库（若已存在则直接返回既有记录），用于攻略文本导入或实时探索。
     */
    @Transactional(rollbackFor = Exception.class)
    public PoiEntity upsertFromAmapPoi(String city, String category, MapPoi poi) {
        if (isBlank(city) || poi == null || isBlank(poi.name())) {
            return null;
        }
        String trimmedCity = city.trim();
        String name = poi.name().trim();
        String safeCat = VALID_CATEGORIES.contains(category == null ? "" : category.trim().toUpperCase(Locale.ROOT))
            ? category.trim().toUpperCase(Locale.ROOT)
            : inferCategoryFromType(List.of(poi));

        PoiEntity existing = poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getCity, trimmedCity)
            .eq(PoiEntity::getName, name)
            .last("LIMIT 1"));
        if (existing != null) {
            return existing;
        }
        if (!isBlank(poi.amapId())) {
            PoiEntity byAmap = poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getAmapPoiId, poi.amapId().trim())
                .last("LIMIT 1"));
            if (byAmap != null) {
                return byAmap;
            }
        }
        importBatch(trimmedCity, safeCat, List.of(poi));
        return poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getCity, trimmedCity)
            .eq(PoiEntity::getName, name)
            .last("LIMIT 1"));
    }

    private int[] importBatch(String city, String category, List<MapPoi> pois) {
        int inserted = 0;
        int skipped = 0;
        int createdSkus = 0;
        if (pois == null) {
            return new int[]{0, 0, 0};
        }
        for (MapPoi poi : pois) {
            if (poi == null || isBlank(poi.name())) {
                continue;
            }
            String name = poi.name().trim();
            Long exists = poiMapper.selectCount(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getCity, city)
                .eq(PoiEntity::getName, name));
            if (exists != null && exists > 0) {
                skipped++;
                continue;
            }
            String realAmapId = !isBlank(poi.amapId())
                ? poi.amapId().trim()
                : "AMAP_" + Math.abs((city + "|" + name).hashCode());
            Long idExists = poiMapper.selectCount(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getAmapPoiId, realAmapId));
            if (idExists != null && idExists > 0) {
                skipped++;
                continue;
            }

            boolean indoor = CAT_HOTEL.equals(category)
                || CAT_RESTAURANT.equals(category)
                || isLikelyIndoor(name, poi.type());
            // 无高德真实参考价时不编造估算价（仅对明确免费的开放景点记 0，其余置 null 不写价格）
            BigDecimal refPrice = resolveVerifiedInitialPrice(category, name, poi.type(), poi);

            PoiEntity entity = new PoiEntity();
            entity.setAmapPoiId(truncate(realAmapId, 60));
            entity.setCity(truncate(city, 60));
            entity.setName(truncate(name, 120));
            entity.setCategory(category);
            entity.setAddress(truncate(poi.address() == null ? "" : poi.address().trim(), 240));
            if (poi.location() != null && poi.location().available()) {
                entity.setLongitude(BigDecimal.valueOf(poi.location().longitude()).setScale(6, RoundingMode.HALF_UP));
                entity.setLatitude(BigDecimal.valueOf(poi.location().latitude()).setScale(6, RoundingMode.HALF_UP));
            }
            entity.setRating(parseRating(poi.rating()));
            entity.setOpenTime(truncate(resolveOpenTime(poi, category), 120));
            entity.setIsIndoor(indoor ? 1 : 0);
            entity.setSuggestedDuration(CAT_ATTRACTION.equals(category) ? 120 : (CAT_RESTAURANT.equals(category) ? 75 : 0));
            entity.setRefPrice(refPrice);
            entity.setTags(truncate(buildTags(category, name, poi.type(), poi.tag(), indoor), 240));
            entity.setImageUrl(truncate(poi.photoUrl() == null ? "" : poi.photoUrl().trim(), 500));
            String extraTag = !isBlank(poi.tag()) ? " · 特色：" + poi.tag() : "";
            String priceSource = poi.hasRealCost() && poi.cost() > 0
                ? "高德参考价"
                : (refPrice != null && refPrice.compareTo(BigDecimal.ZERO) == 0 ? "开放场所" : "高德实时数据");
            entity.setDescription(truncate("高德实时数据（" + priceSource + extraTag + "）", 500));
            entity.setSourceType("amap");
            entity.setStatus(1);
            poiMapper.insert(entity);
            inserted++;

            // 仅当获取到真实/明确免费价格时才创建默认可订 SKU，禁止为未核实价格生成虚假 50 元门票
            if (refPrice != null && (CAT_ATTRACTION.equals(category) || CAT_HOTEL.equals(category))) {
                PoiSkuEntity sku = new PoiSkuEntity();
                sku.setPoiId(entity.getId());
                sku.setSkuType(CAT_HOTEL.equals(category) ? SKU_ROOM : SKU_TICKET);
                sku.setSkuName(CAT_HOTEL.equals(category)
                    ? "舒适大床房（高德同步参考价）"
                    : (refPrice.compareTo(BigDecimal.ZERO) == 0 ? "实名预约免费票" : "标准成人门票"));
                sku.setPrice(refPrice);
                int stock = CAT_HOTEL.equals(category) ? 15 : 100;
                sku.setTotalStock(stock);
                sku.setAvailableStock(stock);
                sku.setVersion(0);
                sku.setStatus(1);
                poiSkuMapper.insert(sku);
                createdSkus++;
            }
        }
        return new int[]{inserted, skipped, createdSkus};
    }

    private void validatePoiRequest(PoiSaveRequest req) {
        if (req == null || isBlank(req.getCity()) || isBlank(req.getName())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "城市与 POI 名称不能为空");
        }
    }

    private String normalizeCategory(String category) {
        String normalized = isBlank(category) ? CAT_ATTRACTION : category.trim().toUpperCase(Locale.ROOT);
        if (!VALID_CATEGORIES.contains(normalized)) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "POI 分类必须为 ATTRACTION / HOTEL / RESTAURANT");
        }
        return normalized;
    }

    /**
     * 活水知识库多维召回：优先返回指定城市未过期（expire_at IS NULL 或 > NOW）且状态正常的 POI，
     * 支持按主分类、细分业态（nightlife/cafe/experience/local_food 等）以及氛围/人群标签打分排序。
     */
    public List<PoiEntity> queryKnowledgePois(
        String city,
        String category,
        String subCategory,
        List<String> vibeHints,
        List<String> audienceHints,
        int limit
    ) {
        if (isBlank(city)) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 60));
        LocalDateTime now = LocalDateTime.now();
        LambdaQueryWrapper<PoiEntity> wrapper = new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getCity, city.trim())
            .eq(PoiEntity::getStatus, 1)
            .and(w -> w.isNull(PoiEntity::getExpireAt).or().gt(PoiEntity::getExpireAt, now));
        if (!isBlank(category)) {
            wrapper.eq(PoiEntity::getCategory, category.trim().toUpperCase(Locale.ROOT));
        }
        if (!isBlank(subCategory)) {
            wrapper.eq(PoiEntity::getSubCategory, subCategory.trim().toLowerCase(Locale.ROOT));
        }
        wrapper.orderByDesc(PoiEntity::getPopularityScore)
            .orderByDesc(PoiEntity::getRating)
            .last("LIMIT " + (safeLimit * 2));
        List<PoiEntity> rows = poiMapper.selectList(wrapper);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        boolean hasHints = (vibeHints != null && !vibeHints.isEmpty())
            || (audienceHints != null && !audienceHints.isEmpty());
        if (!hasHints) {
            return rows.stream().limit(safeLimit).toList();
        }
        return rows.stream()
            .sorted(Comparator.comparingDouble((PoiEntity e) -> -scoreKnowledgeMatch(e, vibeHints, audienceHints)))
            .limit(safeLimit)
            .toList();
    }

    private double scoreKnowledgeMatch(PoiEntity e, List<String> vibeHints, List<String> audienceHints) {
        double score = e.getPopularityScore() == null ? 50.0 : e.getPopularityScore().doubleValue();
        if (e.getRating() != null) {
            score += e.getRating().doubleValue() * 2.0;
        }
        String text = ((e.getVibeTags() == null ? "" : e.getVibeTags()) + " "
            + (e.getTags() == null ? "" : e.getTags()) + " "
            + (e.getHighlights() == null ? "" : e.getHighlights()) + " "
            + (e.getName() == null ? "" : e.getName())).toLowerCase(Locale.ROOT);
        if (vibeHints != null) {
            for (String hint : vibeHints) {
                if (hint != null && !hint.isBlank() && text.contains(hint.trim().toLowerCase(Locale.ROOT))) {
                    score += 12.0;
                }
            }
        }
        String aud = e.getAudienceTags() == null ? "" : e.getAudienceTags().toLowerCase(Locale.ROOT);
        if (audienceHints != null) {
            for (String hint : audienceHints) {
                if (hint != null && !hint.isBlank() && aud.contains(hint.trim().toLowerCase(Locale.ROOT))) {
                    score += 10.0;
                }
            }
        }
        return score;
    }

    /**
     * 活水知识库幂等写回（Write-Back）：
     * 按 {@code amapPoiId} 优先、其次按 {@code (city, name)} 查重，存在则刷新核验时间、TTL 与语义标签，不存在则插入。
     * TTL 分层：景点 60 天 / 酒店 45 天 / 餐厅、酒吧、咖啡等高变动业态 21 天。
     */
    @Transactional(rollbackFor = Exception.class)
    public PoiEntity upsertKnowledgePoi(KnowledgePoiUpsert req) {
        if (req == null || isBlank(req.city()) || isBlank(req.name())) {
            return null;
        }
        String category = normalizeCategory(req.category());
        String subCat = isBlank(req.subCategory()) ? inferSubCategory(category, req.name(), req.tags()) : req.subCategory().trim().toLowerCase(Locale.ROOT);
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expireAt = now.plusDays(ttlDaysFor(category, subCat));

        PoiEntity existing = null;
        if (!isBlank(req.amapPoiId())) {
            existing = poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getAmapPoiId, req.amapPoiId().trim())
                .last("LIMIT 1"));
        }
        if (existing == null) {
            existing = poiMapper.selectOne(new LambdaQueryWrapper<PoiEntity>()
                .eq(PoiEntity::getCity, req.city().trim())
                .eq(PoiEntity::getName, req.name().trim())
                .last("LIMIT 1"));
        }

        if (existing != null) {
            if (!isBlank(req.amapPoiId()) && isBlank(existing.getAmapPoiId())) {
                existing.setAmapPoiId(req.amapPoiId().trim());
            }
            if (!isBlank(req.address())) existing.setAddress(truncate(req.address(), 250));
            if (req.longitude() != null) existing.setLongitude(req.longitude());
            if (req.latitude() != null) existing.setLatitude(req.latitude());
            if (req.rating() != null) existing.setRating(req.rating());
            if (!isBlank(req.openTime())) existing.setOpenTime(truncate(req.openTime(), 120));
            if (req.refPrice() != null && req.refPrice().compareTo(BigDecimal.ZERO) >= 0) {
                existing.setRefPrice(safePrice(req.refPrice()));
            }
            if (!isBlank(req.imageUrl())) existing.setImageUrl(truncate(req.imageUrl(), 500));
            if (!isBlank(req.tags())) existing.setTags(truncate(req.tags(), 250));
            if (!isBlank(req.description())) existing.setDescription(truncate(req.description(), 500));
            existing.setSubCategory(subCat);
            if (!isBlank(req.vibeTags())) existing.setVibeTags(truncate(req.vibeTags(), 250));
            if (!isBlank(req.audienceTags())) existing.setAudienceTags(truncate(req.audienceTags(), 250));
            if (!isBlank(req.bestTimeSlots())) existing.setBestTimeSlots(truncate(req.bestTimeSlots(), 60));
            if (!isBlank(req.highlights())) existing.setHighlights(truncate(req.highlights(), 500));
            if (!isBlank(req.avoidTips())) existing.setAvoidTips(truncate(req.avoidTips(), 250));
            if (req.popularityScore() != null) {
                BigDecimal currentPop = existing.getPopularityScore() == null ? BigDecimal.valueOf(50) : existing.getPopularityScore();
                existing.setPopularityScore(currentPop.max(req.popularityScore()).min(BigDecimal.valueOf(100)));
            }
            if (!isBlank(req.sourceType())) existing.setSourceType(truncate(req.sourceType(), 30));
            existing.setVerifiedAt(now);
            existing.setExpireAt(expireAt);
            existing.setStatus(1);
            poiMapper.updateById(existing);
            cacheService.evictDetail(existing.getId());
            return existing;
        }

        PoiEntity entity = new PoiEntity();
        entity.setAmapPoiId(isBlank(req.amapPoiId()) ? null : req.amapPoiId().trim());
        entity.setCity(req.city().trim());
        entity.setName(truncate(req.name(), 120));
        entity.setCategory(category);
        entity.setSubCategory(subCat);
        entity.setAddress(truncate(req.address() == null ? "" : req.address(), 250));
        entity.setLongitude(req.longitude());
        entity.setLatitude(req.latitude());
        entity.setRating(req.rating() == null ? BigDecimal.valueOf(4.5) : req.rating());
        entity.setOpenTime(isBlank(req.openTime()) ? (CAT_RESTAURANT.equals(category) ? "10:30-22:00" : "09:00-18:00") : truncate(req.openTime(), 120));
        entity.setIsIndoor(req.isIndoor() != null ? req.isIndoor() : (isLikelyIndoor(req.name(), req.tags()) ? 1 : 0));
        entity.setSuggestedDuration(req.suggestedDuration() != null ? req.suggestedDuration() : ("nightlife".equals(subCat) ? 105 : 90));
        // 未获取到准确价格时保持 null，绝不编造 50 元等估算价
        entity.setRefPrice(req.refPrice() != null && req.refPrice().compareTo(BigDecimal.ZERO) >= 0
            ? safePrice(req.refPrice()) : null);
        entity.setTags(truncate(req.tags() == null ? "" : req.tags(), 250));
        entity.setImageUrl(truncate(req.imageUrl() == null ? "" : req.imageUrl(), 500));
        entity.setDescription(truncate(req.description() == null ? "" : req.description(), 500));
        entity.setVibeTags(truncate(req.vibeTags() == null ? "" : req.vibeTags(), 250));
        entity.setAudienceTags(truncate(req.audienceTags() == null ? "" : req.audienceTags(), 250));
        entity.setBestTimeSlots(truncate(req.bestTimeSlots() == null ? "" : req.bestTimeSlots(), 60));
        entity.setHighlights(truncate(req.highlights() == null ? "" : req.highlights(), 500));
        entity.setAvoidTips(truncate(req.avoidTips() == null ? "" : req.avoidTips(), 250));
        entity.setPopularityScore(req.popularityScore() == null ? BigDecimal.valueOf(65.0) : req.popularityScore());
        entity.setFeedbackAccept(0);
        entity.setFeedbackReject(0);
        entity.setSourceType(isBlank(req.sourceType()) ? "web_search" : truncate(req.sourceType(), 30));
        entity.setVerifiedAt(now);
        entity.setExpireAt(expireAt);
        entity.setStatus(1);
        poiMapper.insert(entity);
        return entity;
    }

    /**
     * 隐式行为反馈回写：
     * - 用户保存/采纳行程中的 POI -> feedback_accept + 1，popularity_score 微升 +1.5（封顶 100）；
     * - 用户手动替换/删除该 POI -> feedback_reject + 1，popularity_score 微降 -2.5（保底 10）。
     */
    public boolean recordFeedback(String city, String poiName, boolean accepted) {
        if (isBlank(poiName)) {
            return false;
        }
        LambdaQueryWrapper<PoiEntity> q = new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getName, poiName.trim())
            .last("LIMIT 1");
        if (!isBlank(city)) {
            q.eq(PoiEntity::getCity, city.trim());
        }
        PoiEntity entity = poiMapper.selectOne(q);
        if (entity == null) {
            return false;
        }
        int accept = entity.getFeedbackAccept() == null ? 0 : entity.getFeedbackAccept();
        int reject = entity.getFeedbackReject() == null ? 0 : entity.getFeedbackReject();
        BigDecimal pop = entity.getPopularityScore() == null ? BigDecimal.valueOf(55.0) : entity.getPopularityScore();
        if (accepted) {
            entity.setFeedbackAccept(accept + 1);
            entity.setPopularityScore(pop.add(BigDecimal.valueOf(1.5)).min(BigDecimal.valueOf(100.0)));
        } else {
            entity.setFeedbackReject(reject + 1);
            entity.setPopularityScore(pop.subtract(BigDecimal.valueOf(2.5)).max(BigDecimal.valueOf(10.0)));
        }
        poiMapper.updateById(entity);
        cacheService.evictDetail(entity.getId());
        return true;
    }

    /** 查询已过期的活水库记录，供后台静默复核。 */
    public List<PoiEntity> listExpiredKnowledgePois(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return poiMapper.selectList(new LambdaQueryWrapper<PoiEntity>()
            .eq(PoiEntity::getStatus, 1)
            .isNotNull(PoiEntity::getExpireAt)
            .lt(PoiEntity::getExpireAt, LocalDateTime.now())
            .orderByAsc(PoiEntity::getExpireAt)
            .last("LIMIT " + safeLimit));
    }

    /** 复核发现歇业/已注销时静默下架。 */
    public void deactivatePoi(Long id) {
        if (id == null) return;
        PoiEntity entity = poiMapper.selectById(id);
        if (entity != null) {
            entity.setStatus(0);
            poiMapper.updateById(entity);
            cacheService.evictDetail(id);
        }
    }

    public static int ttlDaysFor(String category, String subCategory) {
        String sub = subCategory == null ? "" : subCategory.toLowerCase(Locale.ROOT);
        if ("nightlife".equals(sub) || "cafe".equals(sub) || "local_food".equals(sub) || "snack".equals(sub)
            || CAT_RESTAURANT.equalsIgnoreCase(category)) {
            return 21;
        }
        if (CAT_HOTEL.equalsIgnoreCase(category) || sub.startsWith("hotel")) {
            return 45;
        }
        return 60;
    }

    private String inferSubCategory(String category, String name, String tags) {
        String text = ((name == null ? "" : name) + " " + (tags == null ? "" : tags)).toLowerCase(Locale.ROOT);
        if (text.contains("酒吧") || text.contains("清吧") || text.contains("酒馆") || text.contains("livehouse")) {
            return "nightlife";
        }
        if (text.contains("咖啡") || text.contains("茶馆") || text.contains("茶室")) {
            return "cafe";
        }
        if (CAT_HOTEL.equals(category)) {
            return "hotel_chain";
        }
        if (CAT_RESTAURANT.equals(category)) {
            return "local_food";
        }
        if (text.contains("博物馆") || text.contains("博物院") || text.contains("美术馆")) {
            return "museum";
        }
        return "scenic";
    }

    private void applyPoiFields(PoiEntity entity, PoiSaveRequest req, String category) {
        if (!isBlank(req.getAmapPoiId())) {
            entity.setAmapPoiId(req.getAmapPoiId().trim());
        }
        entity.setCity(req.getCity().trim());
        entity.setName(req.getName().trim());
        entity.setCategory(category);
        entity.setAddress(req.getAddress() == null ? "" : req.getAddress().trim());
        entity.setLongitude(req.getLongitude());
        entity.setLatitude(req.getLatitude());
        entity.setRating(req.getRating() == null ? BigDecimal.valueOf(4.5) : req.getRating());
        entity.setOpenTime(isBlank(req.getOpenTime()) ? "09:00-18:00" : req.getOpenTime().trim());
        entity.setIsIndoor(req.getIsIndoor() == null ? (CAT_ATTRACTION.equals(category) ? 0 : 1) : req.getIsIndoor());
        entity.setSuggestedDuration(req.getSuggestedDuration() == null ? (CAT_ATTRACTION.equals(category) ? 120 : 0) : req.getSuggestedDuration());
        entity.setRefPrice(req.getRefPrice() == null ? null : safePrice(req.getRefPrice()));
        entity.setTags(req.getTags() == null ? "" : req.getTags().trim());
        entity.setImageUrl(req.getImageUrl() == null ? "" : req.getImageUrl().trim());
        entity.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
    }

    private PoiDetailVO toDetail(PoiEntity entity, List<PoiSkuEntity> skus) {
        PoiDetailVO vo = new PoiDetailVO();
        vo.setId(entity.getId());
        vo.setAmapPoiId(entity.getAmapPoiId());
        vo.setCity(entity.getCity());
        vo.setName(entity.getName());
        vo.setCategory(entity.getCategory());
        vo.setAddress(entity.getAddress());
        vo.setLongitude(entity.getLongitude());
        vo.setLatitude(entity.getLatitude());
        vo.setRating(entity.getRating());
        vo.setOpenTime(entity.getOpenTime());
        vo.setIsIndoor(entity.getIsIndoor());
        vo.setSuggestedDuration(entity.getSuggestedDuration());
        vo.setRefPrice(entity.getRefPrice());
        vo.setTags(entity.getTags());
        vo.setImageUrl(entity.getImageUrl());
        vo.setDescription(entity.getDescription());
        vo.setStatus(entity.getStatus());
        vo.setSkus(skus == null ? List.of() : skus);
        return vo;
    }

    private boolean isLikelyIndoor(String name, String type) {
        String combined = (name == null ? "" : name) + " " + (type == null ? "" : type);
        return INDOOR_KEYWORDS.stream().anyMatch(combined::contains);
    }

    /**
     * 仅在获取到高德真实消费参考价或明确属于免费开放场所时返回初始价格；
     * 未拉取到准确价格信息一律返回 null，绝不编造「50 元」等估算价。
     */
    private BigDecimal resolveVerifiedInitialPrice(String category, String name, String type, MapPoi poi) {
        if (poi != null && poi.hasRealCost() && poi.cost() > 0) {
            return BigDecimal.valueOf(poi.cost()).setScale(2, RoundingMode.HALF_UP);
        }
        if (CAT_ATTRACTION.equals(category)) {
            String text = ((name == null ? "" : name) + " " + (type == null ? "" : type));
            if (FREE_KEYWORDS.stream().anyMatch(text::contains)) {
                return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            }
        }
        return null;
    }

    private BigDecimal parseRating(String rating) {
        if (isBlank(rating)) {
            return BigDecimal.valueOf(4.5);
        }
        try {
            return new BigDecimal(rating.trim()).setScale(1, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            return BigDecimal.valueOf(4.5);
        }
    }

    private String resolveOpenTime(MapPoi poi, String category) {
        if (CAT_HOTEL.equals(category)) {
            return "00:00-24:00";
        }
        String raw = null;
        if (poi.openTimeToday() != null && !poi.openTimeToday().isBlank()) {
            raw = poi.openTimeToday().trim();
        } else if (poi.openTimeWeek() != null && !poi.openTimeWeek().isBlank()) {
            raw = poi.openTimeWeek().trim();
        }
        if (raw == null) {
            return CAT_RESTAURANT.equals(category) ? "10:30-21:30" : "09:00-18:00";
        }
        if (raw.length() > 110 && raw.contains("；")) {
            String first = raw.substring(0, raw.indexOf('；')).trim();
            if (!first.isEmpty()) {
                return truncate(first, 120);
            }
        }
        return truncate(raw, 120);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private String buildTags(String category, String name, String type, String amapTag, boolean indoor) {
        java.util.LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();
        tags.add(CAT_HOTEL.equals(category) ? "住宿" : (CAT_RESTAURANT.equals(category) ? "美食" : "景点"));
        if (indoor && CAT_ATTRACTION.equals(category)) {
            tags.add("室内");
            tags.add("雨天可选");
        }
        if (CAT_ATTRACTION.equals(category) && MONDAY_CLOSED_KEYWORDS.stream().anyMatch(k -> name != null && name.contains(k))) {
            tags.add("周一可能闭馆");
            tags.add("建议提前预约");
        }
        if (CAT_ATTRACTION.equals(category) && NIGHT_SPOT_KEYWORDS.stream().anyMatch(k -> name != null && name.contains(k))) {
            tags.add("夜景推荐");
        }
        if (!isBlank(amapTag)) {
            for (String t : amapTag.split("[,;、\\s]+")) {
                if (!t.isBlank() && tags.size() < 6) {
                    tags.add(t.trim());
                }
            }
        } else if (!isBlank(type)) {
            tags.add(type.split(";")[0]);
        }
        return String.join(",", tags);
    }

    private BigDecimal safePrice(BigDecimal price) {
        if (price == null || price.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO;
        }
        return price.setScale(2, RoundingMode.HALF_UP);
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
