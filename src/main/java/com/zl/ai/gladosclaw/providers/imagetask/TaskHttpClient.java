package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.AllowedHostPattern;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 异步生图链路专用安全 HTTP 客户端：轮询 JSON 与图片下载共用。
 *
 * <p>与 {@link com.zl.ai.gladosclaw.web.SafeHttpFetcher} 的关系：两者共享
 * {@link SsrfGuard} 单一事实源与同一套「禁自动重定向 + 逐跳重校验 + DNS 钉扎 +
 * 拒绝 userinfo + 限长读」骨架；差异在于本类面向 Provider 声明的 host 白名单
 * （apiBase/poll_base_url/extra_allowed_hosts）而不是同源约束，且需要支持
 * Bearer 鉴权头注入与 10MB 级图片下载，因此独立实现而不强行复用。</p>
 *
 * <p>安全基线（需求 §9.1）：</p>
 * <ul>
 *   <li>仅 http/https；默认仅 HTTPS，HTTP 需配置显式允许（受信内网场景）；</li>
 *   <li>每个 URL 的 host 都必须在调用方给定的允许集合内；</li>
 *   <li>不自动跟随重定向；3xx 逐跳解析，每一跳重新校验 scheme/host/SSRF；</li>
 *   <li>拒绝 userinfo（凭据不得进 URL）；响应体限长读取；</li>
 *   <li>连接钉扎到已校验 IP，防 DNS rebinding；显式不使用系统代理。</li>
 * </ul>
 */
public final class TaskHttpClient {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.task");

    private static final Set<String> REDIRECT_STATUSES = Set.of("301", "302", "303", "307", "308");

    private final OkHttpClient client;

    /** 生产客户端：禁自动重定向、禁系统代理，超时按轮询/下载场景设置。 */
    private static final OkHttpClient SHARED = ProxySupport.apply(new OkHttpClient.Builder())
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .build();

    public TaskHttpClient() {
        this(SHARED);
    }

    /** 测试注入：替换底层 OkHttp 客户端。 */
    public TaskHttpClient(OkHttpClient client) {
        this.client = client;
    }

    /**
     * 目标 host 策略。
     *
     * <p>{@code allowedHosts} 是管理员显式配置的白名单（apiBase / poll_base_url /
     * extra_allowed_hosts 的 host），白名单之外的 host 一律拒绝。{@code privateTrustedHosts}
     * 是其中解析结果本身为回环/私网的主机——对应需求 §9.1.3 的豁免条款（已配置的
     * 本地图片 Provider，如 SD WebUI / ComfyUI / 本地测试桩），这些 host 只做解析
     * 与钉扎，不再套用公网黑名单；其余 host 每跳仍走完整 SsrfGuard 黑名单。</p>
     */
    public record HostPolicy(Set<String> allowedHosts, Set<String> privateTrustedHosts,
                             boolean allowInsecureHttp) {
        public boolean allows(String host) {
            return host != null && allowedHosts.stream().anyMatch(pattern ->
                    AllowedHostPattern.matches(host, pattern));
        }

        private boolean isPrivateTrusted(String host) {
            return host != null && privateTrustedHosts.contains(host.toLowerCase(Locale.ROOT));
        }
    }

    /** 一次 HTTP 交互的结果。 */
    public record HttpResult(int status, byte[] body, String contentType) {
        public boolean isRedirect() {
            return REDIRECT_STATUSES.contains(String.valueOf(status));
        }
    }

    /**
     * 发送请求并跟随（受控的）重定向。
     *
     * @throws IOException          网络/协议错误、超过重定向上限、超过截止时间
     * @throws SecurityException    host 不在允许集合、SSRF 黑名单命中
     */
    public HttpResult send(URI uri, String method, Map<String, String> headers, byte[] requestBody,
                           HostPolicy policy, long maxBytes, long deadlineEpochMs,
                           CancellationToken token) throws IOException {
        URI current = uri;
        for (int hop = 0; hop <= SsrfGuard.MAX_REDIRECTS; hop++) {
            if (token != null) token.throwIfCancelled();
            if (System.currentTimeMillis() > deadlineEpochMs) {
                throw new IOException("请求超过截止时间：" + redactUri(current));
            }
            validateTarget(current, policy);
            InetAddress[] pinned = resolveForHop(current.getHost(), policy);
            Response response = executeOnce(current, method, headers, requestBody, pinned, maxBytes);
            try {
                if (response.isRedirect()) {
                    String location = response.header("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("重定向缺少 Location 头：" + redactUri(current));
                    }
                    if (hop == SsrfGuard.MAX_REDIRECTS) {
                        throw new IOException("重定向跳数超过上限 " + SsrfGuard.MAX_REDIRECTS);
                    }
                    URI next = current.resolve(location);
                    if (!java.util.Objects.equals(current.getAuthority(), next.getAuthority()) || !java.util.Objects.equals(current.getScheme(), next.getScheme())) {
                        // A provider credential must never follow a redirect to a CDN or another origin.
                        headers = java.util.Map.of();
                    }
                    current = next;
                    logger.info("Task http redirect", Map.of("hop", hop, "to", redactUri(current)));
                    continue;
                }
                byte[] body = readCapped(response, maxBytes, current);
                return new HttpResult(response.code(), body, response.header("Content-Type"));
            } finally {
                response.close();
            }
        }
        throw new IOException("重定向循环超过上限");
    }

    /** 便捷 GET：返回 2xx 的 JSON 响应；非 2xx 由调用方按状态分类处理。 */
    public HttpResult get(URI uri, Map<String, String> headers, HostPolicy policy,
                          long maxBytes, long deadlineEpochMs, CancellationToken token) throws IOException {
        return send(uri, "GET", headers, null, policy, maxBytes, deadlineEpochMs, token);
    }

    /**
     * 解析并校验当前跳的主机：公网/白名单公网主机走完整 SsrfGuard 黑名单
     * （防 DNS rebinding 到内网）；管理员显式配置的内网/回环本地 Provider 只钉扎。
     */
    private static InetAddress[] resolveForHop(String host, HostPolicy policy) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IOException("请求地址缺少主机名");
        }
        if (policy.isPrivateTrusted(host)) {
            try {
                return InetAddress.getAllByName(host);
            } catch (Exception e) {
                throw new IOException("无法解析主机：" + host, e);
            }
        }
        try {
            return SsrfGuard.resolveAndValidate(host);
        } catch (SecurityException e) {
            throw new IOException("目标地址被拒绝：" + e.getMessage(), e);
        }
    }

    private void validateTarget(URI uri, HostPolicy policy) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && policy.allowInsecureHttp())) {
            throw new IOException("不允许的 URL scheme：" + redactUri(uri)
                    + (policy.allowInsecureHttp() ? "" : "（默认仅允许 HTTPS）"));
        }
        if (uri.getUserInfo() != null) {
            throw new IOException("URL 不得携带 userinfo（凭据只能放请求头）：" + redactUri(uri));
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException("URL 缺少主机名：" + redactUri(uri));
        }
        if (!policy.allows(host)) {
            throw new IOException("目标主机不在该模型的允许列表内：" + host);
        }
    }

    /** 解析外部传入的 URL 字符串：仅 http/https、必须有 host、拒绝 userinfo。 */
    public static URI parseUri(String value, String label) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException(label + "为空");
        }
        final URI uri;
        try {
            uri = new URI(value.trim());
        } catch (URISyntaxException e) {
            throw new IOException(label + "格式非法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IOException(label + "仅允许 http/https");
        }
        if (uri.getUserInfo() != null) {
            throw new IOException(label + "不得携带 userinfo");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IOException(label + "缺少主机名");
        }
        return uri;
    }

    private Response executeOnce(URI uri, String method, Map<String, String> headers,
                                 byte[] requestBody, InetAddress[] pinned, long maxBytes) throws IOException {
        String host = uri.getHost();
        OkHttpClient hopClient = client.newBuilder()
                // DNS 钉扎：连接只落在本跳校验过的 IP 上，防 DNS rebinding
                .dns(h -> h.equalsIgnoreCase(host) ? Arrays.asList(pinned) : Dns.SYSTEM.lookup(h))
                .build();
        Request.Builder builder = new Request.Builder()
                .url(uri.toString())
                .header("User-Agent", "GLaDOSClaw-ImageTask/1.0");
        if (headers != null) {
            headers.forEach(builder::header);
        }
        if (requestBody != null && requestBody.length > 0) {
            builder.method(method, RequestBody.create(requestBody,
                    okhttp3.MediaType.parse(headers != null && headers.containsKey("Content-Type") ? headers.get("Content-Type") : "application/json; charset=utf-8")));
        } else if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            builder.method(method, java.util.Set.of("POST", "PUT", "PATCH").contains(method.toUpperCase(java.util.Locale.ROOT))
                    ? RequestBody.create(new byte[0], null) : null);
        } else {
            builder.method(method, null);
        }
        return hopClient.newCall(builder.build()).execute();
    }

    private static byte[] readCapped(Response response, long maxBytes, URI uri) throws IOException {
        var source = response.body() == null ? null : response.body().source();
        if (source == null) return new byte[0];
        var buffer = new okio.Buffer();
        long total = 0;
        while (total < maxBytes) {
            long read = source.read(buffer, Math.min(8192, maxBytes - total));
            if (read == -1) break;
            total += read;
        }
        if (source.read(new okio.Buffer(), 1) != -1) {
            throw new IOException("响应体超过大小上限 " + maxBytes + " 字节：" + redactUri(uri));
        }
        return buffer.readByteArray();
    }

    /** 日志/异常里只保留 scheme://host[:port]，不带 path/query（可能含敏感参数）。 */
    public static String redactUri(URI uri) {
        if (uri == null) return "";
        int port = uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
    }
}
