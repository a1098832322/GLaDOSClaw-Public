package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.UpdateConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.update.UpdateInfo;
import com.zl.ai.gladosclaw.update.UpdateService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * 处理在线更新 API（/api/update）。
 */
@RequiredArgsConstructor
public class UpdateHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final UpdateService updateService;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                if (path.equals("/api/update/check")) {
                    handleCheck(exchange, corsOrigin);
                } else if (path.equals("/api/update/status")) {
                    handleStatus(exchange, corsOrigin);
                } else if (path.equals("/api/update/config")) {
                    handleGetConfig(exchange, corsOrigin);
                } else {
                    WebUtils.sendNotFound(exchange, corsOrigin);
                }
            } else if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                if (path.equals("/api/update/download")) {
                    handleDownload(exchange, corsOrigin);
                } else if (path.equals("/api/update/apply")) {
                    handleApply(exchange, corsOrigin);
                } else if (path.equals("/api/update/config")) {
                    handleSetConfig(exchange, corsOrigin);
                } else {
                    WebUtils.sendNotFound(exchange, corsOrigin);
                }
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Update API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleCheck(HttpExchange exchange, String corsOrigin) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("currentVersion", updateService.getCurrentVersion());

        try {
            UpdateInfo info = updateService.checkForUpdates();
            if (info != null) {
                result.put("hasUpdate", true);
                ObjectNode updateNode = result.putObject("update");
                updateNode.put("version", info.getVersion());
                updateNode.put("releaseDate", info.getReleaseDate() != null ? info.getReleaseDate() : "");
                updateNode.put("changelog", info.getChangelog() != null ? info.getChangelog() : "");
                updateNode.put("fileSize", info.getFileSize());
                updateNode.put("downloadUrl", info.getDownloadUrl() != null ? info.getDownloadUrl() : "");
                updateNode.put("packageType",
                        info.getPackageType() != null ? info.getPackageType() : "full");
            } else {
                result.put("hasUpdate", false);
            }
        } catch (IOException e) {
            // 透传真实原因（未配置 URL / 网络不可达 / 签名策略拒绝等），
            // 前端会原样展示在提示里，避免只看到笼统的“检查更新失败”。
            logger.warn("Update check failed", Map.of("error",
                    e.getMessage() == null ? "unknown" : e.getMessage()));
            result.put("hasUpdate", false);
            result.put("error", (e.getMessage() != null && !e.getMessage().isBlank())
                    ? e.getMessage() : "检查更新失败");
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handleStatus(HttpExchange exchange, String corsOrigin) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("downloading", updateService.isDownloading());
        result.put("applying", updateService.isApplying());
        result.put("currentVersion", updateService.getCurrentVersion());
        result.put("downloadProgress", updateService.getDownloadProgress());
        result.put("downloadedBytes", updateService.getDownloadedBytes());
        result.put("totalBytes", updateService.getTotalBytes());

        if (updateService.getDownloadError() != null) {
            result.put("error", updateService.getDownloadError());
        }
        UpdateInfo info = updateService.getLatestUpdateInfo();
        if (info != null) {
            result.put("updateAvailable", true);
            result.put("updateVersion", info.getVersion());
        } else {
            result.put("updateAvailable", false);
        }
        Path zipPath = updateService.getDownloadedZipPath();
        result.put("downloaded", zipPath != null);

        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handleDownload(HttpExchange exchange, String corsOrigin) throws IOException {
        UpdateInfo info = updateService.getLatestUpdateInfo();
        if (info == null) {
            // 重新检查
            info = updateService.checkForUpdates();
        }
        if (info == null) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("No update available. Please check for updates first."),
                    corsOrigin);
            return;
        }

        // 在后台线程下载（需要 final 引用）
        final UpdateInfo downloadInfo = info;
        new Thread(() -> {
            try {
                updateService.downloadUpdate(downloadInfo);
            } catch (Exception e) {
                logger.error("Download failed", Map.of("error", e.getMessage()));
            }
        }, "update-download").start();

        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson("下载已开始"), corsOrigin);
    }

    private void handleApply(HttpExchange exchange, String corsOrigin) throws IOException {
        Path zipPath = updateService.getDownloadedZipPath();
        if (zipPath == null || !java.nio.file.Files.exists(zipPath)) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("No downloaded update package found. Please download first."),
                    corsOrigin);
            return;
        }

        // 在后台线程应用更新（会退出 JVM）
        new Thread(() -> {
            try {
                Thread.sleep(500); // 等 HTTP 响应发出去
                updateService.applyUpdate(zipPath);
            } catch (Exception e) {
                logger.error("Apply update failed", Map.of("error", e.getMessage()));
            }
        }, "update-apply").start();

        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson("更新将立即应用，服务即将重启"),
                corsOrigin);
    }

    private void handleGetConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        UpdateConfig uc = config.getUpdate();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("updateUrl", uc.getUpdateUrl() != null ? uc.getUpdateUrl() : "");
        result.put("autoCheckEnabled", uc.isAutoCheckEnabled());
        result.put("allowInsecureHttp", uc.isAllowInsecureHttp());
        result.put("allowUnsignedUpdates", uc.isAllowUnsignedUpdates());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handleSetConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        UpdateConfig uc = config.getUpdate();
        String effectiveUpdateUrl = json.has("updateUrl")
                ? json.get("updateUrl").asText().trim()
                : uc.getUpdateUrl();
        boolean allowInsecureHttp = json.has("allowInsecureHttp")
                ? json.get("allowInsecureHttp").asBoolean()
                : uc.isAllowInsecureHttp();
        if (effectiveUpdateUrl != null && effectiveUpdateUrl.startsWith("http://") && !allowInsecureHttp) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(
                    "更新地址必须使用 HTTPS；请改用 HTTPS 地址，或在「环境配置 > 外部服务配置」中关闭「强制使用 HTTPS 更新源」"),
                    corsOrigin);
            return;
        }

        if (json.has("updateUrl")) {
            String newUrl = json.get("updateUrl").asText().trim();
            uc.setUpdateUrl(newUrl);
        }
        if (json.has("autoCheckEnabled")) {
            uc.setAutoCheckEnabled(json.get("autoCheckEnabled").asBoolean());
        }
        if (json.has("allowInsecureHttp")) {
            uc.setAllowInsecureHttp(json.get("allowInsecureHttp").asBoolean());
        }
        if (json.has("allowUnsignedUpdates")) {
            uc.setAllowUnsignedUpdates(json.get("allowUnsignedUpdates").asBoolean());
        }

        WebUtils.saveConfig(config, logger);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("更新配置已保存"), corsOrigin);
    }
}
