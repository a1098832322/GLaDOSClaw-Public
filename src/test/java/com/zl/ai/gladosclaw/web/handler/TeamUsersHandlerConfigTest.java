package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TeamUsersHandlerConfigTest {

    @TempDir
    Path tempHome;

    private String originalUserHome;

    /**
     * 建用户成功会走 {@code WebUtils.saveConfig}，而它写的是
     * {@code ConfigLoader.getConfigPath()} = {@code $user.home/.glados/config.json}。
     * 测试里必须把这个根指到临时目录，否则一次全量测试就会把开发者真实的
     * {@code ~/.glados/config.json} 覆盖成测试夹具（真实事故：providers/models 全被替换）。
     *
     * <p>全局兜底见 {@code HomeSandbox}/{@code IsolatedHomeExtension}（JUnit 自动注册，
     * 把所有测试类的 home 指向沙箱）。这里是走真实 Handler 的用例，再收敛一次。</p>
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
    void configReadIsRedactedAndIncludesEditableSections() throws Exception {
        Config config = Config.defaultConfig();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        HttpExchange exchange = exchange("GET", "/api/team/config", "");

        new TeamUsersHandler(config, security).handle(exchange);

        String body = body(exchange);
        assertTrue(body.contains("\"roles\""));
        assertTrue(body.contains("\"users\""));
        assertTrue(body.contains("\"coAuthor\""));
        assertTrue(!body.contains("passwordHash"));
        assertEquals(200, responseStatus(exchange));
    }

    @Test
    void invalidConfigDoesNotPartiallyMutateTeam() throws Exception {
        Config config = Config.defaultConfig();
        String originalRole = config.getTeam().getDefaultRole();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        HttpExchange exchange = exchange("PUT", "/api/team/config", "{\"defaultRole\":\"missing\"}");

        new TeamUsersHandler(config, security).handle(exchange);

        assertEquals(originalRole, config.getTeam().getDefaultRole());
        assertEquals(400, responseStatus(exchange));
        assertTrue(body(exchange).contains("默认角色不存在"));
    }

    /**
     * 验收 §1 P0：仅大小写不同的用户名会在大小写不敏感的文件系统上共用日记目录，
     * 建用户时必须直接拒绝，而不是让两个账号静默共享私有数据。
     */
    @Test
    void caseVariantUsernameIsRejectedAtCreation() throws Exception {
        Config config = Config.defaultConfig();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");
        config.getTeam().setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser existing =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        existing.setRole("owner");
        existing.setEnabled(true);
        config.getTeam().getUsers().put("alice", existing);

        HttpExchange exchange = exchange("POST", "/api/team/users",
                "{\"username\":\"Alice\",\"password\":\"password123\"}");

        new TeamUsersHandler(config, security).handle(exchange);

        assertEquals(409, responseStatus(exchange));
        assertTrue(body(exchange).contains("大小写"), body(exchange));
        assertTrue(config.getTeam().getUser("Alice") == null,
                "冲突用户名不得被写入团队配置");
    }

    @Test
    void distinctUsernameIsAccepted() throws Exception {
        Config config = Config.defaultConfig();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        when(security.currentUsername(any())).thenReturn("alice");
        config.getTeam().setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser existing =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        existing.setRole("owner");
        existing.setEnabled(true);
        config.getTeam().getUsers().put("alice", existing);

        HttpExchange exchange = exchange("POST", "/api/team/users",
                "{\"username\":\"Carol\",\"password\":\"password123\"}");

        new TeamUsersHandler(config, security).handle(exchange);

        assertEquals(201, responseStatus(exchange), body(exchange));
        assertTrue(config.getTeam().getUser("Carol") != null);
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
