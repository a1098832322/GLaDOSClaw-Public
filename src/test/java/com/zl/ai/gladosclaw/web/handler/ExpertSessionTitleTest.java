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

import static org.junit.jupiter.api.Assertions.*;

/**
 * 专家会话标题快照与重命名（验收 §3 P1 / 关闭门禁 4）。
 *
 * <p>标题默认按"专家名 · 会话标题"展示；用户重命名后不得再被专家名前缀覆盖或重复拼接；
 * 重命名持久化到服务端会话元数据（跨设备/刷新一致），且必须校验写权限。</p>
 */
@DisplayName("专家会话标题与重命名测试")
class ExpertSessionTitleTest {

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

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions",
                new SessionsHandler(config, sessionManager, security, workspace.toString(),
                        null, null, teamSessionStore, null)::handle);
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

    private HttpResponse<String> rename(String username, String key, String title) throws Exception {
        return client.send(HttpRequest.newBuilder(
                        URI.create(base + "/api/sessions/" + key + "/title"))
                        .header("Authorization", bearer(username))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                "{\"title\":\"" + title + "\"}", StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> list(String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/sessions"))
                        .header("Authorization", bearer(username)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private void seedSession(String key, String expertId, String title) {
        var session = sessionManager.getOrCreate(key);
        var metadata = session.metadata();
        if (expertId != null) {
            metadata.setExpertId(expertId);
            metadata.setExpertNameSnapshot("安全专家");
            metadata.setConversationGroup("expert_team");
        }
        if (title != null) metadata.setTitle(title);
        sessionManager.addMessage(key, "user", "画一只猫");
        sessionManager.save(session);
    }

    @Test
    @DisplayName("重命名写入服务端会话元数据并可重新读回")
    void renamePersistsServerSide() throws Exception {
        seedSession("web:expert", "sec", null);

        HttpResponse<String> response = rename("alice", "web:expert", "沙箱审查");

        assertEquals(200, response.statusCode(), response.body());
        // 新实例重新读盘：标题必须已经在会话 JSON 里，而不是只在浏览器本地
        SessionManager reloaded = new SessionManager(workspace.resolve("sessions").toString());
        assertEquals("沙箱审查", reloaded.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("列表接口返回服务端标题，普通会话（无专家）也返回")
    void listReturnsServerTitleForPlainSessions() throws Exception {
        seedSession("web:plain", null, "我的重命名");

        String body = list("alice").body();

        assertTrue(body.contains("我的重命名"), body);
        assertTrue(body.contains("\"title\""), "只有标题的普通会话也必须返回 metadata：" + body);
    }

    @Test
    @DisplayName("无写权限的用户不能重命名他人会话")
    void renameRequiresWritePermission() throws Exception {
        seedSession("web:expert", "sec", null);
        // alice 建立归属，bob 无写权限（必须用处理器持有的那个实例，否则它读不到记录）
        teamSessionStore.ensure("web:expert", "alice");

        HttpResponse<String> response = rename("bob", "web:expert", "被改掉的标题");

        assertEquals(403, response.statusCode(), response.body());
        assertNull(sessionManager.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("清空标题回到默认展示（按专家名 · 首条消息推导）")
    void blankTitleClearsSnapshot() throws Exception {
        seedSession("web:expert", "sec", "临时标题");

        assertEquals(200, rename("alice", "web:expert", "").statusCode());

        assertNull(sessionManager.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("超长标题被拒绝，不写坏会话元数据")
    void overlongTitleIsRejected() throws Exception {
        seedSession("web:expert", "sec", null);

        HttpResponse<String> response = rename("alice", "web:expert", "长".repeat(200));

        assertEquals(400, response.statusCode(), response.body());
        assertNull(sessionManager.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("不存在的会话返回 404")
    void unknownSessionIsNotFound() throws Exception {
        assertEquals(404, rename("alice", "web:missing", "x").statusCode());
    }

    // ==================== 标题快照 ====================

    @Test
    @DisplayName("专家会话首条消息固化标题快照，且只写一次")
    void snapshotWrittenOnceFromFirstMessage() throws Exception {
        Config config = teamConfig();
        ExpertIdentityService identity = new ExpertIdentityService(sessionManager, config);
        var session = sessionManager.getOrCreate("web:expert");
        session.metadata().setExpertId("sec");
        session.metadata().setConversationGroup("expert_team");
        sessionManager.save(session);

        assertTrue(identity.snapshotTitleIfAbsent("web:expert", "帮我审查这段代码的安全性"));
        assertEquals("帮我审查这段代码的安全性",
                sessionManager.getOrCreate("web:expert").getMetadata().getTitle());

        // 第二轮不再覆盖
        assertFalse(identity.snapshotTitleIfAbsent("web:expert", "第二轮消息"));
        assertEquals("帮我审查这段代码的安全性",
                sessionManager.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("用户已重命名时首条消息不覆盖标题")
    void snapshotDoesNotOverwriteUserRename() {
        Config config = teamConfig();
        ExpertIdentityService identity = new ExpertIdentityService(sessionManager, config);
        seedSession("web:expert", "sec", "我的标题");

        assertFalse(identity.snapshotTitleIfAbsent("web:expert", "新消息"));

        assertEquals("我的标题", sessionManager.getOrCreate("web:expert").getMetadata().getTitle());
    }

    @Test
    @DisplayName("普通会话与通道会话不写标题快照")
    void snapshotOnlyForExpertWebSessions() {
        Config config = teamConfig();
        ExpertIdentityService identity = new ExpertIdentityService(sessionManager, config);
        sessionManager.getOrCreate("web:plain");
        sessionManager.getOrCreate("telegram:chat-1");

        assertFalse(identity.snapshotTitleIfAbsent("web:plain", "普通消息"));
        assertFalse(identity.snapshotTitleIfAbsent("telegram:chat-1", "通道消息"));
        assertNull(sessionManager.getOrCreate("web:plain").getMetadata().getTitle());
    }

    @Test
    @DisplayName("超长首条消息的快照被截断，不会把整段消息塞进元数据")
    void snapshotIsBounded() {
        Config config = teamConfig();
        ExpertIdentityService identity = new ExpertIdentityService(sessionManager, config);
        var session = sessionManager.getOrCreate("web:expert");
        session.metadata().setExpertId("sec");
        sessionManager.save(session);

        assertTrue(identity.snapshotTitleIfAbsent("web:expert", "很长的消息".repeat(50)));

        String title = sessionManager.getOrCreate("web:expert").getMetadata().getTitle();
        assertTrue(title.length() <= 41, "标题快照必须有界：" + title.length());
        assertTrue(title.endsWith("…"), title);
    }
}
