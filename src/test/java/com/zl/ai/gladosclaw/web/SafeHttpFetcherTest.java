package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SafeHttpFetcher 的安全契约回归测试（SEC-P0-03 / SEC-P0-04）。
 *
 * <p>覆盖：禁止自动重定向、逐跳同源校验（含"重定向到内网"）、响应体上限、
 * 方法白名单、以及公网基址下的地址黑名单拦截。</p>
 */
class SafeHttpFetcherTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void respond(HttpServer server, String path, int status, String body) {
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });
    }

    private void redirect(HttpServer server, String path, int status, String location) {
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    // ---------- 正常路径 ----------

    @Test
    void returnsBodyForPlainGet() throws Exception {
        String base = startServer();
        respond(server, "/registry.json", 200, "{\"skills\":[]}");

        SafeHttpFetcher.Result result = SafeHttpFetcher.get(base + "/registry.json");

        assertEquals(200, result.status());
        assertEquals("{\"skills\":[]}", result.bodyString());
    }

    @Test
    void followsSameOriginRedirect() throws Exception {
        String base = startServer();
        redirect(server, "/old", 302, "/new");
        respond(server, "/new", 200, "{\"ok\":true}");

        SafeHttpFetcher.Result result = SafeHttpFetcher.get(base + "/old");

        assertEquals(200, result.status());
        assertEquals("{\"ok\":true}", result.bodyString());
    }

    @Test
    void followsAbsoluteSameOriginLocation() throws Exception {
        String base = startServer();
        redirect(server, "/a", 301, base + "/b");
        respond(server, "/b", 200, "{\"ok\":true}");

        assertEquals(200, SafeHttpFetcher.get(base + "/a").status());
    }

    // ---------- 重定向 / SSRF 防护 ----------

    @Test
    void blocksRedirectToDifferentHost() throws Exception {
        String base = startServer();
        // 攻击者控制的远端把请求重定向到云元数据端点
        redirect(server, "/feedback", 302, "http://169.254.169.254/latest/meta-data/");

        SafeHttpFetcher.BlockedException error = assertThrows(SafeHttpFetcher.BlockedException.class,
                () -> SafeHttpFetcher.get(base + "/feedback"));
        assertTrue(error.getMessage().contains("同源"), error.getMessage());
    }

    @Test
    void blocksRedirectToDifferentPort() throws Exception {
        String base = startServer();
        int otherPort = server.getAddress().getPort() + 1;
        redirect(server, "/feedback", 302, "http://127.0.0.1:" + otherPort + "/internal");

        assertThrows(SafeHttpFetcher.BlockedException.class,
                () -> SafeHttpFetcher.get(base + "/feedback"));
    }

    @Test
    void blocksRedirectToDifferentScheme() throws Exception {
        // 重定向跨协议（http -> ftp）：必须被同源校验拒绝
        String base = startServer();
        redirect(server, "/feedback", 302, "ftp://example.com/steal");

        SafeHttpFetcher.BlockedException error = assertThrows(SafeHttpFetcher.BlockedException.class,
                () -> SafeHttpFetcher.execute(base + "/feedback", base + "/feedback", "GET",
                        null, SafeHttpFetcher.MAX_RESPONSE_BYTES, false));
        assertTrue(error.getMessage().contains("同源"), error.getMessage());
    }

    @Test
    void blocksRedirectChainBeyondLimit() throws Exception {
        String base = startServer();
        AtomicInteger counter = new AtomicInteger();
        server.createContext("/loop", exchange -> {
            int n = counter.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/loop?n=" + n);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        IOException error = assertThrows(IOException.class,
                () -> SafeHttpFetcher.get(base + "/loop"));
        assertTrue(error.getMessage().contains("重定向次数超过上限"), error.getMessage());
        // 首次请求 + 最多 MAX_REDIRECTS 次跳转
        assertEquals(SafeHttpFetcher.MAX_REDIRECTS + 1, counter.get());
    }

    @Test
    void blocksRedirectWithoutLocationHeader() throws Exception {
        String base = startServer();
        server.createContext("/bad", exchange -> {
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        IOException error = assertThrows(IOException.class, () -> SafeHttpFetcher.get(base + "/bad"));
        assertTrue(error.getMessage().contains("Location"), error.getMessage());
    }

    /**
     * 公网基址 + 目标解析到回环地址：必须被地址白名单拦截。
     * 通过显式信任级别重载覆盖该分支（生产路径由 resolvesPublic 推导）。
     */
    @Test
    void blocksNonPublicAddressWhenBaseIsPublic() throws Exception {
        String base = startServer();
        respond(server, "/registry.json", 200, "{}");

        SafeHttpFetcher.BlockedException error = assertThrows(SafeHttpFetcher.BlockedException.class,
                () -> SafeHttpFetcher.execute(base + "/registry.json", base + "/registry.json",
                        "GET", null, SafeHttpFetcher.MAX_RESPONSE_BYTES, true));
        assertTrue(error.getMessage().contains("被拒绝"), error.getMessage());
    }

    /** 内网基址（管理员显式配置）应保持可用，不被地址黑名单误伤。 */
    @Test
    void allowsNonPublicBaseWhenExplicitlyConfigured() throws Exception {
        String base = startServer();
        respond(server, "/registry.json", 200, "{\"skills\":[]}");

        SafeHttpFetcher.Result result = SafeHttpFetcher.execute(base + "/registry.json",
                base + "/registry.json", "GET", null, SafeHttpFetcher.MAX_RESPONSE_BYTES, false);

        assertEquals(200, result.status());
    }

    // ---------- 体积与输入上限 ----------

    @Test
    void rejectsResponseExceedingLimitByDeclaredLength() throws Exception {
        String base = startServer();
        server.createContext("/big", exchange -> {
            byte[] bytes = new byte[4096];
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });

        IOException error = assertThrows(IOException.class,
                () -> SafeHttpFetcher.execute(base + "/big", base + "/big", "GET", null, 1024));
        assertTrue(error.getMessage().contains("超过大小限制"), error.getMessage());
    }

    @Test
    void rejectsResponseExceedingLimitWhenLengthNotDeclared() throws Exception {
        String base = startServer();
        // 使用 chunked（长度 -1）绕过 Content-Length 预检，必须在流式读取时中止
        server.createContext("/chunked", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[1024];
            for (int i = 0; i < 8; i++) {
                exchange.getResponseBody().write(chunk);
            }
            exchange.getResponseBody().close();
        });

        IOException error = assertThrows(IOException.class,
                () -> SafeHttpFetcher.execute(base + "/chunked", base + "/chunked", "GET", null, 4096));
        assertTrue(error.getMessage().contains("超过大小限制"), error.getMessage());
    }

    @Test
    void rejectsDisallowedHttpMethod() throws Exception {
        String base = startServer();
        IOException error = assertThrows(IOException.class,
                () -> SafeHttpFetcher.execute(base + "/x", base + "/x", "TRACE", null,
                        SafeHttpFetcher.MAX_RESPONSE_BYTES));
        assertTrue(error.getMessage().contains("不允许的 HTTP 方法"), error.getMessage());
        assertFalse(SafeHttpFetcher.isAllowedMethod("TRACE"));
        assertFalse(SafeHttpFetcher.isAllowedMethod(null));
    }

    @Test
    void rejectsOversizedRequestBody() throws Exception {
        String base = startServer();
        byte[] huge = new byte[(int) SafeHttpFetcher.MAX_REQUEST_BYTES + 1];

        IOException error = assertThrows(IOException.class,
                () -> SafeHttpFetcher.execute(base + "/x", base + "/x", "POST", huge,
                        SafeHttpFetcher.MAX_RESPONSE_BYTES));
        assertTrue(error.getMessage().contains("请求体超过大小限制"), error.getMessage());
    }

    @Test
    void rejectsCrossOriginInitialTarget() throws Exception {
        String base = startServer();
        IOException error = assertThrows(SafeHttpFetcher.BlockedException.class,
                () -> SafeHttpFetcher.execute(base, "http://127.0.0.1:1/elsewhere", "GET", null,
                        SafeHttpFetcher.MAX_RESPONSE_BYTES, false));
        assertTrue(error.getMessage().contains("同源"), error.getMessage());
    }

    @Test
    void rejectsNonHttpSchemeAndCredentials() {
        assertThrows(IOException.class, () -> SafeHttpFetcher.get("file:///etc/passwd"));
        assertThrows(IOException.class, () -> SafeHttpFetcher.get("gopher://example.com/"));
        assertThrows(IOException.class, () -> SafeHttpFetcher.get("http://user:pw@example.com/"));
        assertThrows(IOException.class, () -> SafeHttpFetcher.get(""));
    }

    // ---------- 请求转发语义 ----------

    @Test
    void forwardsMethodBodyAndQueryString() throws Exception {
        String base = startServer();
        StringBuilder seen = new StringBuilder();
        server.createContext("/api/feedback", exchange -> {
            seen.append(exchange.getRequestMethod()).append(' ')
                .append(exchange.getRequestURI()).append(' ');
            byte[] body = exchange.getRequestBody().readAllBytes();
            seen.append(new String(body, StandardCharsets.UTF_8));
            respondBody(exchange, 201, "{\"id\":\"1\"}");
        });

        SafeHttpFetcher.Result result = SafeHttpFetcher.execute(base, base + "/api/feedback?page=2",
                "POST", "{\"title\":\"hi\"}".getBytes(StandardCharsets.UTF_8),
                SafeHttpFetcher.MAX_RESPONSE_BYTES, false);

        assertEquals(201, result.status());
        assertEquals("POST /api/feedback?page=2 {\"title\":\"hi\"}", seen.toString());
    }

    @Test
    void relaysErrorStatusAndBody() throws Exception {
        String base = startServer();
        respond(server, "/api/feedback/all", 403, "{\"error\":\"denied\"}");

        SafeHttpFetcher.Result result = SafeHttpFetcher.execute(base, base + "/api/feedback/all",
                "GET", null, SafeHttpFetcher.MAX_RESPONSE_BYTES, false);

        assertEquals(403, result.status());
        assertEquals("{\"error\":\"denied\"}", result.bodyString());
    }

    /** 303 语义：重定向后方法降级为 GET 且不携带请求体。 */
    @Test
    void downgradesPostToGetOn303() throws Exception {
        String base = startServer();
        StringBuilder seen = new StringBuilder();
        redirect(server, "/submit", 303, "/result");
        server.createContext("/result", exchange -> {
            seen.append(exchange.getRequestMethod());
            respondBody(exchange, 200, "{}");
        });

        SafeHttpFetcher.Result result = SafeHttpFetcher.execute(base, base + "/submit", "POST",
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8), SafeHttpFetcher.MAX_RESPONSE_BYTES, false);

        assertEquals(200, result.status());
        assertEquals("GET", seen.toString());
    }

    private static void respondBody(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }
}
