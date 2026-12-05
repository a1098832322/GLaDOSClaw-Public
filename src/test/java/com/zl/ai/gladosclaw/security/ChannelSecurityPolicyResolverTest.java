package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-S03：通道专用策略解析优先级与作用域隔离。
 *
 * <p>策略绑定到具体通道实例而不是平台名称；同一平台的两个账号、私聊与群聊
 * 必须能分别控制。</p>
 */
class ChannelSecurityPolicyResolverTest {

    private static ChannelSecurityPolicyResolver.Source source(String channelId, String channelType,
                                                              String accountId, boolean owner) {
        return new ChannelSecurityPolicyResolver.Source(channelId, channelType, accountId, "user-1", owner, false);
    }

    private static Config configWith(Map<String, Map<String, Object>> channelSettings) {
        Config config = new Config();
        channelSettings.forEach((channelId, settings) ->
                config.getChannels().updateSettings(channelId, settings));
        return config;
    }

    private static Map<String, Object> remoteSafeSettings() {
        return Map.of("security", ChannelSecurityPolicy.remoteSafeDefault().toMap());
    }

    @Test
    void legacyConfigWithoutSecurityFieldInheritsGlobalBehaviour() {
        Config config = configWith(Map.of());
        config.getAgent().getSecurity().setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);

        ChannelSecurityPolicyResolver.Resolution resolution =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "default", true));

        assertFalse(resolution.overridden());
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL, resolution.approvalMode(),
                "无 security 字段时必须沿用全局审批模式");
        assertEquals("global", resolution.sourceLevel());
        assertTrue(resolution.deniedTools().isEmpty());
    }

    @Test
    void channelScopedPolicyOverridesGlobalModeWithoutTouchingIt() {
        Config config = configWith(Map.of("qqbot", remoteSafeSettings()));
        config.getAgent().getSecurity().setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);

        ChannelSecurityPolicyResolver.Resolution resolution =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "default", true));

        assertTrue(resolution.overridden());
        assertEquals("channel", resolution.sourceLevel());
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, resolution.approvalMode());
        assertEquals(ChannelSecurityPolicy.ApprovalFallback.DENY,
                resolution.policy().getApprovalFallback());
        // 全局配置本身不被修改
        assertEquals(AgentSecurityConfig.ApprovalMode.MANUAL,
                config.getAgent().getSecurity().getApprovalMode());
    }

    @Test
    void accountScopedPolicyWinsOverChannelScoped() {
        ChannelSecurityPolicy accountPolicy = new ChannelSecurityPolicy();
        accountPolicy.setMode(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM);
        accountPolicy.setApprovalFallback(ChannelSecurityPolicy.ApprovalFallback.INHERIT);
        Map<String, Object> channelSecurity = new java.util.LinkedHashMap<>(
                ChannelSecurityPolicy.remoteSafeDefault().toMap());
        channelSecurity.put("accounts", Map.of("bot-2", accountPolicy.toMap()));

        Config config = configWith(Map.of("qqbot", Map.of("security", channelSecurity)));

        ChannelSecurityPolicyResolver.Resolution bot1 =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "bot-1", true));
        ChannelSecurityPolicyResolver.Resolution bot2 =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "bot-2", true));

        assertEquals("channel", bot1.sourceLevel());
        assertEquals(ChannelSecurityPolicy.Mode.REMOTE_SAFE, bot1.policy().getMode());
        assertEquals("account", bot2.sourceLevel());
        assertEquals(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM, bot2.policy().getMode());
        assertNotSame(bot1.policy().getMode(), bot2.policy().getMode(),
                "两个机器人账号不得共享同一份策略");
    }

    @Test
    void channelTypeDefaultAppliesWhenChannelInstanceHasNoPolicy() {
        Config config = configWith(Map.of("qqbot", remoteSafeSettings()));

        ChannelSecurityPolicyResolver.Resolution resolution =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot-work", "qqbot", "default", true));

        assertTrue(resolution.overridden());
        assertEquals("channelType", resolution.sourceLevel());
    }

    @Test
    void untrustedRemoteSenderNeverGainsRemoteCapabilities() {
        Config config = configWith(Map.of("qqbot", remoteSafeSettings()));

        ChannelSecurityPolicyResolver.Resolution untrusted =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "default", false));

        assertFalse(untrusted.overridden(),
                "未配对且非 owner 的用户不得借用通道策略获得额外能力");
        assertEquals("untrusted-fallback", untrusted.sourceLevel());
        assertFalse(untrusted.remoteTrusted());
    }

    @Test
    void remoteModesAlwaysDenyControlPlaneToolsEvenIfListedAsAllowed() {
        ChannelSecurityPolicy permissive = new ChannelSecurityPolicy();
        permissive.setMode(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM);
        permissive.setDeniedTools(Set.of());          // 用户试图清空拒绝列表
        permissive.setAllowedTools(Set.of("gateway")); // 并显式允许控制面工具
        Config config = configWith(Map.of("qqbot", Map.of("security", permissive.toMap())));

        ChannelSecurityPolicyResolver.Resolution resolution =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "default", true));

        for (String tool : ChannelSecurityPolicy.DEFAULT_DENIED_TOOLS) {
            assertTrue(resolution.deniedTools().contains(tool),
                    "远程模式下控制面工具必须始终拒绝: " + tool);
        }
    }

    @Test
    void channelPolicyCannotWidenFileScopeBeyondGlobalCeiling() {
        ChannelSecurityPolicy hostAccess = new ChannelSecurityPolicy();
        hostAccess.setMode(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM);
        hostAccess.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        Config config = configWith(Map.of("qqbot", Map.of("security", hostAccess.toMap())));
        config.getAgent().getSecurity().setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);

        ChannelSecurityPolicyResolver.Resolution resolution =
                ChannelSecurityPolicyResolver.resolve(config, source("qqbot", "qqbot", "default", true));

        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, resolution.fileAccess(),
                "通道策略只允许收紧文件范围，绝不放大系统硬限制");
    }

    @Test
    void policySnapshotTravelsWithExecutionContextToChildren() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        ToolInvocationPolicy invocation = new ToolInvocationPolicy(
                Set.of(), Set.of(), true, true, null,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, "v3", policy);
        com.zl.ai.gladosclaw.agent.AgentExecutionContext context =
                new com.zl.ai.gladosclaw.agent.AgentExecutionContext(
                        org.mockito.Mockito.mock(com.zl.ai.gladosclaw.providers.LLMProvider.class),
                        "test-provider", "test-model", 10, 4096, 32768, false, 0.7, 1,
                        null, com.zl.ai.gladosclaw.hooks.HookDispatcher.noop(), 1L,
                        new com.zl.ai.gladosclaw.runtime.CancellationToken(), invocation,
                        "exec-1", "", "");

        // 子代理、重试与并发都通过 child()/withAuthority() 派生，策略必须原样继承
        assertEquals(policy, context.child("child-1").toolInvocationPolicy().channelSecurity());
        assertEquals(policy, context.withAuthority("qqbot:user-1", "t", "p", "s")
                .toolInvocationPolicy().channelSecurity());
        assertTrue(context.toolInvocationPolicy().hasChannelSecurity());
    }

    @Test
    void policyValidationRejectsUnsafeCombinations() {
        ChannelSecurityPolicy allOpen = ChannelSecurityPolicy.remoteSafeDefault();
        allOpen.setDeniedTools(Set.of());
        assertThrowsIllegalArgument(allOpen, "远程安全模式必须拒绝控制面工具");

        ChannelSecurityPolicy pendingWhileDeny = ChannelSecurityPolicy.remoteSafeDefault();
        pendingWhileDeny.setMaxPendingApprovals(5);
        assertThrowsIllegalArgument(pendingWhileDeny, "待审批上限必须为 0");

        ChannelSecurityPolicy shellInjection = ChannelSecurityPolicy.remoteSafeDefault();
        shellInjection.setAllowedExecutables(List.of("mvn test; rm -rf /"));
        assertThrowsIllegalArgument(shellInjection, "不允许 shell 元字符");

        ChannelSecurityPolicy hostRemoteSafe = ChannelSecurityPolicy.remoteSafeDefault();
        hostRemoteSafe.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        assertThrowsIllegalArgument(hostRemoteSafe, "文件范围必须为仅工作空间");

        ChannelSecurityPolicy conflicting = ChannelSecurityPolicy.remoteSafeDefault();
        conflicting.setAllowedTools(Set.of("read_file"));
        conflicting.setDeniedTools(Set.of("read_file", "gateway", "cron", "sessions_spawn", "sessions_send"));
        assertThrowsIllegalArgument(conflicting, "同时出现在允许与拒绝列表");
    }

    @Test
    void unknownEnumValuesFallBackToSafeDefaults() {
        Map<String, Object> raw = new java.util.LinkedHashMap<>();
        raw.put("mode", "TOTALLY_UNKNOWN");
        raw.put("approvalFallback", "");
        raw.put("processPolicy", "nonsense");
        raw.put("maxExecutionSeconds", "not-a-number");

        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromMap(raw);
        assertEquals(ChannelSecurityPolicy.Mode.INHERIT, policy.getMode());
        assertEquals(ChannelSecurityPolicy.ApprovalFallback.DENY, policy.getApprovalFallback());
        assertEquals(ChannelSecurityPolicy.ProcessPolicy.ALLOWLIST, policy.getProcessPolicy());
        assertEquals(ChannelSecurityPolicy.DEFAULT_EXECUTION_SECONDS, policy.getMaxExecutionSeconds());
    }

    @Test
    void executableAndNetworkAllowlistsMatchByStructureNotSubstring() {
        ChannelSecurityPolicy policy = new ChannelSecurityPolicy();
        policy.setAllowedExecutables(List.of("mvn", "git status"));
        policy.setNetworkAllowlist(List.of("api.example.com", "10.0.0.5"));

        // 程序名条目：按首个 token 精确匹配完整命令行
        assertTrue(policy.allowsExecutable("mvn"));
        assertTrue(policy.allowsExecutable("mvn -q test"));
        assertFalse(policy.allowsExecutable("mvnx"), "不得做子串匹配");
        assertFalse(policy.allowsExecutable(""));
        // 带参数条目：按 token 前缀匹配，不得放宽到同程序的其他子命令
        assertTrue(policy.allowsExecutable("git status"));
        assertTrue(policy.allowsExecutable("git status --short"));
        assertFalse(policy.allowsExecutable("git push"), "参数结构不匹配时不得放行");

        assertTrue(policy.allowsNetworkTarget("api.example.com/v1"));
        assertFalse(policy.allowsNetworkTarget("evil-api.example.com.attacker.net"));
    }

    private static void assertThrowsIllegalArgument(ChannelSecurityPolicy policy, String messageFragment) {
        IllegalArgumentException error = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, policy::validate);
        assertTrue(error.getMessage().contains(messageFragment),
                "错误信息应说明原因，实际为：" + error.getMessage());
    }
}
