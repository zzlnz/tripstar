package com.zkry.api.trip;

import com.zkry.common.core.domain.R;
import com.zkry.map.dto.MapPoi;
import com.zkry.map.service.AmapMapContextService;
import com.zkry.trip.dto.AlternativeDtos.AlternativeRequest;
import com.zkry.trip.dto.AlternativeDtos.AlternativeResponse;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.dto.TripPlanAdjustRequest;
import com.zkry.trip.dto.TripPlanResponse;
import com.zkry.trip.dto.TripQualityReview;
import com.zkry.trip.service.TripAlternativeService;
import com.zkry.trip.service.TripPlanAdjustService;
import com.zkry.trip.service.TripPlanQualityEvaluator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 行程结果页确定性调整入口（增删景点、顺路重排、拖拽排序、多方向替换、预算重算与五维质量评估）。
 */
@RestController
@RequestMapping("/api/trip")
public class TripController {

    private static final Logger log = LoggerFactory.getLogger(TripController.class);

    private final TripPlanAdjustService tripPlanAdjustService;
    private final TripPlanQualityEvaluator qualityEvaluator;

    @Autowired(required = false)
    private TripAlternativeService alternativeService;

    @Autowired(required = false)
    private AmapMapContextService amapMapContextService;

    public TripController(
        TripPlanAdjustService tripPlanAdjustService,
        TripPlanQualityEvaluator qualityEvaluator
    ) {
        this.tripPlanAdjustService = tripPlanAdjustService;
        this.qualityEvaluator = qualityEvaluator;
    }

    @PostMapping("/plan/{planId}/adjust")
    public TripPlanResponse adjustPlan(
        @PathVariable String planId,
        @RequestBody TripPlanAdjustRequest request
    ) {
        log.info("[API] 调整旅行计划 planId={} action={}", planId, request == null ? null : request.action());
        return tripPlanAdjustService.adjust(planId, request);
    }

    @PostMapping("/evaluate")
    public R<TripQualityReview> evaluatePlan(@RequestBody EvaluateTripRequest request) {
        if (request == null || request.plan() == null) {
            return R.ok(qualityEvaluator.evaluate(null, null, null));
        }
        return R.ok(qualityEvaluator.evaluate(request.plan(), request.targetBudget(), request.accommodation()));
    }

    @PostMapping("/alternatives")
    public R<AlternativeResponse> suggestAlternatives(@RequestBody AlternativeRequest request) {
        if (alternativeService == null) {
            return R.ok(new AlternativeResponse("attraction", "", "", java.util.List.of(), java.util.List.of()));
        }
        return R.ok(alternativeService.suggest(request));
    }

    /**
     * 手动插入景点前的自由搜索：按城市 + 关键词检索高德真实 POI（含坐标/评分/实景图/营业时间），
     * 用户选中后走 add_poi 调整动作落位，保证「搜到什么就加什么」。
     */
    @PostMapping("/poi-search")
    public R<List<MapPoi>> searchPois(@RequestBody PoiSearchRequest request) {
        String keyword = request == null || request.keyword() == null ? "" : request.keyword().trim();
        if (keyword.isBlank()) {
            return R.ok(List.of());
        }
        if (amapMapContextService == null) {
            return R.fail("地图服务未就绪，无法搜索地点");
        }
        String city = request.city() == null ? "" : request.city().trim();
        try {
            return R.ok(amapMapContextService.searchPois(city, keyword, "", 10));
        } catch (Exception ex) {
            log.warn("[API] POI 搜索失败 city={} keyword={} reason={}", city, keyword, ex.getMessage());
            return R.fail("高德搜索失败：" + ex.getMessage());
        }
    }

    public record PoiSearchRequest(String city, String keyword) {
    }

    public record EvaluateTripRequest(
        TripPlan plan,
        Integer targetBudget,
        String accommodation
    ) {
    }
}
