package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * 处理工作空间文件 API（/api/workspace）。
 */
public class WorkspaceHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;

    public WorkspaceHandler(Config config, SecurityMiddleware security) {
        this.config = config;
        this.security = security;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String workspace = config.getWorkspacePath();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_WORKSPACE_FILES.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String queryPath = getQueryParam(exchange, "path");
                if (queryPath != null && !queryPath.isBlank()) {
                    handleListDir(exchange, queryPath, corsOrigin);
                } else {
                    handleListWorkspaceFiles(exchange, workspace, corsOrigin);
                }
            } else if (path.equals(WebUtils.API_WORKSPACE + "/open") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleOpenDir(exchange, corsOrigin);
            } else if (path.startsWith(WebUtils.API_WORKSPACE_FILES + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetWorkspaceFile(exchange, path, workspace, corsOrigin);
            } else if (path.startsWith(WebUtils.API_WORKSPACE_FILES + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleSaveWorkspaceFile(exchange, path, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_CONTENT.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                // GET /api/workspace/content?path=... 读取文件内容
                handleReadContent(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_CONTENT.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                // PUT /api/workspace/content {path, content} 写入文件
                handleWriteContent(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_MKDIR.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleMkdir(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_DELETE.equals(path) && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                handleDelete(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_RENAME.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleRename(exchange, workspace, corsOrigin);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Workspace API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 展开路径中的 ~ 为用户目录，并规范化为系统原生路径分隔符。
     */
    private static String expandTilde(String path) {
        String expanded;
        if (path.startsWith("~/") || path.startsWith("~\\") || path.equals("~")) {
            expanded = System.getProperty("user.home") + path.substring(1);
        } else {
            expanded = path;
        }
        // 规范化为系统原生路径格式（Windows: \  Linux/Mac: /）
        return Paths.get(expanded).toAbsolutePath().normalize().toString();
    }

    // -------------------------------------------------------------------------
    // 目录列表
    // -------------------------------------------------------------------------

    /**
     * 列出指定目录下的所有文件和子目录。
     */
    private void handleListDir(HttpExchange exchange, String rawPath, String corsOrigin) throws IOException {
        // P1-WEB-01：目录列表必须限定在工作空间内，防止枚举外部目录
        String target;
        try {
            target = resolveWithinWorkspace(rawPath, config.getWorkspacePath());
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        Path dir = Paths.get(target);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("path", target);

        if (!Files.exists(dir)) {
            result.put("exists", false);
            result.set("files", WebUtils.MAPPER.createArrayNode());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        if (!Files.isDirectory(dir)) {
            result.put("exists", true);
            result.put("isDirectory", false);
            result.set("files", WebUtils.MAPPER.createArrayNode());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        result.put("exists", true);
        result.put("isDirectory", true);
        ArrayNode files = WebUtils.MAPPER.createArrayNode();
        try (var stream = Files.list(dir)) {
            stream.sorted((a, b) -> {
                // 目录排在前面，然后按名称排序
                boolean aDir = Files.isDirectory(a);
                boolean bDir = Files.isDirectory(b);
                if (aDir != bDir) return aDir ? -1 : 1;
                return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
            }).forEach(f -> {
                ObjectNode fn = WebUtils.MAPPER.createObjectNode();
                fn.put("name", f.getFileName().toString());
                boolean isDir = Files.isDirectory(f);
                fn.put("type", isDir ? "directory" : "file");
                try {
                    fn.put("size", isDir ? 0 : Files.size(f));
                    fn.put("lastModified", Files.getLastModifiedTime(f).toMillis());
                } catch (IOException e) {
                    fn.put("size", 0);
                    fn.put("lastModified", 0);
                }
                files.add(fn);
            });
        }
        result.set("files", files);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 在资源管理器中打开
    // -------------------------------------------------------------------------

    /**
     * 在系统资源管理器中打开指定目录。
     */
    private void handleOpenDir(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }

        // P1-WEB-01：打开目录必须限定在工作空间内，防止创建/打开任意外部目录
        String target;
        try {
            target = resolveWithinWorkspace(rawPath, config.getWorkspacePath());
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        Path dir = Paths.get(target);
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
        }

        try {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                new ProcessBuilder("explorer.exe", target).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", target).start();
            } else {
                new ProcessBuilder("xdg-open", target).start();
            }
            WebUtils.sendJson(exchange, 200, WebUtils.successJson("已打开"), corsOrigin);
        } catch (IOException e) {
            logger.warn("Failed to open directory", Map.of("path", target, "error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // -------------------------------------------------------------------------
    // 原有方法
    // -------------------------------------------------------------------------

    /**
     * 返回工作空间中预定义的文件列表以及 memory 文件（如果存在）。
     */
    private void handleListWorkspaceFiles(HttpExchange exchange, String workspace,
                                          String corsOrigin) throws IOException {
        ArrayNode files = WebUtils.MAPPER.createArrayNode();
        for (String fileName : WebUtils.WORKSPACE_FILES) {
            Path filePath = Paths.get(workspace, fileName);
            if (Files.exists(filePath)) {
                files.add(createFileInfo(fileName, filePath));
            }
        }
        addMemoryFile(files, workspace);
        WebUtils.sendJson(exchange, 200, files, corsOrigin);
    }

    private ObjectNode createFileInfo(String fileName, Path filePath) {
        ObjectNode file = WebUtils.MAPPER.createObjectNode();
        file.put("name", fileName);
        file.put("exists", true);
        try {
            file.put("size", Files.size(filePath));
            file.put("lastModified", Files.getLastModifiedTime(filePath).toMillis());
        } catch (IOException e) {
            file.put("size", 0);
            file.put("lastModified", 0);
        }
        return file;
    }

    private void addMemoryFile(ArrayNode files, String workspace) {
        Path memoryFile = Paths.get(workspace, WebUtils.MEMORY_SUBDIR, WebUtils.MEMORY_FILE);
        if (Files.exists(memoryFile)) {
            String memoryFileName = WebUtils.MEMORY_SUBDIR + WebUtils.PATH_SEPARATOR + WebUtils.MEMORY_FILE;
            files.add(createFileInfo(memoryFileName, memoryFile));
        }
    }

    private void handleGetWorkspaceFile(HttpExchange exchange, String path, String workspace,
                                        String corsOrigin) throws IOException {
        String fileName = URLDecoder.decode(
                path.substring(WebUtils.API_WORKSPACE_FILES.length() + 1), StandardCharsets.UTF_8);
        Path filePath = Paths.get(workspace, fileName).toAbsolutePath().normalize();
        Path root = Paths.get(expandTilde(workspace)).toAbsolutePath().normalize();
        if (!filePath.startsWith(root)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        if (Files.exists(filePath)) {
            // P1-03：读取前先做大小检查，防止超大文件一次性读入内存
            if (Files.size(filePath) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) {
                WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大，超过读取上限"), corsOrigin);
                return;
            }
            String content = Files.readString(filePath);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("name", fileName);
            result.put("content", content);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } else {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("File not found"), corsOrigin);
        }
    }

    private void handleSaveWorkspaceFile(HttpExchange exchange, String path, String workspace,
                                         String corsOrigin) throws IOException {
        String fileName = URLDecoder.decode(
                path.substring(WebUtils.API_WORKSPACE_FILES.length() + 1), StandardCharsets.UTF_8);
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String content = json.path("content").asText();
        Path filePath = Paths.get(workspace, fileName).toAbsolutePath().normalize();
        Path root = Paths.get(expandTilde(workspace)).toAbsolutePath().normalize();
        if (!filePath.startsWith(root)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        Files.createDirectories(filePath.getParent());
        Files.writeString(filePath, content);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("文件已保存"), corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 文件浏览 / 编辑（浏览器资源管理器）端点
    // -------------------------------------------------------------------------

    /** 校验路径必须位于工作空间内，返回规范化后的绝对路径。 */
    private String resolveWithinWorkspace(String rawPath, String workspace) throws IOException {
        Path root = Paths.get(expandTilde(workspace)).toAbsolutePath().normalize();
        Path target = Paths.get(expandTilde(rawPath)).toAbsolutePath().normalize();
        if (!target.startsWith(root)) {
            throw new IOException("路径超出工作空间范围: " + rawPath);
        }
        return target.toString();
    }

    /** GET /api/workspace/content?path=... 读取文件内容（自动识别二进制） */
    private void handleReadContent(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String rawPath = getQueryParam(exchange, "path");
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path filePath = Paths.get(target);
        if (!Files.exists(filePath) || Files.isDirectory(filePath)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("文件不存在"), corsOrigin);
            return;
        }
        // P1-03：读取前先做大小检查，防止超大文件一次性读入内存
        if (Files.size(filePath) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大，超过读取上限"), corsOrigin);
            return;
        }
        byte[] bytes = Files.readAllBytes(filePath);
        boolean isText = !containsNullByte(bytes);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("name", filePath.getFileName().toString());
        result.put("path", target);
        result.put("isText", isText);
        result.put("size", bytes.length);
        if (isText) {
            result.put("content", new String(bytes, StandardCharsets.UTF_8));
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private static boolean containsNullByte(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) return true;
        }
        return false;
    }

    /** PUT /api/workspace/content {path, content} 写入文件（不存在则创建） */
    private void handleWriteContent(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        String content = json.path("content").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path filePath = Paths.get(target);
        Files.createDirectories(filePath.getParent());
        Files.writeString(filePath, content, StandardCharsets.UTF_8);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("文件已保存"), corsOrigin);
    }

    /** POST /api/workspace/mkdir {path} 新建目录 */
    private void handleMkdir(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Files.createDirectories(Paths.get(target));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("目录已创建"), corsOrigin);
    }

    /** DELETE /api/workspace/delete {path} 删除文件或目录（递归） */
    private void handleDelete(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path p = Paths.get(target);
        if (!Files.exists(p)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("目标不存在"), corsOrigin);
            return;
        }
        if (Files.isDirectory(p)) {
            try (var stream = Files.walk(p)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(f -> {
                    try { Files.delete(f); } catch (IOException ignored) { }
                });
            }
        } else {
            Files.delete(p);
        }
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已删除"), corsOrigin);
    }

    /** PUT /api/workspace/rename {path, newName} 重命名 */
    private void handleRename(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        String newName = json.path("newName").asText();
        if (rawPath == null || rawPath.isBlank() || newName == null || newName.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 和 newName 不能为空"), corsOrigin);
            return;
        }
        if (newName.contains("/") || newName.contains("\\")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("新名称不能包含路径分隔符"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path p = Paths.get(target);
        if (!Files.exists(p)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("目标不存在"), corsOrigin);
            return;
        }
        Files.move(p, p.resolveSibling(newName));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已重命名"), corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 工具方法
    // -------------------------------------------------------------------------

    private static String getQueryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf("=");
            if (idx > 0 && name.equals(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8))) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
