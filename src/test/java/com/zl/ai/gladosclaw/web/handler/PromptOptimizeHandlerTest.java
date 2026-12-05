package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link PromptOptimizeHandler} 的路由、错误映射与并发准入（PPO-01~PPO-09 + §7.5）。
 *
 * <p>用 mock {@link HttpExchange} 捕获状态码与响应体；上游用本地 {@code HttpServer} 桩，
 * 不触碰真实 Provider。</p>
 */
@DisplayName("PromptOptimizeHandler：路由、错误码与并发准入")
class PromptOptimizeHandlerTest {

    @TempDir
    Path tempDir;

    private HttpServer upstream;
    private final AtomicInteger upstreamCalls = new AtomicInteger();

    @AfterEach
    void stopUpstream() {
        if (upstream != null) upstream.stop(0);
    }

    // ==================== 状态探测 ====================

    @Test
    @DisplayName("GET status：有可用模型时 available=true 并回带模型名")
    void status_reportsAvailability() throws Exception {
        startUpstream(okBody("优化后"));
        Captured captured = call(newHandler(configWithModel(), null),
                "GET", "/api/prompt/optimize/status", null);

        assertEquals(200, captured.status());
        assertTrue(captured.body().contains("\"available\":true"), captured.body());
        assertTrue(captured.body().contains("\"model\":\"opt-model\""), captured.body());
    }

    @Test
    @DisplayName("GET status：无可用模型时 available=false，不报错")
    void status_reportsUnavailable() throws Exception {
        Captured captured = call(newHandler(new Config(), null),
                "GET", "/api/prompt/optimize/status", null);

        assertEquals(200, captured.status());
        assertTrue(captured.body().contains("\"available\":false"), captured.body());
    }

    // ==================== 优化往返 ====================

    @Test
    @DisplayName("POST optimize：成功返回 optimizedText")
    void optimize_returnsOptimizedText() throws Exception {
        startUpstream(okBody("结构化后的提示词"));
        Captured captured = call(newHandler(configWithModel(), null),
                "POST", "/api/prompt/optimize", "{\"text\":\"原话\"}");

        assertEquals(200, captured.status());
        assertTrue(captured.body().contains("\"optimizedText\":\"结构化后的提示词\""), captured.body());
    }

    // ==================== 错误映射 ====================

    @Test
    @DisplayName("空输入：400 + BAD_REQUEST，不打上游")
    void optimize_blankText_isBadRequest() throws Exception {
        startUpstream(okBody("优化后"));
        Captured captured = call(newHandler(configWithModel(), null),
                "POST", "/api/prompt/optimize", "{\"text\":\"  \"}");

        assertEquals(400, captured.status());
        assertTrue(captured.body().contains("\"errorCode\":\"BAD_REQUEST\""), captured.body());
        assertEquals(0, upstreamCalls.get(), "空输入不应调用上游");
    }

    @Test
    @DisplayName("超长输入：400 + BAD_REQUEST，不打上游")
    void optimize_oversizedText_isBadRequest() throws Exception {
        startUpstream(okBody("优化后"));
        String tooLong = "x".repeat(PromptOptimizeService.MAX_INPUT_CHARS + 1);
        Captured captured = call(newHandler(configWithModel(), null),
                "POST", "/api/prompt/optimize", "{\"text\":\"" + tooLong + "\"}");

        assertEquals(400, captured.status());
        assertTrue(captured.body().contains("\"errorCode\":\"BAD_REQUEST\""), captured.body());
        assertEquals(0, upstreamCalls.get(), "超长输入不应调用上游");
    }

    @Test
    @DisplayName("无可用模型：503 + OPTIMIZE_UNAVAILABLE")
    void optimize_withoutModel_isUnavailable() throws Exception {
        Captured captured = call(newHandler(new Config(), null),
                "POST", "/api/prompt/optimize", "{\"text\":\"随便写点什么\"}");

        assertEquals(503, captured.status());
        assertTrue(captured.body().contains("\"errorCode\":\"OPTIMIZE_UNAVAILABLE\""), captured.body());
    }

    // ==================== 并发准入 ====================

    @Test
    @DisplayName("并发额度耗尽：503 + Retry-After，且不打上游")
    void optimize_whenPermitsExhausted_returnsRetryable() throws Exception {
        startUpstream(okBody("优化后"));
        // 预先把唯一的额度占满，模拟聊天链路正在占用并发上限。
        Semaphore permits = new Semaphore(1, true);
        permits.acquire();

        Captured captured = call(newHandler(configWithModel(), permits),
                "POST", "/api/prompt/optimize", "{\"text\":\"正常输入\"}");

        assertEquals(503, captured.status());
        assertEquals("5", captured.exchange.getResponseHeaders().getFirst("Retry-After"));
        assertTrue(captured.body().contains("\"errorCode\":\"OPTIMIZE_BUSY\""), captured.body());
        assertEquals(0, upstreamCalls.get(), "额度耗尽时不应调用上游");

        // 额度归还后同一实例可正常放行（finally 释放且不会重复释放）。
        permits.release();
        Captured afterRelease = call(newHandler(configWithModel(), permits),
                "POST", "/api/prompt/optimize", "{\"text\":\"正常输入\"}");
        assertEquals(200, afterRelease.status());
        assertEquals(1, permits.availablePermits(), "一次调用只应占用并归还一个额度");
    }

    // ==================== 路由 ====================

    @Test
    @DisplayName("GET thinking-presets：返回内置模板，协议为 wire value，且不依赖可用模型")
    void thinkingPresets_serveBuiltinTemplates() throws Exception {
        Captured captured = call(newHandler(new Config(), null),
                "GET", PromptOptimizeHandler.THINKING_PRESETS, null);

        assertEquals(200, captured.status());
        assertTrue(captured.body().contains("\"presets\""), captured.body());
        assertTrue(captured.body().contains("\"id\":\"deepseek-effort\""), captured.body());
        assertTrue(captured.body().contains("\"protocol\":\"reasoning_effort\""), captured.body());
        assertTrue(captured.body().contains("\"defaultLevel\""), captured.body());
    }

    @Test
    @DisplayName("POST thinking-presets：方法不匹配走 404，不会误触发推荐链路")
    void thinkingPresets_wrongMethod_notFound() throws Exception {
        Captured captured = call(newHandler(new Config(), null),
                "POST", PromptOptimizeHandler.THINKING_PRESETS, "{}");

        assertEquals(404, captured.status());
    }

    @Test
    @DisplayName("未知路径/方法：404")
    void unknownRoute_notFound() throws Exception {
        // 路由分派先于任何模型解析，无需可用模型。
        Captured captured = call(newHandler(new Config(), null),
                "GET", "/api/prompt/optimize", null);

        assertEquals(404, captured.status());
    }

    // ==================== 夹具 ====================

    private PromptOptimizeHandler newHandler(Config config, Semaphore permits) throws IOException {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        return new PromptOptimizeHandler(config, security, new PromptOptimizeService(config), permits);
    }

    /** 指向本地桩上游的可用模型配置。 */
    private Config configWithModel() {
        Config config = new Config();
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:" + upstream.getAddress().getPort());
        config.getProviders().addProvider("opt", provider);
        config.getModels().getDefinitions().put("opt-model",
                new ModelsConfig.ModelDefinition("opt", "actual-model", 4096));
        config.getAgent().setModel("opt-model");
        return config;
    }

    private Captured call(PromptOptimizeHandler handler, String method, String path, String body)
            throws IOException {
        Captured captured = new Captured(method, path, body);
        handler.handle(captured.exchange);
        return captured;
    }

    private static String okBody(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\""
                + content + "\"},\"finish_reason\":\"stop\"}]}";
    }

    private void startUpstream(String responseBody) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/chat/completions", exchange -> {
            upstreamCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.start();
    }

    /** 记录状态码与响应体的 mock 交换器。 */
    private static final class Captured {
        final HttpExchange exchange;
        final int[] status = {-1};

        Captured(String method, String path, String body) {
            HttpExchange ex = mock(HttpExchange.class);
            when(ex.getRequestMethod()).thenReturn(method);
            when(ex.getRequestURI()).thenReturn(URI.create(path));
            when(ex.getRequestHeaders()).thenReturn(new Headers());
            when(ex.getResponseHeaders()).thenReturn(new Headers());
            when(ex.getRequestBody()).thenReturn(new ByteArrayInputStream(
                    body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8)));
            when(ex.getResponseBody()).thenReturn(new ByteArrayOutputStream());
            try {
                doAnswer(inv -> {
                    status[0] = inv.getArgument(0);
                    return null;
                }).when(ex).sendResponseHeaders(anyInt(), anyLong());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            this.exchange = ex;
        }

        int status() {
            return status[0];
        }

        String body() {
            return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        }
    }
}
