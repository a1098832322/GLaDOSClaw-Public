package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 处理前端静态资源（从 classpath web/ 目录加载）。
 * 包含路径遍历攻击防护与缓存策略（FR-UI-R04）：
 * <ul>
 *   <li>HTML 入口（index.html 等）：no-cache，保证发布新版本后入口能立即拉到新引用；</li>
 *   <li>非 hash 静态资源（css/js/img 等）：短缓存（300 秒）+ 内容 ETag，
 *       二次访问通过 If-None-Match 返回 304。</li>
 * </ul>
 */
public class StaticHandler {

    /** 非 hash 静态资源的短缓存时长（秒）。 */
    static final int SHORT_CACHE_SECONDS = 300;
    private static final String HEADER_CACHE_CONTROL = "Cache-Control";
    private static final String HEADER_ETAG = "ETag";
    private static final String HEADER_IF_NONE_MATCH = "If-None-Match";

    /** 独立离线解密器（设计 §8.1）：自包含、内联脚本，需要单独的 CSP。 */
    static final String SHARE_DECRYPT_PATH = "/share-decrypt.html";

    /**
     * 入口路由：对请求路径正规化并进行路径穿越防护处理，然后从 classpath 提供静态资源。
     */
    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            path = URLDecoder.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            WebUtils.sendError(exchange, 400, "Bad Request");
            return;
        }
        path = normalizeStaticPath(path);

        if (isPathTraversalAttempt(path)) {
            WebUtils.sendError(exchange, 403, "Forbidden");
            return;
        }

        serveStaticResource(exchange, path);
    }

    /**
     * 将根路径 "/" 或空路径转换为 "index.html"，其他路径就射1不变。
     */
    private String normalizeStaticPath(String path) {
        if (WebUtils.PATH_ROOT.equals(path) || path.isEmpty()) {
            return WebUtils.PATH_INDEX;
        }
        return path;
    }

    /**
     * 检测路径是否包含 ".." 等路径穿越尝试。
     */
    private boolean isPathTraversalAttempt(String path) {
        if (path.indexOf('\0') >= 0 || path.contains("\\")) return true;
        try {
            Path root = Paths.get(WebUtils.RESOURCE_PREFIX).toAbsolutePath().normalize();
            Path candidate = root.resolve(path.startsWith("/") ? path.substring(1) : path).normalize();
            return !candidate.startsWith(root);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * 从 classpath 的 web/ 目录加载对应资源，资源不存在时返回 404。
     */
    private void serveStaticResource(HttpExchange exchange, String path) throws IOException {
        String resourcePath = WebUtils.RESOURCE_PREFIX + path;
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                WebUtils.sendError(exchange, 404, "Not Found");
                return;
            }
            sendStaticFile(exchange, is, path);
        }
    }

    /**
     * 读取资源内容，依据文件后缀设置 Content-Type 与缓存策略并写入响应。
     * 资源未变化（ETag 匹配）时返回 304，不重发响应体。
     */
    private void sendStaticFile(HttpExchange exchange, InputStream is, String path) throws IOException {
        byte[] content = is.readAllBytes();
        String contentType = WebUtils.getContentType(path);
        String etag = contentEtag(content);

        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, contentType);
        exchange.getResponseHeaders().set(HEADER_CACHE_CONTROL, cacheControlFor(path));
        exchange.getResponseHeaders().set(HEADER_ETAG, "\"" + etag + "\"");
        // 统一安全响应头（nosniff / CSP / X-Frame-Options / Referrer-Policy）
        WebUtils.applySecurityHeaders(exchange);
        // 离线解密器是自包含单文件（内联脚本），全站 script-src 'self' 会把它自己的脚本挡掉
        if (SHARE_DECRYPT_PATH.equals(path)) {
            exchange.getResponseHeaders().set(WebUtils.HEADER_CSP, WebUtils.SHARE_DECRYPT_CSP_VALUE);
        }

        String ifNoneMatch = exchange.getRequestHeaders().getFirst(HEADER_IF_NONE_MATCH);
        if (ifNoneMatch != null && ifNoneMatch.contains(etag)) {
            exchange.sendResponseHeaders(304, -1);
            exchange.close();
            return;
        }

        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
    }

    /**
     * 缓存策略（FR-UI-R04 / FR-UI-R02）：
     * <ul>
     *   <li>HTML 入口：no-cache（可重新验证），保证发布新版本后入口能拉到新引用；</li>
     *   <li>内容 hash 文件名（{@code *.min.<hash>.js|css}，生产构建产物）：
     *       {@code immutable} 长缓存；</li>
     *   <li>其余非 hash 静态资源：短缓存。</li>
     * </ul>
     */
    private String cacheControlFor(String path) {
        if (path.endsWith(".html") || path.endsWith("/")) {
            return "no-cache";
        }
        if (path.matches(".*\\.min\\.[0-9a-f]{8}\\.(js|css)$")) {
            return "public, max-age=31536000, immutable";
        }
        return "public, max-age=" + SHORT_CACHE_SECONDS;
    }

    /** 计算 SHA-256 内容 ETag（不含引号）。 */
    private String contentEtag(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (Exception e) {
            // SHA-256 在标准 JDK 必然可用；不可用时退化为长度指纹
            return "len-" + content.length;
        }
    }
}
