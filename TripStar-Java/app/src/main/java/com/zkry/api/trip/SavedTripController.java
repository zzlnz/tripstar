package com.zkry.api.trip;

import cn.dev33.satoken.stp.StpUtil;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.domain.R;
import com.zkry.common.satoken.core.LoginHelper;
import com.zkry.trip.dto.SavedTripDtos.ManualTripCreateRequest;
import com.zkry.trip.dto.SavedTripDtos.SavedTripDetailVO;
import com.zkry.trip.dto.SavedTripDtos.SavedTripSummaryVO;
import com.zkry.trip.dto.SavedTripDtos.TripPlanSaveRequest;
import com.zkry.trip.service.TripPlanPersistenceService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 持久化行程接口（受 Sa-Token 登录保护）：
 * 支持分页查询我的行程、纯 SSM 零 AI 手动建行程、保存/更新行程、删除行程。
 */
@RestController
@RequestMapping("/api/trips")
public class SavedTripController {

    private final TripPlanPersistenceService persistenceService;

    public SavedTripController(TripPlanPersistenceService persistenceService) {
        this.persistenceService = persistenceService;
    }

    @GetMapping
    public R<PageResult<SavedTripSummaryVO>> listMyTrips(
        @RequestParam(defaultValue = "1") int pageNum,
        @RequestParam(defaultValue = "10") int pageSize
    ) {
        return R.ok(persistenceService.listUserTrips(LoginHelper.getUserId(), pageNum, pageSize));
    }

    @GetMapping("/{idOrUid}")
    public R<SavedTripDetailVO> getTripDetail(@PathVariable String idOrUid) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        return R.ok(persistenceService.getUserTripDetail(LoginHelper.getUserId(), idOrUid, isAdmin));
    }

    @PostMapping("/manual")
    public R<SavedTripDetailVO> createManualTrip(@RequestBody ManualTripCreateRequest request) {
        return R.ok(persistenceService.createManualTrip(LoginHelper.getUserId(), request));
    }

    @PostMapping("/save")
    public R<SavedTripDetailVO> saveTrip(@RequestBody TripPlanSaveRequest request) {
        return R.ok(persistenceService.saveOrUpdatePlan(LoginHelper.getUserId(), request));
    }

    @DeleteMapping("/{id}")
    public R<Void> deleteTrip(@PathVariable Long id) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        persistenceService.deleteUserTrip(LoginHelper.getUserId(), id, isAdmin);
        return R.ok();
    }
}
