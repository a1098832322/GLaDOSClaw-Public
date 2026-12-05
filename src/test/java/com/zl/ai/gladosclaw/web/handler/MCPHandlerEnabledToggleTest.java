package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * /api/mcp 总开关的路由契约。
 *
 * <p>历史缺陷：前端把总开关发成 {@code POST /api/mcp}——那条路由是「添加服务器」，
 * 缺 {@code name} 时返回 400 {@code Server name is required}，于是总开关永远打不开。
 * 这里同时锁住两侧：{@code PUT} 必须持久化 enabled，{@code POST} 必须仍是添加语义。</p>
 */
class MCPHandlerEnabledToggleTest {

    @TempDir
    Path tempHome;

    private String originalUserHome;

    /**
     * PUT 成功分支会走 {@code WebUtils.saveConfig}，写入
     * {@code $user.home/.glados/config.json}；不隔离就会覆盖开发者真实配置。
     */
    @BeforeEach
    void isolateConfigHome() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
    }

    @AfterEach
    void restoreConfigHome() {
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void putTogglesEnabledAndPersistsToDisk() throws Exception {
        Config config = Config.defaultConfig();
        config.getMcpServers().setEnabled(true);
        HttpExchange exchange = exchange("PUT", "/api/mcp", "{\"enabled\":false}");

        new MCPHandler(config, security()).handle(exchange);

        assertEquals(200, responseStatus(exchange), body(exchange));
        assertFalse(config.getMcpServers().isEnabled(), "内存状态应跟随开关");
        assertFalse(ConfigLoader.load(configPath()).getMcpServers().isEnabled(),
                "开关必须落盘，否则重启后回到旧值");
    }

    @Test
    void putCanReEnableAfterDisable() throws Exception {
        Config config = Config.defaultConfig();
        config.getMcpServers().setEnabled(false);
        HttpExchange exchange = exchange("PUT", "/api/mcp", "{\"enabled\":true}");

        new MCPHandler(config, security()).handle(exchange);

        assertEquals(200, responseStatus(exchange), body(exchange));
        assertTrue(config.getMcpServers().isEnabled());
        assertTrue(ConfigLoader.load(configPath()).getMcpServers().isEnabled());
    }

    @Test
    void postIsAddServerAndRejectsMissingName() throws Exception {
        Config config = Config.defaultConfig();
        config.getMcpServers().setEnabled(true);
        HttpExchange exchange = exchange("POST", "/api/mcp", "{\"enabled\":false}");

        new MCPHandler(config, security()).handle(exchange);

        // 总开关误用 POST 时的真实响应：这条路径不会修改 enabled。
        assertEquals(400, responseStatus(exchange));
        assertTrue(body(exchange).contains("Server name is required"), body(exchange));
        assertTrue(config.getMcpServers().isEnabled(), "添加服务器的失败不应改动总开关");
    }

    private String configPath() throws Exception {
        return ConfigLoader.getConfigPath();
    }

    private SecurityMiddleware security() throws Exception {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        return security;
    }

    private HttpExchange exchange(String method, String path, String requestBody) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(requestBody.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }

    private String body(HttpExchange exchange) {
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }

    private int responseStatus(HttpExchange exchange) {
        try {
            var invocation = org.mockito.Mockito.mockingDetails(exchange).getInvocations().stream()
                    .filter(item -> "sendResponseHeaders".equals(item.getMethod().getName()))
                    .findFirst().orElseThrow();
            return (int) invocation.getArguments()[0];
        } catch (Exception e) {
            throw new AssertionError("response status was not written", e);
        }
    }
}
