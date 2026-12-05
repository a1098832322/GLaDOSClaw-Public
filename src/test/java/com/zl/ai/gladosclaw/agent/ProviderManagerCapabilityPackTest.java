package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.capability.CapabilityPackScope;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProviderManagerCapabilityPackTest {
    @Test
    @DisplayName("每轮实际创建的 ReActExecutor 注入 MidTurn 压缩器")
    void acquiredTurnExecutorReceivesMidTurnCompactor(@TempDir Path temp) throws Exception {
        Config config = config(temp);
        ProviderManager manager = manager(config, temp);
        manager.setProvider(new NoCallProvider());

        try (ProviderExecution execution = manager.acquireExecution(null, null, null, null)) {
            Field field = ReActExecutor.class.getDeclaredField("midTurnCompactor");
            field.setAccessible(true);
            assertNotNull(field.get(execution.executor()),
                    "acquireExecution 每轮新建的 executor 必须接收 Provider 代的 MidTurn 压缩器");
        }
    }

    @Test
    void implicitPackSuggestionUsesCurrentRouteAndRecordsSource(@TempDir Path temp) {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", temp.toString());
        try {
            Config config = config(temp);
            try (SessionManager sessions = new SessionManager(temp.resolve("sessions").toString())) {
                CapabilityPackService packs = new CapabilityPackService(config, sessions, temp.resolve("packs"), temp.resolve("config.json"));
                packs.setSessionPacks("web:test", List.of(new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                        "coding", "1.0.0", "", "user", null)), "owner");
                ProviderManager manager = manager(config, temp);
                manager.setCapabilityPackService(packs);
                manager.setProvider(new NoCallProvider());
                try (var ignored = CapabilityPackScope.install(packs.snapshot("web:test"));
                     ProviderExecution execution = manager.acquireExecution(null, null, null,
                             new ModelSelection("model-b", null, null))) {
                    var executor = execution.executor();
                    assertEquals("model-b", executor.getExecutionContext().actualModel());
                    assertEquals(ReasoningProtocol.REASONING_EFFORT, executor.getExecutionContext().reasoningProtocol());
                    assertTrue(executor.getExecutionContext().thinkingEnabled());
                    assertEquals("high", executor.getExecutionContext().reasoningLevel());
                    assertEquals("pack:coding", executor.getReasoningPreferenceSource());
                }
            }
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    @Test
    void explicitReasoningWinsOverPackSuggestion(@TempDir Path temp) {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", temp.toString());
        try {
            Config config = config(temp);
            try (SessionManager sessions = new SessionManager(temp.resolve("sessions").toString())) {
                CapabilityPackService packs = new CapabilityPackService(config, sessions, temp.resolve("packs"), temp.resolve("config.json"));
                packs.setSessionPacks("web:test", List.of(new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                        "coding", "1.0.0", "", "user", null)), "owner");
                ProviderManager manager = manager(config, temp);
                manager.setCapabilityPackService(packs);
                manager.setProvider(new NoCallProvider());
                try (var ignored = CapabilityPackScope.install(packs.snapshot("web:test"));
                     ProviderExecution execution = manager.acquireExecution(null, new ReasoningSelection(false, ""))) {
                    assertFalse(execution.executor().getExecutionContext().thinkingEnabled());
                    assertEquals("", execution.executor().getReasoningPreferenceSource());
                }
            }
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    private static Config config(Path temp) {
        Config config = new Config();
        config.getAgent().setWorkspace(temp.toString());
        config.getAgent().setProvider("test");
        var provider = new com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test", provider);
        config.getAgent().setModel("model-a");
        ModelsConfig.ModelDefinition a = new ModelsConfig.ModelDefinition("test", "model-a", 8192);
        a.setSupportsThinking(true);
        a.setThinkingProtocol(ReasoningProtocol.REASONING_EFFORT);
        a.setThinkingLevels(List.of("low", "medium"));
        config.getModels().getDefinitions().put("model-a", a);
        ModelsConfig.ModelDefinition b = new ModelsConfig.ModelDefinition("test", "model-b", 8192);
        b.setSupportsThinking(true);
        b.setThinkingProtocol(ReasoningProtocol.REASONING_EFFORT);
        b.setThinkingLevels(List.of("low", "medium", "high"));
        config.getModels().getDefinitions().put("model-b", b);
        return config;
    }

    private static ProviderManager manager(Config config, Path temp) {
        return new ProviderManager(config, new ContextBuilder(temp.toString()), new ToolRegistry(),
                new SessionManager(temp.resolve("provider-sessions").toString()), temp.toString());
    }

    private static final class NoCallProvider implements LLMProvider {
        @Override public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) {
            throw new AssertionError("must not call provider");
        }
        @Override public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                                Map<String, Object> options, StreamCallback callback) {
            throw new AssertionError("must not call provider");
        }
        @Override public String getDefaultModel() { return "model-a"; }
        @Override public String getName() { return "test"; }
    }
}
