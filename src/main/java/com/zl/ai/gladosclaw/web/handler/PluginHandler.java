package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.config.MarketplaceConfig;
import com.zl.ai.gladosclaw.marketplace.ClawHubClient;
import com.zl.ai.gladosclaw.marketplace.MarketplaceArchiveInstaller;
import com.zl.ai.gladosclaw.marketplace.MarketplaceItem;
import com.zl.ai.gladosclaw.plugin.PluginEntry;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.plugin.NodeDependencyInstaller;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 插件管理 REST API（/api/plugins）。
 */
public class PluginHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final PluginManager pluginManager;
    private final Path workspacePluginDir;
    private final ClawHubClient clawHubClient;

    /**
     * 按插件 id 的操作锁（UX-01 / SAFE-03）。
     *
     * <p>同一插件的启用/禁用/重载/删除必须串行。这里用 {@code tryLock} 而不是
     * 阻塞等待：拿不到锁说明该插件已有操作在跑，立即返回 409 让前端知道
     * “已有操作在进行”，而不是把请求挂住到超时——挂住会让用户以为点击丢了。</p>
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>
            pluginOperationLocks = new java.util.concurrent.ConcurrentHashMap<>();

    public PluginHandler(Config config, SecurityMiddleware security, PluginManager pluginManager) {
        this(config, security, pluginManager, config.getWorkspacePath());
    }

    public PluginHandler(Config config, SecurityMiddleware security, PluginManager pluginManager, String workspace) {
        this.config = config;
        this.security = security;
        this.pluginManager = pluginManager;
        this.workspacePluginDir = Paths.get(workspace, "plugins");
        this.clawHubClient = new ClawHubClient();
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            String apiPath = "/api/plugins";
            if (path.equals(apiPath + "/marketplace") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleClawHubList(exchange, corsOrigin);
            } else if (path.startsWith(apiPath + "/marketplace/install/")
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String id = URLDecoder.decode(path.substring((apiPath + "/marketplace/install/").length()),
                        StandardCharsets.UTF_8);
                handleClawHubInstall(exchange, corsOrigin, id);
            } else if (path.startsWith(apiPath + "/marketplace/install-stream/")
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String id = URLDecoder.decode(path.substring((apiPath + "/marketplace/install-stream/").length()),
                        StandardCharsets.UTF_8);
                handleClawHubInstallStream(exchange, corsOrigin, id);
            } else if (path.startsWith(apiPath + "/marketplace/uninstall/")
                    && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String id = URLDecoder.decode(path.substring((apiPath + "/marketplace/uninstall/").length()),
                        StandardCharsets.UTF_8);
                handleClawHubUninstall(exchange, corsOrigin, id);
            } else if (apiPath.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListPlugins(exchange, corsOrigin);
            } else if ((apiPath + "/scan").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleScan(exchange, corsOrigin);
            } else if (WebUtils.HTTP_METHOD_DELETE.equals(method) && isLocalPluginDeletePath(exchange, apiPath)) {
                String rawId = exchange.getRequestURI().getRawPath().substring((apiPath + "/").length());
                handleLocalPluginDelete(exchange, corsOrigin,
                        URLDecoder.decode(rawId, StandardCharsets.UTF_8));
            } else if (path.startsWith(apiPath + "/")) {
                String rest = path.substring(apiPath.length() + 1);
                handlePluginAction(exchange, corsOrigin, rest, method);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Plugin API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void requireClawHub() throws IOException {
        if (!MarketplaceConfig.CLAWHUB.equals(config.getMarketplace().getSource())) {
            throw new IOException("当前市场选择不是 clawhub");
        }
    }

    private void handleClawHubList(HttpExchange exchange, String corsOrigin) throws IOException {
        requireClawHub();
        String query = queryParam(exchange, "q");
        List<MarketplaceItem> items = clawHubClient.list("plugins", query);
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (MarketplaceItem item : items) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("id", item.getId());
            node.put("name", item.getName());
            node.put("version", item.getVersion());
            node.put("description", item.getDescription());
            node.put("author", item.getAuthor());
            node.put("downloadUrl", item.getDownloadUrl());
            node.put("source", item.getSource() == null ? "clawhub" : item.getSource());
            node.put("external", item.isExternal());
            node.set("tags", WebUtils.MAPPER.valueToTree(item.getTags()));
            PluginEntry installed = findInstalledPlugin(item);
            node.put("installed", installed != null);
            node.put("localVersion", installed == null ? "" : installed.getVersion());
            node.put("localName", installed == null ? "" : installed.getDisplayName());
            node.put("localDescription", installed == null || installed.getManifest() == null
                    || installed.getManifest().getDescription() == null
                    ? "" : installed.getManifest().getDescription());
            result.add(node);
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handleClawHubInstall(HttpExchange exchange, String corsOrigin, String id) throws IOException {
        requireClawHub();
        MarketplaceItem item = clawHubClient.get("plugins", id);
        item.setKind("plugins");
        Path archive = null;
        try {
            archive = clawHubClient.download(item);
            String installName = safePluginName(item.getId(), id);
            Path target = MarketplaceArchiveInstaller.extractAndInstall(
                    archive, workspacePluginDir, installName, "openclaw.plugin.json");
            installNodeDependencies(target, null);
            pluginManager.refresh();
            WebUtils.sendJson(exchange, 200,
                    WebUtils.successJson("插件 " + target.getFileName() + " 安装成功，请在插件列表中启用"), corsOrigin);
        } catch (Exception e) {
            if (archive != null) Files.deleteIfExists(archive);
            logger.error("ClawHub plugin install failed", Map.of("id", id, "error", e.getMessage()));
            // 第三方托管等可说明的原因直接回显给前端，避免误导性的 500/HTTP 404。
            if (e instanceof IOException && e.getMessage() != null && !e.getMessage().isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
            }
        }
    }

    private void handleClawHubInstallStream(HttpExchange exchange, String corsOrigin, String id) throws IOException {
        requireClawHub();
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, WebUtils.CONTENT_TYPE_SSE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, WebUtils.HEADER_NO_CACHE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONNECTION, WebUtils.HEADER_KEEP_ALIVE);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.sendResponseHeaders(200, 0);

        Path archive = null;
        OutputStream output = exchange.getResponseBody();
        try {
            writeInstallEvent(output, "progress", "lookup", 5, "正在获取插件信息…");
            MarketplaceItem item = clawHubClient.get("plugins", id);
            item.setKind("plugins");
            writeInstallEvent(output, "progress", "metadata", 12, "插件信息已获取，准备下载…");
            archive = clawHubClient.download(item, (downloaded, total) -> {
                int percent = total > 0 ? 12 + (int) Math.min(60, downloaded * 60 / total) : 20;
                writeInstallEvent(output, "progress", "download", percent,
                        total > 0 ? "正在下载插件包… " + percent + "%" : "正在下载插件包…");
            });
            writeInstallEvent(output, "progress", "extract", 78, "下载完成，正在解压安装…");
            String installName = safePluginName(item.getId(), id);
            Path target = MarketplaceArchiveInstaller.extractAndInstall(
                    archive, workspacePluginDir, installName, "openclaw.plugin.json");
            archive = null;
            writeInstallEvent(output, "progress", "dependencies", 80, "正在安装插件依赖（npm install）…");
            installNodeDependencies(target, line -> {
                String message = line == null ? "" : line.trim();
                if (message.length() > 180) message = message.substring(0, 180) + "…";
                if (!message.isBlank()) {
                    try {
                        writeInstallEvent(output, "progress", "dependencies", 84, "npm: " + message);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            });
            writeInstallEvent(output, "progress", "refresh", 94, "依赖安装完成，正在刷新插件列表…");
            pluginManager.refresh();
            writeInstallEvent(output, "complete", "complete", 100,
                    "插件 " + target.getFileName() + " 安装成功，请在插件列表中启用");
            output.write(WebUtils.SSE_DONE.getBytes(StandardCharsets.UTF_8));
            output.flush();
        } catch (Exception e) {
            if (archive != null) Files.deleteIfExists(archive);
            logger.error("ClawHub plugin install stream failed", Map.of("id", id, "error", e.getMessage()));
            try {
                // 第三方托管等可说明的原因直接回显给前端，避免误导性的"请查看服务端日志"。
                String message = (e instanceof IOException && e.getMessage() != null
                        && !e.getMessage().isBlank())
                        ? e.getMessage() : "ClawHub 插件安装失败，请查看服务端日志";
                writeInstallEvent(output, "error", "failed", 0, message);
                output.write(WebUtils.SSE_DONE.getBytes(StandardCharsets.UTF_8));
                output.flush();
            } catch (IOException ignored) {
                // The browser may have disconnected after receiving the failure.
            }
        } finally {
            try { output.close(); } catch (IOException ignored) {}
            exchange.close();
        }
    }

    private void writeInstallEvent(OutputStream output, String type, String stage,
                                   int progress, String message) throws IOException {
        ObjectNode event = WebUtils.MAPPER.createObjectNode();
        event.put("type", type);
        event.put("stage", stage);
        event.put("progress", Math.max(0, Math.min(100, progress)));
        event.put("message", message == null ? "" : message);
        output.write((WebUtils.SSE_PREFIX + event + WebUtils.SSE_SUFFIX).getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private void installNodeDependencies(Path pluginDir,
                                         java.util.function.Consumer<String> output) throws IOException {
        try {
            NodeDependencyInstaller.Result result = NodeDependencyInstaller.install(
                    pluginDir, pluginManager.getNodeExecutablePath(), output);
            if (!result.success()) throw new IOException(result.message());
            logger.info("Plugin dependencies installed", Map.of(
                    "plugin", pluginDir.getFileName().toString(), "message", result.message()));
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("npm install 被中断", e);
        }
    }

    private void handleClawHubUninstall(HttpExchange exchange, String corsOrigin, String id) throws IOException {
        requireClawHub();
        String installName = safePluginName(id, id);
        Path target = workspacePluginDir.resolve(installName).normalize();
        if (!target.getParent().equals(workspacePluginDir.toAbsolutePath().normalize())
                && !target.getParent().equals(workspacePluginDir.normalize())) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("插件名称非法"), corsOrigin);
            return;
        }
        if (!Files.exists(target)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("插件未找到"), corsOrigin);
            return;
        }
        pluginManager.disable(id);
        pluginManager.removePersistedState(id);
        MarketplaceArchiveInstaller.deleteRecursively(target);
        pluginManager.refresh();
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("插件已卸载"), corsOrigin);
    }

    /** 判断 DELETE /api/plugins/{id}，使用 raw path 以保留 scoped plugin id 中的 %2F。 */
    private boolean isLocalPluginDeletePath(HttpExchange exchange, String apiPath) {
        String rawPath = exchange.getRequestURI().getRawPath();
        String prefix = apiPath + "/";
        String suffix = rawPath.startsWith(prefix) ? rawPath.substring(prefix.length()) : "";
        return !suffix.isBlank() && suffix.indexOf('/') < 0;
    }

    /** 删除已发现的本地插件及其完整目录（包括 node_modules）。 */
    private void handleLocalPluginDelete(HttpExchange exchange, String corsOrigin, String id) throws IOException {
        withPluginOperationLock(exchange, corsOrigin, id, () -> doLocalPluginDelete(exchange, corsOrigin, id));
    }

    private void doLocalPluginDelete(HttpExchange exchange, String corsOrigin, String id) throws IOException {
        PluginEntry entry = pluginManager.get(id);
        if (entry == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("插件未找到"), corsOrigin);
            return;
        }

        Path target = entry.getPluginDir().toAbsolutePath().normalize();
        if (!isSafeInstalledPluginDirectory(target)) {
            logger.warn("Refusing to delete plugin outside known plugin directories: " + target);
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("插件目录不在允许删除的插件目录中"), corsOrigin);
            return;
        }
        if (!Files.exists(target)) {
            pluginManager.uninstall(id);
            pluginManager.refresh();
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("插件目录未找到"), corsOrigin);
            return;
        }

        if (!pluginManager.disable(id)) {
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("插件停止失败，未删除插件"), corsOrigin);
            return;
        }

        try {
            MarketplaceArchiveInstaller.deleteRecursively(target);
            pluginManager.removePersistedState(id);
            pluginManager.uninstall(id);
            pluginManager.refresh();
            WebUtils.sendJson(exchange, 200,
                    WebUtils.successJson("插件已删除（包含插件目录及其依赖）"), corsOrigin);
        } catch (IOException e) {
            logger.error("Local plugin delete failed", Map.of("id", id, "path", target.toString(),
                    "error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 插件发现器只扫描这些目录的直接子目录。删除时同样只允许删除直接子目录，
     * 不允许删除根目录本身或根目录之外的路径。
     *
     * <p>目标已存在时先取真实路径再比对父目录：插件目录若是一个指向白名单外的
     * 符号链接，词法上的父目录比对会通过，但真实删除的是链接指向的外部目录。</p>
     */
    private boolean isSafeInstalledPluginDirectory(Path target) {
        Path candidate = target;
        try {
            if (Files.exists(target)) {
                candidate = target.toRealPath();
            }
        } catch (IOException e) {
            logger.warn("Unable to resolve plugin directory real path: " + target);
            return false;
        }
        Path resolved = candidate;
        Path workspace = workspacePluginDir.toAbsolutePath().normalize();
        List<Path> roots = new ArrayList<>();
        roots.add(workspace);
        roots.add(workspace.getParent().resolve(".openclaw").resolve("extensions").toAbsolutePath().normalize());
        roots.add(Paths.get(System.getProperty("user.home"), ".openclaw", "extensions")
                .toAbsolutePath().normalize());
        roots.add(Paths.get(System.getProperty("user.home"), ".qclaw", "plugins")
                .toAbsolutePath().normalize());
        roots.add(Paths.get(System.getProperty("user.home"), ".glados", "plugins")
                .toAbsolutePath().normalize());
        return roots.stream().anyMatch(root -> resolved.getParent() != null && resolved.getParent().equals(root));
    }

    private String safePluginName(String value, String fallback) throws IOException {
        try {
            return MarketplaceArchiveInstaller.safeInstallName(value, fallback);
        } catch (IOException e) {
            throw new IOException("插件名称非法: " + (value == null ? fallback : value), e);
        }
    }

    private String queryParam(HttpExchange exchange, String wanted) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return null;
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && wanted.equals(parts[0])) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** GET /api/plugins */
    private void handleListPlugins(HttpExchange exchange, String corsOrigin) throws IOException {
        Collection<PluginEntry> plugins = pluginManager.listAll();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("nodeAvailable", pluginManager.isNodeAvailable());
        ArrayNode arr = result.putArray("plugins");
        for (PluginEntry p : plugins) {
            arr.add(buildPluginJson(p));
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** POST /api/plugins/scan */
    private void handleScan(HttpExchange exchange, String corsOrigin) throws IOException {
        var newPlugins = pluginManager.scan();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("newCount", newPlugins.size());
        result.put("totalCount", pluginManager.count());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 处理 /api/plugins/{id}/{action} */
    private void handlePluginAction(HttpExchange exchange, String corsOrigin, String rest, String method) throws IOException {
        String[] parts = rest.split("/", 2);
        String pluginId = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
        String action = parts.length > 1 ? parts[1] : "";

        if (WebUtils.HTTP_METHOD_GET.equals(method) && action.isEmpty()) {
            // GET /api/plugins/{id}
            PluginEntry p = pluginManager.get(pluginId);
            if (p == null) { WebUtils.sendNotFound(exchange, corsOrigin); return; }
            WebUtils.sendJson(exchange, 200, buildPluginJson(p), corsOrigin);

        } else if (WebUtils.HTTP_METHOD_PUT.equals(method) && "enable".equals(action)) {
            withPluginOperationLock(exchange, corsOrigin, pluginId, () -> {
                boolean ok = pluginManager.enable(pluginId);
                PluginEntry entry = pluginManager.get(pluginId);
                String errMsg = (entry != null && entry.getError() != null) ? entry.getError() : "Failed to enable";
                WebUtils.sendJson(exchange, ok ? 200 : 500,
                        ok ? WebUtils.successJson("插件已启用") : WebUtils.errorJson(errMsg), corsOrigin);
            });

        } else if (WebUtils.HTTP_METHOD_PUT.equals(method) && "disable".equals(action)) {
            withPluginOperationLock(exchange, corsOrigin, pluginId, () -> {
                boolean ok = pluginManager.disable(pluginId);
                WebUtils.sendJson(exchange, ok ? 200 : 500,
                        ok ? WebUtils.successJson("插件已禁用") : WebUtils.errorJson("禁用失败"), corsOrigin);
            });

        } else if (WebUtils.HTTP_METHOD_POST.equals(method) && "reload".equals(action)) {
            withPluginOperationLock(exchange, corsOrigin, pluginId, () -> {
                boolean ok = pluginManager.reload(pluginId);
                WebUtils.sendJson(exchange, ok ? 200 : 500,
                        ok ? WebUtils.successJson("插件已重载") : WebUtils.errorJson("重载失败"), corsOrigin);
            });

        } else if (WebUtils.HTTP_METHOD_DELETE.equals(method) && action.isEmpty()) {
            withPluginOperationLock(exchange, corsOrigin, pluginId, () -> {
                boolean ok = pluginManager.uninstall(pluginId);
                WebUtils.sendJson(exchange, ok ? 200 : 404,
                        ok ? WebUtils.successJson("插件已卸载") : WebUtils.errorJson("插件未找到"), corsOrigin);
            });

        } else {
            WebUtils.sendNotFound(exchange, corsOrigin);
        }
    }

    /** 同一插件的副作用操作串行执行；已有操作在跑时返回 409 而不是排队等待。 */
    private void withPluginOperationLock(HttpExchange exchange, String corsOrigin, String pluginId,
                                         IOAction action) throws IOException {
        java.util.concurrent.locks.ReentrantLock opLock =
                pluginOperationLocks.computeIfAbsent(pluginId, key -> new java.util.concurrent.locks.ReentrantLock());
        if (!opLock.tryLock()) {
            WebUtils.sendJson(exchange, 409,
                    WebUtils.errorJson("该插件有操作正在进行，请稍后重试"), corsOrigin);
            return;
        }
        try {
            action.run();
        } finally {
            opLock.unlock();
            // 无竞争时移除，避免长时间运行后锁表按插件 id 无限增长。
            if (!opLock.hasQueuedThreads()) pluginOperationLocks.remove(pluginId, opLock);
        }
    }

    /** 可抛 IOException 的操作体。 */
    @FunctionalInterface
    private interface IOAction {
        void run() throws IOException;
    }

    private ObjectNode buildPluginJson(PluginEntry p) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("id", p.getId());
        node.put("name", p.getDisplayName());
        node.put("version", p.getVersion());
        node.put("type", p.getTypeLabel());
        node.put("state", p.getState().name().toLowerCase());
        node.put("bridged", p.isBridged());
        node.put("active", p.isActive());
        if (p.getManifest() != null && p.getManifest().getDescription() != null) {
            node.put("description", p.getManifest().getDescription());
        }
        if (p.getError() != null) {
            node.put("error", p.getError());
        }
        return node;
    }

    /** ClawHub 使用 npm scoped id，而本地清单通常使用 channel id（例如 qqbot）。 */
    private PluginEntry findInstalledPlugin(MarketplaceItem item) {
        if (item == null) return null;
        return pluginManager.listAll().stream().filter(plugin -> {
            String marketId = item.getId() == null ? "" : item.getId();
            String pluginId = plugin.getId() == null ? "" : plugin.getId();
            String displayName = plugin.getDisplayName() == null ? "" : plugin.getDisplayName();
            return marketId.equals(pluginId)
                    || marketId.endsWith("/" + pluginId)
                    || (item.getName() != null && item.getName().equals(displayName));
        }).findFirst().orElse(null);
    }
}
