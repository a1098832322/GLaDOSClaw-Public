package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.cli.GatewayBootstrap;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验收 §1「真实 Gateway 进程级多用户端到端回归」（关闭门禁 4）。
 *
 * <p>启动完整 {@link GatewayBootstrap}（真实配置加载、真实会话创建、真实 Web Console），
 * Provider 指向本地 Stub LLM（不发真实付费模型请求），用真实 HTTP + Bearer 身份跑完
 * 文档要求的链路：认证 → 工作空间专用与通用文件路由 → 日记生成/来源/排除 →
 * DREAMS.md 重试与保存 → 双用户隔离。</p>
 *
 * <p>与 Handler 级测试的区别：这里经过 Bootstrap 的装配与真实端口，能发现"线接错了"
 * 一类问题（例如 TeamSessionStore 没有注入某条链路）。</p>
 */
@DisplayName("真实 Gateway 进程级多用户日记隔离 E2E")
class GatewayDiaryIsolationEndToEndTest {

    @TempDir
    Path workspace;

    private HttpServer stubLlm;
    private GatewayBootstrap gateway;
    private HttpClient client;
    private String base;
    private Config config;

    @BeforeEach
    void setUp() throws Exception {
        stubLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubLlm.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "TOPIC|端到端整理出的主题|web:alice-1|1");
        });
        stubLlm.start();

        config = gatewayConfig();
        // 真实 Provider 对象指向本地 Stub（不发真实请求）：AgentRuntime 用它与
        // ProviderManager 建代，createDailyDiaryService 才能解析出可用的 provider。
        var stubProvider = new com.zl.ai.gladosclaw.providers.HTTPProvider("stub-key",
                "http://127.0.0.1:" + stubLlm.getAddress().getPort(), "stub", 5);
        gateway = new GatewayBootstrap(config,
                new com.zl.ai.gladosclaw.agent.AgentRuntime(config,
                        new com.zl.ai.gladosclaw.bus.MessageBus(), stubProvider),
                new com.zl.ai.gladosclaw.bus.MessageBus())
                .initialize()
                .start();
        base = "http://127.0.0.1:" + (config.getGateway().getPort() + 1);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (gateway != null) gateway.stop();
        if (stubLlm != null) stubLlm.stop(0);
    }

    /**
     * 真实网关配置：团队模式 + 两个用户 + 本地 Stub Provider（不发真实请求），
     * AI 主动检查/进化关闭以避免后台噪声，端口用空闲端口。
     */
    private Config gatewayConfig() throws IOException {
        Config cfg = new Config();
        cfg.getAgent().setWorkspace(workspace.toString());
        cfg.getAgent().setModel("stub-model");
        cfg.getAgent().setHeartbeatEnabled(false);

        ProvidersConfig providers = cfg.getProviders();
        providers.addProvider("stub", new ProvidersConfig.ProviderConfig(
                "http://127.0.0.1:" + stubLlm.getAddress().getPort()));
        providers.getByName("stub").setApiKey("stub-key");
        ModelsConfig.ModelDefinition definition =
                new ModelsConfig.ModelDefinition("stub", "stub-model", 32000);
        cfg.getModels().getDefinitions().put("stub-model", definition);

        TeamConfig team = cfg.getTeam();
        team.setEnabled(true);
        // 双用户都取"看不到他人会话"的角色：这是默认安全策略下的常见配置，
        // 也是隔离断言必须成立的最小前提。
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        for (String name : new String[] { "alice", "bob" }) {
            TeamConfig.TeamUser user = new TeamConfig.TeamUser();
            user.setRole("isolated");
            user.setEnabled(true);
            user.setIdentitySource("password");
            user.setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash("password123"));
            team.getUsers().put(name, user);
        }
        // 管理员：认领/预分配历史共享日记（决策 2026-10-11）。
        team.getRoles().put("admin",
                TeamConfig.TeamRole.of("none",
                        List.of("operator.read", "operator.write", "operator.admin"), "inherit"));
        TeamConfig.TeamUser adminUser = new TeamConfig.TeamUser();
        adminUser.setRole("admin");
        adminUser.setEnabled(true);
        adminUser.setIdentitySource("password");
        adminUser.setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash("password123"));
        team.getUsers().put("admin", adminUser);
        cfg.getGateway().setUsername("alice");
        cfg.getGateway().setPassword("gateway-password");

        cfg.getGateway().setPort(freePort());
        return cfg;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String content)
            throws IOException {
        String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                + WebUtils.MAPPER.valueToTree(content) + "},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    // ==================== HTTP 助手 ====================

    /** 通过真实登录端点取 Bearer token（不手工造会话）。 */
    private String login(String username) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create(base + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header(WebUtils.HEADER_AUTH_MODE, "bearer")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"" + username + "\",\"password\":\"password123\"}"))
                .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        String token = WebUtils.MAPPER.readTree(response.body()).path("token").asText("");
        assertFalse(token.isBlank(), "登录必须返回 token：" + response.body());
        return token;
    }

    private HttpResponse<String> send(String method, String path, String token, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String field(String json, String name) {
        try {
            var node = WebUtils.MAPPER.readTree(json).path(name);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private void seedSession(String key, String text) {
        var sessions = gateway.getAgentRuntime().getSessionManager();
        sessions.addFullMessage(key, Message.user(text));
        sessions.addFullMessage(key, Message.assistant("收到：" + text));
    }

    private String today() throws Exception {
        // 与服务端一致的"今天"：直接问日记端点，避免测试自己重算时区
        HttpResponse<String> response = send("GET", "/api/memory/diary/today", login("alice"), null);
        return field(response.body(), "date");
    }

    // ==================== 用例 ====================

    @Test
    void workspaceRoutesAndDiaryIsolationSurviveTheRealGatewayAssembly() throws Exception {
        String alice = login("alice");
        String bob = login("bob");
        seedSession("web:alice-1", "alice 的端到端讨论");
        seedSession("web:bob-1", "bob 的私密讨论");
        // 会话归属由真实创建链路登记
        assertEquals(200, send("POST", "/api/sessions", alice, "{\"sessionKey\":\"web:alice-1\"}")
                .statusCode());
        assertEquals(200, send("POST", "/api/sessions", bob, "{\"sessionKey\":\"web:bob-1\"}")
                .statusCode());

        // 生成日记：只应覆盖自己的会话
        HttpResponse<String> generated = send("POST", "/api/memory/diary/generate", alice,
                "{\"mode\":\"update\"}");
        assertEquals(200, generated.statusCode(), generated.body());
        assertTrue(generated.body().contains("web:alice-1"), generated.body());
        assertFalse(generated.body().contains("web:bob-1"),
                "真实 Gateway 下 alice 的日记不得包含 bob 的会话：" + generated.body());

        // 专用文件路由：bob 读不到 alice 的日记，且看到的是过滤视图
        HttpResponse<String> bobFiles = send("GET",
                "/api/workspace/files/DREAMS.md", bob, null);
        assertEquals(200, bobFiles.statusCode(), bobFiles.body());
        assertFalse(bobFiles.body().contains("alice 的端到端讨论")
                        || bobFiles.body().contains("端到端整理出的主题"),
                "专用路由不得泄露他人日记：" + bobFiles.body());

        // 通用 content 路由（验收 §1 P0）：同样不得泄露
        HttpResponse<String> bobContent = send("GET",
                "/api/workspace/content?path=DREAMS.md", bob, null);
        assertEquals(200, bobContent.statusCode(), bobContent.body());
        assertFalse(bobContent.body().contains("端到端整理出的主题"),
                "通用 content 路由不得绕过隔离：" + bobContent.body());

        // 排除操作：bob 不能改 alice 的会话
        assertEquals(403, send("PUT",
                        "/api/memory/diary/exclusions/web:alice-1", bob, "{\"reason\":\"x\"}")
                .statusCode());
        // alice 自己可以
        assertEquals(200, send("PUT",
                "/api/memory/diary/exclusions/web:alice-1", alice, "{\"reason\":\"x\"}")
                .statusCode());

        // 两条读路由的版本必须一致（否则编辑器必然冲突）
        String dedicatedVersion = field(send("GET",
                "/api/workspace/files/DREAMS.md", alice, null).body(), "version");
        String contentVersion = field(send("GET",
                "/api/workspace/content?path=DREAMS.md", alice, null).body(), "version");
        assertEquals(dedicatedVersion, contentVersion);
    }

    @Test
    void dreamSectionRetryIsIdempotentThroughTheRealGateway() throws Exception {
        String alice = login("alice");
        seedSession("web:alice-1", "alice 的端到端讨论");
        send("POST", "/api/sessions", alice, "{\"sessionKey\":\"web:alice-1\"}");

        // 让 DREAMS.md 写入失败：把它占成目录
        Files.createDirectories(workspace.resolve("DREAMS.md"));
        HttpResponse<String> failed = send("POST", "/api/memory/diary/generate", alice,
                "{\"mode\":\"update\"}");
        assertEquals(200, failed.statusCode(), failed.body());
        assertTrue(failed.body().contains("\"dreamSectionWritten\":false"),
                "写入失败必须如实反馈：" + failed.body());

        // 修复后重试：两处一致且不重复
        Files.deleteIfExists(workspace.resolve("DREAMS.md"));
        String date = today();
        HttpResponse<String> retried = send("POST", "/api/memory/diary/dreams-section/retry",
                alice, "{\"date\":\"" + date + "\"}");
        assertEquals(200, retried.statusCode(), retried.body());
        assertTrue(retried.body().contains("\"dreamSectionWritten\":true"), retried.body());

        String file = Files.readString(workspace.resolve("DREAMS.md"));
        assertEquals(1, file.split("<!-- diary:alice:" + date + ":start -->", -1).length - 1,
                "重试必须按日期替换而不是追加：" + file);

        HttpResponse<String> again = send("POST", "/api/memory/diary/dreams-section/retry",
                alice, "{\"date\":\"" + date + "\"}");
        assertEquals(200, again.statusCode());
        assertEquals(file, Files.readString(workspace.resolve("DREAMS.md")),
                "重复重试不得改变文件内容");
    }

    @Test
    void legacySharedDiaryClaimRequiresAdminAndSupportsPreassignment() throws Exception {
        String alice = login("alice");

        // 造一份"启用隔离前"的旧式共享分区
        new DreamDiaryStore(workspace.toString())
                .writeDiarySection(null, "2026-09-20", "历史共享日记");

        // 非管理员可列出待认领日期，但无权认领。
        HttpResponse<String> listed = send("GET", "/api/memory/diary/legacy-sections", alice, null);
        assertEquals(200, listed.statusCode(), listed.body());
        assertTrue(listed.body().contains("2026-09-20"), listed.body());
        assertTrue(listed.body().contains("\"canClaim\":false"), listed.body());

        HttpResponse<String> denied = send("POST",
                "/api/memory/diary/legacy-sections/claim", alice, "{\"date\":\"2026-09-20\"}");
        assertEquals(403, denied.statusCode(), denied.body());

        // 管理员可认领，并支持预分配到指定用户（target）。
        String admin = login("admin");
        HttpResponse<String> claimed = send("POST",
                "/api/memory/diary/legacy-sections/claim", admin,
                "{\"date\":\"2026-09-20\",\"target\":\"alice\"}");
        assertEquals(200, claimed.statusCode(), claimed.body());
        assertTrue(claimed.body().contains("\"assignedTo\":\"alice\""), claimed.body());

        String file = Files.readString(workspace.resolve("DREAMS.md"));
        assertTrue(file.contains("<!-- diary:alice:2026-09-20:start -->"), file);
        assertEquals(0, file.split("<!-- diary:2026-09-20:start -->", -1).length - 1,
                "认领后不得留下未归属的旧式分区：" + file);

        // bob 仍然读不到这份日记
        String bob = login("bob");
        assertFalse(send("GET", "/api/workspace/content?path=DREAMS.md", bob, null)
                .body().contains("历史共享日记"));
    }

    @Test
    void automaticDiaryGenerationCoversEveryTeamUser() throws Exception {
        seedSession("web:alice-1", "alice 的自动整理对话");
        seedSession("web:bob-1", "bob 的自动整理对话");

        // 触发梦境 sweep（真实调度器路径）：其中包含按用户的自动日记生成
        gateway.getAgentRuntime().getDreamingScheduler().runSweepSafely();
        // 自动日记生成的是"前一自然日"，因此直接按日期断言各自的用户目录
        String previousDay = java.time.LocalDate.now().minusDays(1).toString();

        assertTrue(Files.exists(workspace.resolve("memory").resolve("diary")
                        .resolve("users").resolve("alice").resolve("diaries.json")),
                "alice 的自动日记必须落在自己的用户目录");
        assertTrue(Files.exists(workspace.resolve("memory").resolve("diary")
                        .resolve("users").resolve("bob").resolve("diaries.json")),
                "bob 的自动日记必须落在自己的用户目录");

        String aliceIndex = Files.readString(workspace.resolve("memory").resolve("diary")
                .resolve("users").resolve("alice").resolve("diaries.json"));
        assertTrue(aliceIndex.contains(previousDay));
        assertFalse(aliceIndex.contains("bob 的自动整理对话"),
                "自动生成的日记也不得跨用户：" + aliceIndex);
    }
}
