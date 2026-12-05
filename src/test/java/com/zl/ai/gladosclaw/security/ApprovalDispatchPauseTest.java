package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-16：审批暂停阈值可配置 + 达阈值后的主动暂停/显式恢复。
 */
class ApprovalDispatchPauseTest {
    @TempDir
    Path tempDir;

    private static final com.zl.ai.gladosclaw.providers.LLMProvider STUB_PROVIDER =
            new com.zl.ai.gladosclaw.providers.LLMProvider() {
                @Override
                public com.zl.ai.gladosclaw.providers.LLMResponse chat(
                        java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                        java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                        String model, java.util.Map<String, Object> options) {
                    return new com.zl.ai.gladosclaw.providers.LLMResponse("");
                }

                @Override
                public com.zl.ai.gladosclaw.providers.LLMResponse chatStream(
                        java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                        java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                        String model, java.util.Map<String, Object> options,
                        StreamCallback callback) {
                    return chat(messages, tools, model, options);
                }

                @Override
                public String getDefaultModel() { return "test-model"; }

                @Override
                public String getName() { return "stub"; }
            };

    private static AgentExecutionContext context(String root) {
        return new AgentExecutionContext(STUB_PROVIDER, "test", "test-model", 1, 1024, 4096,
                false, 0.0, 1, null, null, 1, new CancellationToken(),
                ToolInvocationPolicy.permissive(), root, "", root);
    }

    private OperationDescriptor operation(String suffix) {
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString())
                .argv(List.of("cmd-" + suffix)).withinWorkspace(true)
                .sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();
    }

    @Test
    void thresholdIsConfigurableWithinBounds() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        assertEquals(3, config.getMaxPendingApprovalsPerRoot(), "默认沿用既有产品口径");
        config.setMaxPendingApprovalsPerRoot(5);
        assertEquals(5, config.getMaxPendingApprovalsPerRoot());
        // 越界收敛：0/负数 → 1；超 100 → 100。
        config.setMaxPendingApprovalsPerRoot(0);
        assertEquals(1, config.getMaxPendingApprovalsPerRoot());
        config.setMaxPendingApprovalsPerRoot(999);
        assertEquals(100, config.getMaxPendingApprovalsPerRoot());

        SecurityApprovalService service = new SecurityApprovalService();
        service.setMaxPendingPerRoot(2);
        assertEquals(2, service.maxPendingPerRoot());
        service.setMaxPendingPerRoot(0);
        assertEquals(1, service.maxPendingPerRoot());
    }

    @Test
    void reachingThresholdActivelyPausesDispatchForThatRootOnly() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(30_000);
        service.setMaxPendingPerRoot(2);
        AgentExecutionContext rootA = context("root-a");
        AgentExecutionContext rootB = context("root-b");

        CompletableFuture<SecurityApprovalService.ApprovalDecision> first =
                CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:a", rootA, operation("1"), "one", "cmd-1", tempDir.toString()));
        CompletableFuture<SecurityApprovalService.ApprovalDecision> second =
                CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:a", rootA, operation("2"), "two", "cmd-2", tempDir.toString()));
        waitFor(() -> service.pendingCountForRoot("root-a") == 2);

        // 阈值已达：第 3 个请求被拒绝，并主动暂停 root-a 的派发。
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "web:a", rootA, operation("3"), "three", "cmd-3", tempDir.toString()));
        assertTrue(service.isApprovalPaused("root-a"));
        assertEquals(List.of("root-a"), service.pausedDispatchRoots());
        assertTrue(service.getAuditLedger().events().stream()
                .anyMatch(event -> "dispatch_paused".equals(event.eventType())));

        // 其他 root 不受影响（不误暂停）。
        assertFalse(service.isApprovalPaused("root-b"));
        assertFalse(service.pausedDispatchRoots().contains("root-b"));

        // 显式恢复后才允许重新派发；恢复是幂等的。
        assertTrue(service.resumeDispatch("root-a"));
        assertFalse(service.resumeDispatch("root-a"));
        assertFalse(service.pausedDispatchRoots().contains("root-a"));

        // 清理挂起卡，避免测试结束仍有等待线程。
        service.getPending().forEach(item -> service.resolve(item.id, false));
        first.get(5, java.util.concurrent.TimeUnit.SECONDS);
        second.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "等待条件超时");
    }
}
