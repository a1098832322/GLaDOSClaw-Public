package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 反馈代理转发的请求侧安全契约（SEC-P0-03）。
 *
 * <p>覆盖进入网络之前就能判定的边界：路径白名单、方法白名单、请求体上限，
 * 以及"版本号接口不走代理"的既有约定。重定向/SSRF/响应体上限等需要真实服务端的
 * 语义由 {@code SafeHttpFetcherTest} 覆盖。</p>
 *
 * <p>说明：基址刻意使用非回环的不可达主机名，以便绕过
 * {@code isLocalFeedbackServer} 的"回环即本地"短路，进入代理分支；
 * 这些断言都在发起网络请求之前返回，因此不需要真实服务端。</p>
 */
class FeedbackProxySecurityTest {

    private static final String REMOTE = "http://feedback.invalid";

    @TempDir
    Path workspace;

    private FeedbackHandler handler;

    @BeforeEach
    void setUp() {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getExternalServices().setFeedbackServerUrl(REMOTE);
        handler = new FeedbackHandler(config, new SecurityMiddleware(config), "2.5.0-test");
    }

    private final AtomicInteger lastStatus = new AtomicInteger();

    private HttpExchange exchange(String method, String path, String body) throws IOException {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(
                new ByteArrayInputStream(body == null ? new byte[0]
                        : body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        // WebUtils.sendJson 通过 sendResponseHeaders 传递状态码，需要显式捕获
        doAnswer(invocation -> {
            lastStatus.set(invocation.getArgument(0));
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());
        return exchange;
    }

    private int status(HttpExchange exchange) {
        return lastStatus.get();
    }

    private String body(HttpExchange exchange) {
        return ((ByteArrayOutputStream) exchange.getResponseBody())
                .toString(StandardCharsets.UTF_8);
    }

    // ---------- 路径白名单 ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/other",
            "/internal/metrics",
            "/apix/feedback",
            "/"
    })
    void rejectsPathsOutsideFeedbackApi(String path) throws Exception {
        HttpExchange exchange = exchange("GET", path, null);

        handler.handle(exchange);

        // 非反馈接口路径不得被当作通用代理转发
        assertEquals(404, status(exchange));
        assertTrue(body(exchange).contains("代理不支持的路径"), body(exchange));
    }

    // ---------- 方法白名单 ----------

    @ParameterizedTest
    @ValueSource(strings = {"TRACE", "OPTIONS", "CONNECT"})
    void rejectsNonWhitelistedMethods(String method) throws Exception {
        HttpExchange exchange = exchange(method, "/api/feedback", null);

        handler.handle(exchange);

        assertEquals(405, status(exchange));
        String allow = exchange.getResponseHeaders().getFirst("Allow");
        assertNotNull(allow, "405 必须带 Allow 头");
        assertTrue(allow.contains("GET"), allow);
        assertTrue(allow.contains("POST"), allow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD"})
    void acceptsWhitelistedMethods(String method) throws Exception {
        HttpExchange exchange = exchange(method, "/api/feedback", null);

        handler.handle(exchange);

        // 白名单方法应通过方法校验（此处上游不可达，因此是 502 而非 405）
        assertNotEquals(405, status(exchange), "方法 " + method + " 不应被方法白名单拒绝");
    }

    // ---------- 请求体上限 ----------

    @Test
    void rejectsOversizedRequestBodyWith413() throws Exception {
        // 超过 SafeHttpFetcher.MAX_REQUEST_BYTES（512KB）
        String huge = "x".repeat(600 * 1024);
        HttpExchange exchange = exchange("POST", "/api/feedback", huge);

        handler.handle(exchange);

        assertEquals(413, status(exchange));
    }

    @Test
    void rejectsRequestBodyOverGatewayLimitWith413() throws Exception {
        // 超过 WebUtils.MAX_REQUEST_BODY_SIZE（1MB），在读取阶段即被拒绝
        String huge = "x".repeat(1100 * 1024);
        HttpExchange exchange = exchange("POST", "/api/feedback", huge);

        handler.handle(exchange);

        assertEquals(413, status(exchange));
    }

    // ---------- 本地短路约定 ----------

    @Test
    void versionEndpointIsNeverProxied() throws Exception {
        HttpExchange exchange = exchange("GET", "/api/feedback/version", null);

        handler.handle(exchange);

        // 版本号接口由本地处理，即使配置了远程服务器也不转发
        assertNotEquals(404, status(exchange));
        assertNotEquals(405, status(exchange));
    }

    @Test
    void loopbackFeedbackServerIsTreatedAsLocalAndNotProxied() throws Exception {
        Config localConfig = new Config();
        localConfig.getAgent().setWorkspace(workspace.toString());
        localConfig.getExternalServices().setFeedbackServerUrl("http://127.0.0.1:10087");
        FeedbackHandler localHandler =
                new FeedbackHandler(localConfig, new SecurityMiddleware(localConfig), "t");

        HttpExchange exchange = exchange("GET", "/api/feedback", null);

        localHandler.handle(exchange);

        // 回环基址走本地 FeedbackStore，返回本地列表（空库为 JSON 数组）而不是代理结果
        assertEquals(200, status(exchange));
        assertTrue(body(exchange).trim().startsWith("["), body(exchange));
    }

    @Test
    void unreachableRemoteReturns502() throws Exception {
        HttpExchange exchange = exchange("GET", "/api/feedback", null);

        handler.handle(exchange);

        // 非安全策略拒绝的网络失败应映射为 502（而不是 403/500）
        assertEquals(502, status(exchange));
    }
}
