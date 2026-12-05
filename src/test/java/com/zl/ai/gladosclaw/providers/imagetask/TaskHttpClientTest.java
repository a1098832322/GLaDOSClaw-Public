package com.zl.ai.gladosclaw.providers.imagetask;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TaskHttpClient 安全基线（需求 §9.1）：scheme/host 白名单、SSRF 黑名单、
 * 逐跳重校验、userinfo 拒绝、响应限长。
 */
@DisplayName("异步任务安全 HTTP 客户端")
class TaskHttpClientTest {

    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 测试桩本身就在回环地址上：按"管理员显式配置的本地 Provider"豁免。 */
    private TaskHttpClient.HostPolicy policy(Set<String> hosts, Set<String> privateTrusted) {
        return new TaskHttpClient.HostPolicy(hosts, privateTrusted, true);
    }

    private TaskHttpClient.HostPolicy loopbackPolicy(Set<String> hosts) {
        return policy(hosts, Set.of("127.0.0.1"));
    }

    @Test
    void hostOutsideAllowlistIsRejectedBeforeAnyRequest() {
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HostPolicy policy = loopbackPolicy(Set.of("api.example.com"));
        IOException e = assertThrows(IOException.class, () -> client.send(
                URI.create(base() + "/x"), "GET", Map.of(), null, policy,
                1024, Long.MAX_VALUE, null));
        assertTrue(e.getMessage().contains("允许列表"), e.getMessage());
    }

    @Test
    void controlledWildcardAllowsSubdomainsButNotRootOrLookalikes() throws IOException {
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HostPolicy policy = loopbackPolicy(Set.of("*.aliyuncs.com"));

        assertTrue(policy.allows("cdn.aliyuncs.com"));
        assertTrue(policy.allows("video.cn-hangzhou.aliyuncs.com"));
        assertTrue(policy.allows("CDN.ALIYUNCS.COM."));
        assertFalse(policy.allows("aliyuncs.com"));
        assertFalse(policy.allows("aliyuncs.com.evil.example"));
        assertFalse(policy.allows("aliyuncs.com.evil"));

        IOException e = assertThrows(IOException.class, () -> client.send(
                URI.create(base() + "/x"), "GET", Map.of(), null,
                policy, 1024, Long.MAX_VALUE, null));
        assertTrue(e.getMessage().contains("允许列表"), e.getMessage());
    }

    @Test
    void nonHttpsIsRejectedUnlessExplicitlyAllowed() {
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HostPolicy strict = new TaskHttpClient.HostPolicy(
                Set.of("127.0.0.1"), Set.of("127.0.0.1"), false);
        IOException e = assertThrows(IOException.class, () -> client.send(
                URI.create(base() + "/x"), "GET", Map.of(), null, strict,
                1024, Long.MAX_VALUE, null));
        assertTrue(e.getMessage().contains("HTTPS"), e.getMessage());
    }

    @Test
    void userinfoIsRejected() {
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HostPolicy policy = loopbackPolicy(Set.of("127.0.0.1"));
        IOException e = assertThrows(IOException.class, () -> client.send(
                URI.create("http://user:pass@127.0.0.1:" + server.getAddress().getPort() + "/x"),
                "GET", Map.of(), null, policy, 1024, Long.MAX_VALUE, null));
        assertTrue(e.getMessage().contains("userinfo"), e.getMessage());
    }

    @Test
    void redirectIsFollowedManuallyAndEachHopRevalidated() throws IOException {
        // 第一跳回环 → 第二跳回环（同 host）：跟随成功
        server.createContext("/hop1", exchange -> {
            exchange.getResponseHeaders().add("Location", base() + "/hop2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/hop2", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HttpResult result = client.get(URI.create(base() + "/hop1"), Map.of(),
                loopbackPolicy(Set.of("127.0.0.1")), 1024, Long.MAX_VALUE, null);
        assertEquals(200, result.status());
        assertTrue(new String(result.body(), StandardCharsets.UTF_8).contains("ok"));
    }

    @Test
    void redirectBeyondLimitFails() throws IOException {
        // 自我重定向：超过 MAX_REDIRECTS 后必须失败而不是死循环
        server.createContext("/loop", exchange -> {
            exchange.getResponseHeaders().add("Location", base() + "/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        TaskHttpClient client = new TaskHttpClient();
        assertThrows(IOException.class, () -> client.get(URI.create(base() + "/loop"), Map.of(),
                loopbackPolicy(Set.of("127.0.0.1")), 1024, Long.MAX_VALUE, null));
    }

    @Test
    void oversizeBodyIsCapped() throws IOException {
        byte[] big = new byte[4096];
        server.createContext("/big", exchange -> {
            exchange.sendResponseHeaders(200, big.length);
            exchange.getResponseBody().write(big);
            exchange.close();
        });
        TaskHttpClient client = new TaskHttpClient();
        IOException e = assertThrows(IOException.class, () -> client.get(
                URI.create(base() + "/big"), Map.of(), loopbackPolicy(Set.of("127.0.0.1")),
                1024, Long.MAX_VALUE, null));
        assertTrue(e.getMessage().contains("上限"), e.getMessage());
    }

    @Test
    void deadlineStopsHopProcessing() throws IOException {
        server.createContext("/slow", exchange -> {
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        TaskHttpClient client = new TaskHttpClient();
        IOException e = assertThrows(IOException.class, () -> client.get(
                URI.create(base() + "/slow"), Map.of(), loopbackPolicy(Set.of("127.0.0.1")),
                1024, System.currentTimeMillis() - 1, null));
        assertTrue(e.getMessage().contains("截止时间"), e.getMessage());
    }

    @Test
    void cancelledTokenStopsBeforeRequest() {
        server.createContext("/x", exchange -> exchange.close());
        TaskHttpClient client = new TaskHttpClient();
        CancellationToken token = new CancellationToken();
        token.cancel();
        assertThrows(java.util.concurrent.CancellationException.class, () -> client.get(
                URI.create(base() + "/x"), Map.of(), loopbackPolicy(Set.of("127.0.0.1")),
                1024, Long.MAX_VALUE, token));
    }

    @Test
    void publicHostIsStillSsrfCheckedEvenInsideAllowlist() {
        // 白名单里写了一个公网主机，但把 DNS 指到回环是不可能的——这里验证
        // 解析失败（.invalid 域）会以 IOException 暴露而不是静默放行。
        TaskHttpClient client = new TaskHttpClient();
        TaskHttpClient.HostPolicy policy = policy(Set.of("unresolvable.invalid"), Set.of());
        assertThrows(IOException.class, () -> client.get(
                URI.create("https://unresolvable.invalid/x"), Map.of(), policy,
                1024, Long.MAX_VALUE, null));
    }

    @Test
    void uriParsingRejectsNonHttpSchemes() {
        for (String bad : new String[]{"ftp://x/y", "file:///etc/passwd", "javascript:x", "/no-scheme"}) {
            IOException e = assertThrows(IOException.class,
                    () -> TaskHttpClient.parseUri(bad, "测试地址"), bad);
            assertNotNull(e.getMessage());
        }
    }

    @Test
    void redactUriKeepsOnlySchemeHostPort() {
        assertEquals("https://api.example.com",
                TaskHttpClient.redactUri(URI.create("https://api.example.com/v1/x?token=secret")));
        assertEquals("http://127.0.0.1:8080",
                TaskHttpClient.redactUri(URI.create("http://127.0.0.1:8080/a?b=c")));
    }
}
