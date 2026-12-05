package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.MediaFilePolicy;
import com.zl.ai.gladosclaw.web.GeneratedMp4Validator;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 处理静态文件访问 API（/api/files）。
 *
 * <p>用于访问上传目录（workspace/uploads）下的媒体文件。浏览器通过同源
 * HttpOnly 会话 Cookie 自动携带认证，保留 {@code <img src>} 的使用方式。</p>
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

    /**
     * 图片缓存控制：仅允许浏览器私有缓存 1 小时。
     *
     * <p>SEC-P2-02：uploads 下的文件属于用户上传内容，即使当前是公开读，
     * 也不能使用 {@code public}——那会让共享缓存/中间代理把一个用户的文件
     * 回给另一个用户。{@code private} 只允许最终用户的浏览器缓存。</p>
     */
    private static final String CACHE_CONTROL_IMAGE = "private, max-age=3600";

    /**
     * 文档缓存控制：一律不缓存。
     *
     * <p>文档类（PDF/Office 等）更可能含敏感内容，且已被强制
     * {@code Content-Disposition: attachment}，不缓存可避免其残留在
     * 浏览器磁盘缓存或共享缓存中。</p>
     */
    private static final String CACHE_CONTROL_DOCUMENT = "private, no-store";

    /** 上传目录名 */
    private static final String UPLOADS_DIR = "uploads";

    /** 允许内联展示的图片扩展名 */
    private static final Set<String> INLINE_IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp", "ico", "bmp");

    /** 单个文件最大读取字节数（防止超大文件内存耗尽） */
    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    private static final int FILE_REQUESTS_PER_MINUTE = 120;
    private static final long FILE_RATE_WINDOW_MS = 60_000L;
    private final ConcurrentMap<String, Window> fileRateWindows = new ConcurrentHashMap<>();

    private final Config config;
    private final SecurityMiddleware security;
    private final AttachmentOwnershipStore ownership;

    /**
     * 构造 FilesHandler，注入全局配置与安全中间件。
     */
    public FilesHandler(Config config, SecurityMiddleware security) {
        this(config, security, new AttachmentOwnershipStore(config.getWorkspacePath()));
    }

    /**
     * 完整构造：注入共享的附件归属登记（N-02）。生产路径由 WebConsoleServer
     * 注入与 UploadHandler/ChatHandler 共用的同一实例。
     */
    public FilesHandler(Config config, SecurityMiddleware security, AttachmentOwnershipStore ownership) {
        this.config = config;
        this.security = security;
        this.ownership = ownership;
    }

    /**
     * 入口路由：处理文件访问请求。
     *
     * {@code security.preCheck} 负责认证（浏览器 {@code <img src>} 请求经同源
     * HttpOnly Cookie 自动携带会话）；本接口在其上追加附件归属授权（N-02）。
     * 路径白名单（仅 uploads）、符号链接解析、扩展名白名单和安全响应头不变。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        if (!checkFileRateLimit(exchange)) return;

        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.HTTP_METHOD_GET.equals(method) || "HEAD".equals(method)) {
                handleGetFile(exchange);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            WebUtils.internalError(exchange, logger, e, corsOrigin);
        }
    }

    /** 文件资源使用独立窗口，避免大量媒体请求耗尽普通 API 的限额。 */
    private boolean checkFileRateLimit(HttpExchange exchange) throws IOException {
        String key = exchange.getRemoteAddress() == null
                ? "unknown" : String.valueOf(exchange.getRemoteAddress().getAddress());
        long now = System.currentTimeMillis();
        Window window = fileRateWindows.computeIfAbsent(key, ignored -> new Window());
        synchronized (window) {
            if (now - window.startedAt >= FILE_RATE_WINDOW_MS) {
                window.startedAt = now;
                window.count.set(0);
            }
            if (window.count.incrementAndGet() > FILE_REQUESTS_PER_MINUTE) {
                logger.warn("File resource rate limit exceeded", Map.of("client", key));
                WebUtils.sendJson(exchange, 429, WebUtils.errorJson("文件访问过于频繁，请稍后再试"),
                        config.getGateway().getCorsOrigin());
                return false;
            }
        }
        return true;
    }

    private static final class Window {
        private long startedAt = System.currentTimeMillis();
        private final AtomicLong count = new AtomicLong();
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

        // N-02：附件归属授权。先于存在性判断，越权者无法通过 403/404 差异探测文件是否存在。
        String username = security.currentUsername(exchange);
        if (!ownership.canRead(config, username, relativePath)) {
            logger.warn("Attachment access denied (owner check)",
                    Map.of("path", relativePath, "user", String.valueOf(username)));
            AuditLog.denied("files.read", username, relativePath, "ATTACHMENT_OWNER_REQUIRED");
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

        // A link inside uploads must not bypass the target file's ownership record.
        String realRelativePath = UPLOADS_DIR + "/" + realRoot.relativize(realPath).toString()
                .replace(java.io.File.separatorChar, '/');
        if (!realRelativePath.equals(relativePath) && !ownership.canRead(config, username, realRelativePath)) {
            AuditLog.denied("files.read", username, realRelativePath, "ATTACHMENT_OWNER_REQUIRED");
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
        boolean media = MediaFilePolicy.isMediaExtension(ext);
        if (!inlineImage && !downloadDoc && !media) {
            logger.warn("File type not allowed", Map.of("path", fileName));
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("File type not allowed"), corsOrigin);
            return;
        }

        // 大小上限
        try {
            if (Files.size(realPath) > (media ? GeneratedVideoStore.MAX_BYTES : MAX_FILE_BYTES)) {
                WebUtils.sendJson(exchange, 413, WebUtils.errorJson("File too large"), corsOrigin);
                return;
            }
        } catch (IOException e) {
            WebUtils.sendNotFound(exchange, corsOrigin);
            return;
        }

        if (media) {
            sendMedia(exchange, realPath, fileName, ext, corsOrigin);
        } else {
            sendFile(exchange, realPath, fileName, inlineImage, corsOrigin);
        }
    }

    /** Media is streamed with single-range support without buffering the complete file. */
    private void sendMedia(HttpExchange exchange, Path filePath, String fileName, String extension,
                           String corsOrigin) throws IOException {
        try (FileChannel file = FileChannel.open(filePath, StandardOpenOption.READ)) {
            long size = file.size();
            if (size > GeneratedVideoStore.MAX_BYTES) {
                WebUtils.sendJson(exchange, 413, WebUtils.errorJson("File too large"), corsOrigin);
                return;
            }
            ByteBuffer header = ByteBuffer.allocate((int) Math.min(size, 1024 * 1024));
            while (header.hasRemaining() && file.read(header) > 0) { }
            byte[] bytes = java.util.Arrays.copyOf(header.array(), header.position());
            MediaFilePolicy.Format format = MediaFilePolicy.detect(extension, bytes, size);
            boolean isoInline = "mp4".equals(extension) || "m4v".equals(extension) || "m4a".equals(extension);
            if (format == null || (isoInline && !GeneratedMp4Validator.isValid(file, !"m4a".equals(extension)))) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("Invalid media format"), corsOrigin);
                return;
            }
            boolean head = "HEAD".equals(exchange.getRequestMethod());
            String requestedRange = head ? null : exchange.getRequestHeaders().getFirst("Range");
            long[] range = requestedRange == null ? new long[]{0, size - 1} : parseRange(requestedRange, size);
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
            exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, CACHE_CONTROL_DOCUMENT);
            WebUtils.applySecurityHeaders(exchange);
            if (range == null) {
                exchange.getResponseHeaders().set("Content-Range", "bytes */" + size);
                exchange.sendResponseHeaders(416, -1);
                return;
            }
            long start = range[0], end = range[1];
            long length = end - start + 1;
            exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, format.mime());
            String safeName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
            exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION,
                    format.inline() ? "inline" : "attachment; filename=\"" + safeName + "\"");
            if (requestedRange != null) {
                exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
            }
            if (head) {
                exchange.getResponseHeaders().set("Content-Length", Long.toString(length));
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            file.position(start);
            exchange.sendResponseHeaders(requestedRange == null ? 200 : 206, length);
            try (OutputStream output = exchange.getResponseBody()) {
                ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
                long remaining = length;
                while (remaining > 0) {
                    buffer.clear();
                    buffer.limit((int) Math.min(buffer.capacity(), remaining));
                    int read = file.read(buffer);
                    if (read < 0) throw new IOException("Video file changed during transfer");
                    if (read == 0) continue;
                    output.write(buffer.array(), 0, read);
                    remaining -= read;
                }
            }
        }
    }

    /** Only a single byte range is supported; invalid or unsatisfiable ranges return 416. */
    private static long[] parseRange(String value, long size) {
        if (!value.matches("bytes=(?:[0-9]+-[0-9]*|-[0-9]+)")) return null;
        String[] parts = value.substring(6).split("-", -1);
        try {
            if (parts[0].isEmpty()) {
                long suffix = Long.parseLong(parts[1]);
                if (suffix == 0) return null;
                return new long[]{Math.max(0, size - suffix), size - 1};
            }
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? size - 1 : Long.parseLong(parts[1]);
            if (start >= size || end < start) return null;
            return new long[]{start, Math.min(end, size - 1)};
        } catch (NumberFormatException invalid) {
            return null;
        }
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
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, getContentType(fileName));
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
            exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL,
                    inlineImage ? CACHE_CONTROL_IMAGE : CACHE_CONTROL_DOCUMENT);
            String safeName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
            exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION,
                    inlineImage ? "inline" : "attachment; filename=\"" + safeName + "\"");
            exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(filePath)));
            WebUtils.applySecurityHeaders(exchange);
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        byte[] fileBytes = Files.readAllBytes(filePath);
        String contentType = getContentType(fileName);

        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, contentType);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL,
                inlineImage ? CACHE_CONTROL_IMAGE : CACHE_CONTROL_DOCUMENT);
        // 图片内联展示；文档强制下载，避免浏览器内联渲染可执行内容
        String safeName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safeName.isBlank()) safeName = "download";
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION,
                inlineImage ? "inline" : "attachment; filename=\"" + safeName + "\"");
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
