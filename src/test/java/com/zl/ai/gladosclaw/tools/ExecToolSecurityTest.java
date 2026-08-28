package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.ProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxUnavailableException;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SensitiveOperationApproval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExecToolSecurityTest {

    @TempDir
    Path workspace;

    @Test
    void workspaceRestrictionDisablesShellExecution() throws Exception {
        ProcessSandboxProvider unavailable = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return false; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
                    throws SandboxUnavailableException { throw new SandboxUnavailableException("test"); }
        };
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true),
                60, unavailable);

        String result = tool.execute(Map.of("command", "echo should-not-run"));

        assertTrue(result.contains("应用级拦截") && result.contains("exec"));
    }

    @Test
    void inlineInterpretersRemainBlockedByGuard() {
        SecurityGuard guard = new SecurityGuard(workspace.toString(), true);

        assertNotNull(guard.checkCommand("python -c \"open('outside.txt')\""));
        assertNotNull(guard.checkCommand("powershell -Command Get-ChildItem"));
    }

    @Test
    void approvedDangerFullAccessUpgradeContinuesTheCommand() throws Exception {
        ProcessSandboxProvider available = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return true; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy) {
                return new ConfinedCommand(argv, Enforcement.FULL, "test");
            }
        };
        SecurityApprovalService approvals = new SecurityApprovalService();
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true),
                10, available);
        tool.setApprovalService(approvals);

        CountDownLatch started = new CountDownLatch(1);
        String[] result = new String[1];
        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                tool.setApprovalSessionKey("web:default");
                result[0] = tool.execute(Map.of("command", "echo approved",
                        "sandbox_permissions", "danger-full-access", "justification", "need full access"));
            } catch (Exception e) {
                result[0] = e.toString();
            }
        });
        worker.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));

        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 100 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertEquals("DANGER_FULL_ACCESS", pending.permission);
        assertEquals("web:default", pending.sessionKey);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2000);
        assertNotNull(result[0]);
        assertTrue(result[0].contains("approved"), result[0]);
    }

    @Test
    void sensitiveCommandMatchingAndApprovalSemantics() {
        SecurityGuard guard = new SecurityGuard(workspace.toString(), true);
        // 可审批的高危命令 → 返回命中规则文本（用于审批理由）
        assertNotNull(guard.matchApprovableSensitiveCommand("shutdown -h now"));
        assertNotNull(guard.matchApprovableSensitiveCommand("sudo apt update"));
        // 不可审批的极危向量 → 不弹卡、硬拦截
        assertNull(guard.matchApprovableSensitiveCommand("format c:"));
        assertNull(guard.matchApprovableSensitiveCommand("dd if=/dev/zero of=/dev/sda"));
        assertNull(guard.matchApprovableSensitiveCommand("python -c \"open('x')\""));
        // 工作空间内删除保持直接放行，无需审批（通过 cd 进入工作空间后执行 rm，跨平台）
        String wsPath = workspace.toString().replace('\\', '/');
        String rmInWorkspace = "cd " + wsPath + " && rm -rf build";
        assertNull(guard.matchApprovableSensitiveCommand(rmInWorkspace));
        assertNull(guard.checkCommand(rmInWorkspace));
        // 批准标志语义：可审批规则放行；极危/内联解释器仍拦截
        assertNull(guard.checkCommand("shutdown -h now", true));
        assertNotNull(guard.checkCommand("format c:", true));
        assertNotNull(guard.checkCommand("python -c \"open('x')\"", true));
    }

    @Test
    void sensitiveCommandCreatesApprovalAndRunsAfterApproval() throws Exception {
        ProcessSandboxProvider available = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return true; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy) {
                return new ConfinedCommand(argv, Enforcement.FULL, "test");
            }
        };
        SecurityApprovalService approvals = new SecurityApprovalService();
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true),
                10, available);
        tool.setApprovalService(approvals);

        CountDownLatch started = new CountDownLatch(1);
        String[] result = new String[1];
        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                tool.setApprovalSessionKey("web:default");
                // "rm -rf" 出现在无害 echo 中也会命中黑名单（非工作空间内豁免），触发敏感操作审批
                result[0] = tool.execute(Map.of("command", "echo \"rm -rf\""));
            } catch (Exception e) {
                result[0] = e.toString();
            }
        });
        worker.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));

        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 100 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertEquals(SensitiveOperationApproval.PERMISSION, pending.permission);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2000);
        assertNotNull(result[0]);
        assertFalse(result[0].contains("blocked by safety guard"), result[0]);
    }

    @Test
    void sensitiveCommandWithoutApprovalChannelIsHardBlocked() {
        // 未挂 approvalService → 无审批通道，高危命令立即返回既有硬拦截错误（不等待）
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true), 10);
        String result = tool.execute(Map.of("command", "echo \"rm -rf\""));
        assertTrue(result.contains("blocked by safety guard"), result);
    }
}
