package com.zkry.api.poi;

import cn.dev33.satoken.annotation.SaCheckRole;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.domain.R;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.AmapSyncRequest;
import com.zkry.poi.dto.PoiDtos.AmapSyncResult;
import com.zkry.poi.dto.PoiDtos.CityStatVO;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.dto.PoiDtos.PoiSaveRequest;
import com.zkry.poi.dto.PoiDtos.PoiSearchQuery;
import com.zkry.poi.dto.PoiDtos.PoiSkuSaveRequest;
import com.zkry.poi.dto.PoiDtos.PoiSummaryVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.service.PoiKnowledgeDiscoveryService;
import com.zkry.trip.service.PoiKnowledgeSeeder;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SSM POI 数据管理接口：
 * - 公共浏览：/api/pois/**（分页联表检索、城市统计、详情与票价库存）
 * - 管理员后台：/api/admin/pois/**（增删改、上下架、SKU 票价库存维护、一键高德同步入库）
 */
@RestController
public class PoiManageController {

    private final PoiService poiService;

    @Autowired(required = false)
    private PoiKnowledgeSeeder poiKnowledgeSeeder;

    @Autowired(required = false)
    private PoiKnowledgeDiscoveryService poiKnowledgeDiscoveryService;

    public PoiManageController(PoiService poiService) {
        this.poiService = poiService;
    }

    @GetMapping("/api/pois")
    public R<PageResult<PoiSummaryVO>> listPois(
        @RequestParam(required = false) String city,
        @RequestParam(required = false) String category,
        @RequestParam(required = false) String keyword,
        @RequestParam(required = false) Boolean indoorOnly,
        @RequestParam(required = false) BigDecimal maxPrice,
        @RequestParam(defaultValue = "false") boolean includeDisabled,
        @RequestParam(defaultValue = "true") boolean autoFetch,
        @RequestParam(defaultValue = "1") int pageNum,
        @RequestParam(defaultValue = "12") int pageSize
    ) {
        PoiSearchQuery query = new PoiSearchQuery();
        query.setCity(city);
        query.setCategory(category);
        query.setKeyword(keyword);
        query.setIndoorOnly(indoorOnly);
        query.setMaxPrice(maxPrice);
        query.setIncludeDisabled(includeDisabled);
        query.setPageNum(pageNum);
        query.setPageSize(pageSize);
        return R.ok(poiService.searchPois(query, autoFetch));
    }

    @GetMapping("/api/pois/cities")
    public R<List<CityStatVO>> listCities() {
        return R.ok(poiService.listCityStats());
    }

    @GetMapping("/api/pois/{id}")
    public R<PoiDetailVO> getDetail(@PathVariable Long id) {
        return R.ok(poiService.getPoiDetail(id));
    }

    @SaCheckRole("ADMIN")
    @PostMapping("/api/admin/pois")
    public R<PoiDetailVO> createPoi(@RequestBody PoiSaveRequest request) {
        return R.ok(poiService.createPoi(request));
    }

    @SaCheckRole("ADMIN")
    @PutMapping("/api/admin/pois/{id}")
    public R<PoiDetailVO> updatePoi(@PathVariable Long id, @RequestBody PoiSaveRequest request) {
        return R.ok(poiService.updatePoi(id, request));
    }

    @SaCheckRole("ADMIN")
    @DeleteMapping("/api/admin/pois/{id}")
    public R<Void> deletePoi(@PathVariable Long id) {
        poiService.deletePoi(id);
        return R.ok();
    }

    @SaCheckRole("ADMIN")
    @PostMapping("/api/admin/pois/{id}/skus")
    public R<PoiSkuEntity> createSku(@PathVariable Long id, @RequestBody PoiSkuSaveRequest request) {
        return R.ok(poiService.createSku(id, request));
    }

    @SaCheckRole("ADMIN")
    @PutMapping("/api/admin/pois/skus/{skuId}")
    public R<PoiSkuEntity> updateSku(@PathVariable Long skuId, @RequestBody PoiSkuSaveRequest request) {
        return R.ok(poiService.updateSku(skuId, request));
    }

    @SaCheckRole("ADMIN")
    @DeleteMapping("/api/admin/pois/skus/{skuId}")
    public R<Void> deleteSku(@PathVariable Long skuId) {
        poiService.deleteSku(skuId);
        return R.ok();
    }

    @SaCheckRole("ADMIN")
    @PostMapping("/api/admin/pois/sync/amap")
    public R<AmapSyncResult> syncFromAmap(@RequestBody AmapSyncRequest request) {
        String city = request == null ? "" : request.city();
        int limit = request == null || request.limitPerCategory() == null ? 8 : request.limitPerCategory();
        return R.ok(poiService.syncFromAmap(city, limit));
    }

    /** 活水知识库城市孵化接口：按 8 大标准业态切片为指定城市一键孵化高质量口碑 POI。 */
    @SaCheckRole("ADMIN")
    @PostMapping("/api/admin/pois/knowledge/seed")
    public R<PoiKnowledgeSeeder.BatchSeedReport> seedKnowledge(@RequestBody(required = false) KnowledgeSeedRequest request) {
        if (poiKnowledgeSeeder == null) {
            return R.ok(new PoiKnowledgeSeeder.BatchSeedReport(0, 0, List.of(), 0L));
        }
        List<String> cities = request == null || request.cities() == null ? List.of() : request.cities();
        boolean force = request != null && Boolean.TRUE.equals(request.forceRefresh());
        return R.ok(poiKnowledgeSeeder.seedCities(cities, force));
    }

    /** 活水知识库过期 POI 复核接口：高德仍在营业则续期 TTL，已歇业则静默下架。 */
    @SaCheckRole("ADMIN")
    @PostMapping("/api/admin/pois/knowledge/reverify")
    public R<Map<String, Object>> reverifyExpired(@RequestParam(defaultValue = "20") int limit) {
        int refreshed = poiKnowledgeDiscoveryService == null
            ? 0
            : poiKnowledgeDiscoveryService.refreshExpiredBatch(limit);
        return R.ok(Map.of("refreshedCount", refreshed));
    }

    public record KnowledgeSeedRequest(List<String> cities, Boolean forceRefresh) {}
}
