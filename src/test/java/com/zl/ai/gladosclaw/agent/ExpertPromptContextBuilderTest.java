package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope;
import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 专家身份 Prompt 注入与工具交集测试
 * （需求 §17.1 ExpertPromptContextBuilderTest / ExpertToolPolicyIntersectionTest）。
 */
@DisplayName("专家 Prompt 注入与工具交集测试")
class ExpertPromptContextBuilderTest {

    @AfterEach
    void clearScope() {
        ExpertIdentityScope.clear();
    }

    private static ExpertIdentityService.ExpertView view(String prompt) {
        return new ExpertIdentityService.ExpertView("sec", "安全专家", "权限、沙箱、风险审查",
                prompt, "1727251200000", "test-provider", "test-model", List.of("read_file"));
    }

    @Test
    @DisplayName("安装专家快照后 ContextBuilder 系统提示词包含专家身份区段")
    void injectsExpertSection() {
        ContextBuilder builder = new ContextBuilder("/tmp/glados-test-workspace");
        ExpertIdentityScope.install(view("你是安全专家，专注威胁模型。"));

        String systemPrompt = builder.buildSystemPrompt();
        assertTrue(systemPrompt.contains("## 当前专家身份"), "应包含专家身份区段标题");
        assertTrue(systemPrompt.contains("名称：安全专家"));
        assertTrue(systemPrompt.contains("你是安全专家，专注威胁模型。"), "应包含专家预置 Prompt");
        assertTrue(systemPrompt.contains("不能覆盖系统安全规则"), "应附带不可覆盖声明");
        // 注入顺序：专家身份区段在基础身份（系统级规则）之后（§4.3）
        int expertIdx = systemPrompt.indexOf("## 当前专家身份");
        assertTrue(expertIdx > systemPrompt.indexOf("## 重要规则"), "专家身份在系统级身份区段之后");
        assertTrue(expertIdx < systemPrompt.indexOf("## 已安装技能"), "专家身份在技能区段之前");
    }

    @Test
    @DisplayName("普通助手（无快照）不注入专家身份区段")
    void normalAssistantHasNoSection() {
        ContextBuilder builder = new ContextBuilder("/tmp/glados-test-workspace");
        String systemPrompt = builder.buildSystemPrompt();
        assertFalse(systemPrompt.contains("## 当前专家身份"));
    }

    @Test
    @DisplayName("专家快照仅在安装作用域内生效，close 后恢复")
    void scopeIsRequestLocal() {
        ContextBuilder builder = new ContextBuilder("/tmp/glados-test-workspace");
        try (ExpertIdentityScope.Reclaim ignored = ExpertIdentityScope.install(view("临时身份"))) {
            assertTrue(builder.buildSystemPrompt().contains("临时身份"));
        }
        assertFalse(builder.buildSystemPrompt().contains("临时身份"), "作用域结束不得残留专家身份");
    }

    /** 最小 LLMProvider 桩：AgentExecutionContext 构造要求 provider 非空。 */
    private static final class StubProvider implements com.zl.ai.gladosclaw.providers.LLMProvider {
        @Override
        public com.zl.ai.gladosclaw.providers.LLMResponse chat(List<com.zl.ai.gladosclaw.providers.Message> messages,
                List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools, String model,
                java.util.Map<String, Object> options) {
            return null;
        }
        @Override
        public com.zl.ai.gladosclaw.providers.LLMResponse chatStream(List<com.zl.ai.gladosclaw.providers.Message> messages,
                List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools, String model,
                java.util.Map<String, Object> options, com.zl.ai.gladosclaw.providers.LLMProvider.StreamCallback callback) {
            return null;
        }
        @Override public String getDefaultModel() { return "stub-model"; }
        @Override public String getName() { return "stub"; }
    }

    @Test
    @DisplayName("专家 allowedTools 与现有白名单求交，只收紧不扩大")
    void toolIntersectionNarrowsOnly() {
        var permissive = com.zl.ai.gladosclaw.tools.ToolInvocationPolicy.permissive();
        AgentExecutionContext base = new AgentExecutionContext(new StubProvider(), "test", "model", 1, 128, 7);

        // 现有策略不受限（空 allowedTools）→ 结果 = 专家白名单
        var restricted = MessageRouter.expertToolPolicy(base, List.of("read_file", "search_code"));
        assertTrue(restricted.allowedTools().contains("read_file"));
        assertEquals(2, restricted.allowedTools().size());
        // denied/network/process 等其余字段保持不变
        assertEquals(permissive.networkAllowed(), restricted.networkAllowed());
        assertEquals(permissive.processAllowed(), restricted.processAllowed());

        // 现有策略已受限 → 双重白名单求交
        AgentExecutionContext scoped = MessageRouter.withPolicy(base,
                new com.zl.ai.gladosclaw.tools.ToolInvocationPolicy(
                        java.util.Set.of("read_file", "exec"), java.util.Set.of("cron"),
                        true, true));
        var intersected = MessageRouter.expertToolPolicy(scoped, List.of("read_file", "search_code"));
        assertEquals(java.util.Set.of("read_file"), intersected.allowedTools(), "交集只保留两者共有工具");
        assertTrue(intersected.deniedTools().contains("cron"), "既有拒绝列表继续生效");
    }

    @Test
    @DisplayName("专家 allowedTools 为空表示不额外收紧")
    void emptyExpertToolsKeepsPolicy() {
        AgentExecutionContext base = new AgentExecutionContext(new StubProvider(), "test", "model", 1, 128, 7);
        var policy = MessageRouter.expertToolPolicy(base, List.of());
        assertTrue(policy.allowedTools().isEmpty(), "空白名单 = 不额外收紧，不表示无工具");
    }
}
