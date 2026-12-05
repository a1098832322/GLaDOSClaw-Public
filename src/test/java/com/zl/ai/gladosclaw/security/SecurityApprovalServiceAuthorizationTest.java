package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** TS-01/TS-02 服务层纵深防御：跨团队 resolve/revoke 拒绝与请求级策略快照往返。 */
class SecurityApprovalServiceAuthorizationTest {

    @TempDir
    Path tempDir;

    private static final LLMProvider TEST_PROVIDER = new LLMProvider() {
        @Override public com.zl.ai.gladosclaw.providers.LLMResponse chat(
                List<com.zl.ai.gladosclaw.providers.Message> messages,
                List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }
        @Override public com.zl.ai.gladosclaw.providers.LLMResponse chatStream(
                List<com.zl.ai.gladosclaw.providers.Message> messages,
                List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, Map<String, Object> options,
                StreamCallback callback) {
            throw new UnsupportedOperationException();
        }
        @Override public String getDefaultModel() { return "test-model"; }
        @Override public String getName() { return "test"; }
    };

    private AgentExecutionContext execution(String executionId, String parentExecutionId, String rootExecutionId) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 1, 1024, 4096,
                false, 0.0, 1, null, null, 1, new CancellationToken(),
                ToolInvocationPolicy.permissive(), executionId, parentExecutionId, rootExecutionId);
    }

    private OperationDescriptor teamOperation(String sessionKey, String executionId) {
        AgentExecutionContext context = execution(executionId, "", "root-" + executionId).withTeam("team-a");
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, sessionKey).build();
    }

    private SecurityApprovalService.PendingApproval awaitPending(SecurityApprovalService service) throws Exception {
        for (int i = 0; i < 100; i++) {
            SecurityApprovalService.PendingApproval pending = service.getPending().stream().findFirst().orElse(null);
            if (pending != null) return pending;
            Thread.sleep(10);
        }
        fail("approval was not created");
        return null;
    }

    @Test
    void resolveAsRejectsMismatchedResolverTeam() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext context = execution("team-exec", "", "team-root").withTeam("team-a");
        OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, "web:alice").build();
        Thread worker = new Thread(() -> service.requestOperation(
                "web:alice", context, operation, "run tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertEquals("team-a", pending.teamId);

        // 跨团队 resolverTeamId 必须拒绝（不落决策）。
        assertFalse(service.resolveAs(pending.id, true, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion(), "team-b"));
        // 匹配团队才放行。
        assertTrue(service.resolveAs(pending.id, true, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion(), "team-a"));
        worker.join(1000);
    }

    @Test
    void sessionGrantCarriesTeamIdAndRevokeAuthorizedRejectsCrossTeam() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(5_000);
        AgentExecutionContext context = execution("team-grant", "", "root-grant").withTeam("team-a");
        OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, "web:alice").build();
        Thread worker = new Thread(() -> service.requestOperation(
                "web:alice", context, operation, "run tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolveAs(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()));
        worker.join(1000);

        SecurityApprovalService.AuthorizationGrant grant = service.getGrants().stream().findFirst().orElseThrow();
        assertEquals("team-a", grant.teamId, "授权必须携带权威团队归属（TS-07）");

        // 服务层纵深防御：跨团队撤销拒绝，匹配团队才撤销。
        assertFalse(service.revokeGrantAuthorized(grant.grantId, "operator", "team-b"));
        assertFalse(grant.isRevoked());
        assertTrue(service.revokeGrantAuthorized(grant.grantId, "operator", "team-a"));
        assertTrue(grant.isRevoked());
    }

    @Test
    void snapshotPolicyRoundTripsEffectiveBase() {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        Map<String, String> snapshot = service.snapshotPolicy("/tmp/ws");
        assertNotNull(snapshot);
        assertEquals(service.getPolicyVersion(), snapshot.get(SecurityApprovalService.META_POLICY_VERSION));

        ToolInvocationPolicy policy = service.policyFromSnapshot("/tmp/ws", snapshot);
        assertNotNull(policy);
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL, policy.approvalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, policy.fileAccess());
        assertEquals(service.getPolicyVersion(), policy.approvalPolicyVersion());
        assertTrue(policy.networkAllowed());
        assertTrue(policy.processAllowed());
        assertEquals(SandboxMode.WORKSPACE_WRITE, policy.sandboxPolicy().mode());
    }

    @Test
    void policyFromSnapshotReturnsNullForMissingOrInvalidVersion() {
        SecurityApprovalService service = new SecurityApprovalService();
        assertNull(service.policyFromSnapshot("/tmp/ws", null));
        assertNull(service.policyFromSnapshot("/tmp/ws", Map.of()));
        assertNull(service.policyFromSnapshot("/tmp/ws", Map.of("securityApprovalMode", "FULL_AUTO")));
    }

    @Test
    void policyFromSnapshotFallsBackToDefaultsOnGarbageEnum() {
        SecurityApprovalService service = new SecurityApprovalService();
        Map<String, String> snapshot = service.snapshotPolicy("/tmp/ws");
        snapshot.put(SecurityApprovalService.META_APPROVAL_MODE, "NOT_A_MODE");
        ToolInvocationPolicy policy = service.policyFromSnapshot("/tmp/ws", snapshot);
        assertNotNull(policy);
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, policy.approvalMode(),
                "非法枚举应回退默认而非抛异常");
    }

    @Test
    void acknowledgeVerificationRejectsCrossTeamAndAllowsMatchingTeam() throws Exception {
        Path state = tempDir.resolve("state").resolve("pending-approvals.json");
        SecurityApprovalService first = new SecurityApprovalService();
        first.setTimeoutMillis(60_000);
        first.setPendingPersistencePath(state);
        AgentExecutionContext context = execution("team-verify", "", "root-verify").withTeam("team-a");
        OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context, "web:alice").build();
        CompletableFuture<SecurityApprovalService.ApprovalDecision> waiting =
                CompletableFuture.supplyAsync(() -> first.requestOperation(
                        "web:alice", context, operation, "run", "mvn test", tempDir.toString()));
        SecurityApprovalService.PendingApproval original = awaitPending(first);
        assertTrue(Files.isRegularFile(state));

        // 模拟「批准后、执行中崩溃」→ 重启成为待核实记录（带 teamId=team-a）。
        String persisted = Files.readString(state, StandardCharsets.UTF_8);
        String executing = persisted.replace("\"status\":\"EVALUATING\"", "\"status\":\"EXECUTING\"")
                .replace("\"status\":\"WAITING_HUMAN\"", "\"status\":\"EXECUTING\"");
        assertTrue(executing.contains("\"status\":\"EXECUTING\""), "实际快照：" + persisted);
        Files.writeString(state, executing, StandardCharsets.UTF_8);

        SecurityApprovalService restarted = new SecurityApprovalService();
        restarted.setPendingPersistencePath(state);
        SecurityApprovalService.PendingApproval verification = restarted.getPendingVerifications().get(0);
        assertEquals("team-a", verification.teamId);

        // TS-01 P0：跨团队知悉拒绝（不删除记录），匹配团队才放行。
        assertFalse(restarted.acknowledgeVerification(verification.id, "alice", "team-b"));
        assertEquals(1, restarted.getPendingVerifications().size());
        assertTrue(restarted.acknowledgeVerification(verification.id, "alice", "team-a"));
        assertTrue(restarted.getPendingVerifications().isEmpty());

        // 清理：解除原服务被阻塞的审批线程。
        first.resolve(original.id, false);
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, waiting.get(2, TimeUnit.SECONDS));
    }
}
