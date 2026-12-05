package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** 验证团队自动路由（Harness）从元数据还原请求级权威执行上下文，不丢策略（FR-06）。 */
@DisplayName("Harness 团队安全上下文还原")
class HarnessSecurityContextsTest {

    private SecurityApprovalService approvals() {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setSecurityConfig(new AgentSecurityConfig(), null);
        return service;
    }

    @Test
    @DisplayName("从团队元数据还原审批模式、目录范围、发起人与团队归属")
    void buildsTurnContextFromTeamMetadata() {
        HarnessContext context = new HarnessContext("goal");
        context.getMetadata().put("securityApprovalMode", "AUTO");
        context.getMetadata().put("securityFileAccess", "HOST_ACCESSIBLE");
        context.getMetadata().put("actorId", "user:alice");
        context.getMetadata().put("teamId", "team-sec");

        LLMProvider provider = mock(LLMProvider.class);
        AgentExecutionContext ctx = HarnessSecurityContexts.buildFromProvider(
                provider, "fixture", "model", 4, 1024, context, approvals(), "ws");

        assertNotNull(ctx, "应还原出 turn 上下文");
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, ctx.toolInvocationPolicy().approvalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE, ctx.toolInvocationPolicy().fileAccess());
        assertEquals("user:alice", ctx.actorId());
        assertEquals("team-sec", ctx.teamId());
    }

    @Test
    @DisplayName("无安全选择与发起人时返回 null，保持原有无上下文行为")
    void returnsNullWithoutSecurityMetadata() {
        HarnessContext context = new HarnessContext("goal");
        context.getMetadata().put("teamId", "team-sec");

        AgentExecutionContext ctx = HarnessSecurityContexts.buildFromProvider(
                mock(LLMProvider.class), "fixture", "model", 4, 1024, context, approvals(), "ws");
        assertNull(ctx, "无安全选择/发起人时不应构造上下文");
    }

    @Test
    @DisplayName("非法枚举值不抛错，回退环境基线策略")
    void fallsBackOnInvalidEnum() {
        HarnessContext context = new HarnessContext("goal");
        context.getMetadata().put("securityApprovalMode", "BOGUS");
        context.getMetadata().put("actorId", "user:alice");

        AgentExecutionContext ctx = HarnessSecurityContexts.buildFromProvider(
                mock(LLMProvider.class), "fixture", "model", 4, 1024, context, approvals(), "ws");
        assertNotNull(ctx, "非法枚举不应阻断上下文构造");
        assertEquals("user:alice", ctx.actorId());
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, ctx.toolInvocationPolicy().approvalMode(),
                "非法模式应回退环境基线 SMART");
    }
}
