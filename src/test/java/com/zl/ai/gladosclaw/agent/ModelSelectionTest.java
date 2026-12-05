package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本轮对话模型覆盖的解析与绑定契约。
 *
 * <p>覆盖重点是"只改本轮模型、不写回配置"和"换模型必须重算思考协议/档位"，
 * 不涉及真实网络调用。</p>
 */
class ModelSelectionTest {

    private final ObjectMapper mapper = new ObjectMapper();

    // ---------- 请求解析 ----------

    @Test
    void missingSelectionPreservesEnvironmentDefault() throws Exception {
        assertNull(ModelSelection.fromJson(mapper.readTree("{}")));
        assertNull(ModelSelection.fromJson(mapper.readTree("{\"modelSelection\":null}")));
        assertNull(ModelSelection.fromJson(mapper.readTree("{\"modelSelection\":{}}")));
        assertNull(ModelSelection.fromJson(mapper.readTree("{\"modelSelection\":{\"model\":\"\"}}")));
        assertNull(ModelSelection.fromJson(null));
    }

    @Test
    void validSelectionIsParsedAndTrimmed() throws Exception {
        ModelSelection selection = ModelSelection.fromJson(
                mapper.readTree("{\"modelSelection\":{\"model\":\"  gpt-4o  \"}}"));
        assertNotNull(selection);
        assertEquals("gpt-4o", selection.model());
    }

    @Test
    void nonStringModelIsRejectedInsteadOfSilentlyIgnored() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> ModelSelection.fromJson(mapper.readTree("{\"modelSelection\":{\"model\":123}}")));
    }

    /** 顶层 model 属于聊天请求的其他用途，不能被当作模型选择回退解析。 */
    @Test
    void topLevelModelFieldIsNotTreatedAsSelection() throws Exception {
        assertNull(ModelSelection.fromJson(mapper.readTree("{\"model\":\"gpt-4o\"}")));
    }

    @Test
    void desktopRoutingKeepsAutomaticSelectionAndIsIndependentFromWebSelection() throws Exception {
        // 旧客户端仍会带 maxAttempts：必须被忽略而不是让整个请求解析失败
        // （3.0.x 移除了"单轮最多尝试 N 次"，候选数只由备选列表决定）。
        ModelSelection selection = ModelSelection.fromJson(mapper.readTree("""
                {"desktopRouting":{"enabled":true,"primaryModel":"gpt-4o",
                "fallbackModels":["deepseek-chat","__AUTO__"],"maxAttempts":3}}
                """));
        assertNotNull(selection);
        assertNull(selection.model());
        assertTrue(selection.desktopRouting().isEnabled());
        assertEquals(List.of("gpt-4o", "deepseek-chat", DesktopModelRoutingConfig.AUTO),
                selection.desktopRouting().getFallbackModels());
    }

    @Test
    void legacyPreferredModelMigrationPreservesExistingOrderAndCanBeRemoved() throws Exception {
        DesktopModelRoutingConfig existing = mapper.readValue("""
                {"primaryModel":"b","fallbackModels":["a","b","c"]}
                """, DesktopModelRoutingConfig.class);
        assertEquals(List.of("a", "b", "c"), existing.getFallbackModels());
        DesktopModelRoutingConfig separate = mapper.readValue("""
                {"primaryModel":"b","fallbackModels":["a","c"]}
                """, DesktopModelRoutingConfig.class);
        assertEquals(List.of("b", "a", "c"), separate.getFallbackModels());
        DesktopModelRoutingConfig saved = mapper.readValue("""
                {"fallbackModels":["a","c"]}
                """, DesktopModelRoutingConfig.class);
        assertEquals(List.of("a", "c"), saved.getFallbackModels());
    }

    @Test
    void desktopRoutingDefaultsToEnabledAutomaticFallback() {
        DesktopModelRoutingConfig routing = new DesktopModelRoutingConfig();
        assertTrue(routing.isEnabled());
        assertEquals(List.of(DesktopModelRoutingConfig.AUTO), routing.getFallbackModels());
    }

    @Test
    void desktopRoutingRejectsMoreThanTwentyFallbackModels() throws Exception {
        String models = java.util.stream.IntStream.range(0, DesktopModelRoutingConfig.MAX_FALLBACK_MODELS + 1)
                .mapToObj(i -> "\"model-" + i + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ModelSelection.fromJson(mapper.readTree(
                        "{\"desktopRouting\":{\"fallbackModels\":[" + models + "]}}")));
        assertTrue(error.getMessage().contains("最多支持 20 个模型"));
    }

    @Test
    void desktopRouteRetryAcceptsUpstreamPayloadAndRejectsPermanentFailures() {
        assertTrue(AgentRuntime.isDesktopRouteRetryableFailure(
                new com.zl.ai.gladosclaw.providers.LLMException("overloaded", "LLM_UPSTREAM_ERROR")));
        assertTrue(AgentRuntime.isDesktopRouteRetryableFailure(
                new com.zl.ai.gladosclaw.providers.LLMException("parse", "LLM_RESPONSE_PARSE")));
        assertFalse(AgentRuntime.isDesktopRouteRetryableFailure(
                new com.zl.ai.gladosclaw.providers.LLMException("cancelled", "LLM_CANCELLED")));
        assertFalse(AgentRuntime.isDesktopRouteRetryableFailure(
                new com.zl.ai.gladosclaw.providers.LLMException("unauthorized", "LLM_HTTP_401")));
    }

    // ---------- 模型解析 ----------

    private ProviderManager newManager(Config config) {
        return newManager(config, "default-model");
    }

    private ProviderManager newManager(Config config, String defaultModel) {
        AgentConfig agent = config.getAgent();
        String tmp = System.getProperty("java.io.tmpdir");
        agent.setWorkspace(tmp);
        agent.setModel(defaultModel);
        ProviderManager manager = new ProviderManager(config, new ContextBuilder(tmp),
                new com.zl.ai.gladosclaw.tools.ToolRegistry(),
                new com.zl.ai.gladosclaw.session.SessionManager(tmp), tmp);
        // 先建立一代 provider，执行上下文才会就绪（真实运行由 AgentRuntime 完成）。
        manager.setProvider(new com.zl.ai.gladosclaw.providers.HTTPProvider(
                "sk-test", "https://api.openai.com/v1", "openai", 60));
        return manager;
    }

    private Config baseConfig() {
        Config config = new Config();
        ProvidersConfig providers = new ProvidersConfig();
        ProvidersConfig.ProviderConfig openai = new ProvidersConfig.ProviderConfig();
        openai.setApiKey("sk-test");
        openai.setApiBase("https://api.openai.com/v1");
        providers.addProvider("openai", openai);
        config.setProviders(providers);

        ModelsConfig models = new ModelsConfig();
        ModelsConfig.ModelDefinition def = new ModelsConfig.ModelDefinition("openai", "gpt-4o", 128000);
        def.setSupportsThinking(true);
        def.setThinkingProtocol(ReasoningProtocol.REASONING_EFFORT);
        def.setThinkingLevels(List.of("low", "medium", "high"));
        def.setThinkingDefaultLevel("medium");
        models.getDefinitions().put("gpt-4o", def);
        config.setModels(models);
        return config;
    }

    @Test
    void unknownModelIsRejected() {
        ProviderManager manager = newManager(baseConfig());
        AgentExecutionContext base = manager.captureExecutionContext();
        assertThrows(IllegalArgumentException.class,
                () -> manager.applyModelSelection(base, new ModelSelection("not-registered")));
    }

    @Test
    void unauthorizedProviderIsRejected() {
        Config config = baseConfig();
        config.getProviders().updateProvider("openai", (pc) -> pc.setApiKey(""));
        ProviderManager manager = newManager(config);
        AgentExecutionContext base = manager.captureExecutionContext();
        assertThrows(IllegalStateException.class,
                () -> manager.applyModelSelection(base, new ModelSelection("gpt-4o")));
    }

    /** 空选择必须原样返回，绝不能改动任何字段。 */
    @Test
    void emptySelectionReturnsBaseUnchanged() {
        ProviderManager manager = newManager(baseConfig());
        AgentExecutionContext base = manager.captureExecutionContext();
        assertSame(base, manager.applyModelSelection(base, null));
        assertSame(base, manager.applyModelSelection(base, new ModelSelection("")));
    }

    /** 切换模型必须按新模型重算思考协议与档位，不能沿用旧模型的。 */
    @Test
    void switchingModelRecomputesThinkingProtocolAndLevel() {
        Config config = baseConfig();
        config.getAgent().setThinkingEnabled(true);
        ModelsConfig.ModelDefinition second = new ModelsConfig.ModelDefinition("openai", "o1-preview", 200000);
        second.setSupportsThinking(true);
        second.setThinkingProtocol(ReasoningProtocol.THINKING_OBJECT);
        second.setThinkingLevels(List.of("default"));
        config.getModels().getDefinitions().put("o1-preview", second);

        // 基线使用已登记的 gpt-4o，才能对比"换模型后协议确实变了"。
        ProviderManager manager = newManager(config, "gpt-4o");
        AgentExecutionContext base = manager.captureExecutionContext();
        assertEquals(ReasoningProtocol.REASONING_EFFORT, base.reasoningProtocol());

        AgentExecutionContext switched = manager.applyModelSelection(base, new ModelSelection("o1-preview"));
        assertEquals("o1-preview", switched.actualModel());
        assertEquals(200000, switched.modelContextWindow());
        assertEquals(ReasoningProtocol.THINKING_OBJECT, switched.reasoningProtocol());
        assertEquals(List.of("default"), switched.reasoningLevels());
        // 原上下文不被修改，证明是"本轮覆盖"而非全局改写。
        assertEquals("gpt-4o", base.actualModel());
        assertEquals(ReasoningProtocol.REASONING_EFFORT, base.reasoningProtocol());
    }

    @Test
    void modelDefinitionOverridesAgentMaxTokensAndClearingFallsBackToLegacyDefault() {
        Config config = baseConfig();
        config.getAgent().setMaxTokens(16384);
        ModelsConfig.ModelDefinition primary = config.getModels().getDefinitions().get("gpt-4o");
        primary.setMaxOutputTokens(4096);

        ProviderManager manager = newManager(config, "gpt-4o");
        assertEquals(4096, manager.captureExecutionContext().maxTokens());

        primary.setMaxOutputTokens(null);
        manager.setProvider(new com.zl.ai.gladosclaw.providers.HTTPProvider(
                "sk-test", "https://api.openai.com/v1", "openai", 60));
        assertEquals(16384, manager.captureExecutionContext().maxTokens());
    }

    /** 选回当前模型时应复用原上下文，避免每次发送都重建执行上下文。 */
    @Test
    void selectingSameModelReusesBaseContext() {
        Config config = baseConfig();
        ProviderManager manager = newManager(config, "gpt-4o");
        AgentExecutionContext base = manager.captureExecutionContext();
        assertSame(base, manager.applyModelSelection(base, new ModelSelection("gpt-4o")));
    }

    @Test
    void selectingDifferentAliasRetainsItsIdentityForSameUpstreamModel() {
        Config config = baseConfig();
        config.getModels().getDefinitions().put("alias", config.getModels().getDefinitions().get("gpt-4o"));
        ProviderManager manager = newManager(config, "gpt-4o");
        AgentExecutionContext selected = manager.applyModelSelection(manager.captureExecutionContext(), new ModelSelection("alias"));
        assertEquals("alias", selected.definitionName());
        assertEquals("gpt-4o", selected.actualModel());
    }
}
