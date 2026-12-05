package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 统一的安全 HTTP 抓取器（SEC-P0-03 / SEC-P0-04）。
 *
 * <p>用于所有由配置驱动的服务端出站请求（反馈代理转发、技能市场注册表同步等）。
 * 与直接使用 {@code HttpURLConnection} 相比，本类保证：</p>
 *
 * <ul>
 *   <li><strong>禁止自动重定向</strong>（{@code followRedirects(false)}）：JDK 的
 *       {@code HttpURLConnection} 默认静默跟随 3xx，攻击者只要控制远端响应即可把
 *       请求诱导到任意地址；</li>
 *   <li><strong>逐跳校验</strong>：每一跳都重新检查 scheme/host/port 与配置基址同源，
 *       并重新解析地址，避免"首跳合法、重定向到内网"；</li>
 *   <li><strong>连接地址钉扎</strong>：每跳把已校验的解析结果钉进 DNS，连接只会落到
 *       校验过的 IP，缓解 DNS Rebinding；</li>
 *   <li><strong>响应体上限</strong>：流式读取并在超限时立即中止，避免超大响应打爆内存。</li>
 * </ul>
 *
 * <p><strong>信任模型</strong>：目标是否允许指向内网，取决于管理员显式配置的基址。
 * 若基址本身解析为公网地址，则每一跳都必须解析为公网地址（{@link SsrfGuard} 校验）；
 * 若基址被显式配置为内网/回环地址（如企业内网反馈服务器），则退化为"仅同源 + 地址钉扎"，
 * 以保留合法的内网部署能力，同时仍阻断跨源重定向。</p>
 */
public final class SafeHttpFetcher {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** 最大重定向跳数 */
    public static final int MAX_REDIRECTS = 3;

    /** 响应体最大字节数 */
    public static final long MAX_RESPONSE_BYTES = 2L * 1024 * 1024;

    /** 请求体最大字节数 */
    public static final long MAX_REQUEST_BYTES = 512L * 1024;

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final String USER_AGENT = "GLaDOSClaw-SafeHttpFetcher/1.0";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /** 仅允许这些方法被转发，避免 TRACE/OPTIONS 等被用于探测。 */
    public static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD");

    private static final OkHttpClient SHARED = ProxySupport.apply(new OkHttpClient.Builder())
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            // 显式不使用系统/环境 HTTP 代理：连接必须落到本类校验并钉扎过的 IP 上，
            // 否则代理会绕过地址校验与钉扎，使 SSRF 防护形同虚设。
            .proxy(Proxy.NO_PROXY)
            .build();

    private SafeHttpFetcher() {}

    /**
     * 目标被安全策略拒绝（跨源重定向、命中 SSRF 黑名单等）。
     * 调用方可据此返回 403 而不是把策略拒绝误报为"服务不可达"。
     */
    public static class BlockedException extends IOException {
        public BlockedException(String message) {
            super(message);
        }

        public BlockedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 请求体超过 {@link #MAX_REQUEST_BYTES}。属于调用方的输入问题，
     * 调用方应映射为 413 而不是把它当作上游不可达。
     */
    public static class PayloadTooLargeException extends IOException {
        public PayloadTooLargeException(String message) {
            super(message);
        }
    }

    /** 抓取结果。 */
    public static final class Result {
        private final int status;
        private final String contentType;
        private final byte[] body;

        Result(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        public int status() {
            return status;
        }

        public String contentType() {
            return contentType;
        }

        public byte[] body() {
            return body;
        }

        public String bodyString() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** 方法是否允许被转发。 */
    public static boolean isAllowedMethod(String method) {
        return method != null && ALLOWED_METHODS.contains(method.toUpperCase(Locale.ROOT));
    }

    /** 简单 GET（基址与目标相同），用于读取注册表等只读资源。 */
    public static Result get(String url) throws IOException {
        return execute(url, url, "GET", null, MAX_RESPONSE_BYTES);
    }

    /**
     * 执行一次安全请求，必要时跟随重定向。
     *
     * @param baseUrl     管理员配置的基址，作为同源判断与信任级别基准
     * @param targetUrl   首个请求地址，必须与 {@code baseUrl} 同源
     * @param method      HTTP 方法，须在 {@link #ALLOWED_METHODS} 内
     * @param requestBody 请求体（可为 null）
     * @param maxBytes    响应体上限
     * @throws IOException 校验失败、网络失败或超出上限
     */
    public static Result execute(String baseUrl, String targetUrl, String method,
                                 byte[] requestBody, long maxBytes) throws IOException {
        return execute(baseUrl, targetUrl, method, requestBody, maxBytes,
                resolvesPublic(parseHttpUri(baseUrl, "配置地址").getHost()));
    }

    /**
     * 与 {@link #execute} 相同，但显式指定基址的信任级别。
     *
     * <p>抽出该重载是为了让测试能在本地回环服务器上覆盖"公网基址 + 重定向到内网"
     * 这一分支：生产路径总是由 {@link #resolvesPublic} 推导，不存在外部可控入口。</p>
     */
    static Result execute(String baseUrl, String targetUrl, String method, byte[] requestBody,
                          long maxBytes, boolean baseIsPublic) throws IOException {
        if (!isAllowedMethod(method)) {
            throw new IOException("不允许的 HTTP 方法：" + method);
        }
        if (requestBody != null && requestBody.length > MAX_REQUEST_BYTES) {
            throw new PayloadTooLargeException("请求体超过大小限制 (" + MAX_REQUEST_BYTES / 1024 + "KB)");
        }

        URI base = parseHttpUri(baseUrl, "配置地址");
        URI current = parseHttpUri(targetUrl, "请求地址");
        requireSameOrigin(base, current);

        String httpMethod = method.toUpperCase(Locale.ROOT);
        byte[] body = requestBody;

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            // 每跳重新解析并校验地址，随后把结果钉扎给连接层
            InetAddress[] pinned = resolveForHop(current, baseIsPublic, hop);

            Response response;
            try {
                response = executeOnce(current, httpMethod, body, pinned);
            } catch (IOException e) {
                logger.warn("SafeHttpFetcher request failed", Map.of(
                        "url", safeUrl(current), "hop", String.valueOf(hop),
                        "error", String.valueOf(e.getMessage())));
                throw e;
            }

            try {
                int status = response.code();
                if (isRedirect(status)) {
                    String location = response.header("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("重定向响应缺少 Location 头");
                    }
                    URI next;
                    try {
                        next = current.resolve(location);
                    } catch (IllegalArgumentException e) {
                        throw new BlockedException("无效的重定向地址：" + location, e);
                    }
                    // 逐跳校验：协议、主机、端口必须与配置基址同源
                    requireSameOrigin(base, next);
                    logger.debug("SafeHttpFetcher following redirect", Map.of(
                            "from", safeUrl(current), "to", safeUrl(next),
                            "status", String.valueOf(status)));

                    // 303 与 POST 的 301/302 按 HTTP 语义降级为 GET 并丢弃请求体
                    if (status == 303 || ((status == 301 || status == 302) && "POST".equals(httpMethod))) {
                        httpMethod = "GET";
                        body = null;
                    }
                    current = parseHttpUri(next.toString(), "重定向地址");
                    continue;
                }

                byte[] responseBody = readCapped(response.body(), maxBytes);
                return new Result(status, response.header("Content-Type"), responseBody);
            } finally {
                response.close();
            }
        }
        throw new IOException("重定向次数超过上限 " + MAX_REDIRECTS);
    }

    private static Response executeOnce(URI uri, String method, byte[] body,
                                        InetAddress[] pinned) throws IOException {
        String host = uri.getHost();
        OkHttpClient client = SHARED.newBuilder()
                .dns(h -> h.equalsIgnoreCase(host) ? Arrays.asList(pinned) : Dns.SYSTEM.lookup(h))
                .build();

        RequestBody requestBody = (body != null && body.length > 0)
                ? RequestBody.create(body, JSON) : null;

        Request request = new Request.Builder()
                .url(uri.toString())
                .header("User-Agent", USER_AGENT)
                .method(method, requestBody)
                .build();
        return client.newCall(request).execute();
    }

    /**
     * 解析主机并校验。
     *
     * <p>基址为公网时，每一跳都必须解析为公网地址（拒绝内网/回环/链路本地等）；
     * 基址被显式配置为内网时只做解析与钉扎，保留合法内网部署能力。</p>
     */
    private static InetAddress[] resolveForHop(URI uri, boolean baseIsPublic, int hop) throws IOException {
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException("请求地址缺少主机名");
        }
        if (baseIsPublic) {
            try {
                return SsrfGuard.resolveAndValidate(host);
            } catch (SecurityException e) {
                throw new BlockedException("第 " + hop + " 跳目标地址被拒绝：" + e.getMessage(), e);
            }
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (Exception e) {
            throw new IOException("无法解析主机：" + host, e);
        }
        if (addresses.length == 0) {
            throw new IOException("无法解析主机：" + host);
        }
        return addresses;
    }

    /** 主机是否解析为纯公网地址；解析失败或含受限地址时返回 false。 */
    private static boolean resolvesPublic(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        try {
            SsrfGuard.resolveAndValidate(host);
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    private static URI parseHttpUri(String value, String label) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException(label + "为空");
        }
        final URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("无效的" + label + "：" + value, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
            throw new IOException(label + "必须是无凭据的 http/https URL");
        }
        return uri;
    }

    /** scheme/host/port 三重同源校验；跨源重定向一律拒绝。 */
    private static void requireSameOrigin(URI base, URI candidate) throws IOException {
        boolean sameScheme = base.getScheme().equalsIgnoreCase(candidate.getScheme());
        boolean sameHost = base.getHost().equalsIgnoreCase(candidate.getHost());
        boolean samePort = effectivePort(base) == effectivePort(candidate);
        if (!sameScheme || !sameHost || !samePort) {
            logger.warn("SafeHttpFetcher blocked cross-origin target", Map.of(
                    "base", safeUrl(base), "target", safeUrl(candidate)));
            throw new BlockedException("请求地址必须与配置地址同源（scheme/host/port）");
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /** 流式读取响应体，超过上限立即中止。 */
    private static byte[] readCapped(ResponseBody body, long maxBytes) throws IOException {
        if (body == null) {
            return new byte[0];
        }
        long declared = body.contentLength();
        if (declared > maxBytes) {
            throw new IOException("响应体超过大小限制 (" + maxBytes / 1024 + "KB)");
        }
        try (BufferedSource source = body.source()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = source.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("响应体超过大小限制 (" + maxBytes / 1024 + "KB)");
                }
                buffer.write(buf, 0, n);
            }
            return buffer.toByteArray();
        }
    }

    /** 日志中只保留 scheme/host/port/路径，去掉可能存在的查询串。 */
    private static String safeUrl(URI uri) {
        if (uri == null) {
            return "";
        }
        return uri.getScheme() + "://" + uri.getHost()
                + (uri.getPort() != -1 ? ":" + uri.getPort() : "")
                + (uri.getPath() != null ? uri.getPath() : "");
    }
}
