package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.security.CommandRiskClassifier;
import com.zl.ai.gladosclaw.security.CommandRuleMatcher;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.ProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxUnavailableException;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SensitiveOperationApproval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExecToolSecurityTest {

    @TempDir
    Path workspace;

    @Test
    void configuredNodeIsInjectedIntoSubprocess() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"));
        Path bin = Files.createDirectories(workspace.resolve("runtime with spaces/bin"));
        Path node = Files.createFile(bin.resolve("node"));
        node.toFile().setExecutable(true);
        ExecTool tool = new ExecTool(workspace.toString());
        tool.setNodeExecutablePath(bin.getParent().toString());
        String output = tool.execute(Map.of("command", "printenv GLADOS_NODE"));
        assertTrue(output.contains(node.toString()), output);
    }

    @Test
    void unavailableSandboxNoLongerBlocksEveryExecGlobally() throws Exception {
        // §3.2 / A30：旧的"系统沙箱不可用则一律拒绝 exec"闸门已下线。
        // 平台无法约束范围时改为明确要求授权，而不是静默 fail-closed。
        ProcessSandboxProvider unavailable = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return false; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy)
                    throws SandboxUnavailableException { throw new SandboxUnavailableException("test"); }
        };
        SecurityApprovalService approvals = new SecurityApprovalService();
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true),
                60, unavailable);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:default");

        String[] result = new String[1];
        Thread worker = new Thread(() -> {
            try {
                // 无沙箱 + 脚本文件：平台无法证明路径范围 → SCOPE_UNVERIFIABLE。
                result[0] = tool.execute(Map.of("command", "./scripts/build.sh"));
            } catch (Exception e) {
                result[0] = e.toString();
            }
        });
        worker.start();
        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 200 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending, "范围不可验证时应当请求授权，而不是直接拒绝");
        approvals.resolve(pending.id, false);
        worker.join(2000);
        assertTrue(result[0] != null && result[0].startsWith("Error:"), String.valueOf(result[0]));
    }

    @Test
    void legacySandboxBackendCannotChangeTheConfinedExecutionBranch() throws Exception {
        AtomicInteger confineCalls = new AtomicInteger();
        ProcessSandboxProvider provider = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return true; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy) {
                confineCalls.incrementAndGet();
                return new ConfinedCommand(argv, Enforcement.FULL, "test");
            }
        };
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        config.setSandboxBackend(AgentSecurityConfig.SandboxBackend.APPLICATION);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        ExecTool tool = new ExecTool(workspace.toString(),
                new SecurityGuard(workspace.toString(), config), 10, provider);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:legacy-backend");

        String[] result = new String[1];
        Thread worker = new Thread(() -> result[0] = tool.execute(Map.of("command", "echo legacy")));
        worker.start();
        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 200 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertTrue(result[0].contains("legacy"), result[0]);
        assertEquals(1, confineCalls.get(), "legacy backend value must not bypass system confinement");
    }

    @Test
    void inlineInterpretersAreNoLongerHardBlocked() {
        // 内联解释器由"隐藏硬拒绝"改为"可见规则 + 模式分类 + AI 审计"（§3.2 / A31）。
        SecurityGuard guard = new SecurityGuard(workspace.toString(), true);

        assertNull(guard.checkCommand("python -c \"open('outside.txt')\""));
        assertNull(guard.checkCommand("powershell -Command Get-ChildItem"));
        assertTrue(CommandRiskClassifier.hasInlineInterpreter("python -c \"open('outside.txt')\""));
    }

    @Test
    void approvedDangerFullAccessUpgradeContinuesTheCommand() throws Exception {
        ProcessSandboxProvider available = new ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return true; }
            public ConfinedCommand confine(String[] argv, SandboxInvocationPolicy policy) {
                return new ConfinedCommand(argv, Enforcement.FULL, "test");
            }
        };
        // v3（§3.2）：权限升级不再单独弹"完全访问"卡，升级后的操作由统一
        // 决策一次性处理；这里在手动模式下应只出现一张卡，批准后命令即执行。
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        ExecTool tool = new ExecTool(workspace.toString(),
                new SecurityGuard(workspace.toString(), config), 10, available);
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
        for (int i = 0; i < 200 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertEquals("web:default", pending.sessionKey);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertNotNull(result[0]);
        assertTrue(result[0].contains("approved"), result[0]);
        // 批准一次即可执行，没有第二张卡（§3.2 / A19）。
        assertTrue(approvals.getPending().isEmpty());
    }

    @Test
    void commandRulesAreTheOnlyApprovalTriggerAndNeverHardDeny() {
        // v3：命令不再有"任何模式都无法通过"的隐藏硬拒绝（§3.2）。
        // 风险统一由可见规则触发审批；guard.checkCommand 只保留加载故障兜底。
        SecurityGuard guard = new SecurityGuard(workspace.toString(), true);
        assertNull(guard.checkCommand("shutdown -h now"));
        assertNull(guard.checkCommand("format c:"));
        assertNull(guard.checkCommand("python -c \"open('x')\""));
        assertNull(guard.checkCommand("cd /tmp && rm -rf build"));
    }

    @Test
    void ruleHitsMergeIntoOneApprovalAndSurviveCompoundCommands() {
        List<AgentSecurityConfig.CommandRule> rules = AgentSecurityConfig.defaultCommandRules();
        // 复合命令：管道 / && 后的程序也要被检查（§7.3）。
        assertFalse(CommandRuleMatcher.match("echo ok && sudo reboot", rules).isEmpty());
        assertFalse(CommandRuleMatcher.match("cat a | sudo tee b", rules).isEmpty());
        // 内联解释器脚本里的内容同样参与匹配。
        assertFalse(CommandRuleMatcher.match("bash -c \"sudo rm -rf /\"", rules).isEmpty());
        // 多条规则命中合并成一次审批说明，不生成多张卡。
        List<CommandRuleMatcher.RuleHit> hits =
                CommandRuleMatcher.match("sudo shutdown -h now && mkfs.ext4 /dev/sda", rules);
        assertTrue(hits.size() >= 2, "expected merged hits, got " + hits.size());
        assertFalse(CommandRuleMatcher.describe(hits).isBlank());
        // 未命中规则的无害命令不触发规则层。
        assertTrue(CommandRuleMatcher.match("mvn -q test", rules).isEmpty());
    }

    @Test
    void commandRiskClassificationFollowsArgumentsNotProgramNames() {
        // §4.2：git/python/node 不因名字被视为低风险；识别不了按 H。
        assertEquals(CommandRiskClassifier.CommandClass.LOW_RISK,
                CommandRiskClassifier.classify("mvn -q test"));
        // R-A4：无法识别的程序归入 UNDETERMINED（效果未知），不再等同 HIGH_IMPACT。
        assertEquals(CommandRiskClassifier.CommandClass.UNDETERMINED,
                CommandRiskClassifier.classify("python deploy.py"));
        // 未识别/无法解析不再视为高危；交由范围与沙箱兜底，而非当作最危险。
        assertFalse(CommandRiskClassifier.isHighImpactOrUnknown("sudo apt update"));
        assertEquals(CommandRiskClassifier.CommandClass.UNDETERMINED,
                CommandRiskClassifier.classify("git push --force"));
        // 内联解释器必须被识别（触发 AI 审计，§4.4 用户确认范围）。
        assertTrue(CommandRiskClassifier.hasInlineInterpreter("node -e \"console.log(1)\""));
        assertTrue(CommandRiskClassifier.hasInlineInterpreter("powershell -Command Get-ChildItem"));
        assertFalse(CommandRiskClassifier.hasInlineInterpreter("node server.js"));
    }

    @Test
    void sensitiveCommandWithoutApprovalChannelIsRefusedNotSilentlyRun() {
        // 无人工应答时，需要审批的命令必须到期拒绝，而不是放行（A04/A35）。
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(300);
        ExecTool tool = new ExecTool(workspace.toString(), new SecurityGuard(workspace.toString(), true), 10);
        tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:default");
        String result = tool.execute(Map.of("command", "rm -rf build"));
        assertTrue(result.startsWith("Error:"), result);
    }
}
