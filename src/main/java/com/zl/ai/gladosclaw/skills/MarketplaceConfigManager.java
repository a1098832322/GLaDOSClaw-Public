package com.zl.ai.gladosclaw.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Skill Marketplace 配置管理器
 * <p>
 * 负责管理技能市场的配置信息，包括市场URL等。
 */
public class MarketplaceConfigManager {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("skills");

    private static final String CONFIG_FILE = "skill-marketplace-config.json";

    private final Path configPath;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // 内存缓存
    private final Map<String, String> config = new ConcurrentHashMap<>();

    public MarketplaceConfigManager(String workspace) {
        this.configPath = Paths.get(workspace, CONFIG_FILE);
        loadConfig();
    }

    /**
     * 加载配置文件
     */
    private void loadConfig() {
        if (Files.exists(configPath)) {
            try {
                Map<String, String> loaded = objectMapper.readValue(
                        configPath.toFile(),
                        objectMapper.getTypeFactory().constructMapType(Map.class, String.class, String.class)
                );
                config.putAll(loaded);
                logger.info("Marketplace config loaded", Map.of("path", configPath.toString()));
            } catch (IOException e) {
                logger.warn("Failed to load marketplace config", Map.of("error", e.getMessage()));
            }
        }
    }

    /**
     * 保存配置文件
     */
    private void saveConfig() {
        try {
            Files.createDirectories(configPath.getParent());
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(configPath.toFile(), config);
            logger.info("Marketplace config saved", Map.of("path", configPath.toString()));
        } catch (IOException e) {
            logger.error("Failed to save marketplace config", Map.of("error", e.getMessage()));
        }
    }

    /**
     * 获取市场 URL
     *
     * @return 市场 URL，如果未配置则返回 null
     */
    public String getMarketplaceUrl() {
        String url = config.get("url");
        return (url != null && !url.isBlank()) ? url : "";
    }

    /** 读取旧版工作空间配置中的自定义市场地址，用于兼容升级。 */
    public String getConfiguredMarketplaceUrl() {
        String url = config.get("url");
        return url != null && !url.isBlank() ? url : "";
    }

    /**
     * 设置市场 URL
     *
     * @param url 市场 URL
     */
    public void setMarketplaceUrl(String url) {
        if (url != null && !url.trim().isEmpty()) {
            config.put("url", url.trim());
        } else {
            config.remove("url");
        }
        saveConfig();
    }

    /**
     * 获取所有配置
     *
     * @return 配置映射
     */
    public Map<String, String> getAllConfig() {
        return new ConcurrentHashMap<>(config);
    }
}
