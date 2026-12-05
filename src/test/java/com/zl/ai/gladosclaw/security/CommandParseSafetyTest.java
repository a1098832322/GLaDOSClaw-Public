package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommandParseSafetyTest {
    private OperationDescriptor operation(String command) {
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of(command)).withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
    }

    @Test void verifiesOnlySupportedShellSyntax() {
        assertTrue(ShellCommandParser.verified("ls | grep foo", false).complete());
        for (String command : List.of("echo $(echo $(echo $(echo $(whoami))))", "echo `whoami`",
                "powershell -EncodedCommand YQ==", "echo 'unfinished", "ls > out", "env FOO=bar ls",
                "echo foo\\;whoami", "FOO=bar ls", "l?", "echo $(whoami)")) {
            assertFalse(ShellCommandParser.verified(command, false).complete(), command);
        }
        for (String command : List.of("echo %PATH%", "echo hello ^& whoami", "echo !PATH!")) {
            assertFalse(ShellCommandParser.verified(command, true).complete(), command);
        }
    }

    @Test void allowlistChecksEveryCommandSegmentAndRejectsAmbiguity() {
        var policy = new ChannelSecurityPolicy();
        policy.setMode(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM);
        policy.setProcessPolicy(ChannelSecurityPolicy.ProcessPolicy.ALLOWLIST);
        policy.setAllowedExecutables(List.of("git status", "grep"));
        assertNull(ChannelPolicyGate.hardGate(operation("git status --short | grep src"), policy));
        assertNotNull(ChannelPolicyGate.hardGate(operation("git status && rm -rf x"), policy));
        assertNotNull(ChannelPolicyGate.hardGate(operation("git status $(whoami)"), policy));
        assertNotNull(ChannelPolicyGate.hardGate(operation("git status && grep 'unfinished"), policy));
        assertNotNull(ChannelPolicyGate.hardGate(operation("git status && env grep src"), policy));
        assertNotNull(ChannelPolicyGate.hardGate(operation("git status | grep $(whoami)"), policy));
    }

    @Test void incompleteCommandsRequireApprovalInEveryModeExceptAutoAndFullAuto() {
        var engine = new ApprovalPolicyEngine(null);
        for (var mode : AgentSecurityConfig.ApprovalMode.values()) {
            var decision = engine.evaluate(operation("echo $(whoami)"), mode,
                    AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE, List.of());
            if (mode == AgentSecurityConfig.ApprovalMode.MANUAL) {
                // MANUAL 保持：解析不完整仍需人工确认。
                assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision(), mode.name());
                assertEquals("COMMAND_PARSE_INCOMPLETE", decision.reasonCode());
            } else {
                // R-A2：AUTO 范围内自治（沙箱兜底），FULL_AUTO 无限制。解析不完整不再拦截。
                assertEquals(ApprovalPolicyEngine.Decision.ALLOW, decision.decision(), mode.name());
            }
        }
    }

    @Test void incompleteCommandInAutoStillAsksWhenSandboxEnforcementIsNone() {
        // R-A3：沙箱 enforcement == NONE（如 Windows 未实现写隔离前）时，AUTO 不得放宽，
        // 解析不完整的命令必须回到 ASK。
        var engine = new ApprovalPolicyEngine(null);
        var op = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("echo $(whoami)")).withinWorkspace(true).sandboxAvailable(false)
                .sandboxEnforcement(ProcessSandboxProvider.Enforcement.NONE)
                .risk(OperationDescriptor.Risk.SAFE).build();
        var decision = engine.evaluate(op, AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, List.of());
        assertEquals(ApprovalPolicyEngine.Decision.ASK, decision.decision());
        assertEquals("COMMAND_PARSE_INCOMPLETE", decision.reasonCode());
    }

    @Test void incompleteCommandsCannotReceiveReadOnlyRangeAuthorization() {
        var op = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("cat $FILE")).cwd(System.getProperty("user.dir"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();
        assertFalse(CommandCapabilityClassifier.isReadOnlyInspection(op));
        assertEquals("", CommandCapabilityClassifier.capabilityScope(op));
        assertFalse(new SecurityApprovalService().isTurnDelegationAllowed(
                new SecurityApprovalService.PendingApproval("test", "OPERATION", "", "cat $FILE", "",
                        null, false, op, null, System.currentTimeMillis())));
    }

    @Test void fullAutoAllowsCommonScriptInvocationsTheParserCannotFullyProve() {
        // 真实世界里 python/node 常带重定向、内联 -c 引号等解析器无法静态证明语义的
        // 写法；FULL_AUTO 下这些不应再弹人工审批卡（回归：曾经仍会弹卡）。
        var engine = new ApprovalPolicyEngine(null);
        for (String command : List.of(
                "python3 script.py > output.log",
                "python -c \"print(1)\"",
                "node app.js --config=./config(1).json")) {
            assertFalse(ShellCommandParser.verified(command, false).complete(), command);
            var decision = engine.evaluate(operation(command), AgentSecurityConfig.ApprovalMode.FULL_AUTO,
                    AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE, List.of());
            assertEquals(ApprovalPolicyEngine.Decision.ALLOW, decision.decision(), command);
        }
    }

    @Test void incompleteCommandInFullAutoIsAllowedWithoutHumanApproval() {
        var config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        var guard = new SecurityGuard(System.getProperty("user.dir"), config);
        var service = new SecurityApprovalService();
        service.setSecurityConfig(config, guard);
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        service.setTimeoutMillis(3000);
        var op = operation("echo $(whoami)");
        var result = service.requestOperation(
                "test", null, op, "test", "echo $(whoami)", System.getProperty("user.dir"));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, result);
        assertTrue(service.getPending().isEmpty());
    }
}
