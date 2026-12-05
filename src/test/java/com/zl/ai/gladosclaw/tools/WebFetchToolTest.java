package com.zl.ai.gladosclaw.tools;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import okio.Okio;
import okhttp3.Dns;
import okhttp3.ResponseBody;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebFetchToolTest {
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void webFetchAndWebSearchShareConnectionPool() throws Exception {
        Field fetchClient = WebFetchTool.class.getDeclaredField("httpClient");
        Field searchClient = WebSearchTool.class.getDeclaredField("httpClient");
        fetchClient.setAccessible(true);
        searchClient.setAccessible(true);

        okhttp3.OkHttpClient fetch = (okhttp3.OkHttpClient) fetchClient.get(new WebFetchTool(1000));
        okhttp3.OkHttpClient search = (okhttp3.OkHttpClient) searchClient.get(new WebSearchTool("key", 1));

        assertSame(fetch.connectionPool(), search.connectionPool());
    }

    @Test
    void enforcesResponseLimitWhenContentLengthIsUnknown() throws Exception {
        byte[] body = new byte[2 * 1024 * 1024 + 1];
        ResponseBody responseBody = new ResponseBody() {
            @Override public okhttp3.MediaType contentType() { return null; }
            @Override public long contentLength() { return -1; }
            @Override public okio.BufferedSource source() {
                return Okio.buffer(Okio.source(new ByteArrayInputStream(body)));
            }
        };

        var method = WebFetchTool.class.getDeclaredMethod("readBodyWithLimit", ResponseBody.class);
        method.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> method.invoke(new WebFetchTool(1000), responseBody));
        Throwable error = thrown.getCause();
        assertTrue(error instanceof ToolException);
        assertTrue(error.getMessage().contains("响应体超过大小限制"), error.getMessage());
    }

    // =====================================================================
    // N-01：连接级 SSRF 边界（DNS 钉扎 + 逐跳重校验）
    // =====================================================================

    @Test
    void rejectsLoopbackPrivateAndCloudMetadataTargets() {
        WebFetchTool tool = new WebFetchTool(1000);
        // 生产入口：回环、私网、云元数据、混淆 IP 一律在解析阶段拒绝，连接零发生。
        // 首跳与重定向跳共用同一条 resolveForHop 逐跳校验路径（重定向目标在下一跳
        // 以相同逻辑重新校验），此处覆盖即覆盖全部跳的拒绝逻辑。
        for (String url : new String[]{
                "http://127.0.0.1:9/x",
                "http://[::1]/x",
                "http://10.0.0.5/x",
                "http://192.168.1.10/x",
                "http://172.16.0.9/x",
                "http://169.254.169.254/latest/meta-data/",
                "http://0x7f000001/x",
                "http://2130706433/x"}) {
            ToolException e = assertThrows(ToolException.class,
                    () -> tool.execute(java.util.Map.of("url", url)),
                    () -> "必须拒绝内网/元数据目标: " + url);
            assertTrue(e.getMessage().contains("SSRF 守卫拒绝"), () -> url + " -> " + e.getMessage());
        }
    }

    @Test
    void pinsResolvedAddressesAndFollowsRedirectsOnLoopbackFixture() throws Exception {
        // 回环夹具（测试信任级别放行基址，同 SafeHttpFetcher 的内网基址信任）：
        // 钉扎后的连接能取回内容并跟随重定向，证明钉扎 DNS 与逐跳流程接通
        // （连接真实发生且命中本机服务）。
        AtomicReference<String> lastPath = new AtomicReference<>();
        server.createContext("/start", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            exchange.getResponseHeaders().add("Location",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/final");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        byte[] payload = "pinned-content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        server.createContext("/final", exchange -> {
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });

        WebFetchTool tool = new WebFetchTool(1000);
        String result = tool.fetchWithRedirects(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/start", true, 1000);
        assertTrue(result.contains("pinned-content"), result);
        assertTrue(result.contains("/final"), result);
        assertEquals("/start", lastPath.get());
    }

    @Test
    void pinnedDnsReturnsValidatedAddressesForTargetHostOnly() throws Exception {
        InetAddress[] pinned = {InetAddress.getByName("127.0.0.1")};
        Dns dns = WebFetchTool.pinnedDns("Example.COM", pinned);
        // 目标 host（忽略大小写）必须命中钉扎地址，连接层不得重新解析（防重绑定）。
        assertEquals(java.util.List.of(pinned), dns.lookup("example.com"));
        assertEquals(java.util.List.of(pinned), dns.lookup("EXAMPLE.com"));
        // 其他 host 兜底走系统解析（本工具单跳内不应出现，仅供安全兜底）。
        assertFalse(dns.lookup("localhost").isEmpty());
    }
}
