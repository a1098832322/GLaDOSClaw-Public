package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.diary.DailyDiaryService;
import com.zl.ai.gladosclaw.memory.diary.DiaryAccessPolicy;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验收 §3 P0 / 关闭门禁 2：真实 Handler + 真实认证上下文下的双用户日记隔离。
 *
 * <p>用真实 {@code HttpServer} + {@code AuthSessionStore} Bearer 身份，覆盖文档要求
 * 的四点：对方不能读日记/来源、不能生成包含对方会话的汇总、不能修改对方排除状态、
 * 团队授权共享场景只向具备权限的用户开放。</p>
 */
@DisplayName("记忆日记多用户授权集成测试")
class MemoryHandlerDiaryAuthorizationTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private SessionManager sessionManager;
    private TeamSessionStore teamSessionStore;
    private Config config;

    private static final class StubProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse("TOPIC|整理出来的主题|web:alice-1|1");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return "stub";
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        // 纵深防御：全局测试 home 沙箱已把 user.home 指到临时目录，这里再收敛一次。
        // MemoryHandler 的 /api/memory/dreaming/enabled 分支会走 WebUtils.saveConfig
        // → ConfigLoader.getConfigPath() = $user.home/.glados/config.json，不隔离就会
        // 覆盖开发者真实配置（真实事故）。
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        // alice 是 owner（sessionsOthers=write，允许按配置共享会话）；
        // bob / carol 是 isolated（sessionsOthers=none，只能看到自己的会话）；
        // viewer 是 guest（sessionsOthers=view，可看不可改）。
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getUsers().put("carol", user("isolated"));
        team.getUsers().put("viewer", user("guest"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        sessionManager = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());

        MemoryStore memoryStore = new MemoryStore(workspace.toString());
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(memoryStore);
        when(runtime.getSessionManager()).thenReturn(sessionManager);
        when(runtime.getMemoryEvolver()).thenReturn(null);
        when(runtime.createDailyDiaryService(any(), any())).thenAnswer(invocation -> {
            String actor = invocation.getArgument(0);
            DiaryAccessPolicy policy = invocation.getArgument(1);
            return new DailyDiaryService(memoryStore, sessionManager, new StubProvider(),
                    "test-model", "", new DreamingConfig.Diary(), null, actor, policy);
        });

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

    private void seed(String key, String text) {
        sessionManager.addFullMessage(key, Message.user(text));
        sessionManager.addFullMessage(key, Message.assistant("收到：" + text));
    }

    private String bearer(String username) {
        return "Bearer " + sessions.create(username);
    }

    private HttpResponse<String> send(String method, String path, String username, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", bearer(username))
                .header("Content-Type", "application/json");
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 生成当天日记并返回响应。 */
    private HttpResponse<String> generate(String username) throws Exception {
        return send("POST", "/api/memory/diary/generate", username, "{\"mode\":\"update\"}");
    }

    private String today() {
        return new DailyDiaryService(new MemoryStore(workspace.toString()), sessionManager, null,
                "test-model", "", new DreamingConfig.Diary()).today();
    }

    // ==================== 用例 ====================

    @Test
    void generationOnlySummarisesTheActorsOwnSessions() throws Exception {
        seed("web:carol-1", "carol 的部署讨论");
        seed("web:bob-1", "bob 的私密讨论");
        teamSessionStore.ensure("web:carol-1", "carol");
        teamSessionStore.ensure("web:bob-1", "bob");

        HttpResponse<String> generated = generate("carol");
        assertEquals(200, generated.statusCode(), generated.body());

        String diary = send("GET", "/api/memory/diary/today", "carol", null).body();
        assertTrue(diary.contains("web:carol-1"), diary);
        assertFalse(diary.contains("web:bob-1"), "carol 的日记不得包含 bob 的会话：" + diary);
        assertFalse(diary.contains("bob 的私密讨论"), "更不得包含对方的对话内容：" + diary);
    }

    @Test
    void ownerGeneratedDiaryIsNotVisibleToOtherUsers() throws Exception {
        // 团队授权共享场景：alice 的日记可以覆盖她有权查看的 bob 会话，
        // 但这份日记只能存在于 alice 的视图里，bob 读不到它。
        seed("web:alice-1", "alice 的部署讨论");
        seed("web:bob-1", "bob 的私密讨论");
        teamSessionStore.ensure("web:alice-1", "alice");
        teamSessionStore.ensure("web:bob-1", "bob");

        assertEquals(200, generate("alice").statusCode());

        String aliceDiary = send("GET", "/api/memory/diary/today", "alice", null).body();
        assertTrue(aliceDiary.contains("web:bob-1"), "owner 的共享范围应按配置生效：" + aliceDiary);

        String bobDiary = send("GET", "/api/memory/diary/today", "bob", null).body();
        assertFalse(bobDiary.contains("web:alice-1"), "alice 的日记不得出现在 bob 的视图里：" + bobDiary);
        assertFalse(bobDiary.contains("alice 的部署讨论"), bobDiary);
        assertFalse(Files.exists(workspace.resolve("memory").resolve("diary")
                .resolve("users").resolve("bob").resolve("diaries.json"))
                && Files.readString(workspace.resolve("memory").resolve("diary")
                        .resolve("users").resolve("bob").resolve("diaries.json")).contains("web:alice-1"),
                "bob 的日记索引里不得出现 alice 的会话");
    }

    @Test
    void otherUserCannotReadDiarySourcesOfAnotherUser() throws Exception {
        seed("web:alice-1", "alice 的部署讨论");
        teamSessionStore.ensure("web:alice-1", "alice");
        generate("alice");

        // bob 自己的日记是空的：alice 的日记与来源都不该出现在 bob 的视图里
        HttpResponse<String> bobToday = send("GET", "/api/memory/diary/today", "bob", null);
        assertEquals(200, bobToday.statusCode(), bobToday.body());
        assertFalse(bobToday.body().contains("web:alice-1"), bobToday.body());

        HttpResponse<String> bobSources = send("GET",
                "/api/memory/diary/" + today() + "/sources", "bob", null);
        assertEquals(200, bobSources.statusCode(), bobSources.body());
        assertFalse(bobSources.body().contains("web:alice-1"), bobSources.body());

        // alice 自己仍然读得到
        assertTrue(send("GET", "/api/memory/diary/" + today() + "/sources", "alice", null)
                .body().contains("web:alice-1"));
    }

    @Test
    void otherUserCannotExcludeAnotherUsersSession() throws Exception {
        seed("web:alice-1", "alice 的部署讨论");
        teamSessionStore.ensure("web:alice-1", "alice");

        HttpResponse<String> denied = send("PUT",
                "/api/memory/diary/exclusions/web:alice-1", "bob",
                "{\"reason\":\"user_excluded\"}");
        assertEquals(403, denied.statusCode(), denied.body());

        // alice 自己的日记不受影响，bob 的视图里也没有这条
        assertTrue(send("GET", "/api/memory/diary/today", "alice", null).body()
                .contains("\"excludedSessionCount\":0"), "bob 的越权请求不得改变 alice 的日记");
        HttpResponse<String> bobToday = send("GET", "/api/memory/diary/today", "bob", null);
        assertFalse(bobToday.body().contains("web:alice-1"), bobToday.body());
    }

    @Test
    void forgedSessionKeyIsRejectedInsteadOfBeingWrittenToTheExclusionList() throws Exception {
        HttpResponse<String> missing = send("PUT",
                "/api/memory/diary/exclusions/web:does-not-exist", "alice",
                "{\"reason\":\"user_excluded\"}");
        assertEquals(404, missing.statusCode(), missing.body());
    }

    @Test
    void viewerCanReadOthersSourcesButNotModifyThem() throws Exception {
        seed("web:bob-1", "bob 的私密讨论");
        teamSessionStore.ensure("web:bob-1", "bob");

        // viewer 是 guest（sessionsOthers=view）：可以查看，但不能改 bob 的排除状态
        assertEquals(200, send("GET", "/api/memory/diary/today", "viewer", null).statusCode());
        HttpResponse<String> denied = send("PUT",
                "/api/memory/diary/exclusions/web:bob-1", "viewer", "{\"reason\":\"x\"}");
        assertEquals(403, denied.statusCode(), denied.body());
    }

    @Test
    void sessionWithoutOwnershipIsNotIncludedForAnyUser() throws Exception {
        seed("web:orphan", "没有归属记录的会话");
        teamSessionStore.ensure("web:alice-1", "alice");

        generate("alice");

        String diary = send("GET", "/api/memory/diary/today", "alice", null).body();
        assertFalse(diary.contains("web:orphan"),
                "无 ownership 记录必须 fail closed，不得纳入任何人的日记：" + diary);
    }

    @Test
    void unauthenticatedRequestIsRejectedWhenTeamModeIsOn() throws Exception {
        // 团队模式启用时 isAuthEnabled() 为 true：无凭据请求在认证层就被挡住
        HttpResponse<String> anonymous = client.send(HttpRequest.newBuilder(
                        URI.create(base + "/api/memory/diary/today")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(401, anonymous.statusCode(), anonymous.body());
    }

    @Test
    void dreamSectionFailureIsVisibleThroughTheApiAndRetryIsIdempotent() throws Exception {
        seed("web:alice-1", "alice 的部署讨论");
        teamSessionStore.ensure("web:alice-1", "alice");
        // 让 DREAMS.md 的写入必然失败
        Files.createDirectories(workspace.resolve("DREAMS.md"));

        HttpResponse<String> generated = generate("alice");
        assertEquals(200, generated.statusCode(), generated.body());
        assertTrue(generated.body().contains("\"dreamSectionWritten\":false"), generated.body());
        assertTrue(generated.body().contains("DREAMS.md"), generated.body());

        // 结构化日记仍然可读
        String diary = send("GET", "/api/memory/diary/today", "alice", null).body();
        assertTrue(diary.contains("\"dreamSectionStatus\":\"FAILED\""), diary);

        // 修复文件后重试：两处一致且不重复
        Files.deleteIfExists(workspace.resolve("DREAMS.md"));
        HttpResponse<String> retried = send("POST", "/api/memory/diary/dreams-section/retry",
                "alice", "{\"date\":\"" + today() + "\"}");
        assertEquals(200, retried.statusCode(), retried.body());
        assertTrue(retried.body().contains("\"dreamSectionWritten\":true"), retried.body());

        String file = Files.readString(workspace.resolve("DREAMS.md"));
        assertEquals(1, file.split("<!-- diary:alice:" + today() + ":start -->", -1).length - 1,
                "重试必须按日期替换而不是重复追加：" + file);

        HttpResponse<String> retriedAgain = send("POST", "/api/memory/diary/dreams-section/retry",
                "alice", "{\"date\":\"" + today() + "\"}");
        assertEquals(200, retriedAgain.statusCode());
        assertEquals(file, Files.readString(workspace.resolve("DREAMS.md")),
                "重复重试不得改变文件内容");
    }

    @Test
    void retryWithoutDiaryReturnsNotFound() throws Exception {
        HttpResponse<String> missing = send("POST", "/api/memory/diary/dreams-section/retry",
                "alice", "{\"date\":\"2026-01-01\"}");
        assertEquals(404, missing.statusCode(), missing.body());
    }

    @Test
    void singleUserDeploymentKeepsWorkingWithoutTeamMode() throws Exception {
        Config solo = new Config();
        solo.getAgent().setWorkspace(workspace.toString());
        AuthSessionStore soloSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SessionManager soloSessionManager = new SessionManager(
                workspace.resolve("solo-sessions").toString());
        soloSessionManager.addFullMessage("web:default", Message.user("单用户对话"));
        soloSessionManager.addFullMessage("web:default", Message.assistant("好的"));

        MemoryStore memoryStore = new MemoryStore(workspace.toString());
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(memoryStore);
        when(runtime.getSessionManager()).thenReturn(soloSessionManager);
        when(runtime.getMemoryEvolver()).thenReturn(null);
        when(runtime.createDailyDiaryService(any(), any())).thenAnswer(invocation ->
                new DailyDiaryService(memoryStore, soloSessionManager, new StubProvider(),
                        "test-model", "", new DreamingConfig.Diary(), null,
                        invocation.getArgument(0), invocation.getArgument(1)));

        HttpServer soloServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        soloServer.createContext(WebUtils.API_MEMORY, new MemoryHandler(solo,
                new SecurityMiddleware(solo, soloSessions), runtime, null)::handle);
        soloServer.start();
        try {
            String soloBase = "http://127.0.0.1:" + soloServer.getAddress().getPort();
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                            URI.create(soloBase + "/api/memory/diary/today")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode(), response.body());
            // 未启用认证时不做任何过滤，共享路径下的旧行为保持不变
            assertTrue(Files.exists(workspace.resolve("memory").resolve("diary"))
                    || response.body().contains("NOT_GENERATED"), response.body());
        } finally {
            soloServer.stop(0);
        }
    }
}
