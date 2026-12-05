package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkConfirmationRequiredException;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import com.zl.ai.gladosclaw.webtools.WebFetchProvider;
import com.zl.ai.gladosclaw.webtools.WebFetchResult;
import com.zl.ai.gladosclaw.webtools.WebToolException;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 网页内容获取工具
 * 用于获取网页内容并提取可读文本
 *
 * <p>安全设计：</p>
 * <ul>
 *   <li>关闭自动重定向，改为逐跳重新解析、逐跳校验（最多 {@link SsrfGuard#MAX_REDIRECTS} 跳）；</li>
 *   <li>DNS 钉扎（N-01，与 {@code SafeHttpFetcher} 同一模式）：每跳用
 *       {@link SsrfGuard#resolveAndValidate} 解析并校验一次，连接层通过
 *       {@link Dns} 只使用该次校验返回的 IP，消除"校验时公网、连接时被
 *       重绑定到内网"的 TOCTOU 窗口；</li>
 *   <li>显式禁用代理（{@link Proxy#NO_PROXY}）：代理会在校验之外自行选择出口，
 *       绕过地址校验与钉扎；</li>
 *   <li>响应体流式读取并设硬上限 {@link #MAX_RESPONSE_BYTES}，防止内存耗尽。</li>
 * </ul>
 *
 * <p><b>v3（§3.2 / §15）：</b>独立的"网络访问策略"开关已下线，工具的联网授权
 * 统一由模式与操作分类决定。{@link SsrfGuard} 只作为该工具自身的请求目标防护
 * （域名解析结果校验、逐跳重定向校验），不再是"旧网络开关再次拒绝统一授权"的
 * 第二道拦截；身份服务与更新/市场等服务端自有请求继续各自复用同一实现。</p>
 *
 * <p><b>内网放行通路（§10.4）：</b>默认路径对外网/内网目标一律走 {@link SsrfGuard}
 * 黑名单校验。内置 Provider 在 {@code PrivateNetworkPolicy} 评估并完成用户确认后，
 * 可经 {@link #fetchJsonAllowPrivate} 放行内网/回环基址（DNS 仍钉扎、逐跳重新
 * 校验）；云元数据地址在该通路下依然永久硬禁，任何确认都无法放行。</p>
 *
 * <p><b>内网强确认的落地方式（§10.4.4 / §10.4.5）：</b>提供方把"需要确认"表达为
 * {@link PrivateNetworkConfirmationRequiredException}。模型直接调用本工具时没有
 * 页面级确认框可用，因此这里经 {@link InternalApprovalAware} 拿到会话级审批通道，
 * 用 {@link OperationApproval#check} 打开一张真实审批卡（含具体地址、地址类型与
 * 模型外发提示），用户批准后再以 {@code privateConfirmation=ONCE} 重试——确认
 * 因此只对这一次抓取有效，长期免确认仍由「网络工具 → 内网访问」白名单决定。
 * 没有可用审批通道时 fail closed，返回可读错误并指向白名单入口，绝不静默放行。</p>
 */
public class WebFetchTool implements Tool, InternalApprovalAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final String USER_AGENT = "Mozilla/5.0 (compatible; gladosclaw/1.0)";

    /** 默认提取字符数，CLI 与直接嵌入调用保持一致。 */
    public static final int DEFAULT_MAX_CHARS = 50_000;

    /** 响应体最大字节数（2MB），超限即中止 */
    private static final long MAX_RESPONSE_BYTES = 2L * 1024 * 1024;

    private final int maxChars;
    private final OkHttpClient httpClient;
    /** 非 null 时走 Provider 路径；null 表示保持历史内置抓取路径。 */
    private final Supplier<WebFetchProvider> providerSupplier;

    /**
     * 会话级审批通道（{@link InternalApprovalAware}）。
     *
     * <p>服务本身是进程级的，会话键与执行身份按线程绑定：并发工具调用可能被派到
     * worker 线程执行，容器字段读不到值。</p>
     */
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalContext = new ThreadLocal<>();

    // 从 HTML 中移除的模式
    private static final Pattern SCRIPT_PATTERN = Pattern.compile("<script[\\s\\S]*?</script>", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_PATTERN = Pattern.compile("<style[\\s\\S]*?</style>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    public WebFetchTool(int maxChars) {
        this.maxChars = maxChars > 0 ? maxChars : DEFAULT_MAX_CHARS;
        this.httpClient = createHttpClient();
        this.providerSupplier = null;
    }

    /**
     * Provider 路径构造：每次抓取从 {@code supplier} 取当前生效的提供方。
     *
     * <p>工具名与参数保持不变；{@code supplier} 返回 null 时执行期返回可读错误，
     * 由上层决定是否注册工具。</p>
     */
    public WebFetchTool(Supplier<WebFetchProvider> providerSupplier) {
        this.maxChars = DEFAULT_MAX_CHARS;
        this.httpClient = createHttpClient();
        this.providerSupplier = providerSupplier;
    }

    private static OkHttpClient createHttpClient() {
        return ToolHttpClient.withTimeouts(15, 60, 60).newBuilder()
                // 关闭自动重定向：重定向跳数由本工具手动控制并逐跳重新校验
                .followRedirects(false)
                .followSslRedirects(false)
                // 代理会绕过地址校验与 DNS 钉扎（同 SafeHttpFetcher）
                .proxy(Proxy.NO_PROXY)
                .build();
    }

    @Override
    public void setInternalApprovalContext(SecurityApprovalService service, String sessionKey,
                                           AgentExecutionContext context) {
        this.approvalService = service;
        if (sessionKey == null || sessionKey.isBlank()) {
            approvalSessionKey.remove();
        } else {
            approvalSessionKey.set(sessionKey);
        }
        if (context == null) {
            approvalContext.remove();
        } else {
            approvalContext.set(context);
        }
    }

    @Override
    public void clearInternalApprovalContext() {
        approvalSessionKey.remove();
        approvalContext.remove();
    }

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String description() {
        return "获取 URL 并提取可读内容（HTML 转文本）。用于获取天气信息、新闻、文章或任何网页内容。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> urlParam = new HashMap<>();
        urlParam.put("type", "string");
        urlParam.put("description", "要获取的 URL");
        properties.put("url", urlParam);

        Map<String, Object> maxCharsParam = new HashMap<>();
        maxCharsParam.put("type", "integer");
        maxCharsParam.put("description", "最大提取字符数");
        maxCharsParam.put("minimum", 100);
        properties.put("maxChars", maxCharsParam);

        params.put("properties", properties);
        params.put("required", new String[]{"url"});

        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String urlStr = (String) args.get("url");
        if (urlStr == null || urlStr.isEmpty()) {
            throw new IllegalArgumentException("url 参数是必需的");
        }

        // Provider 路径：只有用户显式传入 maxChars 时才覆盖提供方配置；
        // 未传入时传 0，让 provider 使用自身配置值（含内置/声明式）。
        int requestedMax = 0;
        Object maxObj = args.get("maxChars");
        if (maxObj instanceof Number) {
            int m = ((Number) maxObj).intValue();
            if (m > 100) {
                requestedMax = m;
            }
        }

        if (providerSupplier != null) {
            // 可变 Map：内网确认获批后要追加 privateConfirmation 重试同一目标。
            return executeWithProvider(urlStr, requestedMax, new HashMap<>());
        }

        try {
            return fetchWithRedirects(urlStr,
                    requestedMax > 0 ? requestedMax : maxChars);
        } catch (ToolException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolException("获取网页内容失败: " + e.getMessage(), e);
        }
    }

    /**
     * Provider 路径：统一结果经 {@link WebFetchResult#toMap()} 序列化为与历史
     * 内置抓取完全一致的 JSON 字段集合。
     *
     * <p>{@code options} 原样透传给提供方（普通工具调用传空 Map）。</p>
     */
    private String executeWithProvider(String urlStr, int max, Map<String, Object> options) {
        WebFetchProvider provider = providerSupplier == null ? null : providerSupplier.get();
        if (provider == null) {
            return "错误: 未配置网页抓取提供方";
        }
        try {
            return serialize(provider.fetch(urlStr, max, options));
        } catch (PrivateNetworkConfirmationRequiredException e) {
            return fetchAfterPrivateConfirmation(provider, urlStr, max, options, e);
        } catch (WebToolException e) {
            return "错误: " + e.getMessage();
        } catch (Exception e) {
            return "错误: " + message(e);
        }
    }

    /**
     * 内网目标强确认（需求 §10.4.4 / §10.4.5）：把提供方的"需要确认"转成一张
     * 真实审批卡，由用户在对话里决定，而不是返回一句工具错误。
     *
     * <p>批准后以 {@code privateConfirmation=ONCE} 重试：确认只覆盖本次抓取，
     * 长期免确认由「网络工具 → 内网访问」白名单承担。没有可用审批通道或用户拒绝
     * 时 fail closed。</p>
     */
    private String fetchAfterPrivateConfirmation(WebFetchProvider provider, String url, int max,
                                                 Map<String, Object> options,
                                                 PrivateNetworkConfirmationRequiredException required) {
        String hostPort = hostPortOf(required, url);
        SecurityApprovalService approvals = approvalService;
        String sessionKey = approvalSessionKey.get();
        if (approvals == null || sessionKey == null || sessionKey.isBlank()) {
            return "错误: 目标地址 " + hostPort + " 位于内网，需要用户确认后才能抓取，"
                    + "但当前没有可用的交互审批通道；可在「网络工具 → 内网访问」中把它加入白名单后重试。";
        }
        AgentExecutionContext context = approvalContext.get();
        OperationDescriptor operation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .action("private-network")
                .read(true)
                .networkTargets(List.of(hostPort))
                .risk(OperationDescriptor.Risk.HIGH)
                .effectScope("tool:" + name())
                // 内网确认本身就是这层防护：它不能被审批模式静默跳过（同不可逆操作的处理）。
                .forceConfirmation(true)
                .authority(context, sessionKey)
                .build();
        String policyError = OperationApproval.check(null, approvals, sessionKey, context, operation,
                justificationOf(required, hostPort), url, "");
        if (policyError != null) {
            return "错误: 内网地址 " + hostPort + " 的访问未获批准，本次抓取已取消（"
                    + policyError + "）";
        }
        Map<String, Object> retry = options == null
                ? new HashMap<>() : new HashMap<>(options);
        retry.put("privateConfirmation", "ONCE");
        // 地址由模型在工具调用中提出，审计需与"用户手输"区分（§10.4.6）。
        retry.put("aiGenerated", Boolean.TRUE);
        try {
            return serialize(provider.fetch(url, max, retry));
        } catch (WebToolException e) {
            return "错误: " + e.getMessage();
        } catch (Exception e) {
            return "错误: " + message(e);
        }
    }

    private String serialize(WebFetchResult result) throws com.fasterxml.jackson.core.JsonProcessingException {
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result.toMap());
    }

    /** 确认卡展示的目标地址：优先策略解析结果，缺失时退回原始 URL。 */
    private static String hostPortOf(PrivateNetworkConfirmationRequiredException required,
                                     String url) {
        PrivateNetworkPolicy.Assessment assessment = required.getAssessment();
        if (assessment != null && !assessment.hostPort().isBlank()) {
            return assessment.hostPort();
        }
        return url == null ? "" : url;
    }

    /** 确认卡说明：提供方已按 §10.4.5 组装好时原样使用，否则给出最小可读兜底。 */
    private static String justificationOf(PrivateNetworkConfirmationRequiredException required,
                                          String hostPort) {
        String provided = required.getJustification();
        if (provided != null && !provided.isBlank()) {
            return provided;
        }
        return "AI 请求访问内网地址 " + hostPort + "，需要你确认后才能抓取。";
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    /**
     * 获取网页并返回历史 JSON 结构文本（供内置 Provider 复用同一 SSRF 防护）。
     */
    public String fetchJson(String url, int maxChars) throws ToolException, java.io.IOException {
        return fetchWithRedirects(url, maxChars > 0 ? maxChars : this.maxChars);
    }

    /**
     * 放行内网/回环基址的抓取入口（供内置 Provider 在 {@code PrivateNetworkPolicy}
     * 评估并确认后使用）。
     *
     * <p>安全边界：DNS 仍逐跳解析并钉扎；云元数据地址（{@code 169.254.169.254}、
     * {@code 100.100.100.200}、{@code fd00:ec2::254}）在 allowPrivate 通路下依然
     * 永久拒绝；重定向每一跳延续 allowPrivate 语义但同样受元数据硬禁约束。
     * 只有调用方先完成内网确认闸门（{@code PrivateNetworkPolicy.assess/confirm}）
     * 才允许进入本方法。</p>
     */
    public String fetchJsonAllowPrivate(String url, int maxChars)
            throws ToolException, java.io.IOException {
        return fetchWithRedirects(url, true, maxChars > 0 ? maxChars : this.maxChars);
    }

    /**
     * 手动跟随重定向逐跳获取内容，每一跳都重新解析、重新校验并钉扎连接 IP。
     */
    private String fetchWithRedirects(String startUrl, int max) throws ToolException, java.io.IOException {
        return fetchWithRedirects(startUrl, false, max);
    }

    /**
     * 逐跳获取。{@code allowPrivateBase} 为基址信任级别（与 {@code SafeHttpFetcher}
     * 的 {@code baseIsPublic} 语义一致）：测试回环夹具与内置 Provider 的内网确认
     * 通路（{@link #fetchJsonAllowPrivate}）可放行私有基址并作用于全部跳；生产
     * 默认路径恒为 {@code false}，每一跳都走完整黑名单校验。云元数据地址在两种
     * 信任级别下都永久拒绝（见 {@link #resolveForHop}）。
     */
    String fetchWithRedirects(String startUrl, boolean allowPrivateBase, int max)
            throws ToolException, java.io.IOException {
        String current = startUrl;
        for (int hop = 0; hop <= SsrfGuard.MAX_REDIRECTS; hop++) {
            URI uri = validateUrl(current);
            InetAddress[] pinned = resolveForHop(uri.getHost(), allowPrivateBase);
            // 本跳连接只使用上面校验过的 IP：连接层对目标 host 不再二次解析。
            OkHttpClient hopClient = httpClient.newBuilder()
                    .dns(pinnedDns(uri.getHost(), pinned))
                    .build();

            Request request = new Request.Builder()
                    .url(current)
                    .header("User-Agent", USER_AGENT)
                    .build();

            try (Response response = hopClient.newCall(request).execute()) {
                int code = response.code();

                // 处理重定向：下一跳重新解析并校验
                if (code >= 300 && code < 400) {
                    String location = response.header("Location");
                    if (location == null || location.isEmpty()) {
                        return "错误: HTTP " + code + " (重定向缺少 Location 头)";
                    }
                    URI next;
                    try {
                        next = uri.resolve(location);
                    } catch (IllegalArgumentException e) {
                        return "错误: 无效的重定向地址 " + location;
                    }
                    // 语法校验（scheme + host）；地址级校验在下一跳 resolveForHop 完成
                    validateRedirectTarget(next);
                    current = next.toString();
                    continue;
                }

                if (!response.isSuccessful()) {
                    return "错误: HTTP " + code;
                }

                return processBody(response, current, code, max);
            }
        }
        throw new ToolException("重定向次数超过 " + SsrfGuard.MAX_REDIRECTS + " 次");
    }

    /**
     * 解析并校验一跳的目标地址（N-01）：返回值即允许连接的 IP 集。
     * 默认拒绝回环、私网、链路本地（含云元数据）等黑名单地址。
     *
     * <p>{@code allowPrivateBase=true} 时基址不受黑名单限制（内置 Provider 已在
     * 上游完成内网确认），但云元数据地址仍然永久硬禁；重定向跳延续同一语义。</p>
     */
    private InetAddress[] resolveForHop(String host, boolean allowPrivateBase) throws ToolException {
        if (allowPrivateBase) {
            // 基址不受黑名单限制时仍固定解析结果（同 SafeHttpFetcher 的内网基址信任）。
            try {
                return SsrfGuard.resolveAndValidate(host);
            } catch (SecurityException allowed) {
                InetAddress[] resolved;
                try {
                    resolved = InetAddress.getAllByName(host);
                } catch (UnknownHostException e) {
                    throw new ToolException("无法解析域名: " + host, e);
                }
                // 元数据硬禁与信任级别无关：回退解析出的地址集里出现即拒绝。
                for (InetAddress address : resolved) {
                    if (SsrfGuard.isMetadataAddress(address)) {
                        throw new ToolException(
                                "目标地址为云元数据端点，永久禁止访问: " + address.getHostAddress());
                    }
                }
                return resolved;
            }
        }
        try {
            return SsrfGuard.resolveAndValidate(host);
        } catch (SecurityException e) {
            throw new ToolException("目标地址被 SSRF 守卫拒绝: " + e.getMessage(), e);
        }
    }

    /**
     * 钉扎 DNS（N-01）：目标 host 直接返回已校验地址集，不做二次解析；
     * 其余 host（理论不出现在本工具的单跳请求里，兜底）走系统解析。
     */
    static Dns pinnedDns(String pinnedHost, InetAddress[] addresses) {
        return hostname -> hostname.equalsIgnoreCase(pinnedHost)
                ? Arrays.asList(addresses)
                : Dns.SYSTEM.lookup(hostname);
    }

    /**
     * 校验起始 URL 语法：scheme 必须为 http/https，host 必须存在。
     * 地址级安全校验由 {@link #resolveForHop} 完成并返回钉扎 IP。
     */
    private URI validateUrl(String urlStr) throws ToolException {
        URI uri;
        try {
            uri = new URI(urlStr);
        } catch (Exception e) {
            throw new IllegalArgumentException("无效的 URL: " + e.getMessage());
        }

        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("只允许 http/https URL");
        }

        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException("URL 中缺少域名");
        }

        return uri;
    }

    /**
     * 校验重定向目标语法：要求 http/https scheme 与有效域名。
     *
     * <p>v3 起不再用旧网络开关二次拒绝统一授权已放行的目标（§3.2）；重定向
     * 目标的地址级校验与钉扎在下一跳 {@link #resolveForHop} 完成，防止跳到
     * 非 http(s) 协议、缺失主机或黑名单地址。</p>
     */
    private void validateRedirectTarget(URI next) throws ToolException {
        String scheme = next.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ToolException("重定向目标只允许 http/https: " + next);
        }
        if (next.getHost() == null || next.getHost().isEmpty()) {
            throw new ToolException("重定向目标缺少域名: " + next);
        }
    }

    /**
     * 流式读取响应体（硬上限 {@link #MAX_RESPONSE_BYTES}），并提取可读文本。
     */
    private String processBody(Response response, String url, int httpCode, int max) throws ToolException {
        ResponseBody body = response.body();
        if (body == null) {
            return "错误: 响应无内容";
        }

        String rawBody = readBodyWithLimit(body);
        String contentType = response.header("Content-Type", "");

        String text;
        String extractor;

        if (contentType.contains("application/json")) {
            try {
                JsonNode json = objectMapper.readTree(rawBody);
                text = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(json);
                extractor = "json";
            } catch (Exception e) {
                text = rawBody;
                extractor = "raw";
            }
        } else if (contentType.contains("text/html")
                || rawBody.trim().startsWith("<!DOCTYPE")
                || rawBody.trim().toLowerCase().startsWith("<html")) {
            text = extractText(rawBody);
            extractor = "text";
        } else {
            text = rawBody;
            extractor = "raw";
        }

        boolean truncated = text.length() > max;
        if (truncated) {
            text = text.substring(0, max);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("url", url);
        result.put("status", httpCode);
        result.put("extractor", extractor);
        result.put("truncated", truncated);
        result.put("length", text.length());
        result.put("text", text);

        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ToolException("序列化结果失败", e);
        }
    }

    /**
     * 流式读取响应体，累计字节数超过 {@link #MAX_RESPONSE_BYTES} 立即中止并报错。
     */
    private String readBodyWithLimit(ResponseBody body) throws ToolException {
        long declared = body.contentLength();
        if (declared > MAX_RESPONSE_BYTES) {
            throw new ToolException("响应体超过大小限制 (" + MAX_RESPONSE_BYTES / 1024 + "KB)");
        }
        try (BufferedSource source = body.source()) {
            StringBuilder text = new StringBuilder((int) Math.min(
                    MAX_RESPONSE_BYTES, Math.max(0, declared)));
            long total = 0;
            while (source.request(1)) {
                long available = source.buffer().size();
                long remaining = MAX_RESPONSE_BYTES - total;
                long chunkBytes = Math.min(available, remaining + 1);
                if (chunkBytes <= 0) {
                    throw new ToolException("响应体超过大小限制 (" + MAX_RESPONSE_BYTES / 1024 + "KB)");
                }
                text.append(source.readUtf8(chunkBytes));
                total += chunkBytes;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new ToolException("响应体超过大小限制 (" + MAX_RESPONSE_BYTES / 1024 + "KB)");
                }
            }
            return text.toString();
        } catch (ToolException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolException("读取响应体失败", e);
        }
    }

    private String extractText(String html) {
        // 移除 script 和 style 标签
        String result = SCRIPT_PATTERN.matcher(html).replaceAll("");
        result = STYLE_PATTERN.matcher(result).replaceAll("");

        // 移除所有 HTML 标签
        result = TAG_PATTERN.matcher(result).replaceAll(" ");

        // 规范化空白字符
        result = WHITESPACE_PATTERN.matcher(result.trim()).replaceAll(" ");

        return result;
    }
}
