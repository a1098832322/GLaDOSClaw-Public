package com.zl.ai.gladosclaw.knowledge.embedding;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("OpenAiCompatibleEmbeddingProvider 测试")
class OpenAiCompatibleEmbeddingProviderTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile String responseBody = "{\"data\":[]}";

    @BeforeEach
    void setUp() throws Exception {
        requestCount.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private EmbeddingConfig config() {
        EmbeddingConfig cfg = new EmbeddingConfig();
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey("sk-test-key");
        cfg.setModel("text-embedding-3-small");
        return cfg;
    }

    @Test
    @DisplayName("embed: 空列表不发请求，直接返回空列表")
    void embed_EmptyListSkipsRequest() throws Exception {
        List<float[]> result = new OpenAiCompatibleEmbeddingProvider(config()).embed(List.of());
        assertTrue(result.isEmpty());
        assertEquals(0, requestCount.get());
    }

    @Test
    @DisplayName("embed: 请求体含 model/input，鉴权走 Bearer")
    void embed_SendsModelAndInputWithBearerAuth() throws Exception {
        responseBody = "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2]}]}";

        new OpenAiCompatibleEmbeddingProvider(config()).embed(List.of("hello"));

        assertEquals("Bearer sk-test-key", lastAuthHeader.get());
        assertTrue(lastBody.get().contains("\"model\":\"text-embedding-3-small\""));
        assertTrue(lastBody.get().contains("\"input\":[\"hello\"]"));
    }

    @Test
    @DisplayName("embed: data[] 乱序仍按 index 正确还原顺序")
    void embed_RestoresOrderByIndexEvenWhenShuffled() throws Exception {
        responseBody = "{\"data\":[" +
                "{\"index\":2,\"embedding\":[2.0]}," +
                "{\"index\":0,\"embedding\":[0.0]}," +
                "{\"index\":1,\"embedding\":[1.0]}" +
                "]}";

        List<float[]> result = new OpenAiCompatibleEmbeddingProvider(config())
                .embed(List.of("a", "b", "c"));

        assertEquals(3, result.size());
        assertEquals(0.0f, result.get(0)[0], 0.001f);
        assertEquals(1.0f, result.get(1)[0], 0.001f);
        assertEquals(2.0f, result.get(2)[0], 0.001f);
    }

    @Test
    @DisplayName("embed: 响应缺少某个 index 时抛异常而非静默跳过")
    void embed_MissingIndexThrows() {
        responseBody = "{\"data\":[{\"index\":0,\"embedding\":[0.0]}]}";

        OpenAiCompatibleEmbeddingProvider provider = new OpenAiCompatibleEmbeddingProvider(config());
        assertThrows(KnowledgeBaseException.class, () -> provider.embed(List.of("a", "b")));
    }

    @Test
    @DisplayName("dimension: 显式配置维度时直接返回，不发请求")
    void dimension_ExplicitConfigSkipsProbe() throws Exception {
        EmbeddingConfig cfg = config();
        cfg.setDimension(1536);

        int dim = new OpenAiCompatibleEmbeddingProvider(cfg).dimension();

        assertEquals(1536, dim);
        assertEquals(0, requestCount.get());
    }

    @Test
    @DisplayName("dimension: 未显式配置时探测一次并缓存，第二次调用不再发请求")
    void dimension_ProbesOnceAndCaches() throws Exception {
        responseBody = "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}";

        OpenAiCompatibleEmbeddingProvider provider = new OpenAiCompatibleEmbeddingProvider(config());
        int first = provider.dimension();
        int second = provider.dimension();

        assertEquals(3, first);
        assertEquals(3, second);
        assertEquals(1, requestCount.get());
    }

    @Test
    @DisplayName("validate: 连不上只记日志不抛异常")
    void validate_DoesNotThrowOnFailure() {
        EmbeddingConfig cfg = new EmbeddingConfig();
        cfg.setBaseUrl("http://127.0.0.1:1"); // 不可连接端口
        cfg.setModel("m");

        assertDoesNotThrow(() -> new OpenAiCompatibleEmbeddingProvider(cfg).validate());
    }
}
