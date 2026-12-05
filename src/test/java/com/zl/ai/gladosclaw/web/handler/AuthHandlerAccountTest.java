package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.PasswordHashing;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 账号自身维护接口：改用户名/显示名、恢复码生成与凭恢复码重置密码。
 *
 * <p>这些路径都会写 {@code ~/.glados/config.json}，测试必须把 user.home 指到临时目录，
 * 否则会覆盖开发者本机配置。</p>
 */
class AuthHandlerAccountTest {

    private static final String PASSWORD = "password-123";

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private Config config;
    private SecurityMiddleware security;
    private AuthSessionStore sessionStore;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        config = Config.defaultConfig();
        config.getGateway().setUsername("owner");
        config.getGateway().setPassword("");
        config.getGateway().setPasswordHash(PasswordHashing.hash(PASSWORD));
        security = mock(SecurityMiddleware.class);
        sessionStore = mock(AuthSessionStore.class);
        when(security.checkAuth(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("owner");
        when(security.clientIp(any())).thenReturn("127.0.0.1");
        when(security.checkLoginAllowed(anyString())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", originalUserHome);
    }

    private AuthHandler handler() {
        return new AuthHandler(config, security, sessionStore);
    }

    @Test
    void displayNameUpdateNeedsNoPasswordAndKeepsSession() throws Exception {
        HttpExchange exchange = exchange("PUT", "/api/auth/account", "{\"displayName\":\"本机所有者\"}");

        handler().handle(exchange);

        assertEquals(200, responseStatus(exchange), body(exchange));
        assertEquals("本机所有者", config.getGateway().getDisplayName());
        assertEquals("owner", config.getGateway().getUsername());
        assertTrue(body(exchange).contains("\"requiresLogin\":false"), body(exchange));
        verify(sessionStore, never()).revokeAllFor(anyString());
    }

    @Test
    void renameWithoutCurrentPasswordIsRejected() throws Exception {
        HttpExchange exchange = exchange("PUT", "/api/auth/account", "{\"username\":\"new-owner\"}");

        handler().handle(exchange);

        assertEquals(400, responseStatus(exchange), body(exchange));
        assertTrue(body(exchange).contains("当前密码错误"), body(exchange));
        assertEquals("owner", config.getGateway().getUsername(), "失败时用户名不得改变");
        verify(sessionStore, never()).revokeAllFor(anyString());
    }

    @Test
    void renameWithPasswordSwitchesIdentityAndRevokesSessions() throws Exception {
        HttpExchange exchange = exchange("PUT", "/api/auth/account",
                "{\"username\":\"new-owner\",\"displayName\":\"新名字\",\"currentPassword\":\"" + PASSWORD + "\"}");

        handler().handle(exchange);

        assertEquals(200, responseStatus(exchange), body(exchange));
        assertEquals("new-owner", config.getGateway().getUsername());
        assertEquals("新名字", config.getGateway().getDisplayName());
        assertTrue(body(exchange).contains("\"requiresLogin\":true"), body(exchange));
        verify(sessionStore).revokeAllFor("owner");
    }

    @Test
    void invalidUsernameIsRejectedBeforeSaving() throws Exception {
        HttpExchange exchange = exchange("PUT", "/api/auth/account",
                "{\"username\":\"has space\",\"currentPassword\":\"" + PASSWORD + "\"}");

        handler().handle(exchange);

        assertEquals(400, responseStatus(exchange), body(exchange));
        assertEquals("owner", config.getGateway().getUsername());
    }

    @Test
    void recoveryCodeRotatesThenResetsPasswordExactlyOnce() throws Exception {
        HttpExchange rotate = exchange("POST", "/api/auth/recovery-code",
                "{\"currentPassword\":\"" + PASSWORD + "\"}");
        handler().handle(rotate);
        assertEquals(200, responseStatus(rotate), body(rotate));
        String code = WebUtils.MAPPER.readTree(body(rotate)).path("recoveryCode").asText();
        assertTrue(code.matches("^[A-HJ-NP-Z2-9]{4}(-[A-HJ-NP-Z2-9]{4}){3}$"), code);
        assertTrue(config.getGateway().getPasswordRecoveryHash() != null, "服务端只保存恢复码哈希");

        HttpExchange first = exchange("POST", "/api/auth/password/recovery",
                "{\"username\":\"owner\",\"recoveryCode\":\"" + code + "\",\"newPassword\":\"brand-new-pass\"}");
        handler().handle(first);
        assertEquals(200, responseStatus(first), body(first));
        assertTrue(config.getGateway().verifyPassword("brand-new-pass"), "新密码应生效");
        assertNull(config.getGateway().getPasswordRecoveryHash(), "恢复码用后必须作废");
        verify(sessionStore).revokeAllFor("owner");

        HttpExchange replay = exchange("POST", "/api/auth/password/recovery",
                "{\"username\":\"owner\",\"recoveryCode\":\"" + code + "\",\"newPassword\":\"another-pass\"}");
        handler().handle(replay);
        assertEquals(400, responseStatus(replay), body(replay));
        assertTrue(config.getGateway().verifyPassword("brand-new-pass"), "重放不得改密码");
    }

    @Test
    void recoveryWithWrongCodeKeepsPasswordAndCountsFailure() throws Exception {
        HttpExchange rotate = exchange("POST", "/api/auth/recovery-code",
                "{\"currentPassword\":\"" + PASSWORD + "\"}");
        handler().handle(rotate);
        String code = WebUtils.MAPPER.readTree(body(rotate)).path("recoveryCode").asText();
        String wrong = "AAAA-BBBB-CCCC-DDDD".equals(code) ? "BBBB-CCCC-DDDD-EEEE" : "AAAA-BBBB-CCCC-DDDD";

        HttpExchange reset = exchange("POST", "/api/auth/password/recovery",
                "{\"username\":\"owner\",\"recoveryCode\":\"" + wrong + "\",\"newPassword\":\"attacker-pass\"}");
        handler().handle(reset);

        assertEquals(400, responseStatus(reset), body(reset));
        assertTrue(config.getGateway().verifyPassword(PASSWORD), "失败时密码不得改变");
        verify(security).recordLoginFailure("127.0.0.1");
    }

    @Test
    void recoveryForUnknownUserDoesNotRevealExistence() throws Exception {
        HttpExchange reset = exchange("POST", "/api/auth/password/recovery",
                "{\"username\":\"nobody\",\"recoveryCode\":\"AAAA-BBBB-CCCC-DDDD\",\"newPassword\":\"whatever-123\"}");
        handler().handle(reset);

        assertEquals(400, responseStatus(reset), body(reset));
        assertEquals("用户名或恢复码不正确", WebUtils.MAPPER.readTree(body(reset)).path("error").asText());
    }

    @Test
    void rotateRejectsWrongPassword() throws Exception {
        HttpExchange rotate = exchange("POST", "/api/auth/recovery-code", "{\"currentPassword\":\"nope\"}");
        handler().handle(rotate);

        assertEquals(400, responseStatus(rotate), body(rotate));
        assertNull(config.getGateway().getPasswordRecoveryHash());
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
