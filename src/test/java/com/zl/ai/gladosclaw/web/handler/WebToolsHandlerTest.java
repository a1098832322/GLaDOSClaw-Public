package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.webtools.ApiIntegrationAnalyzer;
import com.zl.ai.gladosclaw.webtools.DeclarativeHttpEngine;
import com.zl.ai.gladosclaw.webtools.IntegrationCategory;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor;
import com.zl.ai.gladosclaw.webtools.IntegrationStore;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkAudit;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import com.zl.ai.gladosclaw.webtools.SecretStore;
import com.zl.ai.gladosclaw.webtools.WebToolHolder;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link WebToolsHandler} 的 REST 契约测试。
 *
 * <p>全部用例使用临时目录与模拟 {@link HttpExchange}，不联网、不写用户目录。</p>
 */
@DisplayName("WebToolsHandler 测试")
class WebToolsHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private Config config;
    private SecurityMiddleware security;
    private IntegrationStore store;
    private SecretStore secretStore;
    private TestPolicy policy;
    private PrivateNetworkAudit audit;
    private DeclarativeHttpEngine engine;
    private WebToolHolder holder;
    private final AtomicInteger saveCount = new AtomicInteger();
    private WebToolsHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        config = Config.defaultConfig();
        security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        store = new IntegrationStore(tempDir);
        secretStore = new SecretStore(tempDir);
        policy = new TestPolicy(config);
        audit = new PrivateNetworkAudit(tempDir);
        engine = new DeclarativeHttpEngine(policy, audit);
        holder = new WebToolHolder(config, store, secretStore, engine);
        holder.reload();
        handler = new WebToolsHandler(config, security, holder, null, audit,
                saveCount::incrementAndGet);
    }

    // ------------------------------------------------------------------
    // GET 状态
    // ------------------------------------------------------------------

    @Test
    @DisplayName("GET /api/web-tools 返回冻结结构且绝不回显密钥")
    void getStateReturnsFrozenShapeWithoutSecrets() throws Exception {
        config.getTools().getWeb().getSearch().setApiKey("sk-status-secret");
        config.getTools().getWeb().getSearch().setMaxResults(7);
        store.save(searchDescriptor("my-search", "https://api.example.com"));
        holder.reload();

        HttpExchange exchange = mockExchange("GET", "/api/web-tools", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String raw = responseBodyOf(exchange);
        assertFalse(raw.contains("sk-status-secret"), raw);

        JsonNode body = MAPPER.readTree(raw);
        assertEquals("", body.path("search").path("provider").asText());
        assertEquals("brave", body.path("search").path("effectiveProvider").asText());
        assertTrue(body.path("search").path("available").asBoolean());
        assertTrue(body.path("search").path("apiKeyConfigured").asBoolean());
        assertEquals(7, body.path("search").path("maxResults").asInt());

        assertEquals("builtin", body.path("fetch").path("effectiveProvider").asText());
        assertTrue(body.path("fetch").path("allowOnlyPublicUrls").asBoolean());

        assertEquals(4, body.path("providers").path("search").size());
        assertEquals("none", body.path("providers").path("search").get(0).path("id").asText());
        assertEquals("brave", body.path("providers").path("search").get(1).path("id").asText());
        assertEquals("deepseek",
                body.path("providers").path("search").get(2).path("id").asText());
        assertEquals("NONE", body.path("providers").path("search").get(0)
                .path("capabilities").path("querySyntax").path("mode").asText());

        assertEquals(2, body.path("providers").path("fetch").size());
        JsonNode builtin = body.path("providers").path("fetch").get(0);
        assertEquals("builtin", builtin.path("id").asText());
        assertEquals("url", builtin.path("arguments").get(0).path("name").asText());
        assertTrue(builtin.path("arguments").get(0).path("required").asBoolean());

        JsonNode integrations = body.path("integrations");
        assertEquals(1, integrations.size(), "内置接口不进入集成列表");
        assertEquals("my-search", integrations.get(0).path("id").asText());
        assertEquals("SEARCH", integrations.get(0).path("category").asText());
        assertTrue(integrations.get(0).path("builtin").isBoolean());
        assertFalse(integrations.get(0).path("builtin").asBoolean());

        assertTrue(body.path("privateNetwork").path("hosts").isArray());
        assertTrue(body.path("warnings").isArray());
        assertFalse(body.path("analysisAvailable").asBoolean(),
                "默认配置没有可用模型");
        assertFalse(body.path("analysisUnavailableReason").asText().isBlank(),
                "不可用时必须给出可读原因");
    }

    @Test
    @DisplayName("GET /api/web-tools 在模型可用时报告 analysisAvailable")
    void getStateReportsAnalysisAvailable() throws Exception {
        ApiIntegrationAnalyzer analyzer = new ApiIntegrationAnalyzer(
                (system, user) -> "{}", url -> null,
                new ApiIntegrationAnalyzer.ModelInfo("test-model", "test-provider"));
        WebToolsHandler stateHandler = new WebToolsHandler(config, security, holder,
                analyzer, audit, saveCount::incrementAndGet);

        HttpExchange exchange = mockExchange("GET", "/api/web-tools", "");
        stateHandler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        JsonNode body = MAPPER.readTree(responseBodyOf(exchange));
        assertTrue(body.path("analysisAvailable").asBoolean());
        assertTrue(body.path("analysisUnavailableReason").isNull(),
                "可用时原因字段为空");
    }

    // ------------------------------------------------------------------
    // PUT 搜索 / 抓取
    // ------------------------------------------------------------------

    @Test
    @DisplayName("PUT /search 保存 Brave 密钥与参数，响应不含密钥")
    void putSearchSavesBraveKeyWithoutEcho() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/search",
                "{\"provider\":\"brave\",\"maxResults\":9,"
                        + "\"secrets\":{\"apiKey\":\"sk-brave-new\"}}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("\"ok\":true"));
        assertFalse(responseBodyOf(exchange).contains("sk-brave-new"));
        assertEquals("brave", config.getTools().getWeb().getSearch().getProvider());
        assertEquals("sk-brave-new", config.getTools().getWeb().getSearch().getApiKey());
        assertEquals(9, config.getTools().getWeb().getSearch().getMaxResults());
        assertEquals(1, saveCount.get());
        assertTrue(holder.searchAvailable());
    }

    @Test
    @DisplayName("PUT /search 为自定义描述符写入对应集成密钥（大小写不敏感）")
    void putSearchSavesCustomDescriptorSecrets() throws Exception {
        store.save(searchDescriptor("my-search", "https://api.example.com"));

        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/search",
                "{\"provider\":\"MY-SEARCH\","
                        + "\"secrets\":{\"apiKey\":\"sk-custom-secret\"}}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertFalse(responseBodyOf(exchange).contains("sk-custom-secret"));
        assertEquals("sk-custom-secret", secretStore.get("my-search").get("apiKey"));
        assertEquals("MY-SEARCH", config.getTools().getWeb().getSearch().getProvider());
        assertEquals(1, saveCount.get());
    }

    @Test
    @DisplayName("PUT /search 未知提供方返回 400")
    void putSearchRejectsUnknownProvider() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/search",
                "{\"provider\":\"mystery\"}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("未知的网络搜索提供方: mystery"));
    }

    @Test
    @DisplayName("PUT /fetch 为 DeepSeek 写入 deepseek-fetch 密钥")
    void putFetchSavesDeepSeekSecrets() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/fetch",
                "{\"provider\":\"deepseek-fetch\",\"allowOnlyPublicUrls\":false,"
                        + "\"secrets\":{\"apiKey\":\"sk-fetch-secret\"}}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertFalse(responseBodyOf(exchange).contains("sk-fetch-secret"));
        assertEquals("deepseek-fetch",
                config.getTools().getWeb().getFetch().getProvider());
        assertFalse(config.getTools().getWeb().getFetch().isAllowOnlyPublicUrls());
        assertEquals("sk-fetch-secret",
                secretStore.get("deepseek-fetch").get("apiKey"));
        assertEquals(1, saveCount.get());
        assertTrue(holder.fetchAvailable());
    }

    // ------------------------------------------------------------------
    // 内网白名单
    // ------------------------------------------------------------------

    @Test
    @DisplayName("PUT /private-network 接受精确 host:port 与合法 CIDR 并去重")
    void putPrivateNetworkAcceptsValidEntries() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/private-network",
                "{\"enabled\":true,\"hosts\":[\"127.0.0.1:8080\",\"Example.COM:443\","
                        + "\"[::1]:9000\",\"127.0.0.1:8080\"],"
                        + "\"cidrs\":[\"10.0.0.0/8\",\"[::1]/128\"],"
                        + "\"allowResponseToExternalModel\":false}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        JsonNode body = MAPPER.readTree(responseBodyOf(exchange));
        assertTrue(body.path("ok").asBoolean());
        JsonNode hosts = body.path("privateNetwork").path("hosts");
        assertEquals(3, hosts.size());
        assertEquals("127.0.0.1:8080", hosts.get(0).asText());
        assertEquals("example.com:443", hosts.get(1).asText());
        assertEquals("[::1]:9000", hosts.get(2).asText());
        assertEquals(2, body.path("privateNetwork").path("cidrs").size());
        assertFalse(body.path("privateNetwork")
                .path("allowResponseToExternalModel").asBoolean());
        assertTrue(config.getTools().getWeb().getAllowPrivateNetwork().isEnabled());
        assertEquals(1, saveCount.get());
    }

    @Test
    @DisplayName("PUT /private-network 移除白名单条目时写入撤销审计")
    void putPrivateNetworkRevocationIsAudited() throws Exception {
        com.zl.ai.gladosclaw.config.ToolsConfig.PrivateNetworkConfig cfg =
                config.getTools().getWeb().getAllowPrivateNetwork();
        cfg.setEnabled(true);
        cfg.setHosts(new ArrayList<>(List.of("127.0.0.1:8080", "example.com:443")));

        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/private-network",
                "{\"hosts\":[\"127.0.0.1:8080\"]}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(audit.readRecent(10).stream().anyMatch(event ->
                "REVOKE".equals(event.get("type"))
                        && "example.com:443".equals(event.get("hostPort"))));
    }

    @Test
    @DisplayName("PUT /private-network 新增 host/cidr 同样写入审计")
    void putPrivateNetworkAdditionsAreAudited() throws Exception {
        HttpExchange exchange = mockExchange("PUT", "/api/web-tools/private-network",
                "{\"hosts\":[\"127.0.0.1:8080\"],\"cidrs\":[\"10.0.0.0/8\"]}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        List<Map<String, Object>> events = audit.readRecent(10);
        assertTrue(events.stream().anyMatch(event ->
                        "ADD".equals(event.get("type"))
                                && "host".equals(event.get("kind"))
                                && "127.0.0.1:8080".equals(event.get("entry"))),
                events.toString());
        assertTrue(events.stream().anyMatch(event ->
                        "ADD".equals(event.get("type"))
                                && "cidr".equals(event.get("kind"))
                                && "10.0.0.0/8".equals(event.get("entry"))),
                events.toString());
    }

    @Test
    @DisplayName("PUT /private-network 拒绝通配符/协议/缺端口/CIDR 写进 hosts")
    void putPrivateNetworkRejectsInvalidHosts() throws Exception {
        String[] invalid = {
                "http://127.0.0.1:8080",
                "127.0.0.1",
                "127.0.0.1:0",
                "*.example.com:443",
                "10.0.0.0/8",
                "user@example.com:443",
                "127.0.0.1:8080/path"
        };
        for (String entry : invalid) {
            HttpExchange exchange = mockExchange("PUT", "/api/web-tools/private-network",
                    "{\"hosts\":[\"" + entry + "\"]}");
            handler.handle(exchange);
            assertEquals(400, statusOf(exchange), "应拒绝: " + entry);
            assertTrue(responseBodyOf(exchange).contains("非法的内网地址条目"), entry);
        }
        assertTrue(config.getTools().getWeb().getAllowPrivateNetwork()
                .getHosts().isEmpty());
    }

    @Test
    @DisplayName("团队模式下所有变更端点缺少 operator.admin 返回 403")
    void mutatingEndpointsRequireAdminScope() throws Exception {
        config.getGateway().setPassword("secret");
        config.getTeam().setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser guest =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        guest.setRole("guest");
        guest.setEnabled(true);
        config.getTeam().getUsers().put("bob", guest);
        when(security.currentUsername(any())).thenReturn("bob");

        String[][] requests = {
                {"PUT", "/api/web-tools/search", "{}"},
                {"PUT", "/api/web-tools/fetch", "{}"},
                {"PUT", "/api/web-tools/private-network", "{}"},
                {"POST", "/api/web-tools/test", "{}"},
                {"POST", "/api/web-tools/integrations/x/enable", "{}"},
                {"DELETE", "/api/web-tools/integrations/x", ""}
        };
        for (String[] request : requests) {
            HttpExchange exchange = mockExchange(request[0], request[1], request[2]);
            handler.handle(exchange);
            assertEquals(403, statusOf(exchange), request[0] + " " + request[1]);
            assertTrue(responseBodyOf(exchange).contains("缺少 operator.admin"),
                    request[0] + " " + request[1]);
        }
    }

    // ------------------------------------------------------------------
    // 干跑
    // ------------------------------------------------------------------

    @Test
    @DisplayName("POST /dry-run 以 *** 遮蔽未填密钥并给出警告")
    void dryRunRedactsSecretsAndWarns() throws Exception {
        IntegrationDescriptor descriptor =
                searchDescriptor("dry-search", "https://api.example.com");
        descriptor.getRequest().getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        descriptor.setSecrets(List.of("apiKey"));

        HttpExchange exchange = mockExchange("POST", "/api/web-tools/dry-run",
                "{\"descriptor\":" + MAPPER.writeValueAsString(descriptor)
                        + ",\"args\":{\"query\":\"hello\"},\"secrets\":{}}");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String raw = responseBodyOf(exchange);
        assertTrue(raw.contains("***"), raw);
        assertTrue(raw.contains("未填写密钥"), raw);
        assertFalse(raw.contains("sk-"), raw);
        JsonNode body = MAPPER.readTree(raw);
        assertTrue(body.path("ok").asBoolean());
        assertEquals("GET", body.path("request").path("method").asText());
        assertTrue(body.path("request").path("headers")
                .path("Authorization").asText().contains("***"));
        assertTrue(body.path("pollRequest").isNull());
    }

    // ------------------------------------------------------------------
    // 连接测试：内网确认 409
    // ------------------------------------------------------------------

    @Test
    @DisplayName("POST /test 命中回环地址返回 409 确认结构")
    void testPrivateTargetReturnsConflict() throws Exception {
        HttpExchange exchange = mockExchange("POST", "/api/web-tools/test",
                "{\"category\":\"SEARCH\",\"provider\":\"local-search\","
                        + "\"descriptor\":" + MAPPER.writeValueAsString(
                        searchDescriptor("local-search", "http://127.0.0.1:8080"))
                        + ",\"args\":{\"query\":\"hello\"}}");
        handler.handle(exchange);

        assertEquals(409, statusOf(exchange));
        String raw = responseBodyOf(exchange);
        assertFalse(raw.contains("sk-"), raw);
        JsonNode body = MAPPER.readTree(raw);
        assertTrue(body.path("requiresPrivateConfirmation").asBoolean());
        assertEquals("LOOPBACK", body.path("privateAddress").path("type").asText());
        assertEquals("local-search",
                body.path("privateAddress").path("descriptorId").asText());
        assertEquals("127.0.0.1", body.path("privateAddress").path("host").asText());
        assertEquals(8080, body.path("privateAddress").path("port").asInt());
        assertTrue(body.path("model").has("external"));
        assertTrue(body.path("model").has("note"));
    }

    // ------------------------------------------------------------------
    // 连接测试：IMAGE / VIDEO
    // ------------------------------------------------------------------

    @Test
    @DisplayName("POST /test 支持 IMAGE：映射结果脱敏截断后返回")
    void testImageIntegrationReturnsTruncatedMappedPreview() throws Exception {
        String longDataUrl = "data:image/png;base64," + "A".repeat(2500);
        DeclarativeHttpEngine mockEngine = mock(DeclarativeHttpEngine.class);
        when(mockEngine.executeAndMap(any(), any(), any(), any())).thenReturn(Map.of(
                "image", longDataUrl, "status", "succeeded"));
        WebToolHolder mediaHolder =
                new WebToolHolder(config, store, secretStore, mockEngine);
        mediaHolder.reload();
        WebToolsHandler mediaHandler = new WebToolsHandler(config, security, mediaHolder,
                null, audit, saveCount::incrementAndGet);

        String descriptorJson = MAPPER.writeValueAsString(imageDescriptor("my-image"));
        HttpExchange exchange = mockExchange("POST", "/api/web-tools/test",
                "{\"category\":\"IMAGE\",\"provider\":\"my-image\",\"descriptor\":"
                        + descriptorJson + ",\"args\":{\"prompt\":\"一只猫\"}}");
        mediaHandler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        String raw = responseBodyOf(exchange);
        assertFalse(raw.contains(longDataUrl), "不得回显完整长串");
        JsonNode body = MAPPER.readTree(raw);
        assertTrue(body.path("ok").asBoolean());
        assertEquals("IMAGE", body.path("kind").asText());
        assertEquals("my-image", body.path("providerId").asText());
        assertEquals(2, body.path("mappedCount").asInt());
        assertEquals("succeeded", body.path("mapped").path("status").asText());
        String image = body.path("mapped").path("image").asText();
        assertTrue(image.contains("已截断"), image);
        assertTrue(image.length() < longDataUrl.length(), "预览必须短于原始值");
    }

    // ------------------------------------------------------------------
    // 启用集成
    // ------------------------------------------------------------------

    @Test
    @DisplayName("POST /integrations/{id}/enable 无确认返回 409，ALWAYS 后落盘并激活")
    void enableRequiresConfirmationThenActivates() throws Exception {
        String descriptorJson = MAPPER.writeValueAsString(
                searchDescriptor("local-search", "http://127.0.0.1:8080"));

        HttpExchange first = mockExchange("POST",
                "/api/web-tools/integrations/local-search/enable",
                "{\"descriptor\":" + descriptorJson + "}");
        handler.handle(first);
        assertEquals(409, statusOf(first));
        assertTrue(responseBodyOf(first).contains("\"requiresPrivateConfirmation\":true"));
        assertTrue(store.find("local-search").isEmpty());

        HttpExchange second = mockExchange("POST",
                "/api/web-tools/integrations/local-search/enable",
                "{\"descriptor\":" + descriptorJson
                        + ",\"privateConfirmation\":\"ALWAYS\",\"activate\":true}");
        handler.handle(second);

        assertEquals(200, statusOf(second));
        assertTrue(responseBodyOf(second).contains("\"ok\":true"));
        assertTrue(store.find("local-search").isPresent());
        assertEquals("local-search",
                config.getTools().getWeb().getSearch().getProvider());
        assertTrue(config.getTools().getWeb().getAllowPrivateNetwork().getHosts()
                .contains("127.0.0.1:8080"));
        JsonNode body = MAPPER.readTree(responseBodyOf(second));
        assertEquals("local-search", body.path("integrations").get(0).path("id").asText());
        assertTrue(body.path("integrations").get(0).path("activeSearch").asBoolean());
    }

    @Test
    @DisplayName("POST /integrations/{id}/enable 拒绝路径 id 与描述符 id 不一致")
    void enableRejectsIdMismatch() throws Exception {
        String descriptorJson = MAPPER.writeValueAsString(
                searchDescriptor("other-id", "https://api.example.com"));
        HttpExchange exchange = mockExchange("POST",
                "/api/web-tools/integrations/local-search/enable",
                "{\"descriptor\":" + descriptorJson + "}");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("路径中的 id 与描述符 id 不一致"));
    }

    // ------------------------------------------------------------------
    // 删除
    // ------------------------------------------------------------------

    @Test
    @DisplayName("DELETE /integrations/{id} 删除文件并复位当前搜索提供方")
    void deleteIntegrationResetsProvider() throws Exception {
        store.save(searchDescriptor("my-search", "https://api.example.com"));
        config.getTools().getWeb().getSearch().setProvider("my-search");
        holder.reload();

        HttpExchange exchange = mockExchange("DELETE",
                "/api/web-tools/integrations/my-search", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        assertTrue(store.find("my-search").isEmpty());
        assertEquals("none", config.getTools().getWeb().getSearch().getProvider());
        assertEquals(1, saveCount.get());
        assertTrue(responseBodyOf(exchange).contains("\"ok\":true"));
    }

    @Test
    @DisplayName("DELETE /integrations/deepseek-search 拒绝删除内置接口")
    void deleteBuiltinIntegrationRejected() throws Exception {
        HttpExchange exchange = mockExchange("DELETE",
                "/api/web-tools/integrations/deepseek-search", "");
        handler.handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("内置接口不可删除"));
    }

    // ------------------------------------------------------------------
    // AI 分析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("POST /analyze 使用注入模型返回描述符")
    void analyzeReturnsDescriptorWithInjectedModel() throws Exception {
        String modelOutput = "{\"descriptor\":{"
                + "\"id\":\"doc-search\",\"displayName\":\"Doc Search\","
                + "\"request\":{\"method\":\"GET\","
                + "\"baseUrl\":\"https://api.example.com\",\"path\":\"/search\","
                + "\"query\":{\"q\":\"{arg.query}\"}},"
                + "\"arguments\":[{\"name\":\"query\",\"type\":\"string\","
                + "\"required\":true,\"description\":\"搜索词\"}],"
                + "\"response\":{\"resultsPath\":\"$.results\","
                + "\"fields\":{\"title\":\"$.title\",\"url\":\"$.url\"}}},"
                + "\"confidence\":0.9,\"warnings\":[],"
                + "\"fieldConfidence\":{\"title\":0.8},"
                + "\"evidence\":{\"request.baseUrl\":\"api.example.com\"}}";
        ApiIntegrationAnalyzer analyzer = new ApiIntegrationAnalyzer(
                (system, user) -> modelOutput,
                url -> {
                    throw new AssertionError("文本模式不应抓取文档");
                },
                new ApiIntegrationAnalyzer.ModelInfo("test-model", "test-provider"));
        WebToolsHandler analyzeHandler = new WebToolsHandler(config, security, holder,
                analyzer, audit, saveCount::incrementAndGet);

        HttpExchange exchange = mockExchange("POST", "/api/web-tools/analyze",
                "{\"docText\":\"接口文档内容\"}");
        analyzeHandler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        JsonNode body = MAPPER.readTree(responseBodyOf(exchange));
        assertTrue(body.path("ok").asBoolean());
        assertEquals("doc-search", body.path("descriptor").path("id").asText());
        assertEquals("SEARCH", body.path("descriptor").path("category").asText());
        assertEquals("test-model", body.path("model").asText());
        assertEquals("test-provider", body.path("provider").asText());
        assertEquals(0.9, body.path("confidence").asDouble(), 1e-9);
        assertEquals(0.8, body.path("fieldConfidence").path("title").asDouble(), 1e-9);
    }

    @Test
    @DisplayName("POST /analyze 无可用模型返回 503")
    void analyzeWithoutModelReturns503() throws Exception {
        config.getModels().getDefinitions().clear();
        WebToolsHandler analyzeHandler = new WebToolsHandler(config, security, holder,
                null, audit, saveCount::incrementAndGet);

        HttpExchange exchange = mockExchange("POST", "/api/web-tools/analyze",
                "{\"docText\":\"接口文档内容\"}");
        analyzeHandler.handle(exchange);

        assertEquals(503, statusOf(exchange));
        assertTrue(responseBodyOf(exchange).contains("未配置可用于分析的模型"));
    }

    // ------------------------------------------------------------------
    // 审计与路由
    // ------------------------------------------------------------------

    @Test
    @DisplayName("GET /audit 返回最近事件")
    void getAuditReturnsEntries() throws Exception {
        audit.recordConfirmation("local-search", assessment(), true, false);

        HttpExchange exchange = mockExchange("GET", "/api/web-tools/audit?limit=5", "");
        handler.handle(exchange);

        assertEquals(200, statusOf(exchange));
        JsonNode body = MAPPER.readTree(responseBodyOf(exchange));
        assertEquals(1, body.path("entries").size());
        assertEquals("CONFIRM", body.path("entries").get(0).path("type").asText());
        assertEquals("local-search",
                body.path("entries").get(0).path("descriptorId").asText());
    }

    @Test
    @DisplayName("未知路由 404，已知路由错误方法 405，未通过 preCheck 时短路")
    void routingSemantics() throws Exception {
        assertEquals(404, statusOf(handle("GET", "/api/web-tools/unknown")));
        assertEquals(405, statusOf(handle("PUT", "/api/web-tools")));
        assertEquals(405, statusOf(handle("GET", "/api/web-tools/search")));

        SecurityMiddleware denied = mock(SecurityMiddleware.class);
        when(denied.preCheck(any())).thenReturn(false);
        WebToolsHandler deniedHandler = new WebToolsHandler(config, denied, holder,
                null, audit, saveCount::incrementAndGet);
        HttpExchange exchange = mockExchange("GET", "/api/web-tools", "");
        deniedHandler.handle(exchange);
        assertEquals(0, statusOf(exchange), "preCheck 拒绝后不应写响应");
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private HttpExchange handle(String method, String path) throws Exception {
        HttpExchange exchange = mockExchange(method, path, "");
        handler.handle(exchange);
        return exchange;
    }

    private HttpExchange mockExchange(String method, String path, String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        Headers responseHeaders = new Headers();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        int[] statusHolder = new int[]{0};
        try {
            org.mockito.Mockito.doAnswer(invocation -> {
                statusHolder[0] = invocation.getArgument(0);
                return null;
            }).when(exchange).sendResponseHeaders(
                    org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyLong());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        statusByExchange.put(exchange, statusHolder);
        return exchange;
    }

    private final Map<HttpExchange, int[]> statusByExchange = new LinkedHashMap<>();

    private int statusOf(HttpExchange exchange) {
        return statusByExchange.get(exchange)[0];
    }

    private String responseBodyOf(HttpExchange exchange) {
        return ((ByteArrayOutputStream) exchange.getResponseBody())
                .toString(StandardCharsets.UTF_8);
    }

    private static IntegrationDescriptor searchDescriptor(String id, String baseUrl) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId(id);
        descriptor.setDisplayName(id);
        descriptor.setCategory(IntegrationCategory.SEARCH);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl(baseUrl);
        request.setPath("/search");
        IntegrationDescriptor.ArgumentSpec query = new IntegrationDescriptor.ArgumentSpec();
        query.setName("query");
        query.setType("string");
        query.setRequired(true);
        query.setDescription("搜索词");
        request.getQuery().put("q", "{arg.query}");
        descriptor.setRequest(request);
        descriptor.setArguments(new ArrayList<>(List.of(query)));
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.setResultsPath("$.results");
        response.getFields().put("title", "$.title");
        response.getFields().put("url", "$.url");
        descriptor.setResponse(response);
        descriptor.setSecrets(new ArrayList<>());
        return descriptor;
    }

    private static IntegrationDescriptor imageDescriptor(String id) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId(id);
        descriptor.setDisplayName("测试生图");
        descriptor.setCategory(IntegrationCategory.IMAGE);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("POST");
        request.setBaseUrl("https://api.example.com");
        request.setPath("/v1/images");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", "{arg.prompt}");
        request.setBody(body);
        IntegrationDescriptor.ArgumentSpec prompt = new IntegrationDescriptor.ArgumentSpec();
        prompt.setName("prompt");
        prompt.setType("string");
        prompt.setRequired(true);
        prompt.setDescription("生图描述");
        descriptor.setRequest(request);
        descriptor.setArguments(new ArrayList<>(List.of(prompt)));
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("image", "$.data.image");
        response.getFields().put("status", "$.data.status");
        descriptor.setResponse(response);
        descriptor.setSecrets(new ArrayList<>());
        return descriptor;
    }

    private static PrivateNetworkPolicy.Assessment assessment() {
        return new PrivateNetworkPolicy.Assessment("127.0.0.1", 8080,
                "127.0.0.1:8080", PrivateNetworkPolicy.AddressType.LOOPBACK,
                PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION,
                "127.0.0.1:8080", "回环地址", List.of());
    }

    /**
     * 测试策略：不做 DNS；回环地址返回 NEEDS_CONFIRMATION，其余 ALLOW。
     */
    private static final class TestPolicy extends PrivateNetworkPolicy {
        TestPolicy(Config config) {
            super(config, null, null);
        }

        @Override
        public Assessment assess(String url) {
            String host;
            int port;
            try {
                URI uri = URI.create(url);
                host = uri.getHost();
                port = uri.getPort();
                if (port <= 0) {
                    port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
                }
            } catch (RuntimeException e) {
                return new Assessment("", 0, "", AddressType.UNKNOWN,
                        Decision.BLOCKED, "", "无法解析地址", List.of());
            }
            String hostPort = host + ":" + port;
            if ("127.0.0.1".equals(host) || "::1".equals(host)) {
                return new Assessment(host, port, hostPort, AddressType.LOOPBACK,
                        Decision.NEEDS_CONFIRMATION, hostPort, "回环地址", List.of());
            }
            return new Assessment(host, port, hostPort, AddressType.PUBLIC,
                    Decision.ALLOW, hostPort, "公网地址", List.of());
        }

        @Override
        public Assessment assessDescriptor(IntegrationDescriptor descriptor) {
            if (descriptor == null || descriptor.getRequest() == null
                    || descriptor.getRequest().getBaseUrl() == null) {
                return new Assessment("", 0, "", AddressType.UNKNOWN,
                        Decision.ALLOW, "", "未配置请求地址", List.of());
            }
            return assess(descriptor.getRequest().getBaseUrl());
        }
    }
}
