package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-UI-R04：静态资源缓存策略（HTML 入口 no-cache、非 hash 资源短缓存 + ETag 304）。 */
class StaticHandlerCacheTest {

    private HttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        StaticHandler handler = new StaticHandler();
        server.createContext("/", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void htmlEntryUsesNoCache() throws Exception {
        HttpResponse<Void> response = client.send(
                HttpRequest.newBuilder(URI.create(base + "/index.html")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(200, response.statusCode());
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElse(""));
    }

    @Test
    void nonHashStaticResourceUsesShortCacheAndEtag() throws Exception {
        HttpResponse<byte[]> first = client.send(
                HttpRequest.newBuilder(URI.create(base + "/css/base.css")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, first.statusCode());
        assertEquals("public, max-age=" + StaticHandler.SHORT_CACHE_SECONDS,
                first.headers().firstValue("Cache-Control").orElse(""));
        String etag = first.headers().firstValue("ETag").orElse("");
        assertTrue(etag.startsWith("\"") && etag.endsWith("\""), etag);
    }

    @Test
    void matchingIfNoneMatchReturns304WithoutBody() throws Exception {
        HttpResponse<byte[]> first = client.send(
                HttpRequest.newBuilder(URI.create(base + "/css/base.css")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        String etag = first.headers().firstValue("ETag").orElseThrow();

        HttpResponse<byte[]> second = client.send(
                HttpRequest.newBuilder(URI.create(base + "/css/base.css"))
                        .header("If-None-Match", etag).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, second.statusCode());
        assertEquals(0, second.body().length);
    }

    @Test
    void nonMatchingIfNoneMatchReturnsFullBody() throws Exception {
        HttpResponse<byte[]> response = client.send(
                HttpRequest.newBuilder(URI.create(base + "/css/base.css"))
                        .header("If-None-Match", "\"stale-etag\"").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().length > 0);
    }

    /**
     * 离线解密器（设计 §8.1）必须能通过 HTTP 访问，且允许它自己的内联脚本执行——
     * 全站 CSP 的 {@code script-src 'self'} 会把单文件解密器的脚本挡掉。
     */
    @Test
    void shareDecryptPageServesWithSelfContainedCsp() throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create(base + StaticHandler.SHARE_DECRYPT_PATH)).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElse(""));
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertTrue(csp.contains("script-src 'unsafe-inline'"), csp);
        assertTrue(csp.contains("default-src 'none'"), csp);
        assertTrue(response.body().contains("GLADOS-SHARE"), "页面应内联解密逻辑");
    }

    /** 普通页面仍沿用全站 CSP，不能因为解密器的例外而放宽。 */
    @Test
    void otherPagesKeepSiteCsp() throws Exception {
        HttpResponse<Void> response = client.send(
                HttpRequest.newBuilder(URI.create(base + "/index.html"))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());

        assertEquals(200, response.statusCode());
        assertEquals(WebUtils.CSP_VALUE,
                response.headers().firstValue("Content-Security-Policy").orElse(""));
    }
}
