package com.zl.ai.gladosclaw.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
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

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule());

    // ==================== Content-Type ====================
    public static final String CONTENT_TYPE_JSON  = "application/json; charset=utf-8";
    public static final String CONTENT_TYPE_HTML  = "text/html; charset=utf-8";
    public static final String CONTENT_TYPE_CSS   = "text/css; charset=utf-8";
    public static final String CONTENT_TYPE_JS    = "application/javascript; charset=utf-8";
    public static final String CONTENT_TYPE_PNG   = "image/png";
    public static final String CONTENT_TYPE_SVG   = "image/svg+xml";
    public static final String CONTENT_TYPE_ICO   = "image/x-icon";
    public static final String CONTENT_TYPE_PDF   = "application/pdf";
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
     * 全站 CSP：脚本只允许同源资源；动态 HTML 的交互统一由外部脚本事件委派处理。
     * 样式允许内联（Mermaid/动态样式需要）；图片允许 data:/blob:（前端 base64 粘贴）。
     */
    public static final String CSP_VALUE =
            "default-src 'self'; " +
            "script-src 'self'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: blob:; " +
            "font-src 'self' data:; " +
            "connect-src 'self'; " +
            "frame-ancestors 'self'";

    /**
     * 独立离线解密器（{@code /share-decrypt.html}）的 CSP（设计 §8.2）。
     *
     * <p>全站 CSP 是 {@code script-src 'self'}，会连页面自身的内联脚本一起挡掉；
     * 该文件必须保持完全自包含，因此单独放行内联脚本与样式，并且不允许任何外连
     * （{@code default-src 'none'}），从浏览器层面保证"解密过程不发网络请求"。
     * 使用 {@code file://} 直接打开时这条响应头不存在，由文件内的 meta CSP 兜底。
     */
    public static final String SHARE_DECRYPT_CSP_VALUE =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'";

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

    /** 生图/视频任务接口请求体上限（50MB，含 Base64 参考图片或视频素材）。 */
    public static final long MAX_MEDIA_TASK_BODY_SIZE = 50L * 1024 * 1024;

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
    /** 流式中断后的"继续生成"入口（需求 §7.5）。 */
    public static final String API_CHAT_CONTINUE   = "/api/chat/continue";
    /** 会话当前执行轮次（turnId / rootExecutionId）查询入口，供状态栏归属使用。 */
    public static final String API_TURNS           = "/api/turns";
    /** Agent 问询（ask_user）：GET 列出待作答，POST 提交作答。 */
    public static final String API_AGENT_QUESTIONS = "/api/agent/questions";
    public static final String API_CHANNELS        = "/api/channels";
    public static final String API_SESSIONS        = "/api/sessions";
    public static final String API_MEMORY           = "/api/memory";
    public static final String API_CRON            = "/api/cron";
    public static final String API_WORKSPACE       = "/api/workspace";
    public static final String API_WORKSPACE_FILES = "/api/workspace/files";
    public static final String API_WORKSPACE_SUMMARY = "/api/workspace/summary";
    public static final String API_WORKSPACE_CONTENT = "/api/workspace/content";
    /** 只读预览：仅图片与 PDF，原样回字节。见 WorkspaceHandler#handleReadRaw。 */
    public static final String API_WORKSPACE_RAW     = "/api/workspace/raw";
    public static final String API_WORKSPACE_MKDIR   = "/api/workspace/mkdir";
    public static final String API_WORKSPACE_DELETE  = "/api/workspace/delete";
    public static final String API_WORKSPACE_RENAME  = "/api/workspace/rename";
    /**
     * 受控本地图片读取：供 Markdown 中 {@code file:///} 图片引用使用。
     *
     * <p>与 {@link #API_WORKSPACE_RAW} 的区别是它不限于工作空间，而是按
     * {@code LocalFileAccessPolicy} 的允许根（默认工作空间 / 会话工作空间 / 下载目录）判定。
     * 仅回图片字节，且对 SVG 强制 CSP 禁止脚本执行。</p>
     */
    public static final String API_LOCAL_FILE       = "/api/local-file";
    /** 应用内目录选择器：只列一层、限定可浏览范围（需求 §4.2.1）。 */
    public static final String API_FS               = "/api/fs";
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
    /** 生图直接 API（POST /api/image/generate）：不走对话，直接调用 ImageGenerationService。 */
    public static final String API_IMAGE_GENERATE  = "/api/image/generate";
    /** 统一生图任务 API（需求 §8.2）：创建/查询/取消/事件流。 */
    public static final String API_IMAGE_TASKS     = "/api/image/tasks";
    /** 统一视频任务 API（需求 VGI-06）：创建/查询/取消/事件流。 */
    public static final String API_VIDEO_TASKS     = "/api/video/tasks";
    /** 用户 Prompt 优化 API（PPO-*）：POST 优化 / GET status 探测能力。 */
    public static final String API_PROMPT_OPTIMIZE        = "/api/prompt/optimize";
    public static final String API_PROMPT_OPTIMIZE_STATUS = "/api/prompt/optimize/status";
    public static final String API_TOKEN_STATS     = "/api/token-stats";
    public static final String API_REFLECTION      = "/api/reflection";
    public static final String API_COLLABORATION   = "/api/collaboration";
    public static final String API_AGENTS          = "/api/agents";
    public static final String API_TEAMS           = "/api/teams";
    public static final String API_SUBAGENTS       = "/api/subagents";
    /** 本地知识库与向量库对接（2.6.x）：向量库/Embedding 配置 + 知识库管理 CRUD。 */
    public static final String API_KNOWLEDGE_BASE                 = "/api/knowledge-base";
    public static final String API_KNOWLEDGE_BASE_STORE            = "/api/knowledge-base/store";
    public static final String API_KNOWLEDGE_BASE_STORE_TEST       = "/api/knowledge-base/store/test";
    public static final String API_KNOWLEDGE_BASE_EMBEDDING        = "/api/knowledge-base/embedding";
    public static final String API_KNOWLEDGE_BASE_EMBEDDING_TEST   = "/api/knowledge-base/embedding/test";
    public static final String API_KNOWLEDGE_BASE_BASES            = "/api/knowledge-base/bases";
    public static final String API_KNOWLEDGE_BASE_BASES_ADOPT      = "/api/knowledge-base/bases/adopt";
    /**
     * 物理集合名预览（FR-N01）：只读，不建集合、不写 Catalog。必须注册在
     * {@code /bases/{kbId}/...} 泛匹配之前，否则会被当成名为 {@code name-preview} 的知识库。
     */
    public static final String API_KNOWLEDGE_BASE_BASES_NAME_PREVIEW = "/api/knowledge-base/bases/name-preview";
    public static final String API_KNOWLEDGE_BASE_STATUS           = "/api/knowledge-base/status";
    public static final String API_KNOWLEDGE_BASE_SYNC_CHECK       = "/api/knowledge-base/sync-check";
    public static final String API_KNOWLEDGE_BASE_SYNC_CHECK_RUN   = "/api/knowledge-base/sync-check/run";
    /** 向量库通用接入抽象（§4.11）：可选类型列表 + 未登记集合发现，均为只读探测端点。 */
    public static final String API_KNOWLEDGE_BASE_STORE_TYPES      = "/api/knowledge-base/store/types";
    public static final String API_KNOWLEDGE_BASE_STORE_DISCOVER   = "/api/knowledge-base/store/discover";
    /** 网络工具外部 API 接入（2.6.x）：搜索/抓取配置、集成描述符、干跑与 AI 分析。 */
    public static final String API_WEB_TOOLS                       = "/api/web-tools";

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
    /**
     * 工作空间「核心文件」列表（需求 §10.1）。
     *
     * <p>{@code DREAMS.md} 与人格/身份文件并列展示：它由梦境引擎维护，用户可以在
     * 工作空间编辑器里查看和编辑，保存走同一套版本冲突检测。列表只声明候选，
     * 实际展示以文件是否存在为准，不存在的文件不会被强行创建。</p>
     */
    public static final String[] WORKSPACE_FILES  = {
        "AGENTS.md", "SOUL.md", "USER.md", "IDENTITY.md", "PROFILE.md", "DREAMS.md", "HEARTBEAT.md"
    };

    // ==================== Channel Names ====================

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
     * 读取 URL 查询参数（已做百分号解码）。
     *
     * <p>与 {@code WorkspaceHandler} 里的私有实现同一语义：取第一个同名参数，
     * 找不到时返回 {@code null}，调用方自行区分"未提供"与"空值"。</p>
     */
    public static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx <= 0) continue;
            String key = java.net.URLDecoder.decode(pair.substring(0, idx),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return java.net.URLDecoder.decode(pair.substring(idx + 1),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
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

    // ==================== Identity Fingerprint ====================

    /** 进程级随机盐：同一进程内可关联，跨进程无法反推。 */
    private static final byte[] FINGERPRINT_KEY = new byte[32];

    static {
        new java.security.SecureRandom().nextBytes(FINGERPRINT_KEY);
    }

    /**
     * 生成用于日志关联的身份指纹（SEC-P3-01）。
     *
     * <p>登录失败等安全事件需要在日志中区分"同一账号被反复尝试"，但直接记录
     * 用户名会把可关联身份信息写进日志，在暴力破解场景放大泄露面。因此这里用
     * 进程级随机密钥的 HMAC-SHA256 短指纹代替明文：</p>
     *
     * <ul>
     *   <li>同一次运行内，相同用户名得到相同指纹，保留关联分析能力；</li>
     *   <li>密钥随机且不落盘，日志被读取后无法逆推出用户名；</li>
     *   <li>不同用户名指纹不同，可区分撞库与单账号爆破。</li>
     * </ul>
     *
     * @param value 原始身份标识（用户名等）
     * @return 形如 {@code u-3f9a1c2b4d5e} 的指纹；空值返回 {@code u-anonymous}
     */
    public static String identityFingerprint(String value) {
        if (value == null || value.isEmpty()) {
            return "u-anonymous";
        }
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(FINGERPRINT_KEY, "HmacSHA256"));
            byte[] digest = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("u-");
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            // 指纹仅用于日志，失败时退化为不可关联的常量，但绝不回退到明文
            return "u-unknown";
        }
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

    /**
     * 将配置保存到文件，失败时抛出 {@link IOException}（而非吞掉）。
     *
     * <p>用于需要在磁盘写失败时回滚内存状态并返回 500 的调用方（如
     * {@code MemoryHandler} 的整理开关/自动化档位/整理计划保存分支）。这些分支依赖
     * {@code catch (Exception)} 触达回滚逻辑；若使用 {@link #saveConfig}，异常会被吞掉，
     * 磁盘写失败仍返回 200，造成内存与磁盘状态不一致（MX-10）。</p>
     */
    public static void saveConfigStrict(Config config, GladosClawLogger logger) throws IOException {
        try {
            ConfigLoader.save(ConfigLoader.getConfigPath(), config);
        } catch (IOException e) {
            logger.error("Failed to save config", Map.of("error", e.getMessage()));
            throw e;
        }
    }
}
