package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ReadFileTool;
import com.zl.ai.gladosclaw.tools.WriteFileTool;
import com.zl.ai.gladosclaw.tools.ExecTool;
import com.zl.ai.gladosclaw.security.ProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end harness over the real registry and approval service for the §4.3
 * mode matrix. It counts how many manual approval cards each mode produces for
 * the same workload.
 */
class ApprovalModeHarnessTest {
    @TempDir Path workspace;

    @Test
    void manualPromptsForEveryWriteAndCommand() throws Exception {
        // 手动模式：范围外读取自动放行，文件修改与命令逐项审批。
        long manual = run(AgentSecurityConfig.ApprovalMode.MANUAL);
        assertTrue(manual >= 15, "manual mode should prompt for every write/command, got " + manual);
    }

    @Test
    void smartAutoAllowsRoutineEditsAndLowRiskCommands() throws Exception {
        // 自动模式：常规编辑与低风险命令自动放行，明显少于手动模式。
        long manual = run(AgentSecurityConfig.ApprovalMode.MANUAL);
        long auto = run(AgentSecurityConfig.ApprovalMode.AUTO);
        assertTrue(auto < manual, "auto (" + auto + ") should prompt less than manual (" + manual + ")");
    }

    @Test
    void readOnlyIsZeroPromptsAndRuleHitsAlwaysPrompt() throws Exception {
        for (AgentSecurityConfig.ApprovalMode mode : AgentSecurityConfig.ApprovalMode.values()) {
            AgentSecurityConfig config = new AgentSecurityConfig();
            config.setApprovalMode(mode);
            SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
            SecurityApprovalService approvals = new SecurityApprovalService();
            approvals.setTimeoutMillis(2_000);
            ToolRegistry registry = new ToolRegistry();
            Files.writeString(workspace.resolve("read.txt"), "readable");
            ReadFileTool reader = new ReadFileTool(guard);
            reader.setApprovalService(approvals);
            reader.setApprovalSessionKey("readonly:" + mode.name());
            registry.register(reader);
            assertTrue(registry.execute("read_file", Map.of("path", "read.txt")).contains("readable"));
            assertEquals(0L, approvals.getAuditLedger().metrics().get("manualPromptCount"));

            // 命中规则：普通模式进入一次审批；全自动由全局风险确认替代逐项审批。
            OperationDescriptor ruleHit = OperationDescriptor.builder("exec",
                            OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                    .path(workspace.toString()).cwd(workspace.toString())
                    .argv(List.of("mvn test && rm -rf /"))
                    .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();
            if (mode == AgentSecurityConfig.ApprovalMode.FULL_AUTO) {
                assertEquals(null, OperationApproval.check(
                        guard, approvals, "rulehit:" + mode.name(), null, ruleHit,
                        "rule hit", "mvn test && rm -rf /", workspace.toString()));
                assertTrue(approvals.getPending().isEmpty());
                assertEquals(0L, approvals.getAuditLedger().metrics().get("manualPromptCount"));
            } else {
                String[] result = new String[1];
                Thread worker = new Thread(() -> result[0] = OperationApproval.check(
                        guard, approvals, "rulehit:" + mode.name(), null, ruleHit,
                        "rule hit", "mvn test && rm -rf /", workspace.toString()));
                worker.start();
                SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
                assertFalse(pending.matchedRules.isEmpty(), "card must show the matched rules");
                assertTrue(approvals.resolve(pending.id, true));
                worker.join(2_000);
                assertFalse(worker.isAlive());
                assertEquals(1L, approvals.getAuditLedger().metrics().get("manualPromptCount"));
            }
        }
    }

    @Test
    void operationGrantChangesRequireNewApprovalWhenCommandScriptOrWorkspaceChanges() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        OperationDescriptor original = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("mvn test"))
                .scriptHash("script-a").risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();
        approve(approvals, original, SecurityApprovalService.ApprovalScope.SESSION);
        OperationDescriptor[] changed = {
                OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                        .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("mvn verify"))
                        .scriptHash("script-a").risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build(),
                OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                        .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("mvn test"))
                        .scriptHash("script-b").risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build(),
                OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                        .path(workspace.resolve("other").toString()).cwd(workspace.resolve("other").toString())
                        .argv(List.of("mvn test")).scriptHash("script-a")
                        .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build()
        };
        for (OperationDescriptor operation : changed) {
            assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE,
                    approve(approvals, operation, SecurityApprovalService.ApprovalScope.ONCE));
        }
        assertEquals(4L, approvals.getAuditLedger().metrics().get("manualPromptCount"));
    }

    private SecurityApprovalService.ApprovalDecision approve(SecurityApprovalService approvals,
                                                              OperationDescriptor operation,
                                                              SecurityApprovalService.ApprovalScope scope)
            throws Exception {
        SecurityApprovalService.ApprovalDecision[] result = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> result[0] = approvals.requestOperation(
                "harness:comparison", null, operation, "run", "run", workspace.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertTrue(approvals.resolve(pending.id, true, scope));
        worker.join(2_000);
        assertFalse(worker.isAlive());
        return result[0];
    }

    private static SecurityApprovalService.PendingApproval awaitPending(SecurityApprovalService approvals)
            throws Exception {
        for (int i = 0; i < 400; i++) {
            SecurityApprovalService.PendingApproval pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending != null) return pending;
            Thread.sleep(5);
        }
        throw new AssertionError("approval harness did not create a pending card");
    }

    private long run(AgentSecurityConfig.ApprovalMode mode) throws Exception {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(mode);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        ToolRegistry registry = new ToolRegistry();
        WriteFileTool writer = new WriteFileTool(guard);
        writer.setApprovalService(approvals);
        writer.setApprovalSessionKey("harness:" + mode.name());
        registry.register(writer);

        for (int i = 0; i < 10; i++) {
            int index = i;
            String result = awaitApproval(approvals, () -> registry.execute("write_file", Map.of(
                    "path", "edit-" + index + ".txt", "content", "edit-" + index)));
            assertTrue(result.contains("成功") || result.contains("written") || result.contains("写入"), result);
        }

        ProcessSandboxProvider availableSandbox = new ProcessSandboxProvider() {
            @Override public boolean isAvailable(SandboxMode mode) { return mode != SandboxMode.DANGER_FULL_ACCESS; }
            @Override public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy) {
                return new ConfinedCommand(argv, Enforcement.FULL, "harness");
            }
        };
        ExecTool executor = new ExecTool(workspace.toString(), guard, 10, availableSandbox);
        executor.setApprovalService(approvals);
        registry.register(executor);
        runProcess(registry, approvals, "test", 3, mode);
        runProcess(registry, approvals, "build", 2, mode);
        return approvals.getAuditLedger().metrics().get("manualPromptCount");
    }

    private void runProcess(ToolRegistry registry, SecurityApprovalService approvals,
                            String capability, int executions,
                            AgentSecurityConfig.ApprovalMode mode) throws Exception {
        for (int i = 0; i < executions; i++) {
            String result = awaitApproval(approvals, () -> {
                // This is the production tool path: the registry invokes ExecTool,
                // which builds its own descriptor and performs the final checks.
                String session = "harness:" + mode.name();
                return executeWithSession(registry, session, Map.of("command", "echo " + capability + "-capability"));
            }, mode == AgentSecurityConfig.ApprovalMode.AUTO
                    ? SecurityApprovalService.ApprovalScope.SESSION
                    : SecurityApprovalService.ApprovalScope.ONCE);
            assertTrue(result != null && !result.startsWith("Error:"), result);
        }
    }

    private static String executeWithSession(ToolRegistry registry, String session,
                                             Map<String, Object> args) throws Exception {
        // ExecTool stores the session on its invocation context; the registry is
        // intentionally used as the execution boundary for this harness.
        if (registry.get("exec").orElseThrow() instanceof ExecTool executor) {
            executor.setApprovalSessionKey(session);
        }
        return registry.execute("exec", args);
    }

    private static <T> T awaitApproval(SecurityApprovalService approvals, Callable<T> action)
            throws Exception {
        return awaitApproval(approvals, action, SecurityApprovalService.ApprovalScope.ONCE);
    }

    private static <T> T awaitApproval(SecurityApprovalService approvals, Callable<T> action,
                                       SecurityApprovalService.ApprovalScope scope) throws Exception {
        final Object[] result = new Object[1];
        final Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                result[0] = action.call();
            } catch (Throwable error) {
                failure[0] = error;
            }
        });
        worker.start();
        for (int i = 0; i < 200 && approvals.getPending().isEmpty(); i++) {
            Thread.sleep(5);
        }
        if (!approvals.getPending().isEmpty()) {
            SecurityApprovalService.PendingApproval pending = approvals.getPending().stream()
                    .findFirst().orElseThrow();
            assertTrue(approvals.resolve(pending.id, true, scope));
        }
        worker.join(2_000);
        if (worker.isAlive()) throw new AssertionError("approval harness worker did not finish");
        if (failure[0] != null) throw new AssertionError(failure[0]);
        @SuppressWarnings("unchecked") T typed = (T) result[0];
        return typed;
    }
}
