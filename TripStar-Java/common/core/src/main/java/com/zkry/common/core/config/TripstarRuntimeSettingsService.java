package com.zkry.common.core.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 运行时配置。
 *
 * <p>优先级：启动参数/环境变量 &lt; {@code runtime_settings.json} &lt; 页面保存。
 * 页面保存后会立即写回 {@code runtime_settings.json}，因此 Cookie、Key 和模型名
 * 在服务重启后仍然可用。该文件已被 .gitignore 忽略，不会进入版本库。
 */
@Service
public class TripstarRuntimeSettingsService {

    private static final Logger log = LoggerFactory.getLogger(TripstarRuntimeSettingsService.class);
    private static final String SETTINGS_FILE_PROPERTY = "tripstar.runtime.settings-file";
    private static final String DEFAULT_SETTINGS_FILE = "runtime_settings.json";

    private final Map<String, Object> settings = new LinkedHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path settingsFile;

    public TripstarRuntimeSettingsService(
        String amapWebKey,
        String dashscopeApiKey,
        String dashscopeModel
    ) {
        this(amapWebKey, dashscopeApiKey, dashscopeModel, "", "https://devapi.qweather.com", "true");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TripstarRuntimeSettingsService(
        @Value("${tripstar.map.amap.key:}") String amapWebKey,
        @Value("${spring.ai.dashscope.api-key:}") String dashscopeApiKey,
        @Value("${spring.ai.dashscope.chat.options.model:qwen4-max}") String dashscopeModel,
        @Value("${tripstar.weather.qweather.key:}") String qweatherApiKey,
        @Value("${tripstar.weather.qweather.host:https://devapi.qweather.com}") String qweatherApiHost,
        @Value("${tripstar.data.live-web-enrich:true}") String liveWebEnrichEnabled
    ) {
        this.settingsFile = resolveSettingsFile();
        settings.put(TripstarSettingKeys.AMAP_WEB_KEY, emptyToDefault(amapWebKey));
        settings.put(TripstarSettingKeys.AMAP_WEB_JS_KEY, "");
        settings.put(TripstarSettingKeys.AMAP_SECURITY_JS_CODE, "");
        settings.put(TripstarSettingKeys.GOOGLE_MAPS_API_KEY, "");
        settings.put(TripstarSettingKeys.GOOGLE_MAPS_PROXY, "");
        settings.put(TripstarSettingKeys.OPENAI_API_KEY, emptyToDefault(dashscopeApiKey));
        settings.put(TripstarSettingKeys.OPENAI_BASE_URL, "");
        settings.put(TripstarSettingKeys.OPENAI_MODEL, emptyToDefault(dashscopeModel));
        settings.put(TripstarSettingKeys.QWEATHER_API_KEY, emptyToDefault(qweatherApiKey));
        settings.put(TripstarSettingKeys.QWEATHER_API_HOST, emptyToDefault(qweatherApiHost));
        settings.put(TripstarSettingKeys.LIVE_WEB_ENRICH_ENABLED,
            liveWebEnrichEnabled == null || liveWebEnrichEnabled.isBlank() ? "true" : liveWebEnrichEnabled.trim());
        loadSettingsFile();
    }

    public synchronized boolean booleanValue(String key, boolean defaultValue) {
        return stringValue(key)
            .map(val -> {
                String lower = val.toLowerCase();
                if ("true".equals(lower) || "1".equals(lower) || "yes".equals(lower)) {
                    return true;
                }
                if ("false".equals(lower) || "0".equals(lower) || "no".equals(lower)) {
                    return false;
                }
                return defaultValue;
            })
            .orElse(defaultValue);
    }

    public synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(settings);
    }

    public synchronized void update(Map<String, Object> updates) {
        if (updates == null) {
            return;
        }
        settings.putAll(updates);
        persistSettings();
    }

    public synchronized Optional<String> stringValue(String key) {
        Object value = settings.get(key);
        if (value == null) {
            return Optional.empty();
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? Optional.empty() : Optional.of(text);
    }

    public synchronized boolean hasText(String key) {
        return stringValue(key).isPresent();
    }

    private void loadSettingsFile() {
        if (!Files.isRegularFile(settingsFile)) {
            log.info("[Settings] 未找到运行时配置文件 {}，使用启动参数/默认值", settingsFile);
            return;
        }
        try {
            Map<String, Object> loaded = objectMapper.readValue(
                settingsFile.toFile(), new TypeReference<Map<String, Object>>() {});
            int applied = 0;
            for (Map.Entry<String, Object> entry : loaded.entrySet()) {
                Object value = entry.getValue();
                if (value != null && !String.valueOf(value).isBlank()) {
                    settings.put(entry.getKey(), value);
                    applied++;
                }
            }
            log.info("[Settings] 已加载运行时配置文件 {}，生效 {} 项", settingsFile, applied);
        } catch (Exception e) {
            log.warn("[Settings] 读取运行时配置文件 {} 失败，将使用启动参数/默认值: {}",
                settingsFile, e.getMessage());
        }
    }

    private void persistSettings() {
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tempFile = settingsFile.resolveSibling(settingsFile.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter()
                .writeValue(tempFile.toFile(), new LinkedHashMap<>(settings));
            try {
                Files.move(tempFile, settingsFile,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, settingsFile, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("[Settings] 运行时配置已保存到 {}，共 {} 项", settingsFile, settings.size());
        } catch (Exception e) {
            log.warn("[Settings] 保存运行时配置失败 {}: {}", settingsFile, e.getMessage());
        }
    }

    /**
     * 默认在当前工作目录找 runtime_settings.json；如果从 app/ 目录启动，则回退到上一级。
     * 也可以通过 -Dtripstar.runtime.settings-file=/path/to/file 指定绝对路径。
     */
    private Path resolveSettingsFile() {
        String configured = System.getProperty(SETTINGS_FILE_PROPERTY, DEFAULT_SETTINGS_FILE);
        Path path = Path.of(configured).toAbsolutePath().normalize();
        if (!Files.exists(path) && DEFAULT_SETTINGS_FILE.equals(configured)) {
            Path parentCandidate = Path.of("..", DEFAULT_SETTINGS_FILE).toAbsolutePath().normalize();
            if (Files.exists(parentCandidate)) {
                return parentCandidate;
            }
        }
        return path;
    }

    private String emptyToDefault(String value) {
        return value == null ? "" : value;
    }
}
