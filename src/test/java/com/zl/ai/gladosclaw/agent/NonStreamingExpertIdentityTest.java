package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 非流式与流式 Web 入口的专家身份一致性（验收 §3 P1 / 关闭门禁 2）。
 *
 * <p>非流式 {@code /api/chat} 原先只做失效预检，随后按普通助手执行——绑定了专家的
 * 会话拿不到专家 Prompt/模型/工具约束。现在两条 Web 入口共用同一套解析；
 * BOT/cron 会话不绑定专家，也不得因为共用入站实现而意外获得专家身份。</p>
 */
@DisplayName("非流式专家身份一致性测试")
class NonStreamingExpertIdentityTest {

    @TempDir
    Path workspace;

    /** 记录收到的系统提示词与模型名，不发起真实请求。 */
    private static final class CapturingProvider implements LLMProvider {
        final List<String> systemPrompts = new ArrayList<>();
        final List<String> models = new ArrayList<>();

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            models.add(model);
            messages.stream().filter(m -> "system".equals(m.getRole()))
                    .findFirst().ifPresent(m -> systemPrompts.add(String.valueOf(m.getContent())));
            return new LLMResponse("好的");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "default-model";
        }

        @Override
        public String getName() {
            return "test-provider";
        }
    }

    private AgentRuntime runtime;
    private AgentRegistry registry;

    @AfterEach
    void tearDown() {
        com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.clear();
    }

    /**
     * 构建一个可执行的运行时：默认模型与专家模型登记在同一个 provider 下，
     * 这样模型切换会复用注入的 stub provider，不会真的发起 HTTP 请求。
     */
    private AgentRuntime runtimeWithExpert(String expertId, String expertPrompt, String expertModel) throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("default-model");
        registerModel(config, "default-model");
        registerModel(config, expertModel);

        AgentRuntime runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(new CapturingProvider());

        registry = new AgentRegistry(workspace.resolve("agents-" + System.nanoTime()).toString());
        registry.create(AgentDefinition.builder(expertId, "安全专家", expertPrompt)
                .description("测试专家").model(expertModel).provider("test-provider")
                .status("idle").allowedTools(List.of("read_file")).build());
        ExpertIdentityService identity = new ExpertIdentityService(runtime.getSessionManager(), config);
        identity.setAgentRegistry(registry);
        runtime.setExpertIdentityService(identity);
        return runtime;
    }

    private static void registerModel(Config config, String name) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider("test-provider");
        definition.setModel(name);
        config.getModels().getDefinitions().put(name, definition);
        ProvidersConfig.ProviderConfig provider = config.getProviders().getByName("test-provider");
        if (provider == null) {
            provider = new ProvidersConfig.ProviderConfig();
            provider.setApiKey("test-key");
            provider.setApiBase("http://127.0.0.1:1");
            config.getProviders().addProvider("test-provider", provider);
        }
    }

    private static void bindExpert(AgentRuntime runtime, String sessionKey, String expertId) {
        SessionManager sessions = runtime.getSessionManager();
        var metadata = sessions.getOrCreate(sessionKey).metadata();
        metadata.setExpertId(expertId);
        metadata.setExpertNameSnapshot("安全专家");
        metadata.setConversationGroup(SessionMetadata.GROUP_EXPERT_TEAM);
        sessions.save(sessions.getOrCreate(sessionKey));
    }

    @Test
    @DisplayName("非流式 Web 入口注入专家 Prompt 并应用专家模型")
    void nonStreamingWebAppliesExpertIdentity() throws Exception {
        runtime = runtimeWithExpert("sec", "你是安全专家，专注威胁模型。", "expert-model");
        bindExpert(runtime, "web:expert", "sec");
        CapturingProvider provider = (CapturingProvider) runtime.getProvider();

        String response = runtime.processDirect("审查这段代码", "web:expert", "alice");

        assertEquals("好的", response);
        assertTrue(provider.systemPrompts.stream().anyMatch(p -> p.contains("## 当前专家身份")),
                "非流式 Web 入口必须注入专家身份区段：" + provider.systemPrompts);
        assertTrue(provider.systemPrompts.stream().anyMatch(p -> p.contains("你是安全专家，专注威胁模型。")));
        assertTrue(provider.models.contains("expert-model"),
                "请求未点名模型时应使用专家模型：" + provider.models);
    }

    @Test
    @DisplayName("请求点名模型时优先于专家模型（与流式一致）")
    void explicitModelWinsOverExpertModel() throws Exception {
        runtime = runtimeWithExpert("sec", "你是安全专家。", "expert-model");
        bindExpert(runtime, "web:expert", "sec");
        CapturingProvider provider = (CapturingProvider) runtime.getProvider();

        runtime.processDirect("审查这段代码", "web:expert", "alice", null, null,
                new ModelSelection("default-model", null));

        assertTrue(provider.models.contains("default-model"), provider.models.toString());
        assertFalse(provider.models.contains("expert-model"), "请求明确点名时不得被专家模型覆盖");
    }

    @Test
    @DisplayName("未绑定专家的 Web 会话保持普通助手行为")
    void unboundWebSessionStaysNormalAssistant() throws Exception {
        runtime = runtimeWithExpert("sec", "你是安全专家。", "expert-model");
        CapturingProvider provider = (CapturingProvider) runtime.getProvider();

        runtime.processDirect("普通提问", "web:plain", "alice");

        assertTrue(provider.systemPrompts.stream().noneMatch(p -> p.contains("## 当前专家身份")));
        assertTrue(provider.models.contains("default-model"), provider.models.toString());
    }

    @Test
    @DisplayName("BOT/cron 会话永不获得专家身份（即使元数据被塞入专家 ID）")
    void channelSessionsNeverGetExpertIdentity() throws Exception {
        runtime = runtimeWithExpert("sec", "你是安全专家。", "expert-model");
        CapturingProvider provider = (CapturingProvider) runtime.getProvider();
        // 直接写入元数据模拟"通道会话被塞了专家 ID"：解析必须按会话类型拒绝
        bindExpert(runtime, "telegram:chat-1", "sec");
        bindExpert(runtime, "cron-daily", "sec");

        runtime.processDirect("通道消息", "telegram:chat-1", "alice");
        runtime.processDirect("定时任务", "cron-daily", "alice");

        assertTrue(provider.systemPrompts.stream().noneMatch(p -> p.contains("## 当前专家身份")),
                "通道/定时会话不得注入专家 Prompt：" + provider.systemPrompts);
        assertTrue(provider.models.stream().noneMatch("expert-model"::equals),
                "通道/定时会话不得应用专家模型：" + provider.models);
    }

    @Test
    @DisplayName("专家在执行前失效时非流式入口明确报错，不静默降级为普通助手")
    void unavailableExpertFailsLoudly() throws Exception {
        runtime = runtimeWithExpert("sec", "你是安全专家。", "expert-model");
        bindExpert(runtime, "web:expert", "sec");
        // 停用专家：会话仍绑定，但解析必然不可用
        registry.get("sec").setStatus("offline");

        assertThrows(ExpertIdentityService.ExpertUnavailableException.class,
                () -> runtime.processDirect("审查这段代码", "web:expert", "alice"),
                "失效专家必须报错，不能按普通助手继续执行");
    }

    @Test
    @DisplayName("专家模型配置无效时明确报错，不静默改用全局默认")
    void invalidExpertModelConfigFailsLoudly() throws Exception {
        // 专家声明了一个未登记的模型：不能悄悄退回全局默认模型执行
        runtime = runtimeWithExpert("sec", "你是安全专家。", "expert-model");
        registry.get("sec").setModel("not-registered-model");
        bindExpert(runtime, "web:expert", "sec");
        CapturingProvider provider = (CapturingProvider) runtime.getProvider();

        var error = assertThrows(ExpertIdentityService.ExpertUnavailableException.class,
                () -> runtime.processDirect("审查这段代码", "web:expert", "alice"));

        assertTrue(error.getMessage().contains("模型配置无效"), error.getMessage());
        assertTrue(error.getMessage().contains("未登记"), error.getMessage());
        assertEquals(List.of(), provider.models, "校验失败不得发起任何模型调用");
    }

    @Test
    @DisplayName("专家工具交集落到非流式路径的执行器上（作用域驱动）")
    void expertToolRestrictionAppliesFromScope() {
        var view = new ExpertIdentityService.ExpertView("sec", "安全专家", "", "prompt",
                "1", "test-provider", "expert-model", List.of("read_file"));

        // 起始策略不受限（空白名单 = 全部允许），专家白名单应当收紧它
        ReActExecutor executor = executorWith(com.zl.ai.gladosclaw.tools.ToolInvocationPolicy.permissive());
        try (var ignored = com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.install(view)) {
            MessageRouter.applyExpertToolRestrictionFromScope(executor);
            assertEquals(java.util.Set.of("read_file"),
                    executor.getExecutionContext().toolInvocationPolicy().allowedTools(),
                    "专家 allowedTools 必须收紧执行器工具集");
        }

        // 没有作用域（BOT/cron/子代理）时不得改动执行器
        ReActExecutor untouched = executorWith(new com.zl.ai.gladosclaw.tools.ToolInvocationPolicy(
                java.util.Set.of("read_file", "exec"), java.util.Set.of(), true, true));
        MessageRouter.applyExpertToolRestrictionFromScope(untouched);
        assertEquals(java.util.Set.of("read_file", "exec"),
                untouched.getExecutionContext().toolInvocationPolicy().allowedTools());
    }

    /** 构造一个只用于工具策略断言的最小执行器。 */
    private static ReActExecutor executorWith(com.zl.ai.gladosclaw.tools.ToolInvocationPolicy policy) {
        ReActExecutor executor = new ReActExecutor(new CapturingProvider(),
                new com.zl.ai.gladosclaw.tools.ToolRegistry(),
                new SessionManager(null), "test-model", "test-provider", 1, 1024);
        executor.setExecutionContext(new AgentExecutionContext(new CapturingProvider(), "test-provider",
                "test-model", 1, 1024, AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null,
                com.zl.ai.gladosclaw.hooks.HookDispatcher.noop(), 1,
                new com.zl.ai.gladosclaw.runtime.CancellationToken(), policy, "", "", ""));
        return executor;
    }
}
