package com.zkry.api.trip;

import com.zkry.common.core.domain.R;
import com.zkry.trip.dto.GuideImportDtos.GuideImportRequest;
import com.zkry.trip.dto.GuideImportDtos.GuideImportResponse;
import com.zkry.trip.service.TextGuideImportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 攻略文本一键提取接口（免登录可用，供游客粘贴小红书/知乎攻略快速提取高德实景地点）。
 */
@RestController
@RequestMapping("/api/guide")
@Tag(name = "攻略文本提取", description = "粘贴旅游攻略文本，AI 提取地点并用高德 API 校准坐标与实景图")
public class GuideImportController {

    private final TextGuideImportService textGuideImportService;

    public GuideImportController(TextGuideImportService textGuideImportService) {
        this.textGuideImportService = textGuideImportService;
    }

    @PostMapping("/import-text")
    @Operation(summary = "粘贴攻略文本提取地点并高德校准")
    public R<GuideImportResponse> importText(@RequestBody GuideImportRequest request) {
        return R.ok(textGuideImportService.importFromText(request));
    }
}
