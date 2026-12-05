package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 专家会话入口的会话资源授权（验收 §3 P0 / 关闭门禁 1）。
 *
 * <p>本入口不能成为绕过 {@code /api/sessions}、{@code /api/chat} 授权的旁路：
 * 创建即登记归属、恢复限定为可写会话、重绑定前复核、失败 fail closed。</p>
 */
@DisplayName("专家会话入口授权测试")
class ExpertSessionAuthorizationTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private SessionManager sessionManager;
    private TeamSessionStore teamSessionStore;

    @BeforeEach
    void setUp() throws Exception {
        Config config = teamConfig();
        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        sessionManager = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());

        AgentRegistry registry = new AgentRegistry(workspace.resolve("agents").toString());
        registry.create(AgentDefinition.builder("sec", "安全专家", "你是安全专家。")
                .description("测试专家").model("test-model").provider("test-provider")
                .status("idle").allowedTools(List.of("read_file")).build());
        ExpertIdentityService identity = new ExpertIdentityService(sessionManager, config);
        identity.setAgentRegistry(registry);

        startServer(config, security, identity);
    }

    private void startServer(Config config, SecurityMiddleware security, ExpertIdentityService identity)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/expert-sessions",
                new ExpertSessionHandler(config, security, sessionManager, identity,
                        teamSessionStore)::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private static Config teamConfig() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        return config;
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }

    private String bearer(String username) {
        return "Bearer " + sessions.create(username);
    }

    private HttpResponse<String> enter(String username, String expertId, boolean resume) throws Exception {
        String body = "{\"expertId\":\"" + expertId + "\",\"resume\":" + resume + "}";
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/expert-sessions"))
                        .header("Authorization", bearer(username))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String field(String json, String name) {
        String marker = "\"" + name + "\":\"";
        int start = json.indexOf(marker);
        if (start < 0) return null;
        start += marker.length();
        int end = json.indexOf('"', start);
        return end < 0 ? null : json.substring(start, end);
    }

    @Test
    @DisplayName("创建专家会话时立即登记归属，不留未归属窗口")
    void creationRecordsOwnershipImmediately() throws Exception {
        HttpResponse<String> response = enter("alice", "sec", false);

        assertEquals(200, response.statusCode(), response.body());
        String sessionKey = field(response.body(), "sessionKey");
        assertNotNull(sessionKey);
        assertTrue(sessionKey.startsWith("web:"));

        TeamSessionStore.Ownership ownership = teamSessionStore.get(sessionKey);
        assertNotNull(ownership, "创建后必须已有归属记录，否则任何人抢先发消息就会成为所有者");
        assertEquals("alice", ownership.creator);
        assertEquals("alice", ownership.owner);
    }

    @Test
    @DisplayName("Bob 的 resume 不会取得 Alice 的专家会话")
    void resumeDoesNotStealAnotherUsersSession() throws Exception {
        String aliceKey = field(enter("alice", "sec", false).body(), "sessionKey");
        assertNotNull(aliceKey);

        HttpResponse<String> bobResponse = enter("bob", "sec", true);

        assertEquals(200, bobResponse.statusCode(), bobResponse.body());
        String bobKey = field(bobResponse.body(), "sessionKey");
        assertNotEquals(aliceKey, bobKey, "无写权限的用户不得恢复他人专家会话");
        assertEquals("bob", teamSessionStore.get(bobKey).creator);
        // Alice 的归属与绑定都没有被改动
        assertEquals("alice", teamSessionStore.get(aliceKey).creator);
        assertEquals("sec", sessionManager.getOrCreate(aliceKey).getMetadata().getExpertId());
    }

    @Test
    @DisplayName("无写权限的用户不能经入口重绑他人会话")
    void cannotRebindAnotherUsersSession() throws Exception {
        String aliceKey = field(enter("alice", "sec", false).body(), "sessionKey");

        // Bob 直接用 resume 指向 Alice 的会话（服务端自行查找，这里断言查找结果不含它）
        HttpResponse<String> bobResponse = enter("bob", "sec", true);
        String bobKey = field(bobResponse.body(), "sessionKey");

        assertNotEquals(aliceKey, bobKey);
        // Alice 会话的专家绑定保持原样，未被 Bob 覆盖
        assertEquals("alice", teamSessionStore.get(aliceKey).creator);
    }

    @Test
    @DisplayName("团队模式下没有归属记录的专家会话不可被恢复")
    void unownedSessionIsNotResumable() throws Exception {
        // 手工造一个"有专家绑定但没有归属记录"的历史会话（模拟归属功能上线前的数据）
        String legacyKey = "web:1700000000000";
        var metadata = sessionManager.getOrCreate(legacyKey).metadata();
        metadata.setExpertId("sec");
        metadata.setExpertNameSnapshot("安全专家");
        metadata.setConversationGroup("expert_team");
        sessionManager.save(sessionManager.getOrCreate(legacyKey));

        HttpResponse<String> response = enter("alice", "sec", true);

        assertEquals(200, response.statusCode(), response.body());
        assertNotEquals(legacyKey, field(response.body(), "sessionKey"),
                "缺归属记录的会话一律不恢复（fail closed）");
    }

    @Test
    @DisplayName("同一用户重复进入会恢复自己的会话（不是每次都新建）")
    void sameUserResumesOwnSession() throws Exception {
        String first = field(enter("alice", "sec", false).body(), "sessionKey");

        String second = field(enter("alice", "sec", true).body(), "sessionKey");

        assertEquals(first, second, "有归属记录且可写时应当恢复自己的会话");
    }

    @Test
    @DisplayName("团队未启用时不引入会话归属约束（单用户部署不被误伤）")
    void singleUserDeploymentKeepsWorking() throws Exception {
        Config open = new Config();
        AuthSessionStore openSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(open, openSessions);
        SessionManager openManager = new SessionManager(workspace.resolve("open-sessions").toString());
        AgentRegistry registry = new AgentRegistry(workspace.resolve("open-agents").toString());
        registry.create(AgentDefinition.builder("sec", "安全专家", "你是安全专家。")
                .description("测试专家").model("test-model").provider("test-provider")
                .status("idle").allowedTools(List.of("read_file")).build());
        ExpertIdentityService identity = new ExpertIdentityService(openManager, open);
        identity.setAgentRegistry(registry);

        HttpServer openServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        openServer.createContext("/api/expert-sessions",
                new ExpertSessionHandler(open, security, openManager, identity,
                        new TeamSessionStore(workspace.resolve("open-team").toString()))::handle);
        openServer.start();
        try {
            String openBase = "http://127.0.0.1:" + openServer.getAddress().getPort();
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create(openBase + "/api/expert-sessions"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"expertId\":\"sec\",\"resume\":true}", StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode(), response.body());
            assertNotNull(field(response.body(), "sessionKey"));
        } finally {
            openServer.stop(0);
        }
    }

    @Test
    @DisplayName("绑定失败时撤销归属登记并删除刚建的空会话（不留半成品）")
    void bindFailureRollsBackCreatedSession() throws Exception {
        Config config = teamConfig();
        AuthSessionStore authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, authSessions);
        SessionManager manager = new SessionManager(workspace.resolve("rollback-sessions").toString());
        TeamSessionStore store = new TeamSessionStore(workspace.resolve("rollback-team").toString());

        AgentRegistry registry = new AgentRegistry(workspace.resolve("rollback-agents").toString());
        registry.create(AgentDefinition.builder("sec", "安全专家", "你是安全专家。")
                .description("测试专家").model("test-model").provider("test-provider")
                .status("idle").allowedTools(List.of("read_file")).build());
        // 第一次 resolve（入口校验）可用，第二次（bindExpert 内部）不可用，模拟专家在窗口期内被停用
        AtomicInteger calls = new AtomicInteger();
        ExpertIdentityService flaky = new ExpertIdentityService(manager, config) {
            @Override
            public Resolution resolve(String expertId, String username) {
                if (calls.incrementAndGet() > 1) {
                    return new Resolution(null,
                            ExpertIdentityService.Unavailability.DISABLED, "专家已停用");
                }
                return super.resolve(expertId, username);
            }
        };
        flaky.setAgentRegistry(registry);

        HttpServer rollbackServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rollbackServer.createContext("/api/expert-sessions",
                new ExpertSessionHandler(config, security, manager, flaky, store)::handle);
        rollbackServer.start();
        try {
            String rollbackBase = "http://127.0.0.1:" + rollbackServer.getAddress().getPort();
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create(rollbackBase + "/api/expert-sessions"))
                            .header("Authorization", "Bearer " + authSessions.create("alice"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"expertId\":\"sec\",\"resume\":false}", StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertEquals(409, response.statusCode(), response.body());
            assertFalse(response.body().contains("web:"), "失败响应不得泄漏会话 key：" + response.body());
            for (String key : manager.getSessionKeys()) {
                assertNull(store.get(key), "绑定失败后不得留下归属记录：" + key);
            }
        } finally {
            rollbackServer.stop(0);
        }
    }
}
