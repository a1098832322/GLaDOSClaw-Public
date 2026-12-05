package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-S05：BOT 请求遇到需要人工确认的动作时，不依赖不可达的桌面弹窗。
 *
 * <p>默认 {@code DENY} 必须立即拒绝、不建卡、不阻塞、返回稳定错误消息；
 * 低风险允许操作照常放行；通道硬闸门先于引擎结论生效。</p>
 */
class BotApprovalFallbackTest {

    @TempDir
    Path workspace;

    private SecurityGuard guard(AgentSecurityConfig.ApprovalMode mode) {
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(mode);
        return new SecurityGuard(workspace.toString(), config);
    }

    private AgentExecutionContext context(ChannelSecurityPolicy channelPolicy) {
        ToolInvocationPolicy policy = new ToolInvocationPolicy(
                Set.of(), Set.of(), true, true, null,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, "v3", channelPolicy);
        return new AgentExecutionContext(Mockito.mock(LLMProvider.class),
                "test-provider", "test-model", 10, 4096, 32768, false, 0.7, 1,
                null, HookDispatcher.noop(), 1L, new CancellationToken(), policy,
                "exec-1", "", "", "qqbot:user-1", "instance:default", "", "qqbot:chat-1");
    }

    private OperationDescriptor writeOutsideWorkspace() {
        return OperationDescriptor.builder("write_file", OperationDescriptor.OperationKind.FILE_WRITE)
                .path(workspace.getParent().resolve("outside.txt").toString())
                .read(true).write(true).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.NORMAL).build();
    }

    private OperationDescriptor readInsideWorkspace() {
        return OperationDescriptor.builder("read_file", OperationDescriptor.OperationKind.FILE_READ)
                .path(workspace.resolve("notes.txt").toString())
                .read(true).withinWorkspace(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
    }

    @Test
    void denyFallbackRefusesImmediatelyWithStableMessageAndNoCard() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        // approvals 为 null：若实现试图建卡或等待，这里会走到"无可用审批通道"分支，
        // 而 DENY 回退必须在更早处直接拒绝。
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), writeOutsideWorkspace(),
                "写工作空间外的文件", "write outside.txt", workspace.toString());

        assertNotNull(error, "需要人工确认的操作在 DENY 回退下必须被拒绝");
        assertTrue(error.contains("当前操作被远程安全策略拒绝"));
        assertTrue(error.contains("需要人工确认"));
        assertTrue(error.contains("环境配置 → 安全配置 → BOT 通道安全"),
                "必须给出可执行的下一步，而不是只抛异常");
        assertFalse(error.contains("全自动"),
                "不得提示用户把全局安全模式改成全自动作为唯一解决办法");
        assertFalse(error.contains("stack"), "不得把内部堆栈透出给用户");
    }

    @Test
    void lowRiskOperationInsideWorkspaceStillPassesWithoutApproval() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), readInsideWorkspace(),
                "读取工作空间内文件", "read notes.txt", workspace.toString());
        assertNull(error, "工作空间内的普通只读操作应自动放行，无需桌面弹窗");
    }

    @Test
    void inheritFallbackKeepsExistingBehaviour() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setApprovalFallback(ChannelSecurityPolicy.ApprovalFallback.INHERIT);
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), writeOutsideWorkspace(),
                "写工作空间外的文件", "write outside.txt", workspace.toString());
        // 继承语义下退回既有"无可用交互审批通道"分支，而不是通道专用拒绝模板
        assertNotNull(error);
        assertFalse(error.contains("当前操作被远程安全策略拒绝"),
                "INHERIT 回退不得套用通道专用拒绝模板");
    }

    @Test
    void noChannelPolicyLeavesGlobalBehaviourUntouched() {
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "web:session", context(null), writeOutsideWorkspace(),
                "写工作空间外的文件", "write outside.txt", workspace.toString());
        assertNotNull(error);
        assertTrue(error.contains("操作需要用户审批"), "无通道策略时必须保持原有文案与语义");
    }

    @Test
    void processAllowlistGateDeniesBeforeAnyApproval() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setProcessPolicy(ChannelSecurityPolicy.ProcessPolicy.ALLOWLIST);
        policy.setAllowedExecutables(List.of("mvn"));

        OperationDescriptor blocked = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).argv(List.of("curl http://evil.example.com"))
                .cwd(workspace.toString()).withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), blocked,
                "执行命令", "curl http://evil.example.com", workspace.toString());
        assertNotNull(error);
        assertTrue(error.contains("白名单"), "不在白名单内的命令必须在开卡前被拒绝");

        OperationDescriptor allowed = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).argv(List.of("mvn test"))
                .cwd(workspace.toString()).withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        assertNull(OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                        "qqbot:chat-1", context(policy), allowed,
                        "执行测试", "mvn test", workspace.toString()),
                "白名单内的低风险命令应自动放行");
    }

    @Test
    void processDenyPolicyBlocksEvenLowRiskCommands() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setProcessPolicy(ChannelSecurityPolicy.ProcessPolicy.DENY);
        OperationDescriptor command = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).argv(List.of("ls"))
                .cwd(workspace.toString()).withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), command, "列目录", "ls", workspace.toString());
        assertNotNull(error);
        assertTrue(error.contains("禁止进程执行"));
    }

    @Test
    void networkDenyPolicyBlocksRequests() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setNetworkPolicy(ChannelSecurityPolicy.NetworkPolicy.DENY);
        OperationDescriptor fetch = OperationDescriptor.builder("web_fetch",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .networkTargets(List.of("https://example.com")).read(true)
                .withinWorkspace(true).risk(OperationDescriptor.Risk.SAFE).build();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), fetch, "抓取网页", "web_fetch", workspace.toString());
        assertNotNull(error);
        assertTrue(error.contains("禁止外部网络访问"));
    }

    @Test
    void sensitivePathIsNeverAutoAllowedEvenWhenScopeLooksPermissive() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        OperationDescriptor credentialRead = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path(workspace.resolve(".ssh/id_rsa").toString())
                .read(true).withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.AUTO), null,
                "qqbot:chat-1", context(policy), credentialRead,
                "读取私钥", "read id_rsa", workspace.toString());
        assertNotNull(error, "敏感目录必须由人工确认，DENY 回退下转为拒绝");
    }

    @Test
    void hardDenyOutranksEveryChannelSetting() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        OperationDescriptor integrityFailure = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).argv(List.of("rm -rf /"))
                .withinWorkspace(false).hardDeny(true).build();
        String error = OperationApproval.check(guard(AgentSecurityConfig.ApprovalMode.FULL_AUTO), null,
                "qqbot:chat-1", context(policy), integrityFailure,
                "删除", "rm -rf /", workspace.toString());
        assertNotNull(error, "完整性失败必须硬拒绝，通道策略与模式都不能放行");
        assertTrue(error.contains("完整性") || error.contains("拒绝"),
                "拒绝原因必须可读，实际为：" + error);
    }

    @Test
    void gateOutcomeCodesAreDistinguishable() {
        // §9.2 要求审计能区分全局允许、BOT 自动允许、无 UI 拒绝、硬闸门与远程审批
        Set<String> expected = Set.of("GLOBAL_ALLOW", "AUTO_ALLOW", "DENY_NO_UI",
                "CHANNEL_GATE_DENY", "HARD_DENY", "ASK_REMOTE", "INHERIT");
        Set<String> actual = java.util.Arrays.stream(ChannelPolicyGate.Outcome.values())
                .map(Enum::name).collect(java.util.stream.Collectors.toSet());
        assertEquals(expected, actual);
    }
}
