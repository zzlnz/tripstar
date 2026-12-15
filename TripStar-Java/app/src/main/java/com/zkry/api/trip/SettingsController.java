package com.zkry.api.trip;

import com.zkry.common.core.config.TripstarRuntimeSettingsService;
import com.zkry.common.core.config.TripstarSettingKeys;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private static final Logger log = LoggerFactory.getLogger(SettingsController.class);

    private final TripstarRuntimeSettingsService runtimeSettingsService;

    public SettingsController(TripstarRuntimeSettingsService runtimeSettingsService) {
        this.runtimeSettingsService = runtimeSettingsService;
    }

    @GetMapping
    public Map<String, Object> get() {
        log.info("[Settings] 读取运行时配置 snapshotKeys={}", runtimeSettingsService.snapshot().keySet());
        return response("配置读取成功");
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> updates) {
        Set<String> keys = updates == null ? Set.of() : updates.keySet();
        // 只记录被更新的配置项名称，避免把 Cookie、API Key 等敏感值打印到控制台。
        log.info("[Settings] 保存运行时配置 updateKeys={}", keys);
        runtimeSettingsService.update(updates);
        return response("配置已保存到 Java 运行时内存");
    }

    private Map<String, Object> response(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", message);
        body.put("data", runtimeSettingsService.snapshot());
        body.put("data_sources", List.of(
            Map.of(
                "id", "amap",
                "name", "高德地图 v5（POI / 路网 / 1-4天天气）",
                "active", runtimeSettingsService.hasText(TripstarSettingKeys.AMAP_WEB_KEY),
                "mode", "实时 API"
            ),
            Map.of(
                "id", "open-meteo",
                "name", "Open-Meteo（16天预报 + 远期历史气候）",
                "active", true,
                "mode", "免费免 Key"
            ),
            Map.of(
                "id", "qweather",
                "name", "和风天气（7~15天国内高精气象）",
                "active", runtimeSettingsService.hasText(TripstarSettingKeys.QWEATHER_API_KEY),
                "mode", runtimeSettingsService.hasText(TripstarSettingKeys.QWEATHER_API_KEY) ? "已配置 Key" : "可选扩展"
            ),
            Map.of(
                "id", "live-web-enrich",
                "name", "实时票价 / 预约 / 闭馆 / 跨城大交通核验",
                "active", runtimeSettingsService.hasText(TripstarSettingKeys.OPENAI_API_KEY)
                    && runtimeSettingsService.booleanValue(TripstarSettingKeys.LIVE_WEB_ENRICH_ENABLED, true),
                "mode", "千问联网 + 7天缓存"
            ),
            Map.of(
                "id", "holiday",
                "name", "中国法定节假日与周一闭馆日历",
                "active", true,
                "mode", "在线同步 + 内置兜底"
            )
        ));
        return body;
    }
}
