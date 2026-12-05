package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-CH-R05：非 owner 外部渠道发送者的控制面硬限制专项测试。
 * 验证限制策略在执行上下文快照（普通/流式共用）、子代理派生（child 继承）、
 * Provider 切换与并发请求（不可变 record 快照）下均不丢失。
 */
class MessageRouterExternalSenderPolicyTest {

    private static final Set<String> CONTROL_PLANE_TOOLS =
            Set.of("cron", "gateway", "sessions_spawn", "sessions_send");

    @Test
    void nonOwnerContextDeniesAllControlPlaneTools() {
        AgentExecutionContext restricted =
                MessageRouter.restrictedForExternalSender(baseContext(ToolInvocationPolicy.permissive()));
        for (String tool : CONTROL_PLANE_TOOLS) {
            assertTrue(restricted.toolInvocationPolicy().deniedTools().contains(tool),
                    "控制面工具必须被拒绝: " + tool);
        }
    }

    @Test
    void preExistingDeniesArePreservedAndOtherPolicyFieldsUnchanged() {
        ToolInvocationPolicy custom = new ToolInvocationPolicy(
                Set.of("fs", "web"), Set.of("dangerous_tool"), false, false,
                new SandboxInvocationPolicy(SandboxMode.READ_ONLY, java.nio.file.Path.of("."), false, "session-1", false));
        AgentExecutionContext restricted = MessageRouter.restrictedForExternalSender(baseContext(custom));

        ToolInvocationPolicy policy = restricted.toolInvocationPolicy();
        // 原有 deny 先于沙箱判断，且不被限制覆盖
        assertTrue(policy.deniedTools().contains("dangerous_tool"));
        assertEquals(Set.of("fs", "web"), policy.allowedTools());
        assertFalse(policy.networkAllowed());
        assertFalse(policy.processAllowed());
        // 沙箱策略保持不变（不得因限制升级或降级）
        assertEquals(SandboxMode.READ_ONLY, policy.sandboxPolicy().mode());
        // 执行身份信息保持
        assertEquals(baseContext(custom).actualModel(), restricted.actualModel());
        assertNotSame(custom, policy);
    }

    @Test
    void restrictedPolicyIsInheritedByDerivedSubagentContext() {
        AgentExecutionContext restricted =
                MessageRouter.restrictedForExternalSender(baseContext(ToolInvocationPolicy.permissive()));
        // 子代理派生不得放宽策略（child 不 widen）
        AgentExecutionContext child = restricted.child("child-exec-1");
        for (String tool : CONTROL_PLANE_TOOLS) {
            assertTrue(child.toolInvocationPolicy().deniedTools().contains(tool),
                    "子代理必须继承控制面限制: " + tool);
        }
    }

    @Test
    void restrictionIsIdempotentUnderRepeatedApplication() {
        AgentExecutionContext once =
                MessageRouter.restrictedForExternalSender(baseContext(ToolInvocationPolicy.permissive()));
        AgentExecutionContext twice = MessageRouter.restrictedForExternalSender(once);
        assertEquals(once.toolInvocationPolicy().deniedTools(), twice.toolInvocationPolicy().deniedTools());
    }

    @Test
    void ownerDetectionCoversOwnerIdsAndOwnerId() {
        assertTrue(MessageRouter.isChannelOwner(
                Map.of("ownerIds", java.util.List.of("alice", "bob")), "bob"));
        assertTrue(MessageRouter.isChannelOwner(Map.of("ownerId", "carol"), "carol"));
        assertFalse(MessageRouter.isChannelOwner(Map.of("ownerIds", java.util.List.of("alice")), "eve"));
        assertFalse(MessageRouter.isChannelOwner(Map.of(), "eve"));
    }

    private AgentExecutionContext baseContext(ToolInvocationPolicy policy) {
        return new AgentExecutionContext(
                org.mockito.Mockito.mock(com.zl.ai.gladosclaw.providers.LLMProvider.class),
                "test-provider", "test-model",
                10, 4096, 32768, false, 0.7, 1,
                null, com.zl.ai.gladosclaw.hooks.HookDispatcher.noop(), 1L,
                new com.zl.ai.gladosclaw.runtime.CancellationToken(), policy,
                "exec-1", "", "");
    }
}
