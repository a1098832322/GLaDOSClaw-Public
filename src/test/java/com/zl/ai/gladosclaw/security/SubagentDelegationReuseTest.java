package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * §10：子代理继承父任务的有效授权，不因"创建了新代理"重复弹窗；
 * 但换命令、换路径或换身份仍是新操作，不能借父授权提权。
 */
class SubagentDelegationReuseTest {
    @TempDir Path workspace;

    private AgentExecutionContext context(String executionId, String sessionId) {
        return new AgentExecutionContext(mock(LLMProvider.class), "openai", "gpt-4o",
                10, 4096, 128_000, false, 0.7, 1, null, null, 0L, null, null,
                executionId, "root-exec", "root-exec", "actor-1", "tenant-1", "project-1", sessionId);
    }

    private OperationDescriptor write(String path) {
        return OperationDescriptor.builder("write_file", OperationDescriptor.OperationKind.FILE_WRITE)
                .path(path).read(true).write(true)
                .risk(OperationDescriptor.Risk.NORMAL).withinWorkspace(true).build();
    }

    private SecurityApprovalService.ApprovalDecision approveTurnDelegated(
            SecurityApprovalService service, OperationDescriptor operation,
            AgentExecutionContext parent, String parentSession) throws Exception {
        AtomicReference<SecurityApprovalService.ApprovalDecision> result = new AtomicReference<>();
        Thread worker = new Thread(() -> result.set(service.requestOperation(
                parentSession, parent, operation, "edit", "write", workspace.toString())));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true,
                SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(2_000);
        return result.get();
    }

    private static SecurityApprovalService.PendingApproval awaitPending(SecurityApprovalService service)
            throws Exception {
        for (int i = 0; i < 300; i++) {
            SecurityApprovalService.PendingApproval pending =
                    service.getPending().stream().findFirst().orElse(null);
            if (pending != null) return pending;
            Thread.sleep(5);
        }
        throw new AssertionError("approval card was not created");
    }

    @Test
    void subagentReusesTheDelegatedApprovalWithoutASecondCard() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(500);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        String target = workspace.resolve("src/App.java").toString();
        OperationDescriptor operation = write(target);

        AgentExecutionContext parent = context("parent-exec", "web:alice");
        // 委派范围授权（本轮任务及其子代理）在批准后即生效。
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                approveTurnDelegated(service, operation, parent, "web:alice"));

        // 子代理：独立 sessionKey，但同一 rootExecutionId 与同一操作。
        AgentExecutionContext child = context("subagent-exec-1", "subagent:task-1");
        SecurityApprovalService.ApprovalDecision reused = service.requestOperation(
                "subagent:task-1", child, operation, "edit", "write", workspace.toString());

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, reused);
        assertTrue(service.getPending().isEmpty(), "子代理不应再产生第二张卡");
        assertTrue(service.getAuditLedger().events().stream()
                .anyMatch(event -> "grant_reused".equals(event.eventType())));
    }

    @Test
    void subagentWithANewCommandOrPathIsStillANewOperation() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(300);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        String target = workspace.resolve("src/App.java").toString();
        approveTurnDelegated(service, write(target), context("parent-exec", "web:alice"), "web:alice");

        AgentExecutionContext child = context("subagent-exec-1", "subagent:task-1");
        // 换路径 → 新操作，不能复用父授权（§10.2 / A22）。
        SecurityApprovalService.ApprovalDecision otherPath = service.requestOperation(
                "subagent:task-1", child, write(workspace.resolve("src/Other.java").toString()),
                "edit", "write", workspace.toString());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, otherPath);

        // 换命令 → 新操作。
        OperationDescriptor otherCommand = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("mvn verify"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();
        SecurityApprovalService.ApprovalDecision newCommand = service.requestOperation(
                "subagent:task-1", child, otherCommand, "run", "mvn verify", workspace.toString());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, newCommand);
    }

    @Test
    void anotherExecutionTreeNeverSharesTheDelegation() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(300);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        String target = workspace.resolve("src/App.java").toString();
        approveTurnDelegated(service, write(target), context("parent-exec", "web:alice"), "web:alice");

        // 另一棵树（不同 rootExecutionId）即使同一操作也不能复用（§10.2 跨用户/团队不共享）。
        AgentExecutionContext otherRoot = new AgentExecutionContext(mock(LLMProvider.class),
                "openai", "gpt-4o", 10, 4096, 128_000, false, 0.7, 1, null, null, 0L, null, null,
                "other-exec", "other-root", "other-root", "actor-2", "tenant-2", "project-2", "web:bob");
        SecurityApprovalService.ApprovalDecision decision = service.requestOperation(
                "web:bob", otherRoot, write(target), "edit", "write", workspace.toString());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision);
    }

    @Test
    void sessionModePromptCountStaysOnePerOperationAcrossTheTree() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(500);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        String target = workspace.resolve("src/App.java").toString();
        OperationDescriptor operation = write(target);
        approveTurnDelegated(service, operation, context("parent-exec", "web:alice"), "web:alice");

        // 多个子代理并发请求同一操作：只合并到已有授权，不重复弹卡。
        for (int i = 0; i < 3; i++) {
            AgentExecutionContext child = context("subagent-exec-" + i, "subagent:task-" + i);
            assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                    service.requestOperation("subagent:task-" + i, child, operation,
                            "edit", "write", workspace.toString()));
        }
        assertEquals(1L, service.getAuditLedger().metrics().get("manualPromptCount"));
        assertFalse(service.getAuditLedger().metrics().get("manualPromptCount") > 1);
    }

    @Test
    void auditRecordsCarryTheExecutionTreeForAttribution() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(500);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        String target = workspace.resolve("src/App.java").toString();
        approveTurnDelegated(service, write(target), context("parent-exec", "web:alice"), "web:alice");

        Map<String, Long> metrics = service.getAuditLedger().metrics();
        assertEquals(1L, metrics.get("manualPromptCount"));
        assertTrue(service.getAuditLedger().events().stream()
                .allMatch(event -> "root-exec".equals(event.rootExecutionId())
                        || event.rootExecutionId().isEmpty()));
    }
}
