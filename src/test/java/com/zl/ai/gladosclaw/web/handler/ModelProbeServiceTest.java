package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelProbeServiceTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void sendsMinimalNonThinkingRequestAndReportsSuccess() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        startServer(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}",
                requestBody, new AtomicInteger());

        ModelProbeService.ProbeResult result = new ModelProbeService(config()).probe("probe-model");

        assertTrue(result.ok());
        assertEquals("probe-model", result.model());
        assertEquals("probe", result.provider());
        assertEquals("OK", result.responsePreview());
        assertNotNull(result.latencyMs());
        String body = requestBody.get();
        assertTrue(body.contains("\"model\":\"actual-model\""));
        assertTrue(body.contains("\"max_tokens\":" + ModelProbeService.MAX_OUTPUT_TOKENS));
        assertTrue(body.contains("\"stream\":false"));
        assertFalse(body.contains("reasoning_effort"));
        assertFalse(body.contains("enable_thinking"));
        assertFalse(body.contains("thinking"));
        assertFalse(body.contains("_usage_source"));
        assertFalse(body.contains("_usage_origin"));
    }

    @Test
    void treatsEmptyVisibleContentAsReachableForReasoningModels() throws Exception {
        // 思考型模型可能把输出预算全部用于推理，可见文本为空：连接性已验证，不算失败。
        startServer(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null},\"finish_reason\":\"length\"}]}",
                new AtomicReference<>(), new AtomicInteger());

        ModelProbeService.ProbeResult result = new ModelProbeService(config()).probe("probe-model");

        assertTrue(result.ok());
        assertFalse(result.responsePreview().isBlank());
    }

    @Test
    void doesNotRetryUpstreamFailureAndReturnsSafeClassification() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        startServer(500, "{\"error\":\"internal secret detail\"}", new AtomicReference<>(), requests);

        ModelProbeService.ProbeResult result = new ModelProbeService(config()).probe("probe-model");

        assertFalse(result.ok());
        assertEquals("LLM_HTTP_500", result.errorCode());
        assertEquals(500, result.statusCode());
        assertEquals("提供商服务异常，请稍后重试", result.message());
        assertEquals(1, requests.get());
        assertFalse(result.message().contains("internal secret detail"));
    }

    private Config config() {
        Config config = new Config();
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        config.getProviders().addProvider("probe", provider);
        config.getModels().getDefinitions().put("probe-model",
                new ModelsConfig.ModelDefinition("probe", "actual-model", 4096));
        return config;
    }

    private void startServer(int status, String responseBody, AtomicReference<String> requestBody,
                             AtomicInteger requestCount) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestCount.incrementAndGet();
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
