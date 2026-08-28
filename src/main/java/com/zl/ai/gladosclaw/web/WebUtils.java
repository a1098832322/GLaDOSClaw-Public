package com.zl.ai.gladosclaw.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Web 层共享工具类，提供 HTTP 响应、JSON 构建、密钥掩码等通用能力。
 */
public class WebUtils {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    // ==================== Content-Type ====================
    public static final String CONTENT_TYPE_JSON  = "application/json; charset=utf-8";
    public static final String CONTENT_TYPE_HTML  = "text/html; charset=utf-8";
    public static final String CONTENT_TYPE_CSS   = "text/css; charset=utf-8";
    public static final String CONTENT_TYPE_JS    = "application/javascript; charset=utf-8";
    public static final String CONTENT_TYPE_PNG   = "image/png";
    public static final String CONTENT_TYPE_SVG   = "image/svg+xml";
    public static final String CONTENT_TYPE_ICO   = "image/x-icon";
    public static final String CONTENT_TYPE_OCTET = "application/octet-stream";
    public static final String CONTENT_TYPE_PLAIN = "text/plain; charset=utf-8";
    public static final String CONTENT_TYPE_SSE   = "text/event-stream; charset=utf-8";

    // ==================== HTTP Headers ====================
    public static final String HEADER_CONTENT_TYPE    = "Content-Type";
    public static final String HEADER_CACHE_CONTROL   = "Cache-Control";
    public static final String HEADER_CONNECTION      = "Connection";
    public static final String HEADER_CORS            = "Access-Control-Allow-Origin";
    public static final String HEADER_CORS_HEADERS    = "Access-Control-Allow-Headers";
    public static final String HEADER_CORS_METHODS    = "Access-Control-Allow-Methods";
    public static final String HEADER_CORS_HEADERS_VALUE = "Content-Type, Authorization, X-CSRF-Token, X-Auth-Mode";
    public static final String HEADER_CORS_METHODS_VALUE = "GET, POST, PUT, DELETE, OPTIONS";
    public static final String HEADER_AUTHORIZATION   = "Authorization";
    public static final String HEADER_COOKIE          = "Cookie";
    public static final String HEADER_SET_COOKIE      = "Set-Cookie";
    public static final String HEADER_CSRF_TOKEN      = "X-CSRF-Token";
    public static final String HEADER_AUTH_MODE       = "X-Auth-Mode";
    public static final String HEADER_NO_CACHE        = "no-cache";
    public static final String HEADER_KEEP_ALIVE      = "keep-alive";

    public static final String COOKIE_SESSION         = "glados_session";
    public static final String COOKIE_CSRF            = "glados_csrf";

    // ==================== SSE ====================
    public static final String SSE_PREFIX             = "data: ";
    public static final String SSE_SUFFIX             = "\n\n";
    public static final String SSE_DONE               = "data: [DONE]\n\n";
    public static final String SSE_ERROR_PREFIX       = "data: [ERROR] ";
    public static final String SSE_NEWLINE_REPLACEMENT = "\ndata: ";

    // ==================== Secret Mask ====================
    public static final int    MASK_PREFIX_LENGTH     = 4;
    public static final int    MASK_SUFFIX_LENGTH     = 4;
    public static final int    MASK_MIN_LENGTH        = 8;
    public static final String MASK_PLACEHOLDER       = "****";
    public static final String SECRET_MASK_INDICATOR  = "*";

    // ==================== Static Files ====================
    public static final String PATH_ROOT              = "/";
    public static final String PATH_SEPARATOR         = "/";
    public static final String PATH_PARENT            = "..";
    public static final String PATH_INDEX             = "/index.html";
    public static final String RESOURCE_PREFIX        = "web";

    // ==================== File Extensions ====================
    public static final String FILE_EXT_HTML = ".html";
    public static final String FILE_EXT_CSS  = ".css";
    public static final String FILE_EXT_JS   = ".js";
    public static final String FILE_EXT_JSON = ".json";
    public static final String FILE_EXT_MD   = ".md";
    public static final String FILE_EXT_PNG  = ".png";
    public static final String FILE_EXT_SVG  = ".svg";
    public static final String FILE_EXT_ICO  = ".ico";

    // ==================== Security Headers ====================
    public static final String HEADER_NOSNIFF         = "X-Content-Type-Options";
    public static final String HEADER_FRAME_OPTIONS   = "X-Frame-Options";
    public static final String HEADER_REFERRER_POLICY = "Referrer-Policy";
    public static final String HEADER_CSP             = "Content-Security-Policy";
    public static final String HEADER_CONTENT_DISPOSITION = "Content-Disposition";
    public static final String HEADER_XSS_PROTECTION  = "X-XSS-Protection";

    /**
     * 全站 CSP：脚本仅允许同源与内联（index.html 第 226 行有内联初始化脚本，
     * 前端动态生成 onclick 处理器，故保留 'unsafe-inline'）；
     * 样式允许同源与内联（Mermaid/动态样式需要）；图片允许 data:/blob:（前端 base64 粘贴）。
     */
    public static final String CSP_VALUE =
            "default-src 'self'; " +
            "script-src 'self' 'unsafe-inline'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: blob:; " +
            "font-src 'self' data:; " +
            "connect-src 'self'; " +
            "frame-ancestors 'self'";

    /**
     * 为响应附加统一安全响应头（nosniff / CSP / X-Frame-Options / Referrer-Policy）。
     * 所有 HTTP 响应（静态、文件、API）都应调用。
     */
    public static void applySecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set(HEADER_NOSNIFF, "nosniff");
        exchange.getResponseHeaders().set(HEADER_CSP, CSP_VALUE);
        exchange.getResponseHeaders().set(HEADER_FRAME_OPTIONS, "SAMEORIGIN");
        exchange.getResponseHeaders().set(HEADER_REFERRER_POLICY, "no-referrer");
        exchange.getResponseHeaders().set(HEADER_XSS_PROTECTION, "1; mode=block");
    }

    /** Returns a cookie value without decoding; issued session values are Base64URL-safe. */
    public static String cookieValue(HttpExchange exchange, String name) {
        String cookieHeader = exchange.getRequestHeaders().getFirst(HEADER_COOKIE);
        if (cookieHeader == null || cookieHeader.isBlank()) {
            return null;
        }
        for (String part : cookieHeader.split(";")) {
            int separator = part.indexOf('=');
            if (separator <= 0) {
                continue;
            }
            if (name.equals(part.substring(0, separator).trim())) {
                String value = part.substring(separator + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    // ==================== Identifier / Path Safety ====================

    /**
     * 可用于文件路径拼接的标识符安全字符集。
     *
     * 与 {@code AgentHandler} / {@code TeamHandler} 的创建逻辑一致：
     * 前缀（agent-/team-）+ 小写化名称清洗为 {@code [a-z0-9一-鿿-]}，必要时追加 {@code -<uuid6>}。
     * 因此合法 ID 只可能包含：ASCII 字母数字、下划线、连字符与中文。
     *
     * 拒绝一切路径分隔符（{@code / \}）、点（含 {@code ..}）、冒号（盘符/UNC）、空白、空字节等，
     * 用于阻断经 URL 传入的 ID 污染文件路径（路径遍历）。
     */
    private static final java.util.regex.Pattern SAFE_ID_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_\\-\\u4e00-\\u9fff]{1,128}$");

    /**
     * 校验标识符是否可安全用于文件路径拼接（防路径遍历）。
     *
     * @param id 待校验的团队/Agent 标识符（可含 URL 解码后的原始内容）
     * @return true 表示合法；null、空串、含路径分隔符/点/冒号等一律返回 false
     */
    public static boolean isValidIdentifier(String id) {
        return id != null && SAFE_ID_PATTERN.matcher(id).matches();
    }

    // ==================== Request Limits ====================
    public static final int MAX_REQUEST_BODY_SIZE = 1024 * 1024;
    /** 工作区文件单次读取上限（字节），防止一次性读入超大文件造成内存放大 */
    public static final long MAX_WORKSPACE_FILE_READ_SIZE = 20L * 1024 * 1024;

    /** 上传接口请求体上限（100MB，JSON Base64 包装后） */
    public static final long MAX_UPLOAD_BODY_SIZE = 100L * 1024 * 1024;

    /** 聊天/流式接口请求体上限（50MB，含内联图片） */
    public static final long MAX_CHAT_BODY_SIZE = 50L * 1024 * 1024;

    /** 单次上传文件数量上限 */
    public static final int MAX_UPLOAD_FILES = 20;

    /**
     * 请求体超限异常（对应 HTTP 413）。
     */
    public static class RequestBodyTooLargeException extends IOException {
        public RequestBodyTooLargeException(long maxBytes) {
            super("Request body too large (max " + maxBytes + " bytes)");
        }
    }

    // ==================== API Paths ====================
    public static final String API_CHAT            = "/api/chat";
    public static final String API_CHAT_STREAM     = "/api/chat/stream";
    public static final String API_CHAT_ABORT      = "/api/chat/abort";
    public static final String API_CHAT_STATUS     = "/api/chat/status";
    public static final String API_CHANNELS        = "/api/channels";
    public static final String API_SESSIONS        = "/api/sessions";
    public static final String API_CRON            = "/api/cron";
    public static final String API_WORKSPACE       = "/api/workspace";
    public static final String API_WORKSPACE_FILES = "/api/workspace/files";
    public static final String API_WORKSPACE_CONTENT = "/api/workspace/content";
    public static final String API_WORKSPACE_MKDIR   = "/api/workspace/mkdir";
    public static final String API_WORKSPACE_DELETE  = "/api/workspace/delete";
    public static final String API_WORKSPACE_RENAME  = "/api/workspace/rename";
    public static final String API_HARNESS          = "/api/harness";
    public static final String API_SKILLS          = "/api/skills";
    public static final String API_PROVIDERS       = "/api/providers";
    public static final String API_MODELS          = "/api/models";
    public static final String API_CONFIG          = "/api/config";
    public static final String API_CONFIG_MODEL    = "/api/config/model";
    public static final String API_CONFIG_AGENT    = "/api/config/agent";
    public static final String API_FEEDBACK        = "/api/feedback";
    public static final String API_MCP             = "/api/mcp";
    public static final String API_UPLOAD          = "/api/upload";
    public static final String API_FILES           = "/api/files";
    public static final String API_TOKEN_STATS     = "/api/token-stats";
    public static final String API_REFLECTION      = "/api/reflection";
    public static final String API_COLLABORATION   = "/api/collaboration";
    public static final String API_AGENTS          = "/api/agents";
    public static final String API_TEAMS           = "/api/teams";

    // ==================== HTTP Methods ====================
    public static final String HTTP_METHOD_GET     = "GET";
    public static final String HTTP_METHOD_POST    = "POST";
    public static final String HTTP_METHOD_PUT     = "PUT";
    public static final String HTTP_METHOD_DELETE  = "DELETE";
    public static final String HTTP_METHOD_OPTIONS = "OPTIONS";

    // ==================== Session ====================
    public static final String DEFAULT_SESSION_ID  = "web:default";

    // ==================== Workspace ====================
    public static final String   MEMORY_SUBDIR    = "memory";
    public static final String   MEMORY_FILE      = "MEMORY.md";
    public static final String[] WORKSPACE_FILES  = {
        "AGENTS.md", "SOUL.md", "USER.md", "IDENTITY.md", "PROFILE.md", "HEARTBEAT.md"
    };

    // ==================== Channel Names ====================

    // ==================== Provider Names ====================
    public static final String PROVIDER_DASHSCOPE  = "dashscope";

    private WebUtils() {}

    // ==================== HTTP Response Helpers ====================

    /**
     * 发送 JSON 响应，并附带 CORS 头。
     */
    public static void sendJson(HttpExchange exchange, int statusCode, Object data, String corsOrigin) throws IOException {
        String json = MAPPER.writeValueAsString(data);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON);
        exchange.getResponseHeaders().set(HEADER_CORS, corsOrigin);
        applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 发送纯文本错误响应。
     */
    public static void sendError(HttpExchange exchange, int statusCode, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(HEADER_CONTENT_TYPE, CONTENT_TYPE_PLAIN);
        applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 发送 404 JSON 响应。
     */
    public static void sendNotFound(HttpExchange exchange, String corsOrigin) throws IOException {
        sendJson(exchange, 404, errorJson("Not found"), corsOrigin);
    }

    // ==================== JSON Builders ====================

    public static ObjectNode errorJson(String message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("error", message);
        return node;
    }

    /** Returns the safe public message for unexpected server failures. */
    public static ObjectNode internalErrorJson() {
        return errorJson("服务器内部错误");
    }

    public static ObjectNode successJson(String message) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("success", true);
        node.put("message", message);
        return node;
    }

    // ==================== Request Body ====================

    /**
     * 读取请求体（无大小限制）。
     */
    public static String readRequestBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 读取请求体（最大 1MB）。
     */
    public static String readRequestBodyLimited(HttpExchange exchange) throws IOException {
        return readRequestBody(exchange, MAX_REQUEST_BODY_SIZE);
    }

    /**
     * 读取请求体并限制总字节数（P1-WEB-02）。
     *
     * <p>先校验 Content-Length 头，超限立即抛 {@link RequestBodyTooLargeException}；
     * 读取过程中累计字节数超限同样中止（覆盖 Content-Length 缺失或谎报、chunked 传输）。</p>
     *
     * @param exchange HTTP 交换对象
     * @param maxBytes 允许的最大字节数
     * @return 请求体字符串
     * @throws IOException 读取失败或超限时抛出
     */
    public static String readRequestBody(HttpExchange exchange, long maxBytes) throws IOException {
        // 先校验 Content-Length
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null && !contentLengthHeader.isBlank()) {
            try {
                long declared = Long.parseLong(contentLengthHeader.trim());
                if (declared > maxBytes) {
                    throw new RequestBodyTooLargeException(maxBytes);
                }
            } catch (NumberFormatException ignored) {
                // 非法 Content-Length，交给读取过程判断
            }
        }

        try (InputStream is = exchange.getRequestBody()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            long totalRead = 0;
            int bytesRead;
            while ((bytesRead = is.read(chunk)) != -1) {
                totalRead += bytesRead;
                if (totalRead > maxBytes) {
                    throw new RequestBodyTooLargeException(maxBytes);
                }
                buffer.write(chunk, 0, bytesRead);
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    /**
     * 发送 HTTP 413 Payload Too Large 响应。
     */
    public static void sendPayloadTooLarge(HttpExchange exchange, String corsOrigin) throws IOException {
        sendJson(exchange, 413, errorJson("请求体过大，已超过大小限制"), corsOrigin);
    }

    private static final java.util.concurrent.atomic.AtomicLong REQUEST_ID_SEQ =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * 统一内部错误响应（P2-WEB-01）。
     *
     * <p>向客户端返回稳定错误码与不透明 requestId，不泄露异常堆栈、文件路径、
     * 命令参数等内部实现细节；详细异常信息仅写入服务端日志。</p>
     *
     * @param exchange HTTP 交换
     * @param logger   日志器（写入完整异常）
     * @param e        异常
     * @param corsOrigin CORS 源
     */
    public static void internalError(HttpExchange exchange, GladosClawLogger logger,
                                     Exception e, String corsOrigin) throws IOException {
        String requestId = Long.toHexString(System.currentTimeMillis()) + "-"
                + Long.toHexString(REQUEST_ID_SEQ.incrementAndGet());
        logger.error("Internal error", Map.of(
                "requestId", requestId,
                "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        ObjectNode body = MAPPER.createObjectNode();
        body.put("error", "internal_error");
        body.put("requestId", requestId);
        sendJson(exchange, 500, body, corsOrigin);
    }

    // ==================== Secret Mask ====================

    /**
     * 掩码显示敏感信息（API Key、Token 等）。
     */
    public static String maskSecret(String secret) {
        if (secret == null || secret.isEmpty()) {
            return "";
        }
        if (secret.length() <= MASK_MIN_LENGTH) {
            return MASK_PLACEHOLDER;
        }
        return secret.substring(0, MASK_PREFIX_LENGTH)
               + MASK_PLACEHOLDER
               + secret.substring(secret.length() - MASK_SUFFIX_LENGTH);
    }

    /**
     * 判断密钥是否已被掩码。
     */
    public static boolean isSecretMasked(String secret) {
        return secret.contains(SECRET_MASK_INDICATOR);
    }

    // ==================== Content Type ====================

    /**
     * 根据文件扩展名返回 Content-Type。
     */
    public static String getContentType(String path) {
        if (path.endsWith(FILE_EXT_HTML)) return CONTENT_TYPE_HTML;
        if (path.endsWith(FILE_EXT_CSS))  return CONTENT_TYPE_CSS;
        if (path.endsWith(FILE_EXT_JS))   return CONTENT_TYPE_JS;
        if (path.endsWith(FILE_EXT_JSON)) return CONTENT_TYPE_JSON;
        if (path.endsWith(FILE_EXT_MD))   return CONTENT_TYPE_PLAIN;
        if (path.endsWith(FILE_EXT_PNG))  return CONTENT_TYPE_PNG;
        if (path.endsWith(FILE_EXT_SVG))  return CONTENT_TYPE_SVG;
        if (path.endsWith(FILE_EXT_ICO))  return CONTENT_TYPE_ICO;
        return CONTENT_TYPE_OCTET;
    }

    // ==================== Config Persistence ====================

    /**
     * 将配置保存到文件。
     */
    public static void saveConfig(Config config, GladosClawLogger logger) {
        try {
            ConfigLoader.save(ConfigLoader.getConfigPath(), config);
        } catch (IOException e) {
            logger.error("Failed to save config", Map.of("error", e.getMessage()));
        }
    }
}
