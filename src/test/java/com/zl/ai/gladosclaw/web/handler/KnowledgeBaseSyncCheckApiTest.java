package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseSyncChecker;
import com.zl.ai.gladosclaw.knowledge.SyncCheckScheduler;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KnowledgeBaseHandler 索引同步检查接口")
class KnowledgeBaseSyncCheckApiTest {

    private Config config;
    private KnowledgeBaseHandler handler;

    @BeforeEach
    void setUp() {
        config = new Config();
        KnowledgeBaseConfig kb = config.getKnowledgeBase();
        kb.getStore().setUrl("http://localhost:6333");
        kb.getEmbedding().setBaseUrl("http://localhost:8000/v1");
        kb.getEmbedding().setModel("test-model");

        var adapter = new com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter() {
            @Override public com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreCapabilities capabilities() {
                return new com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreCapabilities(
                        com.zl.ai.gladosclaw.knowledge.adapter.IdKind.UUID,
                        com.zl.ai.gladosclaw.knowledge.adapter.Layout.COLLECTION_PER_KB,
                        com.zl.ai.gladosclaw.knowledge.adapter.NamingRule.lenient(),
                        false, false, false, java.util.Set.of(), false, 100, 100, 65536);
            }
            @Override public void initialize(com.zl.ai.gladosclaw.knowledge.VectorStoreConfig c) {}
            @Override public com.zl.ai.gladosclaw.knowledge.adapter.StoreProbe probe() {
                return com.zl.ai.gladosclaw.knowledge.adapter.StoreProbe.ok(0);
            }
            @Override public com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection ensureCollection(
                    com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection requested) {
                return new com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection(
                        requested.kbId(), requested.physicalName(), requested.namespace(), requested.dimension());
            }
            @Override public void upsert(com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c,
                                         java.util.List<com.zl.ai.gladosclaw.knowledge.VectorRecord> b) {}
            @Override public void delete(com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c,
                                         java.util.Collection<String> ids) {}
            @Override public void drop(com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c) {}
            @Override public java.util.List<com.zl.ai.gladosclaw.knowledge.VectorHit> search(
                    com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c, float[] q, int k,
                    com.zl.ai.gladosclaw.knowledge.adapter.VectorFilter f) { return java.util.List.of(); }
            @Override public java.util.OptionalLong count(
                    com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c) {
                return java.util.OptionalLong.of(0);
            }
            @Override public java.util.Optional<com.zl.ai.gladosclaw.knowledge.VectorRecord> fetch(
                    com.zl.ai.gladosclaw.knowledge.adapter.StoreCollection c, String id) {
                return java.util.Optional.empty();
            }
            @Override public void close() {}
        };

        var holder = new com.zl.ai.gladosclaw.knowledge.VectorStoreHolder(adapter, "fp-api-test");
        var embedding = new com.zl.ai.gladosclaw.knowledge.embedding.EmbeddingProvider() {
            @Override public String protocol() { return "openai-compatible"; }
            @Override public java.util.List<float[]> embed(java.util.List<String> texts) {
                java.util.List<float[]> out = new java.util.ArrayList<>();
                for (int i = 0; i < texts.size(); i++) out.add(new float[]{0f, 0f, 1f});
                return out;
            }
            @Override public int dimension() { return 3; }
            @Override public void validate() {}
        };

        var service = new com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService(kb, holder, embedding);
        var checker = new KnowledgeBaseSyncChecker(service);
        var scheduler = new SyncCheckScheduler(checker, kb.getSyncCheck());

        handler = new KnowledgeBaseHandler(config, new NoopSecurity(config), embedding, service,
                () -> false, scheduler, checker);
    }

    // ---------------- 用例 ----------------

    @Test
    @DisplayName("GET /sync-check 返回默认配置")
    void getSyncCheck_returnsDefaults() throws Exception {
        FakeExchange ex = new FakeExchange("GET", "/api/knowledge-base/sync-check", null);
        handler.handle(ex);
        JsonNode json = WebUtils.MAPPER.readTree(ex.responseBody());

        assertEquals(200, ex.statusCode);
        assertTrue(json.get("enabled").asBoolean());
        assertEquals(24, json.get("intervalValue").asInt());
        assertEquals("HOURS", json.get("intervalUnit").asText());
        assertEquals("24 小时", json.get("intervalLabel").asText());
    }

    @Test
    @DisplayName("PUT /sync-check 以分钟为单位保存，并回显换算结果")
    void putSyncCheck_savesMinutes() throws Exception {
        FakeExchange ex = new FakeExchange("PUT", "/api/knowledge-base/sync-check",
                "{\"enabled\":true,\"intervalValue\":30,\"intervalUnit\":\"MINUTES\"}");
        handler.handle(ex);

        assertEquals(200, ex.statusCode);
        var cfg = config.getKnowledgeBase().getSyncCheck();
        assertEquals(30, cfg.getIntervalValue());
        assertEquals("MINUTES", cfg.getIntervalUnit());
        assertEquals(30 * 60_000L, cfg.intervalMillis());
        assertEquals("30 分钟", cfg.intervalLabel());
    }

    @Test
    @DisplayName("PUT /sync-check 单位非法时返回 400")
    void putSyncCheck_rejectsInvalidUnit() throws Exception {
        FakeExchange ex = new FakeExchange("PUT", "/api/knowledge-base/sync-check",
                "{\"intervalUnit\":\"DAYS\"}");
        handler.handle(ex);

        assertEquals(400, ex.statusCode);
    }

    @Test
    @DisplayName("PUT /sync-check 间隔为负时返回 400")
    void putSyncCheck_rejectsNegativeInterval() throws Exception {
        FakeExchange ex = new FakeExchange("PUT", "/api/knowledge-base/sync-check",
                "{\"intervalValue\":-5}");
        handler.handle(ex);

        assertEquals(400, ex.statusCode);
    }

    @Test
    @DisplayName("PUT /sync-check 间隔为 0 时表示仅手动")
    void putSyncCheck_zeroMeansManualOnly() throws Exception {
        FakeExchange ex = new FakeExchange("PUT", "/api/knowledge-base/sync-check",
                "{\"intervalValue\":0,\"intervalUnit\":\"HOURS\"}");
        handler.handle(ex);

        assertEquals(200, ex.statusCode);
        assertEquals(0L, config.getKnowledgeBase().getSyncCheck().intervalMillis());
        assertEquals("仅手动", config.getKnowledgeBase().getSyncCheck().intervalLabel());
    }

    @Test
    @DisplayName("POST /sync-check/run 返回结构化结果")
    void runSyncCheck_returnsStructuredResult() throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/api/knowledge-base/sync-check/run", "{}");
        handler.handle(ex);

        assertEquals(200, ex.statusCode);
        JsonNode json = WebUtils.MAPPER.readTree(ex.responseBody());
        assertTrue(json.has("healthy"));
        assertTrue(json.has("stats"));
        assertTrue(json.has("issues"));
    }

    @Test
    @DisplayName("不支持的 HTTP 方法返回 405")
    void unsupportedMethod_returns405() throws Exception {
        FakeExchange ex = new FakeExchange("DELETE", "/api/knowledge-base/sync-check", null);
        handler.handle(ex);

        assertEquals(405, ex.statusCode);
    }

    // ---------------- 测试替身 ----------------

    private static class NoopSecurity extends SecurityMiddleware {
        NoopSecurity(Config config) { super(config); }
        @Override public boolean preCheck(HttpExchange exchange) { return true; }
    }

    /** 最小 HttpExchange 实现，只支持本次测试需要的读写。 */
    private static class FakeExchange extends HttpExchange {
        private final String method;
        private final URI uri;
        private final Headers reqHeaders = new Headers();
        private final Headers respHeaders = new Headers();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final InputStream reqBody;
        int statusCode = 0;

        FakeExchange(String method, String path, String requestBody) {
            this.method = method;
            this.uri = URI.create("http://127.0.0.1" + path);
            this.reqBody = new ByteArrayInputStream(
                    (requestBody == null ? "" : requestBody).getBytes(StandardCharsets.UTF_8));
        }

        String responseBody() { return body.toString(StandardCharsets.UTF_8); }

        @Override public Headers getRequestHeaders() { return reqHeaders; }
        @Override public Headers getResponseHeaders() { return respHeaders; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() {}
        @Override public InputStream getRequestBody() { return reqBody; }
        @Override public OutputStream getResponseBody() { return body; }
        @Override public void sendResponseHeaders(int rCode, long responseLength) {
            this.statusCode = rCode;
        }
        @Override public InetSocketAddress getRemoteAddress() {
            return new InetSocketAddress("127.0.0.1", 12345);
        }
        @Override public int getResponseCode() { return statusCode; }
        @Override public InetSocketAddress getLocalAddress() {
            return new InetSocketAddress("127.0.0.1", 8080);
        }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) {}
        @Override public void setStreams(InputStream i, OutputStream o) {}
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
