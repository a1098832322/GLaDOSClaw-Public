package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 分享接口的访问闸门（设计 §6.3 / §12.3）：
 * <ul>
 *   <li>socket 级 loopback 判定（不看 X-Forwarded-For）；</li>
 *   <li>{@code operator.admin} 权限；</li>
 *   <li>错误码与 {@code Cache-Control: no-store}；</li>
 *   <li>口令/Key 不进入响应与日志。</li>
 * </ul>
 */
class ConfigHandlerShareAccessTest {

    @TempDir
    Path tempDir;

    private SecurityMiddleware security;

    @BeforeEach
    void setUp() throws Exception {
        security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        // 认证关闭时 currentUsername 返回 owner（OperatorAuthorization 对 owner 放行）
        when(security.currentUsername(any())).thenReturn("owner");
    }

    private ConfigHandler handler(Config config) {
        return new ConfigHandler(config, security, mock(ProvidersHandler.class), null,
                mock(MarketplaceConfigManager.class), tempDir.resolve("config.json").toString());
    }

    private HttpExchange exchange(String method, String path, String body,
                                  String remoteHost, ByteArrayOutputStream out) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(out);
        when(exchange.getRemoteAddress()).thenReturn(
                new InetSocketAddress(remoteHost, 51234));
        return exchange;
    }

    private JsonNode json(ByteArrayOutputStream out) throws Exception {
        return WebUtils.MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void nonLoopbackRemoteIsRejected() throws Exception {
        Config config = Config.defaultConfig();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/export",
                "{\"confirm\":true,\"selection\":{\"providers\":[]}}", "10.20.30.40", out);

        handler(config).handle(exchange);

        JsonNode body = json(out);
        assertEquals("SHARE_NOT_LOOPBACK", body.path("code").asText());
        verify(exchange).sendResponseHeaders(eq(403), anyLong());
        // 连 body 都不该被读取：非本机调用不应有机会触发 PBKDF2
        verify(exchange, never()).getRequestBody();
    }

    @Test
    void loopbackButMissingAdminScopeIsRejected() throws Exception {
        // 只有团队模式才会真正按 scope 拒绝：构造一个无 operator.admin 的成员
        Config config = Config.defaultConfig();
        config.getTeam().setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser guest =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        guest.setRole("viewer");
        guest.setEnabled(true);
        config.getTeam().getUsers().put("guest", guest);
        // 只读角色没有 operator.admin
        config.getTeam().getRoles().put("viewer",
                com.zl.ai.gladosclaw.config.TeamConfig.TeamRole.of(
                        "view", java.util.List.of("operator.read"), "inherit"));
        when(security.currentUsername(any())).thenReturn("guest");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/export",
                "{\"confirm\":true,\"selection\":{\"providers\":[]}}", "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals("SHARE_FORBIDDEN", json(out).path("code").asText());
        verify(exchange).sendResponseHeaders(eq(403), anyLong());
    }

    @Test
    void exportWithoutConfirmIsRejectedBeforeEncryption() throws Exception {
        Config config = Config.defaultConfig();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/export",
                "{\"selection\":{\"providers\":[]}}", "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertEquals("SHARE_INVALID_VALUE", json(out).path("code").asText());
    }

    @Test
    void malformedShareTextIsReportedAs400() throws Exception {
        Config config = Config.defaultConfig();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/inspect",
                "{\"shareText\":\"not json\",\"password\":\"correct-horse-battery\"}",
                "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals(400, statusOf(exchange));
        assertEquals("SHARE_MALFORMED", json(out).path("code").asText());
    }

    @Test
    void importWithStaleRevisionConflictsBeforeDecrypt() throws Exception {
        Config config = Config.defaultConfig();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 版本号明显过期：应在解密前直接 409，不跑 PBKDF2
        HttpExchange exchange = exchange("POST", "/api/config/share/import",
                "{\"confirm\":true,\"shareText\":\"{}\",\"password\":\"correct-horse-battery\","
                        + "\"expectedConfigRevision\":1}",
                "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals(409, statusOf(exchange));
        JsonNode body = json(out);
        assertEquals("SHARE_REVISION_CONFLICT", body.path("code").asText());
        assertTrue(body.path("configRevision").asLong() > 1);
    }

    @Test
    void shareResponsesAreNotCacheable() throws Exception {
        Config config = Config.defaultConfig();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/inspect",
                "{\"shareText\":\"not json\",\"password\":\"x\"}", "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals("no-store", exchange.getResponseHeaders().getFirst("Cache-Control"));
    }

    @Test
    void oversizedBodyIsRejectedAs413() throws Exception {
        Config config = Config.defaultConfig();
        StringBuilder huge = new StringBuilder("{\"shareText\":\"");
        huge.append("A".repeat(WebUtils.MAX_REQUEST_BODY_SIZE + 16));
        huge.append("\"}");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpExchange exchange = exchange("POST", "/api/config/share/inspect",
                huge.toString(), "127.0.0.1", out);

        handler(config).handle(exchange);

        assertEquals(413, statusOf(exchange));
        assertEquals("SHARE_SIZE_EXCEEDED", json(out).path("code").asText());
    }

    private int statusOf(HttpExchange exchange) throws Exception {
        org.mockito.ArgumentCaptor<Integer> captor =
                org.mockito.ArgumentCaptor.forClass(Integer.class);
        verify(exchange).sendResponseHeaders(captor.capture(), anyLong());
        return captor.getValue();
    }
}
