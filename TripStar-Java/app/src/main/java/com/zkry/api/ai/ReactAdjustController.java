package com.zkry.api.ai;

import com.zkry.common.core.domain.R;
import com.zkry.trip.dto.ReactAdjustDtos.ReactAdjustRequest;
import com.zkry.trip.dto.ReactAdjustDtos.ReactAdjustResponse;
import com.zkry.trip.service.ReactDynamicAdjustService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ReAct + Function Calling 动态重规划入口。
 */
@RestController
@RequestMapping("/api/ai")
public class ReactAdjustController {

    private final ReactDynamicAdjustService reactDynamicAdjustService;

    public ReactAdjustController(ReactDynamicAdjustService reactDynamicAdjustService) {
        this.reactDynamicAdjustService = reactDynamicAdjustService;
    }

    @PostMapping("/react-adjust")
    public R<ReactAdjustResponse> reactAdjust(@RequestBody ReactAdjustRequest request) {
        return R.ok(reactDynamicAdjustService.execute(request));
    }
}
