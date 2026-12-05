package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 逐轮专家配置版本证据（验收 §3 P1 / 关闭门禁 3）。
 *
 * <p>场景：更新专家配置 → 同一会话发送第二轮 → 历史里两条 assistant 消息应分别
 * 记录各自的版本，旧轮次不被新版本改写。</p>
 */
@DisplayName("逐轮专家配置版本测试")
class ExpertConfigVersionPerTurnTest {

    @TempDir
    Path workspace;

    private static final class StubProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse("好的");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "expert-model";
        }

        @Override
        public String getName() {
            return "test-provider";
        }
    }

    private AgentRegistry registry;

    @AfterEach
    void clearScope() {
        ExpertIdentityScope.clear();
    }

    private AgentRuntime runtimeWithExpert() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("expert-model");
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider("test-provider");
        definition.setModel("expert-model-upstream");
        config.getModels().getDefinitions().put("expert-model", definition);
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", provider);

        AgentRuntime runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(new StubProvider());

        registry = new AgentRegistry(workspace.resolve("agents").toString());
        registry.create(AgentDefinition.builder("sec", "安全专家", "第一版 Prompt")
                .description("测试专家").model("expert-model").provider("test-provider")
                .status("idle").allowedTools(List.of("read_file")).build());
        ExpertIdentityService identity = new ExpertIdentityService(runtime.getSessionManager(), config);
        identity.setAgentRegistry(registry);
        runtime.setExpertIdentityService(identity);
        return runtime;
    }

    private static void bindExpert(AgentRuntime runtime, String sessionKey, String expertId) {
        SessionManager sessions = runtime.getSessionManager();
        var metadata = sessions.getOrCreate(sessionKey).metadata();
        metadata.setExpertId(expertId);
        metadata.setExpertNameSnapshot("安全专家");
        metadata.setConversationGroup(SessionMetadata.GROUP_EXPERT_TEAM);
        sessions.save(sessions.getOrCreate(sessionKey));
    }

    private static List<Message> assistantHistory(AgentRuntime runtime, String sessionKey) {
        return runtime.getSessionManager().getHistory(sessionKey).stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .toList();
    }

    @Test
    @DisplayName("更新专家配置后，两轮 assistant 消息分别记录各自的配置版本")
    void eachTurnRecordsItsOwnExpertVersion() throws Exception {
        AgentRuntime runtime = runtimeWithExpert();
        bindExpert(runtime, "web:expert", "sec");
        String firstVersion = String.valueOf(registry.get("sec").getUpdatedAt());

        runtime.processDirect("第一轮", "web:expert", "alice");
        // 更新专家配置：版本号变化，Prompt 也换新
        registry.get("sec").setSystemPrompt("第二版 Prompt");
        registry.get("sec").setUpdatedAt(registry.get("sec").getUpdatedAt() + 1000);
        String secondVersion = String.valueOf(registry.get("sec").getUpdatedAt());
        assertNotEquals(firstVersion, secondVersion, "测试前提：配置版本必须发生变化");

        runtime.processDirect("第二轮", "web:expert", "alice");

        List<Message> history = assistantHistory(runtime, "web:expert");
        assertEquals(2, history.size());
        assertNotNull(history.get(0).getExpert(), "第一轮必须留下专家快照");
        assertNotNull(history.get(1).getExpert());
        assertEquals(firstVersion, history.get(0).getExpert().getConfigVersion(),
                "旧轮次必须保留它当时使用的版本，不被新版本改写");
        assertEquals(secondVersion, history.get(1).getExpert().getConfigVersion());
        assertEquals("sec", history.get(1).getExpert().getExpertId());
        assertEquals("expert-model", history.get(1).getExpert().getModel());
        assertEquals("test-provider", history.get(1).getExpert().getProvider());
        assertEquals(List.of("read_file"), history.get(1).getExpert().getAllowedTools());
    }

    @Test
    @DisplayName("逐轮快照随会话持久化，重新加载后仍可区分版本")
    void snapshotsSurviveReload() throws Exception {
        AgentRuntime runtime = runtimeWithExpert();
        bindExpert(runtime, "web:expert", "sec");
        String firstVersion = String.valueOf(registry.get("sec").getUpdatedAt());
        runtime.processDirect("第一轮", "web:expert", "alice");

        registry.get("sec").setSystemPrompt("第二版 Prompt");
        registry.get("sec").setUpdatedAt(registry.get("sec").getUpdatedAt() + 1000);
        runtime.processDirect("第二轮", "web:expert", "alice");

        // 新实例重新读盘：快照必须已经在会话 JSON 里
        SessionManager reloaded = new SessionManager(workspace.resolve("sessions").toString());
        List<Message> history = reloaded.getHistory("web:expert").stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .toList();

        assertEquals(2, history.size());
        assertEquals(firstVersion, history.get(0).getExpert().getConfigVersion());
        assertNotEquals(history.get(0).getExpert().getConfigVersion(),
                history.get(1).getExpert().getConfigVersion());
    }

    @Test
    @DisplayName("多次切换专家时每轮各自可追溯")
    void switchingExpertsIsTraceable() throws Exception {
        AgentRuntime runtime = runtimeWithExpert();
        registry.create(AgentDefinition.builder("ops", "运维专家", "运维 Prompt")
                .description("测试专家").model("expert-model").provider("test-provider")
                .status("idle").allowedTools(List.of("exec")).build());
        bindExpert(runtime, "web:expert", "sec");

        runtime.processDirect("问安全", "web:expert", "alice");
        bindExpert(runtime, "web:expert", "ops");
        runtime.processDirect("问运维", "web:expert", "alice");

        List<Message> history = assistantHistory(runtime, "web:expert");
        assertEquals("sec", history.get(0).getExpert().getExpertId());
        assertEquals(List.of("read_file"), history.get(0).getExpert().getAllowedTools());
        assertEquals("ops", history.get(1).getExpert().getExpertId());
        assertEquals(List.of("exec"), history.get(1).getExpert().getAllowedTools());
    }

    @Test
    @DisplayName("普通助手消息不携带专家快照")
    void plainAssistantHasNoSnapshot() throws Exception {
        AgentRuntime runtime = runtimeWithExpert();

        runtime.processDirect("普通提问", "web:plain", "alice");

        List<Message> history = assistantHistory(runtime, "web:plain");
        assertEquals(1, history.size());
        assertNull(history.get(0).getExpert(), "未绑定专家的轮次不得留下专家快照");
    }
}
