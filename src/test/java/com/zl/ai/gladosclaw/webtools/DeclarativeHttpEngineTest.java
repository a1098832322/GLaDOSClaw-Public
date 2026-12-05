package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeclarativeHttpEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String baseUrl;
    private final AtomicInteger requests = new AtomicInteger();
    private DeclarativeHttpEngine engine;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        engine = new DeclarativeHttpEngine(null, null);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 干跑 / 参数
    // ------------------------------------------------------------------

    @Test
    void dryRunUsesTypedSubstitutionsAndMasksSecrets() throws Exception {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        Map<String, Object> args = searchArgs();

        PreparedRequest prepared = engine.prepare(descriptor, args,
                Map.of("apiKey", "sk-secret-123"));

        assertEquals("POST", prepared.method());
        assertEquals("https://api.deepseek.com/v1/tools/search", prepared.url());
        JsonNode body = MAPPER.readTree(prepared.body());
        assertTrue(body.get("query").isTextual());
        assertTrue(body.get("count").isNumber(), "count 应保持数字类型");
        assertEquals(5, body.get("count").asInt());
        assertFalse(body.get("need_content").asBoolean(), "need_content 应保持布尔类型");
        assertTrue(body.get("need_content").isBoolean());
        assertEquals("q", body.get("ori_question").asText());

        assertEquals("Bearer ***", prepared.redactedHeaders().get("Authorization"));
        assertFalse(prepared.toPreview().toString().contains("sk-secret-123"));
        assertTrue(prepared.warnings().isEmpty());
    }

    @Test
    void preparePreviewWorksWithoutSecretsAndReportsWarnings() throws Exception {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();

        PreparedRequest preview = engine.preparePreview(descriptor, searchArgs(), Map.of());

        assertEquals("Bearer ***", preview.headers().get("Authorization"));
        assertEquals("Bearer ***", preview.redactedHeaders().get("Authorization"));
        assertTrue(preview.warnings().stream()
                .anyMatch(warning -> warning.contains("apiKey")));
        assertFalse(preview.toPreview().toString().contains("sk-"));
    }

    @Test
    void prepareIsStrictAboutMissingSecrets() {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.prepare(descriptor, searchArgs(), Map.of()));
        assertTrue(error.getMessage().contains("密钥"));
    }

    @Test
    void prepareRejectsMissingRequiredArgument() {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.prepare(descriptor, Map.of(), Map.of("apiKey", "k")));
        assertTrue(error.getMessage().contains("query"));
    }

    // ------------------------------------------------------------------
    // 执行 / 状态码
    // ------------------------------------------------------------------

    @Test
    void mapsSearchResponse() throws Exception {
        route("/search", 200, """
                {"results":[{"title":"T1","url":"https://example.com","snippet":"S",
                "summary":"SM","content":"C","site_name":"Site","date":"2026-10-18",
                "authority":3,"rerank_score":0.91}]}
                """);
        IntegrationDescriptor descriptor = searchDescriptor("/search");

        String body = engine.execute(descriptor,
                engine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                Map.of());
        List<WebSearchResult> results = engine.mapSearch(descriptor, MAPPER.readTree(body));

        assertEquals(1, results.size());
        WebSearchResult result = results.get(0);
        assertEquals("T1", result.title());
        assertEquals("https://example.com", result.url());
        assertEquals("Site", result.siteName());
        assertEquals("2026-10-18", result.date());
        assertEquals(3, result.authority());
        assertEquals(0.91, result.score());
        assertEquals(1, requests.get());
    }

    @Test
    void emptyResultsAreNotAnError() throws Exception {
        route("/empty", 200, "{\"results\":[]}");
        IntegrationDescriptor descriptor = searchDescriptor("/empty");

        String body = engine.execute(descriptor,
                engine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                Map.of());

        assertTrue(engine.mapSearch(descriptor, MAPPER.readTree(body)).isEmpty());
        assertTrue(JsonPath.isMissingOrEmptyArray(MAPPER.readTree(body), "$.results"));
    }

    @Test
    void mapsMissingResultsPathToEmptyList() throws Exception {
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        assertTrue(engine.mapSearch(descriptor,
                MAPPER.readTree("{\"unexpected\":true}")).isEmpty());
    }

    @Test
    void unauthorizedIsNotRetried() {
        route("/auth", 401, "{\"error\":{\"message\":\"bad key\"}}");
        IntegrationDescriptor descriptor = searchDescriptor("/auth");

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.execute(descriptor,
                        engine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                        Map.of()));

        assertEquals("API Key 无效或缺失", error.getMessage());
        assertEquals(401, error.getHttpStatus());
        assertEquals(1, requests.get());
    }

    @Test
    void badRequestMapsReadableMessageAndStripsSecrets() {
        route("/bad", 400,
                "{\"error\":{\"message\":\"bad key sk-secret-123\"}}");
        IntegrationDescriptor descriptor = searchDescriptor("/bad");

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.execute(descriptor,
                        engine.prepare(descriptor, searchArgs(),
                                Map.of("apiKey", "sk-secret-123")),
                        Map.of()));

        assertTrue(error.getMessage().startsWith("请求参数不合法"));
        assertFalse(error.getMessage().contains("sk-secret-123"));
        assertEquals(1, requests.get());
    }

    @Test
    void retriesServerErrorsUntilMaxAttempts() {
        route("/fail", 500, "{}");
        IntegrationDescriptor descriptor = searchDescriptor("/fail");
        descriptor.getRetry().setMaxAttempts(2);
        descriptor.getRetry().setBackoffMs(List.of(10L));

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.execute(descriptor,
                        engine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                        Map.of()));

        assertEquals("服务暂时不可用，请稍后重试", error.getMessage());
        assertEquals(2, requests.get());
    }

    @Test
    void doesNotFollowRedirects() {
        server.createContext("/redirect", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Location", baseUrl + "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        route("/target", 200, "{}");
        IntegrationDescriptor descriptor = searchDescriptor("/redirect");

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.execute(descriptor,
                        engine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                        Map.of()));

        assertTrue(error.getMessage().contains("不允许重定向"));
        assertTrue(error.getMessage().contains("302"));
        assertEquals(1, requests.get(), "不应请求重定向目标");
    }

    @Test
    void cachesIdenticalSearchRequests() throws Exception {
        route("/search", 200, "{\"results\":[{\"title\":\"T\",\"url\":\"u\"}]}");
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        PreparedRequest prepared = engine.prepare(descriptor, searchArgs(),
                Map.of("apiKey", "sk-1"));

        engine.execute(descriptor, prepared, Map.of());
        engine.execute(descriptor, prepared, Map.of());

        assertEquals(1, requests.get(), "60 秒内相同查询应命中缓存");
    }

    @Test
    void eachRetryAttemptConsumesRateLimitToken() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        DeclarativeHttpEngine limitedEngine =
                new DeclarativeHttpEngine(null, null, null, clock::get);
        route("/rate-limited-fail", 500, "{}");
        IntegrationDescriptor descriptor = searchDescriptor("/rate-limited-fail");
        descriptor.setId("rate-limited-search");
        descriptor.getRateLimit().setQps(1);
        descriptor.getRateLimit().setBurst(10);
        descriptor.getRetry().setMaxAttempts(3);
        descriptor.getRetry().setBackoffMs(List.of(1L));

        assertThrows(WebToolException.class, () -> limitedEngine.execute(descriptor,
                limitedEngine.prepare(descriptor, searchArgs(), Map.of("apiKey", "sk-1")),
                Map.of()));

        assertEquals(3, requests.get(), "3 次物理尝试");
        TokenBucket bucket = limitedEngine.rateLimiterFor("rate-limited-search|public");
        assertNotNull(bucket);
        assertEquals(7.0, bucket.availableTokens(), 1e-6,
                "每次重试都必须消耗一个令牌（10 - 3 = 7）");
    }

    @Test
    void cacheDoesNotShareEntriesAcrossAuthorizationIdentities() throws Exception {
        route("/search", 200, "{\"results\":[{\"title\":\"T\",\"url\":\"u\"}]}");
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        PreparedRequest keyOne = engine.prepare(descriptor, searchArgs(),
                Map.of("apiKey", "sk-1"));
        PreparedRequest keyTwo = engine.prepare(descriptor, searchArgs(),
                Map.of("apiKey", "sk-2"));

        engine.execute(descriptor, keyOne, Map.of());
        engine.execute(descriptor, keyOne, Map.of());
        assertEquals(1, requests.get(), "同一 Authorization 应命中缓存");

        engine.execute(descriptor, keyTwo, Map.of());
        assertEquals(2, requests.get(), "不同 Authorization 不得复用彼此缓存");
    }

    @Test
    void cacheIsBoundedAndEvictsOldestInsertion() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        DeclarativeHttpEngine limitedEngine =
                new DeclarativeHttpEngine(null, null, null, clock::get);
        route("/search", 200, "{\"results\":[]}");
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        descriptor.getRateLimit().setQps(10_000);
        descriptor.getRateLimit().setBurst(10_000);

        String firstKey = null;
        String lastKey = null;
        for (int i = 0; i <= DeclarativeHttpEngine.MAX_CACHE_ENTRIES; i++) {
            Map<String, Object> args = searchArgs();
            args.put("query", "query-" + i);
            PreparedRequest prepared = limitedEngine.prepare(descriptor, args,
                    Map.of("apiKey", "sk-1"));
            String key = DeclarativeHttpEngine.cacheKey(descriptor, prepared);
            if (i == 0) {
                firstKey = key;
            }
            lastKey = key;
            limitedEngine.execute(descriptor, prepared, Map.of());
        }

        assertEquals(DeclarativeHttpEngine.MAX_CACHE_ENTRIES + 1, requests.get());
        assertEquals(DeclarativeHttpEngine.MAX_CACHE_ENTRIES, limitedEngine.cacheSize());
        assertFalse(limitedEngine.cacheContains(firstKey), "最旧条目应被淘汰");
        assertTrue(limitedEngine.cacheContains(lastKey), "最新条目应保留");
    }

    @Test
    void expiredCacheEntryIsRemovedAndRefetched() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        DeclarativeHttpEngine limitedEngine =
                new DeclarativeHttpEngine(null, null, null, clock::get);
        route("/search", 200, "{\"results\":[]}");
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        descriptor.getCache().setTtlSeconds(60);
        PreparedRequest prepared = limitedEngine.prepare(descriptor, searchArgs(),
                Map.of("apiKey", "sk-1"));

        limitedEngine.execute(descriptor, prepared, Map.of());
        assertEquals(1, requests.get());

        clock.addAndGet(TimeUnit.SECONDS.toNanos(61));
        limitedEngine.execute(descriptor, prepared, Map.of());
        assertEquals(2, requests.get(), "TTL 过期后必须重新请求");
        assertEquals(1, limitedEngine.cacheSize(), "过期条目应被清理");
    }

    @Test
    void pollRequestTimeoutCanOverrideMainRequestTimeout() {
        IntegrationDescriptor descriptor = pollDescriptor();
        descriptor.getRequest().setTimeoutMs(15_000);
        descriptor.getPoll().getRequest().setTimeoutMs(4_321);

        assertEquals(15_000, engine.buildCallClient(descriptor, null, null)
                .callTimeoutMillis());
        assertEquals(4_321, engine.buildCallClient(descriptor, null,
                descriptor.getPoll().getRequest().getTimeoutMs()).callTimeoutMillis());
    }

    @Test
    void mapsFetchAndTruncates() throws Exception {
        String content = "x".repeat(100);
        route("/fetch", 200, "{\"content\":\"" + content + "\"}");
        IntegrationDescriptor descriptor = fetchDescriptor("/fetch");

        String body = engine.execute(descriptor,
                engine.prepare(descriptor, Map.of("url", "https://example.com"),
                        Map.of("apiKey", "sk-1")),
                Map.of());
        WebFetchResult result = engine.mapFetch(descriptor, MAPPER.readTree(body),
                "https://example.com", 10);

        assertTrue(result.truncated());
        assertEquals(10, result.length());
        assertEquals(10, result.text().length());
        assertEquals("declarative", result.extractor());
        assertEquals(Set.of("url", "status", "extractor", "truncated", "length", "text"),
                result.toMap().keySet());
    }

    // ------------------------------------------------------------------
    // 轮询 / 通用映射
    // ------------------------------------------------------------------

    @Test
    void pollSuccessReturnsMappedFields() throws Exception {
        route("/submit", 200, "{\"task_id\":\"t-1\"}");
        route("/poll/t-1", 200, """
                {"status":"SUCCEEDED","result":{"image_url":"https://img/x.png"}}
                """);
        IntegrationDescriptor descriptor = pollDescriptor();

        PollResult result = engine.executeWithPoll(descriptor, Map.of(), Map.of(), Map.of());

        assertEquals("SUCCESS", result.status());
        assertEquals("t-1", result.taskId());
        assertEquals("https://img/x.png", result.fields().get("url"));
    }

    @Test
    void pollTimeoutGivesReadableError() {
        route("/submit", 200, "{\"task_id\":\"t-2\"}");
        route("/poll/t-2", 200, "{\"status\":\"PENDING\"}");
        IntegrationDescriptor descriptor = pollDescriptor();
        descriptor.getPoll().setIntervalMs(20);
        descriptor.getPoll().setMaxWaitMs(120);
        descriptor.getPoll().setMaxAttempts(100);

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.executeWithPoll(descriptor, Map.of(), Map.of(), Map.of()));

        assertTrue(error.getMessage().contains("轮询超时"));
    }

    @Test
    void pollFailureUsesErrorPath() {
        route("/submit", 200, "{\"task_id\":\"t-3\"}");
        route("/poll/t-3", 200,
                "{\"status\":\"FAILED\",\"error\":{\"message\":\"内容不合规\"}}");
        IntegrationDescriptor descriptor = pollDescriptor();

        WebToolException error = assertThrows(WebToolException.class,
                () -> engine.executeWithPoll(descriptor, Map.of(), Map.of(), Map.of()));

        assertTrue(error.getMessage().contains("任务执行失败"));
        assertTrue(error.getMessage().contains("内容不合规"));
    }

    @Test
    void executeAndMapHandlesSyncImageDescriptor() throws Exception {
        route("/image", 200, "{\"image_url\":\"https://img/sync.png\"}");
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("sync-image");
        descriptor.setDisplayName("Sync Image");
        descriptor.setCategory(IntegrationCategory.IMAGE);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("POST");
        request.setBaseUrl(baseUrl);
        request.setPath("/image");
        request.setBody(new LinkedHashMap<>());
        descriptor.setRequest(request);
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("url", "$.image_url");
        descriptor.setResponse(response);
        descriptor.getRateLimit().setQps(100);
        descriptor.getRateLimit().setBurst(100);

        Map<String, Object> fields = engine.executeAndMap(descriptor, Map.of(), Map.of(), Map.of());

        assertEquals("https://img/sync.png", fields.get("url"));
    }

    @Test
    void mapFieldsReturnsNullForMissingFields() throws Exception {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("url", "$.image_url");
        response.getFields().put("missing", "$.nope");
        descriptor.setResponse(response);

        Map<String, Object> fields = engine.mapFields(descriptor,
                MAPPER.readTree("{\"image_url\":\"https://img/x.png\"}"));

        assertEquals("https://img/x.png", fields.get("url"));
        assertTrue(fields.containsKey("missing"));
        assertEquals(null, fields.get("missing"));
    }

    // ------------------------------------------------------------------
    // 内网策略 / DNS 钉扎
    // ------------------------------------------------------------------

    @Test
    void loopbackNeedsConfirmationExceptionWith409() {
        route("/search", 200, "{\"results\":[]}");
        Config config = new Config();
        config.getTools().getWeb().getAllowPrivateNetwork().setEnabled(false);
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, () -> {},
                new PrivateNetworkAudit(tempDir));
        DeclarativeHttpEngine privateEngine = new DeclarativeHttpEngine(policy,
                new PrivateNetworkAudit(tempDir));
        IntegrationDescriptor descriptor = searchDescriptor("/search");
        PreparedRequest prepared;
        try {
            prepared = privateEngine.prepare(descriptor, searchArgs(),
                    Map.of("apiKey", "sk-1"));
        } catch (WebToolException e) {
            throw new AssertionError(e);
        }

        PrivateNetworkConfirmationRequiredException error = assertThrows(
                PrivateNetworkConfirmationRequiredException.class,
                () -> privateEngine.execute(descriptor, prepared, Map.of()));

        assertEquals(409, error.getHttpStatus());
        assertEquals(descriptor.getId(), error.getDescriptorId());
        assertNotNull(error.getAssessment());
        assertEquals(PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION,
                error.getAssessment().decision());
        assertEquals(0, requests.get());

        Map<String, Object> options = new HashMap<>();
        options.put("privateConfirmation", "ONCE");
        try {
            privateEngine.execute(descriptor, prepared, options);
        } catch (WebToolException e) {
            throw new AssertionError("ONCE 确认后应成功执行：" + e.getMessage(), e);
        }
        assertEquals(1, requests.get(), "ONCE 确认后应真正发出请求");
    }

    @Test
    void pinnedDnsOnlyResolvesAssessedAddresses() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        Dns dns = DeclarativeHttpEngine.pinnedDns("example.com", List.of(loopback));

        assertEquals(List.of(loopback), dns.lookup("EXAMPLE.COM."));
        assertThrows(UnknownHostException.class, () -> dns.lookup("evil.example.com"));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private Map<String, Object> searchArgs() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("query", "DeepSeek V4");
        args.put("count", 5);
        args.put("needContent", false);
        args.put("oriQuestion", "q");
        return args;
    }

    private IntegrationDescriptor searchDescriptor(String path) {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
        descriptor.getRequest().setBaseUrl(baseUrl);
        descriptor.getRequest().setPath(path);
        descriptor.getRateLimit().setQps(100);
        descriptor.getRateLimit().setBurst(100);
        return descriptor;
    }

    private IntegrationDescriptor fetchDescriptor(String path) {
        IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekFetch();
        descriptor.getRequest().setBaseUrl(baseUrl);
        descriptor.getRequest().setPath(path);
        descriptor.getRateLimit().setQps(100);
        descriptor.getRateLimit().setBurst(100);
        return descriptor;
    }

    private IntegrationDescriptor pollDescriptor() {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("async-image");
        descriptor.setDisplayName("Async Image");
        descriptor.setCategory(IntegrationCategory.IMAGE);

        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("POST");
        request.setBaseUrl(baseUrl);
        request.setPath("/submit");
        request.setBody(new LinkedHashMap<>());
        descriptor.setRequest(request);

        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        poll.setTaskIdPath("$.task_id");
        IntegrationDescriptor.RequestSpec pollRequest =
                new IntegrationDescriptor.RequestSpec();
        pollRequest.setMethod("GET");
        pollRequest.setBaseUrl(baseUrl);
        pollRequest.setPath("/poll/{taskId}");
        poll.setRequest(pollRequest);
        poll.setStatusPath("$.status");
        poll.getStatusMapping().put("PENDING", "RUNNING");
        poll.getStatusMapping().put("SUCCEEDED", "SUCCESS");
        poll.getStatusMapping().put("FAILED", "FAILURE");
        poll.getResultFields().put("url", "$.result.image_url");
        poll.setErrorPath("$.error.message");
        poll.setIntervalMs(20);
        poll.setMaxWaitMs(2000);
        poll.setMaxAttempts(20);
        descriptor.setPoll(poll);

        descriptor.getRateLimit().setQps(100);
        descriptor.getRateLimit().setBurst(100);
        return descriptor;
    }

    private void route(String path, int status, String responseBody) {
        server.createContext(path, exchange -> {
            requests.incrementAndGet();
            drain(exchange);
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private static void drain(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
    }
}
