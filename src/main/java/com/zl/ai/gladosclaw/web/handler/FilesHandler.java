package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;

/**
 * 处理静态文件访问 API（/api/files）。
 *
 * <p>用于访问上传目录（workspace/uploads）下的媒体文件，供 {@code <img src>} 等
 * 浏览器直链（不带 Authorization 头）使用。</p>
 *
 * <p>安全限制（P0-SEC-01 整改）：</p>
 * <ul>
 *   <li><strong>仅允许</strong> workspace/uploads 下的相对路径，不再支持任何绝对路径；</li>
 *   <li>对相对路径做 toRealPath() 解析后重新校验根目录包含关系（防符号链接逃逸）；</li>
 *   <li>拒绝 {@code ..}、盘符、反斜杠、空字节等异常形式；</li>
 *   <li>拒绝公开可执行/敏感文件类型（SVG/HTML/JS/MD/JSON/配置文件等），仅开放图片与少数文档；</li>
 *   <li>响应附带统一安全头（nosniff / CSP / X-Frame-Options），文档类型强制 attachment。</li>
 * </ul>
 */
public class FilesHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** 缓存控制：图片缓存 1 小时 */
    private static final String CACHE_CONTROL_VALUE = "public, max-age=3600";

    /** 上传目录名 */
    private static final String UPLOADS_DIR = "uploads";

    /** 允许内联展示的图片扩展名 */
    private static final Set<String> INLINE_IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp", "ico", "bmp");

    /** 单个文件最大读取字节数（防止超大文件内存耗尽） */
    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private final Config config;
    private final SecurityMiddleware security;

    /**
     * 构造 FilesHandler，注入全局配置与安全中间件。
     */
    public FilesHandler(Config config, SecurityMiddleware security) {
        this.config = config;
        this.security = security;
    }

    /**
     * 入口路由：处理文件访问请求。
     *
     * 注意：此接口不做 Auth 认证，因为 {@code <img src>} 等浏览器直接请求不会携带
     * Authorization header。安全由路径白名单（仅 uploads）、符号链接解析、
     * 扩展名白名单和安全响应头共同保证。
     */
    public void handle(HttpExchange exchange) throws IOException {
        // 仅处理 CORS 预检，不做 Auth 认证
        if (security.handleCorsPreFlight(exchange)) return;

        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetFile(exchange);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            WebUtils.internalError(exchange, logger, e, corsOrigin);
        }
    }

    /**
     * 处理获取文件请求。
     *
     * 仅接受形如 {@code uploads/xxx.jpg} 的相对路径，其余一律拒绝。
     */
    private void handleGetFile(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();

        // 提取相对路径：/api/files/uploads/xxx.jpg -> uploads/xxx.jpg
        String relativePath = path.substring(WebUtils.API_FILES.length());
        if (relativePath.startsWith("/")) {
            relativePath = relativePath.substring(1);
        }

        // URL 解码
        relativePath = URLDecoder.decode(relativePath, StandardCharsets.UTF_8);

        // 安全校验：只允许 uploads 前缀的相对路径
        String rejectReason = validateRelativePath(relativePath);
        if (rejectReason != null) {
            logger.warn("File access denied", Map.of("path", relativePath, "reason", rejectReason));
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("Access denied"), corsOrigin);
            return;
        }

        String workspace = config.getWorkspacePath();
        Path uploadsRoot = Paths.get(workspace, UPLOADS_DIR).toAbsolutePath().normalize();
        Path filePath = uploadsRoot.resolve(relativePath.substring(UPLOADS_DIR.length() + 1)).normalize();

        // 解析真实路径并再次校验根目录包含关系（防符号链接逃逸）
        Path realRoot;
        Path realPath;
        try {
            realRoot = uploadsRoot.toRealPath();
            if (!Files.exists(filePath)) {
                WebUtils.sendNotFound(exchange, corsOrigin);
                return;
            }
            realPath = filePath.toRealPath();
        } catch (IOException e) {
            logger.warn("File access denied (cannot resolve)", Map.of("path", relativePath));
            WebUtils.sendNotFound(exchange, corsOrigin);
            return;
        }
        if (!realPath.startsWith(realRoot)) {
            logger.warn("File access denied (outside uploads)", Map.of("path", realPath.toString()));
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("Access denied"), corsOrigin);
            return;
        }

        if (!Files.isRegularFile(realPath)) {
            WebUtils.sendNotFound(exchange, corsOrigin);
            return;
        }

        // 扩展名白名单
        String fileName = realPath.getFileName().toString();
        String ext = extensionOf(fileName);
        boolean inlineImage = INLINE_IMAGE_EXTENSIONS.contains(ext);
        boolean downloadDoc = AttachmentPolicy.isDocumentExtension(ext);
        if (!inlineImage && !downloadDoc) {
            logger.warn("File type not allowed", Map.of("path", fileName));
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("File type not allowed"), corsOrigin);
            return;
        }

        // 大小上限
        try {
            if (Files.size(realPath) > MAX_FILE_BYTES) {
                WebUtils.sendJson(exchange, 413, WebUtils.errorJson("File too large"), corsOrigin);
                return;
            }
        } catch (IOException e) {
            WebUtils.sendNotFound(exchange, corsOrigin);
            return;
        }

        sendFile(exchange, realPath, fileName, inlineImage, corsOrigin);
    }

    /**
     * 校验相对路径是否合法。
     *
     * @return null 表示合法，否则返回拒绝原因
     */
    private String validateRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return "empty";
        }
        // 必须位于 uploads 前缀下
        if (!relativePath.startsWith(UPLOADS_DIR + "/")) {
            return "not-in-uploads";
        }
        // 拒绝路径穿越与异常形式
        if (relativePath.contains("..")) {
            return "dotdot";
        }
        if (relativePath.startsWith("/") || relativePath.startsWith("\\")) {
            return "absolute";
        }
        // 拒绝 Windows 盘符、UNC、反斜杠（Windows 路径分隔符混入）
        if (relativePath.matches("^[a-zA-Z]:.*") || relativePath.contains("\\\\")
                || relativePath.contains("\\")) {
            return "windows-path";
        }
        // 拒绝控制字符与空字节
        if (relativePath.indexOf('\0') >= 0) {
            return "null-byte";
        }
        return null;
    }

    /**
     * 发送文件内容到客户端。
     */
    private void sendFile(HttpExchange exchange, Path filePath, String fileName,
                          boolean inlineImage, String corsOrigin) throws IOException {
        byte[] fileBytes = Files.readAllBytes(filePath);
        String contentType = getContentType(fileName);

        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, contentType);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, CACHE_CONTROL_VALUE);
        // 图片内联展示；文档强制下载，避免浏览器内联渲染可执行内容
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION,
                inlineImage ? "inline" : "attachment; filename=\"" + fileName + "\"");
        WebUtils.applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(200, fileBytes.length);

        try (OutputStream os = exchange.getResponseBody()) {
            os.write(fileBytes);
        }

        logger.debug("File served", Map.of("path", filePath.toString(), "size", fileBytes.length));
    }

    private String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase();
    }

    /**
     * 根据扩展名获取 Content-Type（仅白名单内的类型会到达这里）。
     */
    private String getContentType(String fileName) {
        switch (extensionOf(fileName)) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "bmp":
                return "image/bmp";
            case "ico":
                return "image/x-icon";
            case "pdf":
                return "application/pdf";
            case "txt":
                return "text/plain; charset=utf-8";
            case "json":
                return "application/json";
            case "doc":
                return "application/msword";
            case "docx":
                return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls":
                return "application/vnd.ms-excel";
            case "xlsx":
                return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt":
                return "application/vnd.ms-powerpoint";
            case "pptx":
                return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default:
                return "application/octet-stream";
        }
    }
}
