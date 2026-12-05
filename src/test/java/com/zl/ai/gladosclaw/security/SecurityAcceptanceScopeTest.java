package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求文档 §16 验收用例中与目录范围、旧字段失效相关的部分
 * （A13–A18、A29–A31、A34）。
 */
class SecurityAcceptanceScopeTest {
    @TempDir Path workspace;

    private SecurityGuard guard(AgentSecurityConfig config) {
        return new SecurityGuard(workspace.toString(), config);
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

    private OperationDescriptor outsideWrite(String path) {
        return OperationDescriptor.builder("write_file", OperationDescriptor.OperationKind.FILE_WRITE)
                .path(path).read(true).write(true).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.NORMAL).build();
    }

    @Test
    void a13OutsidePathAsksForOneTimeExceptionWithoutChangingGlobalConfig() throws Exception {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        SecurityGuard guard = guard(config);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(500);
        Path outside = workspace.getParent().resolve("outside-" + System.nanoTime() + ".txt");

        // 策略引擎先评估，卡片携带真实原因码与越界说明（V-10：替换两分支同值的恒真断言）。
        OperationDescriptor outsideOperation = outsideWrite(outside.toString());
        ApprovalPolicyEngine.PolicyDecision policy = new ApprovalPolicyEngine(guard).evaluate(outsideOperation);
        assertEquals("PATH_EXCEPTION_REQUIRED", policy.reasonCode());
        assertTrue(policy.matchedRule().contains("可访问目录之外"),
                () -> "路径例外说明应描述越界，实际：" + policy.matchedRule());

        AtomicReference<SecurityApprovalService.ApprovalDecision> decision = new AtomicReference<>();
        Thread worker = new Thread(() -> decision.set(approvals.requestOperation(
                "web:alice", null, outsideWrite(outside.toString()), "写外部文件", "write", outside.toString(),
                policy.reasonCode(), policy.matchedRules(), policy.matchedRule())));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertTrue(pending.reasonDetail.contains("可访问目录之外"),
                () -> "路径例外卡应说明越界，实际 reasonDetail：" + pending.reasonDetail);
        assertFalse(pending.operation.withinWorkspace());
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        // 单次例外只影响本次操作，不修改全局配置（§6.2）。
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, config.getFileAccess());
    }

    @Test
    void a14OutsidePathAndRuleHitProduceOneMergedCard() throws Exception {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        SecurityGuard guard = guard(config);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(500);
        // 越界路径 + 命中规则：一次决策、一张卡（§5 示例）。
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.getParent().toString()).cwd(workspace.getParent().toString())
                .argv(List.of("sudo rm -rf /tmp/x")).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();

        ApprovalPolicyEngine.PolicyDecision policy = new ApprovalPolicyEngine(guard).evaluate(operation);
        assertEquals(ApprovalPolicyEngine.Decision.ASK, policy.decision());
        // 路径例外优先给出，但规则命中不会因此被跳过（同一张卡上都会说明）。
        assertEquals("PATH_EXCEPTION_REQUIRED", policy.reasonCode());
        // V-10：替换 P 或非 P 的恒真断言——sudo 与 rm -rf 的默认规则必须真实命中并进卡片证据。
        List<String> hitRuleIds = policy.matchedRules().stream()
                .map(CommandRuleMatcher.RuleHit::ruleId).toList();
        assertTrue(hitRuleIds.contains("rule-system-elevation") && hitRuleIds.contains("rule-recursive-delete"),
                () -> "应命中 sudo 与 rm -rf 默认规则，实际：" + hitRuleIds);
        assertTrue(policy.matchedRule().contains("可访问目录之外") && policy.matchedRule().contains("；同时"),
                () -> "合并卡说明应同时包含路径例外与规则命中，实际：" + policy.matchedRule());

        AtomicReference<SecurityApprovalService.ApprovalDecision> decision = new AtomicReference<>();
        Thread worker = new Thread(() -> decision.set(approvals.requestOperation(
                "web:alice", null, operation, "运行命令", "sudo rm -rf /tmp/x", workspace.toString())));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertTrue(approvals.getPending().isEmpty(), "批准后不得再出现第二张卡");
    }

    @Test
    void a15HostAccessibleScopeStillAppliesTheModeToWrites() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard(config));

        // 目录通过，但手动模式下外部文件修改仍需人工审批（§6.1）。
        assertEquals(ApprovalPolicyEngine.Decision.ASK,
                engine.evaluate(outsideWrite(workspace.getParent().resolve("notes.txt").toString())).decision());
    }

    @Test
    void a16RelaxedDirectoryScopeDoesNotSkipCommandRules() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard(config));

        OperationDescriptor ruleHit = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString())
                .argv(List.of("mvn test && sudo reboot"))
                .withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(ruleHit);
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("RULE_MATCH", decision.reasonCode());
    }

    @Test
    void a17SymlinkOutsideWorkspaceIsRecognised() throws Exception {
        SecurityGuard guard = guard(new AgentSecurityConfig());
        Path outside = Files.createTempFile("glados-outside", ".txt");
        Path link = workspace.resolve("link.txt");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException unsupported) {
            return; // 平台不支持符号链接时跳过
        }
        assertTrue(guard.isPathOutsideWorkspace(link.toString()),
                "符号链接必须解析到真实路径后判定范围");
        assertNotNull(guard.checkFilePath(link.toString()));
    }

    @Test
    void a18UnconstrainedCommandScopeIsReportedNotClaimedAsIsolated() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        SecurityGuard guard = guard(config);

        // 脚本文件与内联解释器无法静态界定路径效果 → 不得声称严格仅工作空间（§6.3）。
        assertFalse(guard.canConstrainCommandScope("./scripts/deploy.sh", workspace.toString()));
        assertFalse(guard.canConstrainCommandScope("python -c \"open('/etc/passwd')\"", workspace.toString()));
        assertFalse(guard.canConstrainCommandScope("cat /etc/passwd", workspace.toString()));
        // 静态可界定的只读命令仍可证明范围。
        assertTrue(guard.canConstrainCommandScope("cat " + workspace.resolve("a.txt"), workspace.toString()));
    }

    @Test
    void a29LegacyFieldsNoLongerInfluenceTheDecision() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        // 旧字段被显式设置为"最宽松"，但新策略必须忽略它们（§3.2 / A29）。
        config.setSandboxBackend(AgentSecurityConfig.SandboxBackend.APPLICATION);
        config.setApplicationFallback(AgentSecurityConfig.ApplicationFallback.APPLICATION_INTERCEPT);
        config.setNetworkPolicy(AgentSecurityConfig.NetworkPolicy.ALLOW);
        config.setRequireApprovalForDangerFullAccess(false);
        config.setRequireApprovalForSensitiveOperations(false);
        config.setApprovalPreset(AgentSecurityConfig.ApprovalPreset.RESTRICTED_FULL_AUTO);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard(config));

        OperationDescriptor ruleHit = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString())
                .argv(List.of("sudo reboot")).withinWorkspace(true).sandboxAvailable(false)
                .risk(OperationDescriptor.Risk.SAFE).build();
        // 命中规则 + 范围不可验证：仍然要审批，旧开关关不掉。
        assertEquals(ApprovalPolicyEngine.Decision.ASK, engine.evaluate(ruleHit).decision());
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, engine.effectiveMode());
    }

    @Test
    void a30UnavailableSandboxDoesNotBlockEveryExec() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        SecurityGuard guard = guard(config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        // 沙箱不可用但范围可验证的只读命令仍按模式放行（不再 fail-closed）。
        OperationDescriptor readable = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString())
                .argv(List.of("cat " + workspace.resolve("readme.txt")))
                .withinWorkspace(true).sandboxAvailable(false)
                .risk(OperationDescriptor.Risk.SAFE).build();
        assertEquals(ApprovalPolicyEngine.Decision.ALLOW, engine.evaluate(readable).decision());
    }

    @Test
    void a31PreviouslyHardDeniedCommandsNowGoThroughTheVisibleRules() {
        SecurityGuard guard = guard(new AgentSecurityConfig());
        // 旧黑名单硬拒绝的极危向量现在不再是"任何模式都无法通过"（§3.2）。
        for (String command : List.of("mkfs.ext4 /dev/sda", "dd if=/dev/zero of=/dev/sda",
                "chattr +i /etc/passwd", "insmod evil.ko", ":(){ :|:& };:")) {
            assertEquals(null, guard.checkCommand(command), command);
        }
        // 但它们仍应命中可见规则或被分类为高影响（不是"无人看管"）。
        List<AgentSecurityConfig.CommandRule> rules = AgentSecurityConfig.defaultCommandRules();
        assertFalse(CommandRuleMatcher.match("mkfs.ext4 /dev/sda", rules).isEmpty());
        // dd 的规则模式是程序名 "dd"，任意参数都命中（不是只看 if= 形式）。
        assertFalse(CommandRuleMatcher.match("dd if=/dev/zero of=/dev/sda", rules).isEmpty());
        assertFalse(CommandRuleMatcher.match("dd of=/tmp/x if=/dev/zero", rules).isEmpty());
        assertEquals(CommandRiskClassifier.CommandClass.HIGH_IMPACT,
                CommandRiskClassifier.classify("insmod evil.ko"));
    }

    @Test
    void a34ScriptContentChangeInvalidatesThePreviousApproval() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(500);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        OperationDescriptor before = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("./build.sh"))
                .scriptHash("hash-a").withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();

        AtomicReference<SecurityApprovalService.ApprovalDecision> decision = new AtomicReference<>();
        Thread worker = new Thread(() -> decision.set(service.requestOperation(
                "web:alice", null, before, "run", "./build.sh", workspace.toString())));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true));
        worker.join(2_000);

        OperationDescriptor after = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("./build.sh"))
                .scriptHash("hash-b").withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        // 脚本内容变化后旧批准失效（§7.3 / A34）。
        ApprovalPolicyEngine.PolicyDecision policy = new ApprovalPolicyEngine(null)
                .evaluate(after, AgentSecurityConfig.ApprovalMode.MANUAL);
        assertFalse(service.revalidateOperation("web:alice", null, after, policy));
    }
}
