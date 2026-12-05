package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 声明式 HTTP 引擎（需求 §7 / §13 P1）。
 *
 * <p>三分法对齐 {@code ImageProtocolAdapter}：</p>
 * <ul>
 *   <li>{@link #prepare}：描述符 + 参数 → {@link PreparedRequest}，零外网；</li>
 *   <li>{@link #execute}：发送、状态码分流、重试、限流、缓存、内网策略；</li>
 *   <li>{@link #mapSearch} / {@link #mapFetch} / {@link #mapFields}：响应 → 中间模型。</li>
 * </ul>
 *
 * <p>安全约定：</p>
 * <ul>
 *   <li>不跟随重定向；</li>
 *   <li>策略校验后使用解析出的 IP 做 DNS 钉扎，避免二次解析（TOCTOU）；</li>
 *   <li>响应体读取上限 2MB；</li>
 *   <li>错误消息统一剥离密钥；预览视图永远不含真实密钥。</li>
 * </ul>
 *
 * <p>{@code options} 支持的键：</p>
 * <ul>
 *   <li>{@code cache}（Boolean，默认 true）：是否使用 SEARCH 缓存；</li>
 *   <li>{@code privateConfirmation}（"ONCE" / "ALWAYS"）：内网地址强确认；</li>
 *   <li>{@code aiGenerated}（Boolean）：描述符是否由 AI 分析生成，用于审计。</li>
 * </ul>
 */
public class DeclarativeHttpEngine {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webtools");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)}");
    private static final Pattern WHOLE_PLACEHOLDER = Pattern.compile("^\\{([^{}]+)\\}$");
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    /** 搜索结果缓存条数上限；写入时清理过期并按插入顺序淘汰最旧条目。 */
    static final int MAX_CACHE_ENTRIES = 256;

    private static final OkHttpClient DEFAULT_CLIENT = ProxySupport.apply(new OkHttpClient.Builder())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    private final PrivateNetworkPolicy policy;
    private final PrivateNetworkAudit audit;
    private final OkHttpClient client;
    private final LongSupplier nanoTime;
    private final DescriptorValidator validator = new DescriptorValidator();

    private final Map<String, TokenBucket> rateLimiters = new ConcurrentHashMap<>();
    /** 插入顺序 = 写入顺序，便于按最旧条目淘汰。 */
    private final Map<String, CacheEntry> cache = new LinkedHashMap<>();
    private final Set<String> seenPrivateTargets = ConcurrentHashMap.newKeySet();

    public DeclarativeHttpEngine(PrivateNetworkPolicy policy, PrivateNetworkAudit audit,
                                 OkHttpClient client) {
        this(policy, audit, client, System::nanoTime);
    }

    /** 测试接缝：注入单调时钟，让缓存 TTL 与令牌桶可确定性验证。 */
    DeclarativeHttpEngine(PrivateNetworkPolicy policy, PrivateNetworkAudit audit,
                          OkHttpClient client, LongSupplier nanoTime) {
        this.policy = policy;
        this.audit = audit;
        this.nanoTime = nanoTime == null ? System::nanoTime : nanoTime;
        OkHttpClient base = client == null ? DEFAULT_CLIENT : client;
        this.client = base.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
                .build();
    }

    public DeclarativeHttpEngine(PrivateNetworkPolicy policy, PrivateNetworkAudit audit) {
        this(policy, audit, null);
    }

    /**
     * 当前生效的内网策略；未注入时为 {@code null}。
     *
     * <p>供 {@code WebToolHolder} 在热加载时复用同一策略实例，避免配置副本分裂。</p>
     */
    public PrivateNetworkPolicy policy() {
        return policy;
    }

    // ------------------------------------------------------------------
    // 准备（零外网）
    // ------------------------------------------------------------------

    /**
     * 严格准备：缺少必填参数或密钥时抛出可读异常，用于真实执行。
     */
    public PreparedRequest prepare(IntegrationDescriptor descriptor,
                                   Map<String, Object> args,
                                   Map<String, String> secrets) throws WebToolException {
        return buildPrepared(descriptor, requireRequest(descriptor), args, secrets, null, false);
    }

    /**
     * 预览准备：未填写的密钥以字面量 {@code ***} 代替，并返回 warnings。
     *
     * <p>用于「未填密钥也能干跑预览」（需求 §6.4）。真实执行请使用 {@link #prepare}。</p>
     */
    public PreparedRequest preparePreview(IntegrationDescriptor descriptor,
                                          Map<String, Object> args,
                                          Map<String, String> secrets) throws WebToolException {
        return buildPrepared(descriptor, requireRequest(descriptor), args, secrets, null, true);
    }

    /**
     * 轮询请求准备：替换 {@code {taskId}} 与密钥。
     */
    public PreparedRequest preparePoll(IntegrationDescriptor descriptor, String taskId,
                                       Map<String, String> secrets) throws WebToolException {
        if (descriptor == null || descriptor.getPoll() == null
                || descriptor.getPoll().getRequest() == null) {
            throw new WebToolException("该接口未声明轮询配置");
        }
        return buildPrepared(descriptor, descriptor.getPoll().getRequest(),
                Map.of(), secrets, taskId, false);
    }

    private IntegrationDescriptor.RequestSpec requireRequest(IntegrationDescriptor descriptor)
            throws WebToolException {
        IntegrationDescriptor normalized = validator.normalize(descriptor);
        if (normalized == null || normalized.getRequest() == null) {
            throw new WebToolException("描述符缺少 request 配置");
        }
        return normalized.getRequest();
    }

    private PreparedRequest buildPrepared(IntegrationDescriptor descriptor,
                                          IntegrationDescriptor.RequestSpec request,
                                          Map<String, Object> args,
                                          Map<String, String> secrets,
                                          String taskId,
                                          boolean preview) throws WebToolException {
        IntegrationDescriptor normalized = validator.normalize(descriptor);
        if (normalized == null || request == null) {
            throw new WebToolException("描述符缺少请求配置");
        }
        Map<String, Object> values = resolveArguments(normalized.getArguments(), args);
        SubstitutionContext ctx = new SubstitutionContext(values, secrets, taskId, preview);

        String baseUrl = request.getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new WebToolException("描述符缺少 request.baseUrl");
        }
        String path = substituteText(request.getPath(), ctx);
        String joined = joinUrl(baseUrl, path);
        HttpUrl parsed = HttpUrl.parse(joined);
        if (parsed == null) {
            throw new WebToolException("无效的请求 URL：" + joined);
        }
        HttpUrl.Builder urlBuilder = parsed.newBuilder();

        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        if (request.getHeaders() != null) {
            for (Map.Entry<String, String> entry : request.getHeaders().entrySet()) {
                headers.put(entry.getKey(), substituteText(entry.getValue(), ctx));
            }
        }

        List<Map.Entry<String, String>> queryParams = new ArrayList<>();
        if (request.getQuery() != null) {
            for (Map.Entry<String, Object> entry : request.getQuery().entrySet()) {
                Object value = entry.getValue();
                if (value == null) {
                    continue;
                }
                String text = value instanceof String s ? substituteText(s, ctx)
                        : String.valueOf(value);
                if (text != null) {
                    queryParams.add(Map.entry(String.valueOf(entry.getKey()), text));
                }
            }
        }

        Set<String> sensitiveHeaders = new LinkedHashSet<>();
        applyAuth(normalized.getAuth(), headers, queryParams, ctx, sensitiveHeaders);
        for (Map.Entry<String, String> entry : queryParams) {
            urlBuilder.addQueryParameter(entry.getKey(), entry.getValue());
        }
        String finalUrl = urlBuilder.build().toString();

        String body = null;
        if (request.getBody() != null) {
            if (request.getBody() instanceof String raw) {
                body = substituteText(raw, ctx);
            } else {
                JsonNode substituted = substituteNode(MAPPER.valueToTree(request.getBody()), ctx);
                try {
                    body = MAPPER.writeValueAsString(substituted);
                } catch (Exception e) {
                    throw new WebToolException("无法序列化请求体：" + e.getMessage(), e);
                }
            }
        }

        List<String> secretValues = secretValues(secrets);
        Map<String, String> redactedHeaders =
                redactHeaders(headers, secretValues, sensitiveHeaders);
        Object redactedBody = redactBody(body, secretValues);
        String redactedUrl = maskText(finalUrl, secretValues);

        String method = request.getMethod() == null ? "GET"
                : request.getMethod().trim().toUpperCase(Locale.ROOT);
        return new PreparedRequest(method, finalUrl, headers, body, redactedHeaders,
                redactedBody, redactedUrl, new ArrayList<>(ctx.warnings));
    }

    // ------------------------------------------------------------------
    // 执行
    // ------------------------------------------------------------------

    /**
     * 发送已准备请求，返回响应体文本。
     */
    public String execute(IntegrationDescriptor descriptor, PreparedRequest prepared,
                          Map<String, Object> options) throws WebToolException {
        return execute(descriptor, prepared, options, null);
    }

    /**
     * 发送已准备请求，并使用显式超时覆盖描述符主请求的 {@code timeoutMs}。
     *
     * <p>供轮询请求使用 {@code poll.request.timeoutMs}；{@code null} 表示沿用主请求超时。</p>
     */
    public String execute(IntegrationDescriptor descriptor, PreparedRequest prepared,
                          Map<String, Object> options, Long timeoutMsOverride)
            throws WebToolException {
        IntegrationDescriptor normalized = validator.normalize(descriptor);
        if (normalized == null || prepared == null) {
            throw new WebToolException("缺少执行所需的描述符或请求");
        }

        PrivateNetworkPolicy.Assessment assessment = null;
        boolean privateTarget = false;
        if (policy != null) {
            assessment = policy.assess(prepared.url());
            if (assessment.decision() == PrivateNetworkPolicy.Decision.BLOCKED) {
                throw new WebToolException("访问被拒绝：" + assessment.detail());
            }
            if (assessment.decision() == PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION) {
                String choice = privateConfirmation(options);
                if (!"ONCE".equals(choice) && !"ALWAYS".equals(choice)) {
                    throw new PrivateNetworkConfirmationRequiredException(
                            "访问内网地址需要确认：" + assessment.hostPort()
                                    + "（" + assessment.detail() + "）",
                            normalized.getId(), assessment,
                            policy.describeConfirmation(assessment));
                }
                if (!Boolean.TRUE.equals(option(options, "_confirmationRecorded"))) {
                    policy.confirm(assessment, normalized.getId(), "ALWAYS".equals(choice),
                            Boolean.TRUE.equals(option(options, "aiGenerated")));
                    markConfirmationRecorded(options);
                }
                privateTarget = true;
            } else {
                privateTarget = assessment.type() != PrivateNetworkPolicy.AddressType.PUBLIC;
            }
        }

        boolean cacheable = normalized.getCategory() == IntegrationCategory.SEARCH
                && cacheEnabled(options)
                && normalized.getCache() != null
                && normalized.getCache().getTtlSeconds() > 0;
        String cacheKey = cacheable ? cacheKey(normalized, prepared) : null;
        if (cacheable) {
            CacheEntry entry = cacheGet(cacheKey);
            if (entry != null) {
                return entry.body;
            }
        }

        IntegrationDescriptor.RateLimitSpec rateLimit = normalized.getRateLimit();
        int qps = rateLimit == null ? 4 : Math.max(1, rateLimit.getQps());
        int burst = rateLimit == null ? 8 : Math.max(1, rateLimit.getBurst());
        String limiterKey = normalized.getId() + "|" + (privateTarget ? "private" : "public");
        final boolean strictRateLimit = privateTarget;
        TokenBucket limiter = rateLimiters.computeIfAbsent(limiterKey,
                key -> strictRateLimit
                        ? new TokenBucket(1, 1, nanoTime)
                        : new TokenBucket(qps, burst, nanoTime));

        OkHttpClient callClient = buildCallClient(normalized, assessment, timeoutMsOverride);
        Request request = buildRequest(prepared);

        IntegrationDescriptor.RetrySpec retry = normalized.getRetry();
        int maxAttempts = retry == null ? 3 : Math.max(1, Math.min(10, retry.getMaxAttempts()));
        List<Long> backoff = retry == null ? List.of(500L, 1500L) : retry.getBackoffMs();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            // 每次物理尝试（含重试）都消耗一个令牌，避免重试绕过 QPS/内网 1 QPS。
            limiter.acquire();
            try (Response response = callClient.newCall(request).execute()) {
                byte[] bytes = readBody(response);
                Charset charset = charsetOf(response.body());
                String bodyText = new String(bytes, charset);

                if (privateTarget && assessment != null) {
                    String hostPort = assessment.hostPort() == null ? "" : assessment.hostPort();
                    boolean firstTime = seenPrivateTargets.add(hostPort);
                    if (audit != null) {
                        audit.recordPrivateRequest(normalized.getId(), hostPort,
                                bytes.length, firstTime);
                    }
                    // [PRIVATE] 应用日志只记录元数据，绝不记录请求/响应正文与密钥。
                    logger.info("[PRIVATE] web tool request", Map.of(
                            "descriptorId", normalized.getId(),
                            "hostPort", hostPort,
                            "responseBytes", bytes.length,
                            "firstTime", firstTime));
                }

                int code = response.code();
                if (code >= 200 && code < 300) {
                    if (cacheable) {
                        long ttlNanos = TimeUnit.SECONDS.toNanos(
                                normalized.getCache().getTtlSeconds());
                        cachePut(cacheKey, bodyText, ttlNanos);
                    }
                    return bodyText;
                }
                if (code >= 300 && code < 400) {
                    throw new WebToolException("声明式接口不允许重定向（HTTP " + code + "）", code);
                }

                boolean retryableStatus = isRetryable(retry, code);
                if (retryableStatus && attempt < maxAttempts) {
                    backoff(backoff, attempt);
                    continue;
                }
                if (retryableStatus) {
                    throw new WebToolException("服务暂时不可用，请稍后重试", code);
                }
                throw mapStatusError(normalized, code, bodyText, prepared);
            } catch (IOException e) {
                if (attempt >= maxAttempts) {
                    throw new WebToolException("网络请求失败："
                            + sanitize(e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage(), prepared), e);
                }
                backoff(backoff, attempt);
            }
        }
        throw new WebToolException("服务暂时不可用，请稍后重试");
    }

    /**
     * 提交 → 轮询 → 终态结果（需求 §5.2 poll / §13 P5）。
     */
    public PollResult executeWithPoll(IntegrationDescriptor descriptor,
                                      Map<String, Object> args,
                                      Map<String, String> secrets,
                                      Map<String, Object> options) throws WebToolException {
        IntegrationDescriptor normalized = validator.normalize(descriptor);
        if (normalized == null || normalized.getPoll() == null) {
            throw new WebToolException("该接口未声明轮询配置");
        }
        IntegrationDescriptor.PollSpec poll = normalized.getPoll();
        Map<String, Object> mutableOptions = options == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(options);

        String submitBodyText = execute(normalized, prepare(normalized, args, secrets),
                mutableOptions);
        JsonNode submitBody = parseJson(submitBodyText);
        JsonNode taskNode = JsonPath.read(submitBody, poll.getTaskIdPath());
        String taskId = nodeText(taskNode);
        if (taskId == null || taskId.isBlank()) {
            throw new WebToolException("提交成功但未找到任务 ID（路径 "
                    + poll.getTaskIdPath() + "）");
        }

        long start = System.nanoTime();
        int attempts = 0;
        int maxAttempts = Math.max(1, poll.getMaxAttempts());
        long maxWaitMs = Math.max(1, poll.getMaxWaitMs());
        long intervalMs = Math.max(1, poll.getIntervalMs());
        // 轮询请求使用 poll.request.timeoutMs，而不是主请求（提交）的超时。
        Long pollTimeoutMs = poll.getRequest() == null
                ? null : poll.getRequest().getTimeoutMs();

        while (true) {
            if (attempts >= maxAttempts) {
                throw pollTimeout(maxAttempts, elapsedMillis(start), "达到最大轮询次数");
            }
            if (elapsedMillis(start) >= maxWaitMs) {
                throw pollTimeout(attempts, elapsedMillis(start), "达到最大等待时间");
            }
            sleepPoll(intervalMs);
            attempts++;

            String pollBodyText = execute(normalized,
                    preparePoll(normalized, taskId, secrets), mutableOptions, pollTimeoutMs);
            JsonNode pollBody = parseJson(pollBodyText);
            String rawStatus = nodeText(JsonPath.read(pollBody, poll.getStatusPath()));
            String status = mappedStatus(poll.getStatusMapping(), rawStatus);

            if ("SUCCESS".equals(status)) {
                Map<String, Object> fields = new LinkedHashMap<>();
                if (poll.getResultFields() != null) {
                    for (Map.Entry<String, String> entry : poll.getResultFields().entrySet()) {
                        fields.put(entry.getKey(),
                                nodeValue(JsonPath.read(pollBody, entry.getValue())));
                    }
                }
                return new PollResult("SUCCESS", fields, taskId);
            }
            if ("FAILURE".equals(status)) {
                String error = nodeText(JsonPath.read(pollBody, poll.getErrorPath()));
                if (error == null || error.isBlank()) {
                    error = "服务返回失败状态 " + rawStatus;
                }
                throw new WebToolException("任务执行失败：" + error);
            }
            // RUNNING / PENDING / 未知状态 → 继续轮询
        }
    }

    /**
     * 通用映射入口：同步描述符返回 {@code response.fields}；异步描述符返回轮询结果。
     *
     * <p>这是 IMAGE / VIDEO 描述符表达「同步直出」与「异步轮询」的统一入口，
     * 不改变 SEARCH / FETCH 的既有行为。</p>
     */
    public Map<String, Object> executeAndMap(IntegrationDescriptor descriptor,
                                             Map<String, Object> args,
                                             Map<String, String> secrets,
                                             Map<String, Object> options) throws WebToolException {
        IntegrationDescriptor normalized = validator.normalize(descriptor);
        if (normalized == null) {
            throw new WebToolException("描述符不能为空");
        }
        if (normalized.getPoll() != null) {
            return executeWithPoll(normalized, args, secrets, options).fields();
        }
        String bodyText = execute(normalized, prepare(normalized, args, secrets), options);
        return mapFields(normalized, parseJson(bodyText));
    }

    // ------------------------------------------------------------------
    // 映射
    // ------------------------------------------------------------------

    /**
     * 按 {@code response.fields} 映射响应根节点（缺失字段为 null）。
     */
    public Map<String, Object> mapFields(IntegrationDescriptor descriptor, JsonNode body) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (descriptor == null || descriptor.getResponse() == null
                || descriptor.getResponse().getFields() == null) {
            return result;
        }
        for (Map.Entry<String, String> entry : descriptor.getResponse().getFields().entrySet()) {
            result.put(entry.getKey(), nodeValue(JsonPath.read(body, entry.getValue())));
        }
        return result;
    }

    /**
     * SEARCH 响应映射；空/缺失 resultsPath 返回空列表，绝不报错。
     */
    public List<WebSearchResult> mapSearch(IntegrationDescriptor descriptor, JsonNode body) {
        if (descriptor == null || body == null || descriptor.getResponse() == null
                || descriptor.getResponse().getResultsPath() == null
                || descriptor.getResponse().getResultsPath().isBlank()) {
            return List.of();
        }
        JsonNode array = JsonPath.read(body, descriptor.getResponse().getResultsPath());
        if (array == null || !array.isArray()) {
            return List.of();
        }
        Map<String, String> fields = descriptor.getResponse().getFields();
        if (fields == null) {
            fields = Map.of();
        }
        List<WebSearchResult> results = new ArrayList<>();
        for (JsonNode element : array) {
            if (element == null || !element.isObject()) {
                continue;
            }
            results.add(new WebSearchResult(
                    textAt(element, fields.get("title")),
                    textAt(element, fields.get("url")),
                    textAt(element, fields.get("snippet")),
                    textAt(element, fields.get("summary")),
                    textAt(element, fields.get("content")),
                    textAt(element, fields.get("siteName")),
                    textAt(element, fields.get("date")),
                    nodeValue(JsonPath.read(element, fields.get("authority"))),
                    toDouble(nodeValue(JsonPath.read(element, fields.get("score"))))));
        }
        return results;
    }

    /**
     * FETCH 响应映射：按 text/content/body、textPath、整段 body 依次取正文并截断。
     */
    public WebFetchResult mapFetch(IntegrationDescriptor descriptor, JsonNode body,
                                   String requestedUrl, int maxChars) {
        String text = null;
        IntegrationDescriptor.ResponseSpec response =
                descriptor == null ? null : descriptor.getResponse();
        if (response != null && response.getFields() != null) {
            for (String key : List.of("text", "content", "body")) {
                String path = response.getFields().get(key);
                if (path != null && !path.isBlank()) {
                    text = textAt(body, path);
                    if (text != null && !text.isEmpty()) {
                        break;
                    }
                }
            }
        }
        if ((text == null || text.isEmpty()) && response != null
                && response.getTextPath() != null && !response.getTextPath().isBlank()) {
            text = textAt(body, response.getTextPath());
        }
        if (text == null && body != null) {
            text = body.isTextual() ? body.asText() : body.toString();
        }
        if (text == null) {
            text = "";
        }
        boolean truncated = maxChars > 0 && text.length() > maxChars;
        if (truncated) {
            text = text.substring(0, maxChars);
        }
        return new WebFetchResult(requestedUrl, 200, "declarative", truncated,
                text.length(), text, descriptor == null ? null : descriptor.getId());
    }

    // ------------------------------------------------------------------
    // DNS 钉扎（包内可见，供测试直接验证）
    // ------------------------------------------------------------------

    /**
     * 构造只返回已校验地址的 {@link Dns}，避免连接阶段二次解析（TOCTOU）。
     */
    static Dns pinnedDns(String host, List<InetAddress> addresses) {
        List<InetAddress> pinned = addresses == null ? List.of() : List.copyOf(addresses);
        String expected = normalizeDnsHost(host);
        return hostname -> {
            if (pinned.isEmpty() || !expected.equals(normalizeDnsHost(hostname))) {
                throw new UnknownHostException("DNS 钉扎拒绝解析：" + hostname);
            }
            return pinned;
        };
    }

    private static String normalizeDnsHost(String host) {
        if (host == null) {
            return "";
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        while (value.endsWith(".") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    // ------------------------------------------------------------------
    // 内部：请求构建
    // ------------------------------------------------------------------

    private static final class SubstitutionContext {
        private final Map<String, Object> args;
        private final Map<String, String> secrets;
        private final String taskId;
        private final boolean preview;
        private final Set<String> warnings = new LinkedHashSet<>();

        private SubstitutionContext(Map<String, Object> args, Map<String, String> secrets,
                                    String taskId, boolean preview) {
            this.args = args == null ? Map.of() : args;
            this.secrets = secrets == null ? Map.of() : secrets;
            this.taskId = taskId;
            this.preview = preview;
        }
    }

    private Map<String, Object> resolveArguments(List<IntegrationDescriptor.ArgumentSpec> specs,
                                                 Map<String, Object> raw)
            throws WebToolException {
        Map<String, Object> values = new LinkedHashMap<>();
        if (specs == null) {
            return values;
        }
        for (IntegrationDescriptor.ArgumentSpec spec : specs) {
            if (spec == null || spec.getName() == null) {
                continue;
            }
            Object provided = raw == null ? null : raw.get(spec.getName());
            if (provided != null) {
                values.put(spec.getName(), coerce(spec, provided));
            } else if (spec.getDefaultValue() != null) {
                values.put(spec.getName(), coerce(spec, spec.getDefaultValue()));
            } else if (spec.isRequired()) {
                String description = spec.getDescription() == null
                        ? "" : "（" + spec.getDescription() + "）";
                throw new WebToolException("缺少必填参数：" + spec.getName() + description);
            }
        }
        return values;
    }

    private Object coerce(IntegrationDescriptor.ArgumentSpec spec, Object value)
            throws WebToolException {
        String type = spec.getType() == null ? "string" : spec.getType();
        Object coerced;
        try {
            coerced = switch (type) {
                case "string" -> value instanceof String s ? s : String.valueOf(value);
                case "integer" -> {
                    long number = value instanceof Number n ? n.longValue()
                            : Long.parseLong(String.valueOf(value).trim());
                    yield number;
                }
                case "number" -> value instanceof Number n ? n.doubleValue()
                        : Double.parseDouble(String.valueOf(value).trim());
                case "boolean" -> value instanceof Boolean b ? b
                        : Boolean.parseBoolean(String.valueOf(value).trim());
                default -> throw new WebToolException("参数 " + spec.getName()
                        + " 的类型不受支持：" + type);
            };
        } catch (NumberFormatException e) {
            throw new WebToolException("参数 " + spec.getName() + " 的类型应为 " + type);
        }
        if (coerced instanceof Number number) {
            double numeric = number.doubleValue();
            if (spec.getMinimum() != null && numeric < spec.getMinimum()) {
                throw new WebToolException("参数 " + spec.getName()
                        + " 不能小于 " + spec.getMinimum());
            }
            if (spec.getMaximum() != null && numeric > spec.getMaximum()) {
                throw new WebToolException("参数 " + spec.getName()
                        + " 不能大于 " + spec.getMaximum());
            }
        }
        return coerced;
    }

    private Object resolveToken(String token, SubstitutionContext ctx) throws WebToolException {
        if (token.startsWith("arg.")) {
            return ctx.args.get(token.substring(4));
        }
        if (token.startsWith("secret.")) {
            return secretValue(token.substring(7), ctx);
        }
        if ("taskId".equals(token)) {
            if (ctx.taskId == null) {
                throw new WebToolException("占位符 {taskId} 缺少任务 ID");
            }
            return ctx.taskId;
        }
        throw new WebToolException("未知占位符 {" + token + "}");
    }

    private String secretValue(String name, SubstitutionContext ctx) throws WebToolException {
        String value = ctx.secrets.get(name);
        if (value == null || value.isBlank()) {
            if (ctx.preview) {
                ctx.warnings.add("未填写密钥 " + name + "，预览中以 *** 代替");
                return "***";
            }
            throw new WebToolException("缺少密钥 " + name + "，请先在网络工具设置中填写");
        }
        return value;
    }

    private String substituteText(String template, SubstitutionContext ctx)
            throws WebToolException {
        if (template == null || template.isEmpty()) {
            return template;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            Object value = resolveToken(matcher.group(1).trim(), ctx);
            matcher.appendReplacement(buffer,
                    Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private JsonNode substituteNode(JsonNode node, SubstitutionContext ctx)
            throws WebToolException {
        if (node == null || node.isNull()) {
            return NullNode.getInstance();
        }
        if (node.isTextual()) {
            String text = node.asText();
            Matcher whole = WHOLE_PLACEHOLDER.matcher(text);
            if (whole.matches()) {
                Object value = resolveToken(whole.group(1).trim(), ctx);
                return value == null ? NullNode.getInstance() : MAPPER.valueToTree(value);
            }
            return TextNode.valueOf(substituteText(text, ctx));
        }
        if (node.isObject()) {
            ObjectNode copy = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> iterator = node.fields();
            while (iterator.hasNext()) {
                Map.Entry<String, JsonNode> entry = iterator.next();
                copy.set(entry.getKey(), substituteNode(entry.getValue(), ctx));
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            for (JsonNode child : node) {
                copy.add(substituteNode(child, ctx));
            }
            return copy;
        }
        return node;
    }

    private void applyAuth(IntegrationDescriptor.AuthSpec auth,
                           Map<String, String> headers,
                           List<Map.Entry<String, String>> queryParams,
                           SubstitutionContext ctx,
                           Set<String> sensitiveHeaders) throws WebToolException {
        if (auth == null || auth.getType() == null
                || auth.getType() == IntegrationDescriptor.AuthSpec.Type.NONE) {
            return;
        }
        String secretKey = auth.getSecretKey();
        switch (auth.getType()) {
            case BEARER -> {
                String value = secretValue(secretKey, ctx);
                headers.put("Authorization", "Bearer " + value);
                sensitiveHeaders.add("authorization");
            }
            case HEADER -> {
                String name = isBlank(auth.getHeaderName())
                        ? "Authorization" : auth.getHeaderName().trim();
                headers.put(name, secretValue(secretKey, ctx));
                sensitiveHeaders.add(name.toLowerCase(Locale.ROOT));
            }
            case QUERY -> {
                String name = isBlank(auth.getHeaderName())
                        ? (isBlank(secretKey) ? "api_key" : secretKey)
                        : auth.getHeaderName().trim();
                queryParams.add(Map.entry(name, secretValue(secretKey, ctx)));
            }
            case BASIC -> {
                String user = ctx.secrets.get("user");
                String pass = ctx.secrets.get("pass");
                String raw;
                if (user != null || pass != null) {
                    raw = (user == null ? "" : user) + ":" + (pass == null ? "" : pass);
                } else {
                    String value = secretValue(secretKey, ctx);
                    raw = value.contains(":") ? value : value + ":";
                }
                headers.put("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
                sensitiveHeaders.add("authorization");
            }
            default -> {
                // NONE 已在上面返回
            }
        }
    }

    private String joinUrl(String baseUrl, String path) throws WebToolException {
        String base = baseUrl.trim();
        if (path == null || path.isBlank()) {
            return base;
        }
        String value = path.trim();
        if (value.startsWith("http://") || value.startsWith("https://")) {
            throw new WebToolException("请求路径不允许覆盖 baseUrl 的主机");
        }
        if (base.endsWith("/") && value.startsWith("/")) {
            return base + value.substring(1);
        }
        if (!base.endsWith("/") && !value.startsWith("/") && !value.startsWith("?")) {
            return base + "/" + value;
        }
        return base + value;
    }

    private Request buildRequest(PreparedRequest prepared) throws WebToolException {
        Request.Builder builder = new Request.Builder().url(prepared.url());
        for (Map.Entry<String, String> entry : prepared.headers().entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        String method = prepared.method() == null ? "GET"
                : prepared.method().trim().toUpperCase(Locale.ROOT);
        String body = prepared.body();
        boolean bodyMethod = "POST".equals(method) || "PUT".equals(method)
                || "PATCH".equals(method);
        if (body != null && !body.isBlank()) {
            builder.method(method, RequestBody.create(body, JSON));
        } else if (bodyMethod) {
            builder.method(method, RequestBody.create(new byte[0], null));
        } else {
            builder.method(method, null);
        }
        return builder.build();
    }

    OkHttpClient buildCallClient(IntegrationDescriptor descriptor,
                                 PrivateNetworkPolicy.Assessment assessment,
                                 Long timeoutMsOverride) {
        OkHttpClient.Builder builder = client.newBuilder();
        long timeout = timeoutMsOverride != null
                ? timeoutMsOverride
                : (descriptor.getRequest() == null
                        ? 15000 : descriptor.getRequest().getTimeoutMs());
        builder.callTimeout(Math.max(1000, timeout), TimeUnit.MILLISECONDS);
        if (policy != null && assessment != null && !assessment.addresses().isEmpty()) {
            builder.dns(pinnedDns(assessment.host(), assessment.addresses()));
        }
        return builder.build();
    }

    // ------------------------------------------------------------------
    // 内部：有界缓存
    // ------------------------------------------------------------------

    /**
     * 缓存键：描述符 + 实际 URL/body + 认证身份摘要。
     *
     * <p>认证身份取排序后请求头的 SHA-256（含 Authorization 等敏感头），
     * 不同密钥不会互相命中，摘要也不含明文密钥。</p>
     */
    static String cacheKey(IntegrationDescriptor descriptor, PreparedRequest prepared) {
        String id = descriptor == null ? "" : descriptor.getId();
        return id + "|" + prepared.url() + "|"
                + (prepared.body() == null ? "" : prepared.body())
                + "|" + authDigest(prepared.headers());
    }

    /** 对排序后的请求头做 SHA-256；只保留摘要，避免密钥明文进入缓存键。 */
    static String authDigest(Map<String, String> headers) {
        TreeMap<String, String> sorted = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (name != null) {
                    sorted.put(name, value == null ? "" : value);
                }
            });
        }
        StringBuilder canonical = new StringBuilder();
        sorted.forEach((name, value) -> canonical
                .append(name.toLowerCase(Locale.ROOT)).append('\0')
                .append(value).append('\n'));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private synchronized CacheEntry cacheGet(String key) {
        CacheEntry entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtNanos <= nanoTime.getAsLong()) {
            cache.remove(key);
            return null;
        }
        return entry;
    }

    private synchronized void cachePut(String key, String body, long ttlNanos) {
        long now = nanoTime.getAsLong();
        // 写入时清理过期条目，再按插入顺序淘汰最旧条目。
        cache.entrySet().removeIf(entry -> entry.getValue().expiresAtNanos <= now);
        cache.remove(key);
        cache.put(key, new CacheEntry(body, now + ttlNanos));
        Iterator<Map.Entry<String, CacheEntry>> iterator = cache.entrySet().iterator();
        while (cache.size() > MAX_CACHE_ENTRIES && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    synchronized int cacheSize() {
        return cache.size();
    }

    synchronized boolean cacheContains(String key) {
        return cache.containsKey(key);
    }

    /** 测试接缝：按 limiter key 取当前令牌桶（{@code id|public/private}）。 */
    TokenBucket rateLimiterFor(String limiterKey) {
        return rateLimiters.get(limiterKey);
    }

    // ------------------------------------------------------------------
    // 内部：状态码、重试、脱敏
    // ------------------------------------------------------------------

    private WebToolException mapStatusError(IntegrationDescriptor descriptor, int code,
                                            String body, PreparedRequest prepared) {
        String detail = sanitize(errorMessage(body), prepared);
        String message;
        switch (code) {
            case 400 -> message = detail.isBlank()
                    ? "请求参数不合法（HTTP 400）" : "请求参数不合法：" + detail;
            case 401 -> message = "API Key 无效或缺失";
            case 402 -> message = "账号余额不足，请充值后重试";
            case 403 -> message = "请求被安全策略拒绝";
            case 404 -> message = descriptor.getCategory() == IntegrationCategory.FETCH
                    ? "未能获取网页内容（URL 不可用或被站点拦截）"
                    : "请求的接口不存在（404）";
            case 408, 429 -> message = "服务暂时不可用，请稍后重试";
            default -> {
                if (code >= 500) {
                    message = "服务暂时不可用，请稍后重试";
                } else {
                    message = "HTTP " + code + (detail.isBlank() ? "" : "：" + detail);
                }
            }
        }
        return new WebToolException(message, code);
    }

    private String errorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode error = root.path("error");
            String text = firstText(error.path("message"), root.path("message"),
                    error.isTextual() ? error : null, root.path("msg"));
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        } catch (Exception ignored) {
            // 非 JSON 响应 → 回退到截断原文
        }
        String text = body.trim();
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    private static String firstText(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            if (node != null && node.isTextual() && !node.asText().isBlank()) {
                return node.asText();
            }
        }
        return null;
    }

    private boolean isRetryable(IntegrationDescriptor.RetrySpec retry, int code) {
        if (retry == null) {
            return code == 408 || code == 429 || code >= 500;
        }
        if (retry.getNonRetryable() != null && retry.getNonRetryable().contains(code)) {
            return false;
        }
        if (retry.getRetryable() != null) {
            return retry.getRetryable().contains(code);
        }
        return code == 408 || code == 429 || code >= 500;
    }

    private void backoff(List<Long> backoffMs, int attempt) throws WebToolException {
        long delay = 500L;
        if (backoffMs != null && !backoffMs.isEmpty()) {
            delay = backoffMs.get(Math.min(attempt - 1, backoffMs.size() - 1));
        }
        if (delay <= 0) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebToolException("请求被中断", e);
        }
    }

    private byte[] readBody(Response response) throws IOException, WebToolException {
        ResponseBody responseBody = response.body();
        if (responseBody == null) {
            return new byte[0];
        }
        try (InputStream in = responseBody.byteStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_BODY_BYTES) {
                    throw new WebToolException("响应体超过 2MB 上限，已中止读取", 502);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static Charset charsetOf(ResponseBody body) {
        try {
            MediaType contentType = body == null ? null : body.contentType();
            if (contentType != null && contentType.charset() != null) {
                return contentType.charset();
            }
        } catch (RuntimeException ignored) {
            // 非法 charset 回退 UTF-8
        }
        return StandardCharsets.UTF_8;
    }

    private Map<String, String> redactHeaders(Map<String, String> headers,
                                              List<String> secretValues,
                                              Set<String> sensitiveHeaders) {
        Map<String, String> redacted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String value = entry.getValue();
            String masked = maskText(value, secretValues);
            boolean sensitive = entry.getKey() != null
                    && sensitiveHeaders.contains(entry.getKey().toLowerCase(Locale.ROOT));
            if (sensitive && masked != null && masked.equals(value) && !value.isBlank()
                    && !"***".equals(value)) {
                masked = value.regionMatches(true, 0, "Bearer ", 0, 7)
                        ? "Bearer ***" : "***";
            }
            redacted.put(entry.getKey(), masked);
        }
        return redacted;
    }

    private Object redactBody(String body, List<String> secretValues) throws WebToolException {
        if (body == null) {
            return null;
        }
        String masked = maskText(body, secretValues);
        if (bodyIsJsonText(body)) {
            try {
                JsonNode node = MAPPER.readTree(masked);
                return MAPPER.convertValue(node, Object.class);
            } catch (Exception ignored) {
                return masked;
            }
        }
        return masked;
    }

    private static boolean bodyIsJsonText(String body) {
        if (body == null) {
            return false;
        }
        String trimmed = body.trim();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    private static String maskText(String text, List<String> secretValues) {
        if (text == null || secretValues == null || secretValues.isEmpty()) {
            return text;
        }
        String masked = text;
        for (String secret : secretValues) {
            if (secret != null && !secret.isBlank()) {
                masked = masked.replace(secret, "***");
            }
        }
        return masked;
    }

    private static List<String> secretValues(Map<String, String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String value : secrets.values()) {
            if (value != null && !value.isBlank()) {
                values.add(value);
            }
        }
        return values;
    }

    private String sanitize(String message, PreparedRequest prepared) {
        String result = message == null ? "" : message;
        if (prepared != null && prepared.headers() != null) {
            for (Map.Entry<String, String> entry : prepared.headers().entrySet()) {
                String name = entry.getKey() == null
                        ? "" : entry.getKey().toLowerCase(Locale.ROOT);
                String value = entry.getValue();
                if (value == null || value.isBlank()) {
                    continue;
                }
                boolean sensitive = name.contains("auth") || name.contains("key")
                        || name.contains("token") || name.contains("secret");
                if (!sensitive) {
                    continue;
                }
                String token = value.regionMatches(true, 0, "Bearer ", 0, 7)
                        ? value.substring(7).trim() : value.trim();
                if (token.length() >= 6) {
                    result = result.replace(token, "***");
                }
            }
        }
        result = result.replaceAll("(?i)sk-[A-Za-z0-9_-]{6,}", "***");
        result = result.replaceAll("(?i)(api[_-]?key\\s*[=:]\\s*)[^\\s,}\"']+", "$1***");
        return result;
    }

    // ------------------------------------------------------------------
    // 内部：轮询与映射工具
    // ------------------------------------------------------------------

    private JsonNode parseJson(String body) throws WebToolException {
        try {
            return MAPPER.readTree(body == null ? "" : body);
        } catch (Exception e) {
            throw new WebToolException("响应不是合法 JSON：" + e.getMessage());
        }
    }

    private String mappedStatus(Map<String, String> mapping, String rawStatus) {
        if (mapping == null || rawStatus == null) {
            return null;
        }
        String direct = mapping.get(rawStatus);
        if (direct != null) {
            return direct;
        }
        String upper = rawStatus.trim().toUpperCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            if (entry.getKey() != null
                    && entry.getKey().trim().toUpperCase(Locale.ROOT).equals(upper)) {
                return entry.getValue() == null ? null
                        : entry.getValue().trim().toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    private void sleepPoll(long intervalMs) throws WebToolException {
        try {
            Thread.sleep(intervalMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebToolException("轮询被中断", e);
        }
    }

    private WebToolException pollTimeout(int attempts, long elapsedMs, String reason) {
        return new WebToolException("任务轮询超时（" + reason + "，已等待 "
                + (elapsedMs / 1000) + " 秒 / " + attempts + " 次）");
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private String textAt(JsonNode root, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String text = nodeText(JsonPath.read(root, path));
        return text == null || text.isEmpty() ? null : text;
    }

    private static String nodeText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isValueNode()) {
            return node.asText();
        }
        return node.toString();
    }

    private static Object nodeValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            if (node.canConvertToInt()) {
                return node.intValue();
            }
            return node.longValue();
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        return MAPPER.convertValue(node, Object.class);
    }

    private static Double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static Object option(Map<String, Object> options, String key) {
        return options == null ? null : options.get(key);
    }

    private static boolean cacheEnabled(Map<String, Object> options) {
        Object value = option(options, "cache");
        return !(value instanceof Boolean flag) || flag;
    }

    private static String privateConfirmation(Map<String, Object> options) {
        Object value = option(options, "privateConfirmation");
        if (value == null) {
            return null;
        }
        return String.valueOf(value).trim().toUpperCase(Locale.ROOT);
    }

    private static void markConfirmationRecorded(Map<String, Object> options) {
        if (options == null) {
            return;
        }
        try {
            options.put("_confirmationRecorded", Boolean.TRUE);
        } catch (UnsupportedOperationException ignored) {
            // 调用方传入不可变 Map：由调用方自行保证不重复确认
        }
    }

    private record CacheEntry(String body, long expiresAtNanos) {
    }
}
