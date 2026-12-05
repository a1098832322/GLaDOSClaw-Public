package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.diary.DailyDiaryService;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.util.ActorScopes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验收 §1 P0「大小写用户名身份碰撞」的回归。
 *
 * <p>团队配置里的用户名大小写敏感（{@code getUser} 用大小写敏感的 Map），但隔离标识
 * 只能折叠小写——否则在大小写不敏感的文件系统（macOS 默认、Windows）上，
 * {@code Alice} 与 {@code alice} 会落到同一目录，共享同一份日记索引、排除列表与
 * DREAMS.md 分区。两条性质叠加时唯一正确的做法是：<b>在配置层面拒绝这种组合</b>，
 * 而不是让两个账号静默共用私有数据。</p>
 *
 * <p>本测试锁定三件事：标识确实折叠、碰撞确实被检出并阻塞启动与建用户、
 * 而正常的不同用户名照常各自隔离。</p>
 */
@DisplayName("大小写用户名身份碰撞检测")
class CaseVariantDiaryIdentityTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private Config config;
    private SessionManager sessionManager;
    private TeamSessionStore teamSessionStore;

    private static final class StubProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse("TOPIC|整理出的主题|web:alice-1|1");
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
        // 建用户成功会走 WebUtils.saveConfig → $user.home/.glados/config.json。
        // 不隔离这个根，一次测试就会覆盖开发者真实配置（真实事故）。
        // 全局兜底见 HomeSandbox/IsolatedHomeExtension（JUnit 自动注册）。
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = validConfig();

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        sessionManager = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());

        MemoryStore memoryStore = new MemoryStore(workspace.toString());
        com.zl.ai.gladosclaw.agent.AgentRuntime runtime =
                org.mockito.Mockito.mock(com.zl.ai.gladosclaw.agent.AgentRuntime.class);
        org.mockito.Mockito.when(runtime.getMemoryStore()).thenReturn(memoryStore);
        org.mockito.Mockito.when(runtime.getSessionManager()).thenReturn(sessionManager);
        org.mockito.Mockito.when(runtime.getMemoryEvolver()).thenReturn(null);
        org.mockito.Mockito.when(runtime.createDailyDiaryService(
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> new DailyDiaryService(memoryStore, sessionManager,
                        new StubProvider(), "test-model", "", new DreamingConfig.Diary(), null,
                        invocation.getArgument(0), invocation.getArgument(1)));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_MEMORY,
                new MemoryHandler(config, security, runtime, teamSessionStore)::handle);
        server.createContext(WebUtils.API_WORKSPACE,
                new WorkspaceHandler(config, security, teamSessionStore)::handle);
        server.createContext("/api/team/users",
                new TeamUsersHandler(config, security)::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    /** 其余字段都合法、只有用户名单待定的配置：确保碰撞是唯一让校验失败的原因。 */
    private Config validConfig() {
        Config cfg = new Config();
        cfg.getAgent().setWorkspace(workspace.toString());
        // getByName 返回的是快照副本：必须先配好 key 再 addProvider
        ProvidersConfig.ProviderConfig provider =
                new ProvidersConfig.ProviderConfig("http://127.0.0.1:1");
        provider.setApiKey("stub-key");
        cfg.getProviders().addProvider("stub", provider);
        TeamConfig team = cfg.getTeam();
        team.setEnabled(true);
        // 默认安全策略：用户看不到他人会话（隔离断言的最小前提）
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        return cfg;
    }

    private void addUser(TeamConfig team, String name) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole("isolated");
        user.setEnabled(true);
        team.getUsers().put(name, user);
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

    private HttpResponse<String> send(String method, String path, String username, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + sessions.create(username))
                .header("Content-Type", "application/json");
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String field(String json, String name) {
        try {
            JsonNode node = WebUtils.MAPPER.readTree(json).path(name);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 用例 ====================

    @Test
    void identityIsCaseFoldedSoVariantsWouldShareOneDirectory() {
        // 这是"必须在配置层拒绝"的根因：两个用户名折叠到同一个标识
        assertEquals(ActorScopes.normalize("Alice"), ActorScopes.normalize("alice"));
        assertEquals("alice", ActorScopes.normalize(" Alice "));
        assertEquals(ActorScopes.comparisonKey("Alice"), ActorScopes.comparisonKey("alice"));
        // 磁盘路径也确实相同
        Path base1 = workspace.resolve("memory").resolve("diary");
        assertEquals(ActorScopes.scopedPath(base1, "diaries.json", "Alice"),
                ActorScopes.scopedPath(base1, "diaries.json", "alice"));
    }

    @Test
    void configurationValidationRefusesCollidingUsernames() {
        TeamConfig team = config.getTeam();
        addUser(team, "Bob");
        assertNull(team.userIdentityCollision(), "不同用户名不应误报");
        assertFalse(config.validate().orElse("").contains("碰撞"));

        addUser(team, "Alice");
        addUser(team, "alice");

        String collision = team.userIdentityCollision();
        assertNotNull(collision, "大小写变体必须被检出");
        assertTrue(collision.contains("Alice") && collision.contains("alice"), collision);
        assertTrue(config.validate().orElse("").contains("碰撞"),
                "启动校验必须拒绝该配置，而不是静默合并私有数据："
                        + config.validate().orElse(""));
    }

    /**
     * 回归：{@code Config.validate()} 此前<b>没有任何生产调用方</b>——只有 javadoc 示例
     * 和测试引用它，因此「启动时拒绝碰撞配置」实际并未生效。手改 config.json 写进
     * {@code Alice}/{@code alice} 后服务照常启动，两个身份折叠到同一个日记目录。
     * 本用例从磁盘加载配置，锁定启动路径的 fail-closed。
     */
    @Test
    void loadingCollidingConfigFromDiskRefusesToStart() throws Exception {
        Config colliding = new Config();
        colliding.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = colliding.getTeam();
        team.setEnabled(true);
        addUser(team, "Alice");
        addUser(team, "alice");

        Path configFile = workspace.resolve("colliding-config.json");
        ConfigLoader.save(configFile.toString(), colliding);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ConfigLoader.load(configFile.toString()),
                "碰撞配置必须在加载/启动时被拒绝，而不是静默启动");

        assertTrue(failure.getMessage().contains("隔离"), failure.getMessage());
        assertTrue(failure.getMessage().contains("Alice"), failure.getMessage());
    }

    /** 反例：不碰撞的团队配置必须能正常加载（避免闸门过宽挡掉正常启动）。 */
    @Test
    void loadingNonCollidingConfigFromDiskSucceeds() throws Exception {
        Config ok = new Config();
        ok.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = ok.getTeam();
        team.setEnabled(true);
        addUser(team, "Alice");
        addUser(team, "Bob");

        Path configFile = workspace.resolve("ok-config.json");
        ConfigLoader.save(configFile.toString(), ok);

        assertNotNull(ConfigLoader.load(configFile.toString()),
                "无碰撞的配置不应被启动闸门挡住");
    }

    /** 未启用团队时不涉及跨账号隔离，不应被闸门挡住。 */
    @Test
    void collidingNamesWithoutTeamModeAreNotBlocked() throws Exception {
        Config solo = new Config();
        solo.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = solo.getTeam();
        team.setEnabled(false);
        addUser(team, "Alice");
        addUser(team, "alice");

        Path configFile = workspace.resolve("solo-config.json");
        ConfigLoader.save(configFile.toString(), solo);

        assertNotNull(ConfigLoader.load(configFile.toString()),
                "未启用团队隔离时没有共享面，不该拒绝启动");
    }

    @Test
    void creatingACaseVariantUserThroughTheApiIsRejected() throws Exception {        TeamConfig team = config.getTeam();
        addUser(team, "alice");

        HttpResponse<String> rejected = send("POST", "/api/team/users", "alice",
                "{\"username\":\"Alice\",\"password\":\"password123\"}");
        assertEquals(409, rejected.statusCode(), rejected.body());
        assertNull(team.getUser("Alice"), "冲突用户名不得写入配置");

        HttpResponse<String> accepted = send("POST", "/api/team/users", "alice",
                "{\"username\":\"Carol\",\"password\":\"password123\"}");
        assertEquals(201, accepted.statusCode(), accepted.body());
        assertNotNull(team.getUser("Carol"));
    }

    @Test
    void distinctUsersStillGetIsolatedDiaryData() throws Exception {
        TeamConfig team = config.getTeam();
        addUser(team, "alice");
        addUser(team, "bob");

        seedSession("web:alice-1", "alice 的会议记录", "alice");
        seedSession("web:bob-1", "bob 的实现笔记", "bob");

        assertEquals(200, send("POST", "/api/memory/diary/generate", "alice", "{\"mode\":\"update\"}")
                .statusCode());
        assertEquals(200, send("POST", "/api/memory/diary/generate", "bob", "{\"mode\":\"update\"}")
                .statusCode());

        String aliceDiary = send("GET", "/api/memory/diary/today", "alice", null).body();
        String bobDiary = send("GET", "/api/memory/diary/today", "bob", null).body();
        assertEquals(List.of("web:alice-1"), sessionKeysOf(aliceDiary), aliceDiary);
        assertEquals(List.of("web:bob-1"), sessionKeysOf(bobDiary), bobDiary);

        // 排除状态与存储目录各自独立：各自排自己的，且不能改对方的
        assertEquals(200, send("PUT", "/api/memory/diary/exclusions/web:alice-1", "alice",
                "{\"reason\":\"x\"}").statusCode());
        assertEquals(403, send("PUT", "/api/memory/diary/exclusions/web:alice-1", "bob",
                "{\"reason\":\"x\"}").statusCode());
        assertEquals(200, send("PUT", "/api/memory/diary/exclusions/web:bob-1", "bob",
                "{\"reason\":\"x\"}").statusCode());

        Path users = workspace.resolve("memory").resolve("diary").resolve("users");
        assertTrue(java.nio.file.Files.exists(users.resolve("alice").resolve("exclusions.json")),
                "alice 的排除列表");
        assertTrue(java.nio.file.Files.exists(users.resolve("bob").resolve("exclusions.json")),
                "bob 的排除列表");
        assertNotEquals(readOrEmpty(users.resolve("alice").resolve("exclusions.json")),
                readOrEmpty(users.resolve("bob").resolve("exclusions.json")),
                "两个用户的排除列表不得共用同一份文件");
        // bob 的视图里始终没有 alice 的会话
        assertFalse(send("GET", "/api/memory/diary/today", "bob", null).body()
                .contains("web:alice-1"));

        // DREAMS.md 分区同样各自独立，保存互不覆盖
        String aliceView = send("GET", "/api/workspace/content?path=DREAMS.md", "alice", null).body();
        assertFalse(aliceView.contains("bob 的实现笔记"), aliceView);
        String version = field(aliceView, "version");
        String visible = field(aliceView, "content");
        assertEquals(200, send("PUT", "/api/workspace/content", "alice",
                "{\"path\":\"DREAMS.md\",\"content\":"
                        + WebUtils.MAPPER.valueToTree(visible)
                        + ",\"baseVersion\":\"" + version + "\"}").statusCode());
        DreamDiaryStore store = new DreamDiaryStore(workspace.toString());
        assertTrue(store.readDiarySection("bob", todayOf()).contains("bob")
                        || !store.readDiarySection("bob", todayOf()).isEmpty(),
                "保存后 bob 的分区必须还在");
    }

    @Test
    void bothSessionAndDiaryStayPerUserEvenForSameDayWrites() {
        TeamConfig team = config.getTeam();
        addUser(team, "alice");
        addUser(team, "bob");
        seedSession("web:alice-1", "alice 的会议记录", "alice");
        seedSession("web:bob-1", "bob 的实现笔记", "bob");

        String today = todayOf();
        for (String actor : List.of("alice", "bob")) {
            DailyDiaryService service = new DailyDiaryService(new MemoryStore(workspace.toString()),
                    sessionManager, new StubProvider(), "test-model", "", new DreamingConfig.Diary(),
                    null, actor, TeamDiaryAccessPolicy.of(config, teamSessionStore));
            service.generate(today, false, actor);
        }

        Path users = workspace.resolve("memory").resolve("diary").resolve("users");
        String aliceIndex = readOrEmpty(users.resolve("alice").resolve("diaries.json"));
        String bobIndex = readOrEmpty(users.resolve("bob").resolve("diaries.json"));
        assertTrue(aliceIndex.contains("web:alice-1"), aliceIndex);
        assertFalse(aliceIndex.contains("web:bob-1"), aliceIndex);
        assertTrue(bobIndex.contains("web:bob-1"), bobIndex);
        assertFalse(bobIndex.contains("web:alice-1"), bobIndex);
    }

    private String todayOf() {
        return new DailyDiaryService(new MemoryStore(workspace.toString()), sessionManager, null,
                "test-model", "", new DreamingConfig.Diary()).today();
    }

    private void seedSession(String key, String text, String actor) {
        sessionManager.addFullMessage(key, Message.user(text));
        sessionManager.addFullMessage(key, Message.assistant("收到：" + text));
        long now = System.currentTimeMillis();
        for (Message message : sessionManager.getHistory(key)) {
            message.setCreatedAt(now);
        }
        sessionManager.save(sessionManager.getOrCreate(key));
        teamSessionStore.ensure(key, actor);
    }

    private static List<String> sessionKeysOf(String diaryPayload) {
        try {
            return WebUtils.MAPPER.readTree(diaryPayload).path("diary").path("sources")
                    .findValues("sessionKey").stream().map(JsonNode::asText).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String readOrEmpty(Path path) {
        try {
            return java.nio.file.Files.exists(path) ? java.nio.file.Files.readString(path) : "";
        } catch (Exception e) {
            return "";
        }
    }
}
