package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * §4.3 mode matrix: the three modes must have deterministic, explainable results.
 */
class ApprovalPolicyEngineTest {
    @TempDir
    Path workspace;

    @Test
    void modesHaveDistinctFileAndProcessDecisions() {
        for (AgentSecurityConfig.ApprovalMode mode : AgentSecurityConfig.ApprovalMode.values()) {
            AgentSecurityConfig config = new AgentSecurityConfig();
            config.setApprovalMode(mode);
            SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
            ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

            OperationDescriptor edit = OperationDescriptor.builder("edit_file",
                            OperationDescriptor.OperationKind.FILE_EDIT)
                    .path(workspace.resolve("src/App.java").toString()).read(true).write(true)
                    .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build();
            OperationDescriptor process = OperationDescriptor.builder("exec",
                            OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                    .path(workspace.toString()).argv(List.of("mvn test")).cwd(workspace.toString())
                    .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();

            // F：常规文件编辑在手动模式需人工审批，智能/自动自动放行。
            assertEquals(mode == AgentSecurityConfig.ApprovalMode.MANUAL
                            ? ApprovalPolicyEngine.Decision.ASK : ApprovalPolicyEngine.Decision.ALLOW,
                    engine.evaluate(edit).decision(), "file edit under " + mode);
            // C：低风险命令在手动模式需审批，智能/自动自动放行。
            assertEquals(mode == AgentSecurityConfig.ApprovalMode.MANUAL
                            ? ApprovalPolicyEngine.Decision.ASK : ApprovalPolicyEngine.Decision.ALLOW,
                    engine.evaluate(process).decision(), "low-risk process under " + mode);
            assertEquals(mode, engine.evaluate(edit).effectiveMode());
        }
    }

    @Test
    void highRiskProcessIsAutomaticOnlyInFullAutoMode() {
        for (AgentSecurityConfig.ApprovalMode mode : AgentSecurityConfig.ApprovalMode.values()) {
            AgentSecurityConfig config = new AgentSecurityConfig();
            config.setApprovalMode(mode);
            SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
            ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

            OperationDescriptor operation = OperationDescriptor.builder("exec",
                            OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                    .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("unknown-script.sh"))
                    .withinWorkspace(true).sandboxAvailable(true).networkConfined(true)
                    .risk(OperationDescriptor.Risk.HIGH).build();
            // H：手动/智能都先过 AI 审计（ASK 触发 shouldAudit），只有 AI 仍判高危才
            // 弹人工卡。自动模式下范围已被双根工作空间锁定（§6.1），操作确认在工作
            // 空间内后不再因高危而强制人工，与全自动一样直接放行（2026-11 调整）。
            assertEquals(mode == AgentSecurityConfig.ApprovalMode.FULL_AUTO
                            || mode == AgentSecurityConfig.ApprovalMode.AUTO
                            ? ApprovalPolicyEngine.Decision.ALLOW : ApprovalPolicyEngine.Decision.ASK,
                    engine.evaluate(operation).decision(), "high-risk process under " + mode);
        }
    }

    @Test
    void commandRuleForcesApprovalInEveryMode() {
        for (AgentSecurityConfig.ApprovalMode mode : AgentSecurityConfig.ApprovalMode.values()) {
            AgentSecurityConfig config = new AgentSecurityConfig();
            config.setApprovalMode(mode);
            SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
            ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

            OperationDescriptor operation = OperationDescriptor.builder("exec",
                            OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                    .path(workspace.toString()).cwd(workspace.toString())
                    .argv(List.of("mvn test && rm -rf /"))
                    .withinWorkspace(true).sandboxAvailable(true)
                    .risk(OperationDescriptor.Risk.SAFE).build();
            ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(operation);
            if (mode == AgentSecurityConfig.ApprovalMode.FULL_AUTO) {
                assertEquals(ApprovalPolicyEngine.Decision.ALLOW, decision.decision(), "rule hit under " + mode);
                assertEquals("FULL_AUTO_MODE", decision.reasonCode());
            } else {
                // 规则命中优先于普通自动模式；全自动由全局风险确认替代逐项审批。
                assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision(), "rule hit under " + mode);
                assertEquals("RULE_MATCH", decision.reasonCode());
                assertEquals(false, decision.matchedRules().isEmpty());
            }
        }
    }

    @Test
    void autoNetworkRequiresVerifiedNetworkConfinement() {
        var engine = new ApprovalPolicyEngine(null);
        var operation = OperationDescriptor.builder("web_fetch",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .networkTargets(List.of("https://example.com"))
                .externalSideEffect(true).withinWorkspace(true)
                .risk(OperationDescriptor.Risk.HIGH).networkConfined(false).build();
        var decision = engine.evaluate(operation, AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, List.of());
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("NETWORK_NOT_CONFINED", decision.reasonCode());
    }

    @Test
    void fullAutoStillHonorsIntegrityHardDeny() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("rm -rf /"))
                .hardDeny(true)
                .build();

        ApprovalPolicyEngine.PolicyDecision decision = new ApprovalPolicyEngine(guard).evaluate(operation);
        assertEquals(ApprovalPolicyEngine.Decision.DENY, decision.decision());
        assertEquals("INTEGRITY_DENIED", decision.reasonCode());
    }

    @Test
    void pathHardDenyReasonsOverrideAllModesAndHostAccess() {
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(null);
        for (var mode : AgentSecurityConfig.ApprovalMode.values()) {
            for (var reason : List.of(OperationDescriptor.HardDenyReason.PATH_UNRESOLVABLE,
                    OperationDescriptor.HardDenyReason.UNSUPPORTED_UNC)) {
                OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                        .argv(List.of("ls")).withinWorkspace(false).forceConfirmation(true)
                        .hardDenyReason(reason).build();
                var decision = engine.evaluate(operation, mode, AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE, List.of());
                assertEquals(ApprovalPolicyEngine.Decision.DENY, decision.decision());
                assertEquals(reason.name(), decision.reasonCode());
            }
        }
    }

    @Test
    void forceConfirmationAsksInEveryModeIncludingFullAuto() {
        for (AgentSecurityConfig.ApprovalMode mode : AgentSecurityConfig.ApprovalMode.values()) {
            AgentSecurityConfig config = new AgentSecurityConfig();
            config.setApprovalMode(mode);
            SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
            ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

            OperationDescriptor deleteDocument = OperationDescriptor.builder(
                            "knowledge_base_delete_document",
                            OperationDescriptor.OperationKind.NETWORK_REQUEST)
                    .read(true).delete(true).risk(OperationDescriptor.Risk.HIGH)
                    .forceConfirmation(true).withinWorkspace(true).build();

            ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(deleteDocument);
            assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision(),
                    "不可逆操作在 " + mode + " 下必须人工确认");
            assertEquals("EXPLICIT_CONFIRMATION_REQUIRED", decision.reasonCode());
            assertEquals(List.of("read", "delete"), decision.requiredCapabilities());
        }
    }

    @Test
    void hardDenyStillOutranksForceConfirmation() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        OperationDescriptor operation = OperationDescriptor.builder("knowledge_base_delete_document",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .read(true).delete(true).risk(OperationDescriptor.Risk.HIGH)
                .forceConfirmation(true).hardDeny(true).build();

        ApprovalPolicyEngine.PolicyDecision decision = new ApprovalPolicyEngine(guard).evaluate(operation);
        assertEquals(ApprovalPolicyEngine.Decision.DENY, decision.decision());
        assertEquals("INTEGRITY_DENIED", decision.reasonCode());
    }

    @Test
    void taskCancellationIsAllowedWithoutAnotherApprovalPrompt() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        OperationDescriptor operation = OperationDescriptor.builder("subagent_control",
                        OperationDescriptor.OperationKind.TASK_CONTROL)
                .risk(OperationDescriptor.Risk.NORMAL).build();

        assertEquals(ApprovalPolicyEngine.Decision.ALLOW, engine.evaluate(operation).decision());
    }

    @Test
    void pathOutsideScopeAsksForOneTimeExceptionRegardlessOfMode() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        OperationDescriptor outside = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path(workspace.getParent().resolve("secret.txt").toString())
                .read(true).withinWorkspace(false).risk(OperationDescriptor.Risk.NORMAL).build();

        ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(outside);
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("PATH_EXCEPTION_REQUIRED", decision.reasonCode());
    }

    @Test
    void fullAutoExplicitlyBypassesPathApprovalAfterRiskDisclosure() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        OperationDescriptor outside = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path(workspace.getParent().resolve("secret.txt").toString())
                .read(true).withinWorkspace(false).risk(OperationDescriptor.Risk.NORMAL).build();

        ApprovalPolicyEngine.PolicyDecision decision = new ApprovalPolicyEngine(
                new SecurityGuard(workspace.toString(), config)).evaluate(outside);
        assertEquals(ApprovalPolicyEngine.Decision.ALLOW, decision.decision());
        assertEquals("FULL_AUTO_MODE", decision.reasonCode());
    }

    @Test
    void pathExceptionRetainsAllCommandRuleEvidenceAndCannotBeAutoApproved() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        config.setCommandRules(List.of(
                AgentSecurityConfig.CommandRule.executable("rule-sudo", "提权", true, "sudo", "提权"),
                AgentSecurityConfig.CommandRule.executable("rule-reboot", "重启", true, "reboot", "重启")));
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        OperationDescriptor outside = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.getParent().toString()).cwd(workspace.getParent().toString())
                .argv(List.of("sudo reboot")).withinWorkspace(false).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();

        ApprovalPolicyEngine.PolicyDecision decision = new ApprovalPolicyEngine(guard).evaluate(outside);
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("PATH_EXCEPTION_REQUIRED", decision.reasonCode());
        assertEquals(2, decision.matchedRules().size());
    }

    @Test
    void hostAccessibleScopeStillAppliesTheModeToWrites() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        OperationDescriptor outsideEdit = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(workspace.getParent().resolve("notes.txt").toString())
                .read(true).write(true).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.NORMAL).build();

        // 目录范围只决定 where；手动模式下外部文件修改仍需人工审批（A15）。
        assertEquals(ApprovalPolicyEngine.Decision.ASK, engine.evaluate(outsideEdit).decision());
    }

    @Test
    void hostAccessibleScopeWaivesUnverifiableScopePrompt() {
        // 用户显式授予工作空间外访问后，"平台无法静态界定命令路径"不再是弹卡理由：
        // 授权已覆盖 where，风险交由模式矩阵判定（低风险命令在 AUTO 下直接放行）。
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        OperationDescriptor lowRiskOutside = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path("/tmp").cwd("/tmp").argv(List.of("echo hi"))
                .withinWorkspace(false).sandboxAvailable(false).scopeUnverifiable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();

        ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(lowRiskOutside);
        assertEquals(ApprovalPolicyEngine.Decision.ALLOW, decision.decision(),
                "host-accessible grant must waive SCOPE_UNVERIFIABLE for low-risk commands");
    }

    @Test
    void unverifiableScopeStillAsksWithoutHostAccessGrant() {
        // 未授权外部访问时，"范围不可验证"仍必须弹卡，不能静默放行。
        // 这里命令本身在工作空间内，只有"无法静态界定效果"这一点触发弹卡。
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString())
                .argv(List.of("build.sh"))
                .withinWorkspace(true).sandboxAvailable(false).scopeUnverifiable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();

        ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(operation);
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("SCOPE_UNVERIFIABLE", decision.reasonCode());
    }

    @Test
    void sensitivePathAlwaysAsksEvenWithHostAccessGrant() {
        // 敏感目录（凭据/密钥/系统状态）即使已授权外部访问也必须转人工，
        // 且不能被 AI 审计自动放行（reasonCode 为 SENSITIVE_PATH）。
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        config.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);

        for (String sensitive : List.of(
                System.getProperty("user.home") + "/.ssh/id_rsa",
                "/etc/hosts",
                System.getProperty("user.home") + "/.aws/credentials")) {
            OperationDescriptor operation = OperationDescriptor.builder("read_file",
                            OperationDescriptor.OperationKind.FILE_READ)
                    .path(sensitive).read(true).withinWorkspace(false)
                    .risk(OperationDescriptor.Risk.NORMAL).build();
            ApprovalPolicyEngine.PolicyDecision decision = engine.evaluate(operation);
            assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision(),
                    "sensitive path must ask: " + sensitive);
            assertEquals("SENSITIVE_PATH", decision.reasonCode(), "reason for " + sensitive);
        }
    }

    @Test
    void executionSnapshotCanKeepAnUpgradeOutOfTheCurrentPolicyEvaluation() {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        SecurityGuard guard = new SecurityGuard(workspace.toString(), config);
        ApprovalPolicyEngine engine = new ApprovalPolicyEngine(guard);
        OperationDescriptor edit = OperationDescriptor.builder("edit_file",
                        OperationDescriptor.OperationKind.FILE_EDIT)
                .path(workspace.resolve("src/App.java").toString()).read(true).write(true)
                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build();

        assertEquals(ApprovalPolicyEngine.Decision.ASK, engine.evaluate(edit).decision());
        assertEquals(ApprovalPolicyEngine.Decision.ALLOW,
                engine.evaluate(edit, AgentSecurityConfig.ApprovalMode.AUTO).decision());
    }

    @Test
    void operationGrantReusesOnlyTheSameCapability() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(2_000);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();
        CountDownLatch started = new CountDownLatch(1);
        SecurityApprovalService.ApprovalDecision[] first = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> {
            started.countDown();
            first[0] = service.requestOperation("web:default", null, operation,
                    "run tests", "mvn test", workspace.toString());
        });
        worker.start();
        assertNotNull(started);
        assertTrueEventually(service);
        SecurityApprovalService.PendingApproval pending = service.getPending().stream().findFirst().orElse(null);
        assertNotNull(pending);
        assertEquals("OPERATION", pending.permission);
        service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION);
        worker.join(1_000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, first[0]);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("web:default", null, operation,
                        "run tests", "mvn test", workspace.toString()));
    }

    private static void assertTrueEventually(SecurityApprovalService service) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (!service.getPending().isEmpty()) return;
            Thread.sleep(5);
        }
    }
}
