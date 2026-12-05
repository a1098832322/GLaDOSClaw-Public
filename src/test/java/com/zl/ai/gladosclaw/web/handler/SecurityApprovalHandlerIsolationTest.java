package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * TS-01 P0：审批 Handler 层的跨团队隔离矩阵。
 *
 * <p>用真实 {@code HttpServer} + Bearer 认证 + 两个团队/两个成员 + 虚构审批数据，
 * 验证跨团队 list / resolve / revoke / verification ACK 统一返回隔离结果，且
 * 对象不存在与「不可见团队」不可区分（不泄露存在性）。</p>
 */
@DisplayName("审批 Handler 跨团队隔离矩阵")
class SecurityApprovalHandlerIsolationTest {

    @TempDir
    Path tempDir;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private Config config;
    private SecurityApprovalService service;
    private final List<Thread> workers = new ArrayList<>();
    private final List<SecurityApprovalService.PendingApproval> seeded = new ArrayList<>();

    private static final LLMProvider TEST_PROVIDER = new LLMProvider() {
        @Override public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                          String model, Map<String, Object> options) {
            return new LLMResponse("ok");
        }
        @Override public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                                String model, Map<String, Object> options,
                                                StreamCallback callback) {
            return chat(messages, tools, model, options);
        }
        @Override public String getDefaultModel() { return "test-model"; }
        @Override public String getName() { return "test"; }
    };

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        TeamConfig.TeamRole roleA = TeamConfig.TeamRole.of(
                "none", List.of("operator.read", "operator.approvals"), "inherit");
        roleA.setAgents(List.of("agent-a"));
        TeamConfig.TeamRole roleB = TeamConfig.TeamRole.of(
                "none", List.of("operator.read", "operator.approvals"), "inherit");
        roleB.setAgents(List.of("agent-b"));
        team.getRoles().put("role-a", roleA);
        team.getRoles().put("role-b", roleB);
        team.getUsers().put("alice", user("role-a"));
        team.getUsers().put("bob", user("role-b"));

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        service = new SecurityApprovalService();
        service.setTimeoutMillis(60_000);

        SecurityApprovalHandler handler = new SecurityApprovalHandler(config, security, service);
        TeamDefinition teamA = TeamDefinition.builder("team-a", "Team A")
                .memberIds(List.of("agent-a")).leaderId("agent-a").build();
        TeamDefinition teamB = TeamDefinition.builder("team-b", "Team B")
                .memberIds(List.of("agent-b")).leaderId("agent-b").build();
        TeamRegistry registry = mock(TeamRegistry.class);
        when(registry.listAll()).thenReturn(List.of(teamA, teamB));
        when(registry.get("team-a")).thenReturn(teamA);
        when(registry.get("team-b")).thenReturn(teamB);
        handler.setTeamRegistry(registry);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/security", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (SecurityApprovalService.PendingApproval pending : seeded) {
            service.resolve(pending.id, false);
        }
        for (Thread worker : workers) {
            worker.join(2000);
        }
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

    private AgentExecutionContext execution(String executionId, String parentExecutionId, String rootExecutionId) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 1, 1024, 4096,
                false, 0.0, 1, null, null, 1, new CancellationToken(),
                ToolInvocationPolicy.permissive(), executionId, parentExecutionId, rootExecutionId);
    }

    private SecurityApprovalService.PendingApproval seedPending(String teamId, String username) throws Exception {
        AgentExecutionContext context = execution("exec-" + teamId, "", "root-" + teamId).withTeam(teamId);
        OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, "web:" + username).build();
        Thread worker = new Thread(() -> service.requestOperation(
                "web:" + username, context, operation, "run tests", "mvn test", tempDir.toString()));
        workers.add(worker);
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(teamId);
        seeded.add(pending);
        return pending;
    }

    private SecurityApprovalService.PendingApproval awaitPending(String teamId) throws Exception {
        for (int i = 0; i < 200; i++) {
            for (SecurityApprovalService.PendingApproval pending : service.getPending()) {
                if (teamId.equals(pending.teamId)) return pending;
            }
            Thread.sleep(10);
        }
        fail("approval for team " + teamId + " was not created");
        return null;
    }

    private String bearer(String username) {
        return "Bearer " + sessions.create(username);
    }

    private HttpResponse<String> send(String method, String path, String username, String body) throws Exception {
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

    // ==================== 用例 ====================

    @Test
    void listDoesNotExposeOtherTeamApprovals() throws Exception {
        SecurityApprovalService.PendingApproval teamA = seedPending("team-a", "alice");
        seedPending("team-b", "bob");

        HttpResponse<String> bobList = send("GET", "/api/security/approvals", "bob", null);
        assertEquals(200, bobList.statusCode(), bobList.body());
        assertFalse(bobList.body().contains(teamA.id), "bob 不得看到 team-a 的审批：" + bobList.body());
        assertTrue(bobList.body().contains("\"teamId\":\"team-b\""), bobList.body());
    }

    @Test
    void explicitTeamIdFilterForInvisibleTeamReturnsForbidden() throws Exception {
        seedPending("team-a", "alice");

        HttpResponse<String> denied = send("GET", "/api/security/approvals?teamId=team-a", "bob", null);
        assertEquals(403, denied.statusCode(), denied.body());
    }

    @Test
    void crossTeamResolveReturnsNotFoundWithoutLeakingExistence() throws Exception {
        SecurityApprovalService.PendingApproval teamA = seedPending("team-a", "alice");

        // bob 跨团队 resolve：统一 404，与「不存在」不可区分（不泄露存在性）。
        HttpResponse<String> cross = send("POST", "/api/security/approvals/" + teamA.id,
                "bob", "{\"approved\":true}");
        assertEquals(404, cross.statusCode(), cross.body());

        // 匹配团队才放行。
        HttpResponse<String> own = send("POST", "/api/security/approvals/" + teamA.id,
                "alice", "{\"approved\":true}");
        assertEquals(200, own.statusCode(), own.body());
    }

    @Test
    void crossTeamRevokeReturnsNotFound() throws Exception {
        SecurityApprovalService.PendingApproval teamA = seedPending("team-a", "alice");
        assertTrue(service.resolveAs(teamA.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()), "团队授权应创建成功");
        // 授权由 worker 线程在 decision 完成后落表；先 join 再读 grants。
        for (Thread worker : workers) worker.join(2000);
        SecurityApprovalService.AuthorizationGrant grant = service.getGrants().stream().findFirst().orElseThrow();

        HttpResponse<String> cross = send("POST",
                "/api/security/approvals/grants/" + grant.grantId + "/revoke", "bob", null);
        assertEquals(404, cross.statusCode(), cross.body());
        assertFalse(grant.isRevoked(), "跨团队撤销不得生效");

        HttpResponse<String> own = send("POST",
                "/api/security/approvals/grants/" + grant.grantId + "/revoke", "alice", null);
        assertEquals(200, own.statusCode(), own.body());
        assertTrue(grant.isRevoked());
    }

    @Test
    void crossTeamVerificationAckReturnsNotFound() throws Exception {
        Path state = tempDir.resolve("state").resolve("pending-approvals.json");
        // 用真实持久化把「执行中」的记录恢复成待核实，再让 Handler 用恢复后的服务。
        SecurityApprovalService first = new SecurityApprovalService();
        first.setTimeoutMillis(60_000);
        first.setPendingPersistencePath(state);
        AgentExecutionContext context = execution("team-verify", "", "root-verify").withTeam("team-a");
        OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, "web:alice").build();
        Thread worker = new Thread(() -> first.requestOperation(
                "web:alice", context, operation, "run", "mvn test", tempDir.toString()));
        worker.start();
        for (int i = 0; i < 200 && !Files.isRegularFile(state); i++) Thread.sleep(10);
        assertTrue(Files.isRegularFile(state), "审批快照未落盘");

        String persisted = Files.readString(state, StandardCharsets.UTF_8);
        String executing = persisted.replace("\"status\":\"EVALUATING\"", "\"status\":\"EXECUTING\"")
                .replace("\"status\":\"WAITING_HUMAN\"", "\"status\":\"EXECUTING\"");
        Files.writeString(state, executing, StandardCharsets.UTF_8);

        SecurityApprovalService restarted = new SecurityApprovalService();
        restarted.setPendingPersistencePath(state);
        SecurityApprovalService.PendingApproval verification = restarted.getPendingVerifications().get(0);
        assertEquals("team-a", verification.teamId);

        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        SecurityApprovalHandler handler = new SecurityApprovalHandler(config, security, restarted);
        TeamDefinition teamA = TeamDefinition.builder("team-a", "Team A")
                .memberIds(List.of("agent-a")).leaderId("agent-a").build();
        TeamDefinition teamB = TeamDefinition.builder("team-b", "Team B")
                .memberIds(List.of("agent-b")).leaderId("agent-b").build();
        TeamRegistry registry = mock(TeamRegistry.class);
        when(registry.listAll()).thenReturn(List.of(teamA, teamB));
        when(registry.get("team-a")).thenReturn(teamA);
        when(registry.get("team-b")).thenReturn(teamB);
        handler.setTeamRegistry(registry);

        HttpServer ackServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ackServer.createContext("/api/security", handler::handle);
        ackServer.start();
        try {
            String ackBase = "http://127.0.0.1:" + ackServer.getAddress().getPort();
            HttpResponse<String> cross = sendTo(ackBase, "POST",
                    "/api/security/approvals/verifications/" + verification.id, "bob", null);
            assertEquals(404, cross.statusCode(), cross.body());
            assertFalse(restarted.getPendingVerifications().isEmpty(), "跨团队知悉不得删除记录");

            HttpResponse<String> own = sendTo(ackBase, "POST",
                    "/api/security/approvals/verifications/" + verification.id, "alice", null);
            assertEquals(200, own.statusCode(), own.body());
            assertTrue(restarted.getPendingVerifications().isEmpty());
        } finally {
            ackServer.stop(0);
            first.resolve(verification.id, false);
            worker.join(2000);
        }
    }

    private HttpResponse<String> sendTo(String targetBase, String method, String path, String username, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(targetBase + path))
                .header("Authorization", bearer(username))
                .header("Content-Type", "application/json");
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
