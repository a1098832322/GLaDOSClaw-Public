package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验收报告 §4.1 P0：记忆库/候选/来源/统计/撤销等 Memory API 的双用户隔离。
 *
 * <p>用真实 {@code HttpServer} + Bearer 身份覆盖：列表与计数不跨用户暴露、来源追踪
 * 与条目级写操作对不可见条目一律 404（不泄露存在性）、全局写操作（批量晋升/回填/
 * 自动化档位）只对可写共享数据的角色开放、自动化审计对隔离角色隐藏、未认证请求
 * 在认证层被拒绝、单用户部署行为完全不变。</p>
 */
@DisplayName("记忆库 API 多用户授权集成测试")
class MemoryHandlerLibraryAuthorizationTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore authSessions;
    private SessionManager sessionManager;
    private TeamSessionStore teamSessionStore;
    private MemoryStore memoryStore;
    private Config config;

    private MemoryEntry aliceEntry;
    private MemoryEntry bobEntry;
    private MemoryEntry bobOwnedEntry;
    private MemoryEntry sharedEntry;

    @BeforeEach
    void setUp() throws Exception {
        // 纵深防御：全局测试 home 沙箱已把 user.home 指到临时目录，这里再收敛一次。
        // 任何触发 WebUtils.saveConfig 的分支不隔离就会覆盖真实 ~/.glados/config.json。
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        // alice 是 owner（sessionsOthers=write，可管理共享数据）；
        // bob 是 isolated（sessionsOthers=none，只能看到自己的条目）。
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, authSessions);
        sessionManager = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());

        // 会话归属：各自的会话登记到各自名下（web:carol-1 无归属，fail closed）
        teamSessionStore.ensure("web:alice-1", "alice");
        teamSessionStore.ensure("web:bob-1", "bob");

        memoryStore = new MemoryStore(workspace.toString());
        // alice 的候选：来源会话归属 alice
        aliceEntry = candidate("alice 的部署偏好：偏好浅色主题", "web:alice-1", null);
        // bob 的候选：来源会话归属 bob
        bobEntry = candidate("bob 的部署偏好：偏好深色主题", "web:bob-1", null);
        // bob 显式确认过的条目：带 actor 标记（如 HTTP 确认动作写入的条目）
        bobOwnedEntry = candidate("bob 手工确认保留的事实", null, "bob");
        // 无归属共享条目（agent 级记忆 / 历史数据）：仅对可查看他人会话的角色可见
        sharedEntry = candidate("共享的工具使用约定", null, null);
        memoryStore.appendEntries(List.of(aliceEntry, bobEntry, bobOwnedEntry, sharedEntry));

        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(memoryStore);
        when(runtime.getSessionManager()).thenReturn(sessionManager);
        when(runtime.getMemoryEvolver()).thenReturn(null);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_MEMORY,
                new MemoryHandler(config, security, runtime, teamSessionStore)::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser teamUser = new TeamConfig.TeamUser();
        teamUser.setRole(role);
        teamUser.setEnabled(true);
        return teamUser;
    }

    /** 构造能通过结构晋升门槛的候选条目（用户确认 + OWNER 来源 + 交互会话）。 */
    private static MemoryEntry candidate(String content, String sessionKey, String actor) {
        List<String> tags = new ArrayList<>(List.of("test"));
        if (sessionKey != null) tags.add("session_key:" + sessionKey);
        MemoryEntry entry = new MemoryEntry(content, 0.7, tags, "test_source",
                MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        entry.setUserConfirmed(true);
        entry.setConfirmedAt(java.time.Instant.now());
        if (actor != null) entry.setActor(actor);
        return entry;
    }

    private String bearer(String username) {
        return "Bearer " + authSessions.create(username);
    }

    private HttpResponse<String> send(String method, String path, String username, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        if (username != null) builder.header("Authorization", bearer(username));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    // ==================== 用例 ====================

    @Test
    void libraryListsAndCountsNeverCrossUsers() throws Exception {
        HttpResponse<String> bobLibrary = send("GET", "/api/memory/library?type=short_term", "bob", null);
        assertEquals(200, bobLibrary.statusCode(), bobLibrary.body());
        String bobBody = bobLibrary.body();
        assertTrue(bobBody.contains("bob 的部署偏好"), bobBody);
        assertTrue(bobBody.contains("bob 手工确认保留的事实"), "显式 actor 标记的条目对本人可见：" + bobBody);
        assertFalse(bobBody.contains("alice 的部署偏好"), "bob 的列表不得包含 alice 的条目：" + bobBody);
        assertFalse(bobBody.contains("共享的工具使用约定"),
                "隔离角色不可见无归属共享条目（fail closed）：" + bobBody);
        assertTrue(bobBody.contains("\"counts\":{\"short_term\":2,\"long_term\":0,\"archived\":0}"),
                "counts 与列表同一套可见性：" + bobBody);

        // owner（write 角色）可见全部：自己的、bob 的、共享的
        String aliceBody = send("GET", "/api/memory/library?type=short_term", "alice", null).body();
        assertTrue(aliceBody.contains("alice 的部署偏好"), aliceBody);
        assertTrue(aliceBody.contains("bob 的部署偏好"), "owner 可按团队角色查看他人条目：" + aliceBody);
        assertTrue(aliceBody.contains("共享的工具使用约定"), "owner 可管理共享条目：" + aliceBody);
    }

    @Test
    void candidateListAndStatsAreFilteredPerActor() throws Exception {
        String bobBody = send("GET", "/api/memory/candidates", "bob", null).body();
        assertTrue(bobBody.contains("bob 的部署偏好"), bobBody);
        assertFalse(bobBody.contains("alice 的部署偏好"), bobBody);
        assertFalse(bobBody.contains("共享的工具使用约定"), bobBody);
        // stats 与 items 同源：total 只数可见条目
        assertTrue(bobBody.contains("\"total\":2"), "候选统计按可见范围重算：" + bobBody);

        String aliceBody = send("GET", "/api/memory/candidates", "alice", null).body();
        assertTrue(aliceBody.contains("\"total\":4"), "owner 统计覆盖可见的全部条目：" + aliceBody);
    }

    @Test
    void sourcesOfAnotherUsersEntryReturnNotFound() throws Exception {
        HttpResponse<String> denied = send("GET",
                "/api/memory/entries/" + aliceEntry.getId() + "/sources", "bob", null);
        assertEquals(404, denied.statusCode(), denied.body());

        HttpResponse<String> allowed = send("GET",
                "/api/memory/entries/" + aliceEntry.getId() + "/sources", "alice", null);
        assertEquals(200, allowed.statusCode(), allowed.body());
        assertTrue(allowed.body().contains("web:alice-1"), allowed.body());
    }

    @Test
    void candidateMutationsOnAnotherUsersEntryAreNotFound() throws Exception {
        // 忽略
        HttpResponse<String> ignored = send("POST",
                "/api/memory/candidates/" + aliceEntry.getId() + "/ignore", "bob",
                "{\"reason\":\"user_ignored\"}");
        assertEquals(404, ignored.statusCode(), ignored.body());
        // 编辑
        HttpResponse<String> edited = send("PUT",
                "/api/memory/candidates/" + aliceEntry.getId(), "bob",
                "{\"content\":\"被 bob 篡改的内容\"}");
        assertEquals(404, edited.statusCode(), edited.body());
        // 确认
        HttpResponse<String> confirmed = send("POST",
                "/api/memory/candidates/" + aliceEntry.getId() + "/confirm", "bob", "{}");
        assertEquals(404, confirmed.statusCode(), confirmed.body());

        // 越权请求不得改变 alice 的条目（条目在 setUp 里就带 userConfirmed 标记，
        // 这里校验的是越权请求没有产生任何新状态变化）
        java.time.Instant confirmedAtBefore = aliceEntry.getConfirmedAt();
        MemoryEntry after = memoryStore.findEntry(aliceEntry.getId());
        assertFalse(after.isRejected(), "越权忽略不得生效");
        assertEquals(confirmedAtBefore, after.getConfirmedAt(), "越权确认不得生效");
        assertEquals("alice 的部署偏好：偏好浅色主题", after.getContent(), "越权编辑不得生效");

        // 对照组：alice 确认他人条目应通过权限闸门（mock runtime 未注入 evolver，
        // 请求止步于下游 500/503，而不是被范围闸门拒绝的 403/404）
        HttpResponse<String> own = send("POST",
                "/api/memory/candidates/" + bobEntry.getId() + "/confirm", "alice", "{}");
        assertTrue(own.statusCode() == 500 || own.statusCode() == 503,
                "owner 确认他人条目应通过范围闸门：" + own.body());
    }

    @Test
    void entryMutationsOnAnotherUsersEntryAreNotFound() throws Exception {
        for (String action : List.of("remove", "restore", "unpromote")) {
            HttpResponse<String> denied = send("POST",
                    "/api/memory/entries/" + aliceEntry.getId() + "/" + action, "bob", null);
            assertEquals(404, denied.statusCode(), action + "：" + denied.body());
        }
        // alice 的条目仍在库中，未被归档或撤销
        assertNotNull(memoryStore.findEntry(aliceEntry.getId()));
        assertFalse(memoryStore.findEntry(aliceEntry.getId()).isPromoted() == false
                && memoryStore.getArchivedEntries().stream()
                        .anyMatch(entry -> entry.getId().equals(aliceEntry.getId())),
                "越权 remove 不得把 alice 的条目归档");
    }

    @Test
    void globalWriteOperationsAreRestrictedToSharedWriters() throws Exception {
        // bob（isolated）不能执行影响共享记忆库的全局操作
        assertEquals(403, send("POST", "/api/memory/promote", "bob",
                "{\"limit\":20,\"apply\":false}").statusCode());
        assertEquals(403, send("POST", "/api/memory/backfill",
                "bob", "{\"stageShortTerm\":false}").statusCode());
        assertEquals(403, send("POST", "/api/memory/dreaming/enabled",
                "bob", "{\"enabled\":false}").statusCode());
        assertEquals(403, send("POST", "/api/memory/dreaming/schedule",
                "bob", "{\"frequency\":\"03:00\",\"timezone\":\"UTC\"}").statusCode());
        assertEquals(403, send("POST", "/api/memory/automation/tier",
                "bob", "{\"tier\":\"balanced\"}").statusCode());

        // alice（owner，write）通过权限闸门；evolver 未注入时是 503 而不是 403
        assertEquals(503, send("POST", "/api/memory/promote", "alice",
                "{\"limit\":20,\"apply\":false}").statusCode());
    }

    @Test
    void reflectionCandidatesAreFilteredBySourceOwnership() throws Exception {
        var reflections = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore(
                workspace.toString());
        var aliceItem = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItem(
                "r-alice-1", "decision", "alice 的反思内容", "web:alice-1", "alice 的会话", 1, "high");
        var bobItem = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItem(
                "r-bob-1", "user_correction", "bob 的反思内容", "web:bob-1", "bob 的会话", 1, "high");
        var orphanItem = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItem(
                "r-orphan-1", "decision", "无来源的反思内容", null, null, null, null);
        reflections.addAll(List.of(aliceItem, bobItem, orphanItem));

        String bobBody = send("GET", "/api/memory/reflections", "bob", null).body();
        assertTrue(bobBody.contains("bob 的反思内容"), bobBody);
        assertFalse(bobBody.contains("alice 的反思内容"), bobBody);
        assertFalse(bobBody.contains("无来源的反思内容"),
                "无来源候选对隔离角色不可见（fail closed）：" + bobBody);
        assertTrue(bobBody.contains("\"counts\":{\"pending\":1}"),
                "counts 按可见范围重算：" + bobBody);

        // bob 不能确认/忽略别人的反思候选
        assertEquals(404, send("POST",
                "/api/memory/reflections/" + aliceItem.getId() + "/confirm", "bob", "{}").statusCode());
        assertEquals(404, send("POST",
                "/api/memory/reflections/" + aliceItem.getId() + "/ignore", "bob", null).statusCode());
        assertEquals("pending", reflections.find(aliceItem.getId()).getStatus(),
                "越权请求不得改变 alice 的反思候选状态");
    }

    @Test
    void reviewSummaryCountsOnlyVisibleMemoryCandidates() throws Exception {
        String bobSummary = send("GET", "/api/memory/review-summary", "bob", null).body();
        assertTrue(bobSummary.contains("\"memory\":2"), "复盘聚合只数 bob 可见的候选：" + bobSummary);

        String aliceSummary = send("GET", "/api/memory/review-summary", "alice", null).body();
        assertTrue(aliceSummary.contains("\"memory\":4"), aliceSummary);
    }

    @Test
    void automationAuditIsHiddenFromIsolatedUsers() throws Exception {
        // 先写入一条影子审计记录（内容只含决策与哈希，不含记忆原文）
        var audit = new com.zl.ai.gladosclaw.memory.ShadowAuditStore(workspace.toString());
        var record = WebUtils.MAPPER.createObjectNode();
        record.put("decision", "WOULD_PROMOTE");
        record.put("contentHash", "abc");
        audit.record(record);

        String bobBody = send("GET", "/api/memory/automation", "bob", null).body();
        assertTrue(bobBody.contains("\"recentDecisions\":[]"),
                "隔离角色不可见共享审计记录：" + bobBody);
        assertTrue(bobBody.contains("\"total\":0"), bobBody);

        String aliceBody = send("GET", "/api/memory/automation", "alice", null).body();
        assertTrue(aliceBody.contains("WOULD_PROMOTE"), "owner 可见审计记录：" + aliceBody);
        assertTrue(aliceBody.contains("\"total\":1"), aliceBody);
    }

    @Test
    void overviewStatsReflectOnlyVisibleEntries() throws Exception {
        String bobBody = send("GET", "/api/memory", "bob", null).body();
        assertTrue(bobBody.contains("\"structured_entries\":2"), "统计只数可见条目：" + bobBody);

        String aliceBody = send("GET", "/api/memory", "alice", null).body();
        assertTrue(aliceBody.contains("\"structured_entries\":4"), aliceBody);
    }

    @Test
    void unauthenticatedRequestIsRejectedWhenTeamModeIsOn() throws Exception {
        HttpResponse<String> anonymous = send("GET", "/api/memory/library", null, null);
        assertEquals(401, anonymous.statusCode(), anonymous.body());
    }

    @Test
    void singleUserDeploymentKeepsSeeingEverythingWithoutTeamMode() throws Exception {
        Config solo = new Config();
        solo.getAgent().setWorkspace(workspace.toString());
        AuthSessionStore soloAuth = new AuthSessionStore(3_600_000L, 3_600_000L);

        AgentRuntime soloRuntime = mock(AgentRuntime.class);
        when(soloRuntime.getMemoryStore()).thenReturn(memoryStore);
        when(soloRuntime.getSessionManager()).thenReturn(sessionManager);
        when(soloRuntime.getMemoryEvolver()).thenReturn(null);

        HttpServer soloServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        soloServer.createContext(WebUtils.API_MEMORY, new MemoryHandler(solo,
                new SecurityMiddleware(solo, soloAuth), soloRuntime, null)::handle);
        soloServer.start();
        try {
            String soloBase = "http://127.0.0.1:" + soloServer.getAddress().getPort();
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(soloBase + "/api/memory/library"))
                            .header("Authorization", "Bearer " + soloAuth.create("solo-user"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode(), response.body());
            // 未启用团队时不做任何过滤：所有条目（包括无归属共享条目）保持既有行为
            assertTrue(response.body().contains("共享的工具使用约定"), response.body());
            assertTrue(response.body().contains("alice 的部署偏好"), response.body());
        } finally {
            soloServer.stop(0);
        }
    }
}
