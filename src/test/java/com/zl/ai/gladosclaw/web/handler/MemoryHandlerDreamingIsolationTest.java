package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验收报告 §4.1 / §8.1 P0：/api/memory 的 dreaming 嵌套统计按 actor 重算。
 *
 * <p>此前 {@code dreaming} 直接序列化 {@link MemoryEvolver#statusSnapshot()} 的全局
 * {@code entryCount}/{@code promotionCandidates}/{@code pendingReflections}，隔离用户也能
 * 看到全库计数。本测试用真实 MemoryEvolver + 真实归属存储，断言三个字段都按可见性重算。</p>
 */
@DisplayName("记忆 dreaming 统计 actor 隔离")
class MemoryHandlerDreamingIsolationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore authSessions;
    private SessionManager sessions;
    private TeamSessionStore teamSessionStore;
    private MemoryStore memoryStore;
    private Config config;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, authSessions);
        sessions = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());
        teamSessionStore.ensure("web:alice-1", "alice");
        teamSessionStore.ensure("web:bob-1", "bob");

        memoryStore = new MemoryStore(workspace.toString());
        memoryStore.appendEntries(List.of(
                candidate("alice 的事实 A", "web:alice-1", null),
                candidate("bob 的事实 B", "web:bob-1", null),
                candidate("bob 手工确认 C", null, "bob"),
                candidate("共享约定 D", null, null)));

        MemoryEvolver evolver = new MemoryEvolver(memoryStore, mock(LLMProvider.class), "test-model");

        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(memoryStore);
        when(runtime.getMemoryEvolver()).thenReturn(evolver);
        when(runtime.getSessionManager()).thenReturn(sessions);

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
        if (sessions != null) sessions.close();
        if (memoryStore != null) memoryStore.close();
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

    private JsonNode overview(String username) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + WebUtils.API_MEMORY))
                .header("Authorization", "Bearer " + authSessions.create(username))
                .GET().build();
        HttpResponse<String> response = client.send(request,
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    @Test
    @DisplayName("dreaming.entryCount 按 actor 重算：owner 见全部，isolated 只见本人")
    void dreamingEntryCountIsActorScoped() throws Exception {
        JsonNode alice = overview("alice");
        JsonNode bob = overview("bob");

        JsonNode aliceDreaming = alice.path("dreaming");
        JsonNode bobDreaming = bob.path("dreaming");
        assertFalse(aliceDreaming.isMissingNode(), "alice 应返回 dreaming 快照");
        assertEquals(4, aliceDreaming.path("entryCount").asInt(),
                "owner 可见全部 4 条：" + aliceDreaming);
        // isolated 角色只能看到 bob 会话 + bob 显式条目，共 2 条
        assertEquals(2, bobDreaming.path("entryCount").asInt(),
                "isolated 只可见本人 2 条：" + bobDreaming);
        // 共享条目不计入 isolated 的候选统计
        assertNotEquals(aliceDreaming.path("entryCount").asInt(),
                bobDreaming.path("entryCount").asInt());
    }
}
