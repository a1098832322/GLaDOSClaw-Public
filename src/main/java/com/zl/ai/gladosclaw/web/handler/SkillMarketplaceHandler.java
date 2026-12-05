package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.MarketplaceConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.marketplace.ClawHubClient;
import com.zl.ai.gladosclaw.marketplace.MarketplaceArchiveInstaller;
import com.zl.ai.gladosclaw.marketplace.MarketplaceItem;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.skills.SkillCategories;
import com.zl.ai.gladosclaw.skills.SkillCategoriesManager;
import com.zl.ai.gladosclaw.skills.SkillInstaller;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.SafeHttpFetcher;
import com.zl.ai.gladosclaw.web.RemoteUrlValidator;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 处理 Skill Marketplace API（/api/skill-marketplace）
 */
public class SkillMarketplaceHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final MarketplaceConfigManager marketplaceConfigManager;
    private final SkillCategoriesManager categoriesManager;
    private final SkillInstaller skillInstaller;
    private final Path skillCategoriesPath;
    private final ClawHubClient clawHubClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public SkillMarketplaceHandler(Config config, SecurityMiddleware security,
                                   MarketplaceConfigManager marketplaceConfigManager,
                                   SkillCategoriesManager categoriesManager,
                                   String workspace) {
        this.config = config;
        this.security = security;
        this.marketplaceConfigManager = marketplaceConfigManager;
        this.categoriesManager = categoriesManager;
        this.skillInstaller = new SkillInstaller(workspace, categoriesManager);
        this.skillCategoriesPath = Paths.get(workspace, "registry.json");
        this.clawHubClient = new ClawHubClient();
    }

    /**
     * 入口路由：预检通过后，按路径分发到配置管理操作
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            // ClawHub is deliberately handled before the legacy custom-market
            // branches. The custom branch below remains unchanged.
            if (MarketplaceConfig.CLAWHUB.equals(config.getMarketplace().getSource())
                    && handleClawHub(exchange, path, method, corsOrigin)) {
                return;
            }
            // GET /api/skill-marketplace/config - 获取市场配置
            if (path.equals("/api/skill-marketplace/config") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                String url = getMarketplaceUrl();
                result.put("url", url != null ? url : "");
                result.put("source", config.getMarketplace().getSource());
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            // PUT /api/skill-marketplace/config - 更新市场配置
            } else if (path.equals("/api/skill-marketplace/config") && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                
                if (json.has("url")) {
                    String url = json.path("url").asText().trim();
                    if (!isLocalMarketplacePath(url)) {
                        try {
                            RemoteUrlValidator.requireResolvableUrl(url);
                        } catch (IOException e) {
                            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                            return;
                        }
                    }
                    marketplaceConfigManager.setMarketplaceUrl(url);
                    config.getMarketplace().setCustomUrl(url);
                    config.getMarketplace().setSource(MarketplaceConfig.CUSTOM);
                    WebUtils.saveConfig(config, logger);
                    logger.info("Marketplace URL updated", Map.of("url", url));
                    
                    // 尝试从新URL同步技能数据
                    try {
                        syncSkillsFromMarketplace(url);
                        logger.info("Skills synced from marketplace URL", Map.of("url", url));
                    } catch (Exception e) {
                        logger.warn("Failed to sync skills from marketplace", Map.of("error", e.getMessage()));
                    }
                }
                
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("配置已保存"), corsOrigin);

            // POST /api/skill-marketplace/refresh - 从配置的市场 URL 重新同步技能。
            // 浏览器 CSP (connect-src 'self') 禁止前端跨域请求，远程市场统一由服务端拉取。
            } else if (path.equals("/api/skill-marketplace/refresh") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                if (MarketplaceConfig.CLAWHUB.equals(config.getMarketplace().getSource())) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("ClawHub 模式无需手动刷新"), corsOrigin);
                    return;
                }
                String url = getMarketplaceUrl();
                if (url == null || url.isBlank()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("未配置市场 URL"), corsOrigin);
                    return;
                }
                try {
                    syncSkillsFromMarketplace(url);
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("success", true);
                    result.put("syncedCount", categoriesManager.getAllSkills().size());
                    WebUtils.sendJson(exchange, 200, result, corsOrigin);
                } catch (Exception e) {
                    logger.warn("Failed to refresh marketplace skills", Map.of("error", e.getMessage()));
                    WebUtils.sendJson(exchange, 502, WebUtils.errorJson(e.getMessage()), corsOrigin);
                }

            // GET /api/skill-marketplace/skills - 获取技能列表（带本地版本对比）
            } else if (path.equals("/api/skill-marketplace/skills") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                List<SkillCategories.SkillMetadata> skills = categoriesManager.getAllSkills();
                ArrayNode result = WebUtils.MAPPER.createArrayNode();
                
                for (SkillCategories.SkillMetadata skill : skills) {
                    ObjectNode skillNode = WebUtils.MAPPER.createObjectNode();
                    skillNode.put("name", skill.getName());
                    skillNode.put("version", skill.getVersion());
                    skillNode.put("description", skill.getDescription() != null ? skill.getDescription() : "");
                    skillNode.put("author", skill.getAuthor() != null ? skill.getAuthor() : "");
                    skillNode.put("uploadTime", skill.getUploadTime() != null ? skill.getUploadTime() : "");
                    skillNode.put("updateTime", skill.getUpdateTime() != null ? skill.getUpdateTime() : "");
                    skillNode.put("downloadUrl", skill.getDownloadUrl() != null ? skill.getDownloadUrl() : "");
                    
                    // 添加标签数组
                    ArrayNode tagsNode = WebUtils.MAPPER.createArrayNode();
                    if (skill.getTags() != null) {
                        for (String tag : skill.getTags()) {
                            tagsNode.add(tag);
                        }
                    }
                    skillNode.set("tags", tagsNode);
                    
                    // 获取本地版本并计算状态
                    String localVersion = skillInstaller.getLocalVersion(skill.getName());
                    skillNode.put("localVersion", localVersion != null ? localVersion : "");
                    
                    // 计算安装状态
                    String status = calculateInstallStatus(skill.getVersion(), localVersion);
                    skillNode.put("status", status);
                    
                    result.add(skillNode);
                }
                
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            // POST /api/skill-marketplace/install/{skillName} - 安装技能
            } else if (path.startsWith("/api/skill-marketplace/install/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String skillName = path.substring("/api/skill-marketplace/install/".length());
                
                // 从请求体中获取下载 URL
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode json = WebUtils.MAPPER.readTree(body);
                String downloadUrl = json.has("downloadUrl") ? json.path("downloadUrl").asText() : null;
                
                if (downloadUrl == null || downloadUrl.isEmpty()) {
                    // 尝试从元数据中获取
                    SkillCategories.SkillMetadata skill = categoriesManager.getSkill(skillName);
                    if (skill != null) {
                        downloadUrl = skill.getDownloadUrl();
                    }
                }
                
                if (downloadUrl == null || downloadUrl.isEmpty()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Missing download URL"), corsOrigin);
                } else {
                    // 如果下载URL是相对路径，自动拼接市场URL的host
                    String fullDownloadUrl = resolveDownloadUrl(downloadUrl);
                    try {
                        RemoteUrlValidator.requireSameOrigin(getMarketplaceUrl(), fullDownloadUrl);
                    } catch (IOException e) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                        return;
                    }
                    String result = skillInstaller.installSkill(skillName, fullDownloadUrl);
                    if (result.contains("成功")) {
                        WebUtils.sendJson(exchange, 200, WebUtils.successJson(result), corsOrigin);
                    } else {
                        WebUtils.sendJson(exchange, 500, WebUtils.errorJson(result), corsOrigin);
                    }
                }

            // DELETE /api/skill-marketplace/uninstall/{skillName} - 卸载技能
            } else if (path.startsWith("/api/skill-marketplace/uninstall/") && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String skillName = path.substring("/api/skill-marketplace/uninstall/".length());
                String result = skillInstaller.uninstallSkill(skillName);
                
                if (result.contains("已卸载")) {
                    WebUtils.sendJson(exchange, 200, WebUtils.successJson(result), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson(result), corsOrigin);
                }

            // GET /api/skill-marketplace/registry - 获取 registry.json 原始文件（模拟远程市场）
            } else if (path.equals("/api/skill-marketplace/registry") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                try {
                    if (Files.exists(skillCategoriesPath)) {
                        String jsonContent = Files.readString(skillCategoriesPath);
                        // 直接返回 JSON 字符串
                        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", corsOrigin);
                        byte[] responseBytes = jsonContent.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, responseBytes.length);
                        exchange.getResponseBody().write(responseBytes);
                        exchange.getResponseBody().close();
                        logger.info("Served registry.json", Map.of(
                                "path", skillCategoriesPath.toString(),
                                "size", responseBytes.length
                        ));
                    } else {
                        WebUtils.sendJson(exchange, 404, WebUtils.errorJson("registry.json not found"), corsOrigin);
                    }
                } catch (IOException e) {
                    logger.error("Failed to read registry.json", Map.of("error", e.getMessage()));
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Failed to read registry file"), corsOrigin);
                }

            // POST /api/skill-marketplace/sync - 从前端同步技能数据
            } else if (path.equals("/api/skill-marketplace/sync") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                try {
                    String body = WebUtils.readRequestBodyLimited(exchange);
                    JsonNode json = WebUtils.MAPPER.readTree(body);
                    JsonNode skillsNode = json.get("skills");
                    
                    if (skillsNode == null || !skillsNode.isArray()) {
                        WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Invalid request: missing 'skills' array"), corsOrigin);
                        return;
                    }
                    
                    // 解析技能列表
                    List<SkillCategories.SkillMetadata> skills = new ArrayList<>();
                    for (JsonNode skillNode : skillsNode) {
                        SkillCategories.SkillMetadata skill = new SkillCategories.SkillMetadata();
                        skill.setName(skillNode.has("name") ? skillNode.get("name").asText() : "");
                        skill.setVersion(skillNode.has("version") ? skillNode.get("version").asText() : "1.0.0");
                        skill.setDescription(skillNode.has("description") ? skillNode.get("description").asText() : "");
                        skill.setAuthor(skillNode.has("author") ? skillNode.get("author").asText() : "community");
                        skill.setDownloadUrl(skillNode.has("downloadUrl") ? skillNode.get("downloadUrl").asText() : "");
                        skill.setUploadTime(skillNode.has("uploadTime") ? skillNode.get("uploadTime").asText() : "");
                        skill.setUpdateTime(skillNode.has("updateTime") ? skillNode.get("updateTime").asText() : "");
                        
                        // 解析标签数组
                        if (skillNode.has("tags") && skillNode.get("tags").isArray()) {
                            List<String> tags = new ArrayList<>();
                            for (JsonNode tagNode : skillNode.get("tags")) {
                                tags.add(tagNode.asText());
                            }
                            skill.setTags(tags);
                        }
                        
                        skills.add(skill);
                    }
                    
                    // 批量替换本地技能（完全同步）
                    categoriesManager.replaceAllSkills(skills);
                    
                    logger.info("Synced skills from frontend", Map.of(
                            "count", skills.size()
                    ));
                    
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("success", true);
                    result.put("syncedCount", skills.size());
                    WebUtils.sendJson(exchange, 200, result, corsOrigin);
                    
                } catch (Exception e) {
                    logger.error("Failed to sync skills", Map.of("error", e.getMessage()));
                    WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
                }

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Skill Marketplace API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /** ClawHub skill catalog and installation flow. */
    private boolean handleClawHub(HttpExchange exchange, String path, String method, String corsOrigin)
            throws IOException {
        if (path.equals("/api/skill-marketplace/skills") && WebUtils.HTTP_METHOD_GET.equals(method)) {
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            String query = queryParam(exchange, "q");
            for (MarketplaceItem item : clawHubClient.list("skills", query)) {
                ObjectNode node = WebUtils.MAPPER.createObjectNode();
                String name = nonBlank(item.getName(), item.getId());
                String id = nonBlank(item.getId(), name);
                String version = nonBlank(item.getVersion(), "0.0.0");
                node.put("id", id);
                node.put("name", name);
                node.put("version", version);
                node.put("description", nonBlank(item.getDescription(), ""));
                node.put("author", nonBlank(item.getAuthor(), "ClawHub"));
                node.put("downloadUrl", nonBlank(item.getDownloadUrl(), ""));
                node.put("source", nonBlank(item.getSource(), "clawhub"));
                node.put("external", item.isExternal());
                String localName = safeResourceName(id, name);
                String localVersion = skillInstaller.getLocalVersion(localName);
                node.put("localVersion", nonBlank(localVersion, ""));
                ArrayNode tags = node.putArray("tags");
                item.getTags().forEach(tags::add);
                node.put("status", calculateInstallStatus(version, localVersion));
                result.add(node);
            }
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return true;
        }

        if (path.startsWith("/api/skill-marketplace/install/")
                && WebUtils.HTTP_METHOD_POST.equals(method)) {
            String name = java.net.URLDecoder.decode(
                    path.substring("/api/skill-marketplace/install/".length()), StandardCharsets.UTF_8);
            MarketplaceItem item = clawHubClient.get("skills", name);
            item.setKind("skills");
            if (item.getName() == null || item.getName().isBlank()) item.setName(name);
            Path archive = null;
            try {
                archive = clawHubClient.download(item);
                Path target = MarketplaceArchiveInstaller.extractAndInstall(
                        archive, Paths.get(config.getWorkspacePath(), "skills"),
                        safeResourceName(item.getId(), item.getName()), "SKILL.md");
                WebUtils.sendJson(exchange, 200,
                        WebUtils.successJson("技能 " + target.getFileName() + " 安装成功"), corsOrigin);
            } catch (Exception e) {
                if (archive != null) Files.deleteIfExists(archive);
                logger.error("ClawHub skill install failed", Map.of("name", name, "error", e.getMessage()));
                // 第三方托管等可说明的原因直接回显给前端，避免误导性的 500/HTTP 404。
                if (e instanceof IOException && e.getMessage() != null && !e.getMessage().isBlank()) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
                }
            }
            return true;
        }
        return false;
    }

    private String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private String safeResourceName(String value, String fallback) throws IOException {
        try {
            return MarketplaceArchiveInstaller.safeInstallName(value, fallback);
        } catch (IOException e) {
            throw new IOException("ClawHub 技能名称非法: " + nonBlank(value, fallback), e);
        }
    }

    private String queryParam(HttpExchange exchange, String wanted) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return null;
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && wanted.equals(parts[0])) {
                return java.net.URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /**
     * 计算安装状态
     *
     * @param marketVersion 市场版本号
     * @param localVersion  本地版本号（null 表示未安装）
     * @return installed / updatable / not_installed
     */
    private String calculateInstallStatus(String marketVersion, String localVersion) {
        if (localVersion == null || localVersion.isEmpty()) {
            return "not_installed";
        }
        
        // 简单版本号比较（假设格式为 x.y.z）
        int comparison = compareVersions(marketVersion, localVersion);
        if (comparison > 0) {
            return "updatable";  // 市场版本更新
        } else {
            return "installed";   // 已安装且是最新版本
        }
    }

    /**
     * 比较两个版本号
     *
     * @param v1 版本1
     * @param v2 版本2
     * @return >0 表示 v1 > v2, <0 表示 v1 < v2, =0 表示相等
     */
    private int compareVersions(String v1, String v2) {
        if (v1 == null || v2 == null) {
            return 0;
        }
        
        String[] parts1 = v1.split("\\.");
        String[] parts2 = v2.split("\\.");
        
        int maxLength = Math.max(parts1.length, parts2.length);
        
        for (int i = 0; i < maxLength; i++) {
            int num1 = i < parts1.length ? parseVersionPart(parts1[i]) : 0;
            int num2 = i < parts2.length ? parseVersionPart(parts2[i]) : 0;
            
            if (num1 != num2) {
                return num1 - num2;
            }
        }
        
        return 0;
    }

    /**
     * 解析版本号部分
     */
    private int parseVersionPart(String part) {
        try {
            // 只取数字部分
            StringBuilder digits = new StringBuilder();
            for (char c : part.toCharArray()) {
                if (Character.isDigit(c)) {
                    digits.append(c);
                } else {
                    break;
                }
            }
            return digits.length() > 0 ? Integer.parseInt(digits.toString()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 从市场 URL 同步技能数据
     *
     * @param marketplaceUrl 市场 URL
     */
    private void syncSkillsFromMarketplace(String marketplaceUrl) throws IOException {
        if (marketplaceUrl == null || marketplaceUrl.isEmpty()) {
            return;
        }

        // 如果是相对路径或本地路径，直接读取文件
        if (isLocalMarketplacePath(marketplaceUrl)) {
            // 假设是本地 API 路径，这里不做处理，由前端调用 registry 接口
            logger.debug("Local marketplace URL, skipping server-side sync", Map.of("url", marketplaceUrl));
            return;
        }

        // 统一走安全抓取器：禁止自动重定向、逐跳同源与地址校验、响应体上限（SEC-P0-04）。
        // 此前这里直接使用 HttpURLConnection 且未关闭自动重定向，会静默跟随 3xx。
        SafeHttpFetcher.Result result = SafeHttpFetcher.get(marketplaceUrl);
        if (result.status() != HttpURLConnection.HTTP_OK) {
            throw new IOException("HTTP error: " + result.status());
        }
        String jsonResponse = result.bodyString();

        // 解析 JSON - 支持两种格式：
        // 1. {"skills": [...]}
        // 2. [...] (直接返回数组)
        JsonNode rootNode = objectMapper.readTree(jsonResponse);
        JsonNode skillsNode;
        
        if (rootNode.isArray()) {
            // 格式 2：直接返回数组
            skillsNode = rootNode;
        } else {
            // 格式 1：包含 skills 字段的对象
            skillsNode = rootNode.get("skills");
            if (skillsNode == null || !skillsNode.isArray()) {
                throw new IOException("Invalid registry format: missing 'skills' array");
            }
        }

        // 转换为 SkillMetadata 列表
        List<SkillCategories.SkillMetadata> skills = new ArrayList<>();
        for (JsonNode skillNode : skillsNode) {
            SkillCategories.SkillMetadata skill = new SkillCategories.SkillMetadata();
            skill.setName(skillNode.has("name") ? skillNode.get("name").asText() : "");
            skill.setVersion(skillNode.has("version") ? skillNode.get("version").asText() : "1.0.0");
            skill.setDescription(skillNode.has("description") ? skillNode.get("description").asText() : "");
            skill.setAuthor(skillNode.has("author") ? skillNode.get("author").asText() : "community");
            skill.setDownloadUrl(skillNode.has("downloadUrl") ? skillNode.get("downloadUrl").asText() : "");
            skill.setUploadTime(skillNode.has("uploadTime") ? skillNode.get("uploadTime").asText() : "");
            skill.setUpdateTime(skillNode.has("updateTime") ? skillNode.get("updateTime").asText() : "");
            
            // 解析标签数组，清理标签中的多余空格和引号
            if (skillNode.has("tags") && skillNode.get("tags").isArray()) {
                List<String> tags = new ArrayList<>();
                for (JsonNode tagNode : skillNode.get("tags")) {
                    String tag = tagNode.asText().trim();
                    // 移除标签两端的引号
                    tag = tag.replaceAll("^['\"]|['\"]$", "");
                    if (!tag.isEmpty()) {
                        tags.add(tag);
                    }
                }
                skill.setTags(tags);
            }
            
            skills.add(skill);
        }

        // 批量替换本地技能（完全同步）
        categoriesManager.replaceAllSkills(skills);
        logger.info("Synced skills from marketplace", Map.of(
                "url", marketplaceUrl,
                "count", skills.size()
        ));
    }

    /**
     * 解析下载 URL，如果是相对路径则自动拼接市场 URL 的 host
     *
     * @param downloadUrl 原始下载 URL
     * @return 完整的下载 URL
     */
    private String resolveDownloadUrl(String downloadUrl) {
        if (downloadUrl == null || downloadUrl.isEmpty()) {
            return downloadUrl;
        }

        // 如果已经是完整 URL（以 http:// 或 https:// 开头），直接返回
        if (downloadUrl.startsWith("http://") || downloadUrl.startsWith("https://")) {
            return downloadUrl;
        }

        // 获取市场配置 URL
        String marketplaceUrl = getMarketplaceUrl();
        if (marketplaceUrl == null || marketplaceUrl.isEmpty()) {
            logger.warn("Marketplace URL not configured, using download URL as-is",
                    Map.of("downloadUrl", downloadUrl));
            return downloadUrl;
        }

        try {
            // 解析市场 URL 获取协议和主机
            URL marketUrl = new URL(marketplaceUrl);
            String protocol = marketUrl.getProtocol();
            String host = marketUrl.getHost();
            int port = marketUrl.getPort();

            // 构建基础 URL（例如：http://localhost:10088）
            StringBuilder baseUrl = new StringBuilder();
            baseUrl.append(protocol).append("://").append(host);
            if (port != -1 && port != 80 && port != 443) {
                baseUrl.append(":").append(port);
            }

            // 拼接下载 URL
            String fullPath;
            if (downloadUrl.startsWith("/")) {
                // 相对路径以 / 开头，直接拼接
                fullPath = baseUrl.toString() + downloadUrl;
            } else {
                // 相对路径不以 / 开头，添加 /
                fullPath = baseUrl.toString() + "/" + downloadUrl;
            }

            logger.debug("Resolved download URL",
                    Map.of("original", downloadUrl, "resolved", fullPath));
            return fullPath;

        } catch (Exception e) {
            logger.error("Failed to resolve download URL, using original",
                    Map.of("downloadUrl", downloadUrl, "error", e.getMessage()));
            return downloadUrl;
        }
    }

    private String getMarketplaceUrl() {
        if (MarketplaceConfig.CLAWHUB.equals(config.getMarketplace().getSource())) {
            return ClawHubClient.DEFAULT_BASE_URL;
        }
        String configured = config.getMarketplace().getCustomUrl();
        return configured != null && !configured.isBlank()
                ? configured : marketplaceConfigManager.getMarketplaceUrl();
    }

    private boolean isLocalMarketplacePath(String value) {
        return value != null && value.startsWith("/") && !value.startsWith("//")
                && !value.contains("\\") && !value.contains("\u0000");
    }
}
