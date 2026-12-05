package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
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
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验收 §3 P0：工作空间编辑器不能成为跨用户读取日记的旁路。
 *
 * <p>{@code DREAMS.md} 是共享文件，但它的日记分区按 actor 标记。团队模式下读取
 * 只返回本人分区，保存时他人分区既不被覆盖也不被暴露。</p>
 */
@DisplayName("DREAMS.md 工作空间视图隔离测试")
class DreamDiaryWorkspaceIsolationTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        TeamConfig.TeamUser alice = new TeamConfig.TeamUser();
        alice.setRole("owner");
        alice.setEnabled(true);
        team.getUsers().put("alice", alice);
        TeamConfig.TeamUser bob = new TeamConfig.TeamUser();
        bob.setRole("owner");
        bob.setEnabled(true);
        team.getUsers().put("bob", bob);

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        TeamSessionStore teamSessionStore = new TeamSessionStore(workspace.toString());
        WorkspaceHandler handler = new WorkspaceHandler(config,
                new SecurityMiddleware(config, sessions), teamSessionStore);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_WORKSPACE, handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private HttpResponse<String> get(String path, String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String path, String body, String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 用 Jackson 解析响应字段：content 含换行，必须走真正的 JSON 解码。 */
    private static String field(String json, String name) {
        try {
            JsonNode node = WebUtils.MAPPER.readTree(json).path(name);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private void seedDiaries() {
        DreamDiaryStore diary = new DreamDiaryStore(workspace.toString());
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("alice", "2026-09-25", "alice 的私密日记");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");
    }

    @Test
    void editorReadOnlyReturnsTheActorsOwnDiarySection() throws Exception {
        seedDiaries();

        HttpResponse<String> aliceRead = get("/api/workspace/files/DREAMS.md", "alice");
        assertEquals(200, aliceRead.statusCode(), aliceRead.body());
        assertTrue(aliceRead.body().contains("alice 的私密日记"), aliceRead.body());
        assertFalse(aliceRead.body().contains("bob 的私密日记"),
                "工作空间编辑器不得读到他人日记：" + aliceRead.body());
        assertTrue(aliceRead.body().contains("共享运行流水"), "共享内容仍然可见");
    }

    @Test
    void savingTheFilteredViewKeepsTheOtherUsersSection() throws Exception {
        seedDiaries();
        String version = field(get("/api/workspace/files/DREAMS.md", "alice").body(), "version");
        assertNotNull(version);

        // alice 在原样保存她看到的（过滤后的）内容，并加一句自己的话
        String aliceView = get("/api/workspace/files/DREAMS.md", "alice").body();
        String content = field(aliceView, "content") + "\n- alice 的补充\n";
        HttpResponse<String> save = put("/api/workspace/files/DREAMS.md",
                "{\"content\":" + WebUtils.MAPPER.valueToTree(content) + ",\"baseVersion\":\""
                        + version + "\"}", "alice");
        assertEquals(200, save.statusCode(), save.body());

        String onDisk = Files.readString(workspace.resolve("DREAMS.md"));
        assertTrue(onDisk.contains("bob 的私密日记"), "保存过滤视图不得删掉他人日记：" + onDisk);
        assertTrue(onDisk.contains("alice 的补充"));
        assertFalse(get("/api/workspace/files/DREAMS.md", "alice").body().contains("bob 的私密日记"),
                "保存后他人日记仍然只对本人可见");
        assertTrue(get("/api/workspace/files/DREAMS.md", "bob").body().contains("bob 的私密日记"));
    }

    @Test
    void staleVersionFromTheFilteredViewStillConflicts() throws Exception {
        seedDiaries();
        String staleVersion = field(get("/api/workspace/files/DREAMS.md", "alice").body(), "version");

        // 后台梦境整理写入 alice 自己的日记分区（版本随之变化）
        new DreamDiaryStore(workspace.toString())
                .writeDiarySection("alice", "2026-09-25", "alice 的私密日记（第二版）");

        HttpResponse<String> save = put("/api/workspace/files/DREAMS.md",
                "{\"content\":\"用户草稿\",\"baseVersion\":\"" + staleVersion + "\"}", "alice");
        assertEquals(409, save.statusCode(), "过期版本必须冲突而不是静默覆盖");
        assertTrue(save.body().contains("梦境整理更新"), save.body());
        assertFalse(Files.readString(workspace.resolve("DREAMS.md")).contains("用户草稿"));
    }

    @Test
    void singleUserDeploymentReadsAndWritesTheSharedFileUnchanged() throws Exception {
        Config solo = new Config();
        solo.getAgent().setWorkspace(workspace.toString());
        AuthSessionStore soloSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        HttpServer soloServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        soloServer.createContext(WebUtils.API_WORKSPACE, new WorkspaceHandler(solo,
                new SecurityMiddleware(solo, soloSessions), new TeamSessionStore(workspace.toString()))::handle);
        soloServer.start();
        try {
            DreamDiaryStore diary = new DreamDiaryStore(workspace.toString());
            diary.writeDiarySection("2026-09-25", "旧式共享日记");
            String soloBase = "http://127.0.0.1:" + soloServer.getAddress().getPort();

            HttpResponse<String> read = client.send(HttpRequest.newBuilder(
                            URI.create(soloBase + "/api/workspace/files/DREAMS.md")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, read.statusCode(), read.body());
            assertTrue(read.body().contains("旧式共享日记"),
                    "未启用团队时不得过滤共享分区：" + read.body());
        } finally {
            soloServer.stop(0);
        }
    }
}
