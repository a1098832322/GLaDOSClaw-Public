package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DesktopModelRouteEventTest {
    @TempDir Path workspace;

    @Test void retryableFailureSwitchesModelsAndEmitsRouteEvent() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("first");
        config.getAgent().setCompressionEnabled(false);
        for (String name : List.of("first", "second", "third")) {
            var model = new ModelsConfig.ModelDefinition();
            model.setProvider("test-provider");
            model.setModel(name);
            config.getModels().getDefinitions().put(name, model);
        }
        var alias = new ModelsConfig.ModelDefinition();
        alias.setProvider("test-provider");
        alias.setModel("third");
        config.getModels().getDefinitions().put("selected-alias", alias);
        var providerConfig = new ProvidersConfig.ProviderConfig();
        providerConfig.setApiKey("test-key");
        providerConfig.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", providerConfig);
        var attempts = new ArrayList<String>();
        LLMProvider provider = new LLMProvider() {
            public String getDefaultModel() { return "first"; }
            public String getName() { return "test-provider"; }
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) { return new LLMResponse("ok"); }
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options, StreamCallback callback) {
                attempts.add(model);
                if (!model.equals("third")) throw new LLMException("unavailable", "LLM_HTTP_503");
                callback.onChunk("fallback reply");
                return new LLMResponse("fallback reply");
            }
        };
        var routing = new DesktopModelRoutingConfig();
        routing.setPrimaryModel("second");
        routing.setFallbackModels(List.of("first", "second", "third"));
        routing.setPerModelTimeoutSeconds(config.getAgent().getReadTimeoutSeconds());
        var events = new ArrayList<StreamEvent>();
        var runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(provider);
        try {
            String answer = runtime.processDirectStream("hello", List.of(), List.of(), "web:route-test",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection(null, null, routing));
            assertEquals("fallback reply", answer);
            assertEquals(List.of("first", "second", "third"), attempts);
            var route = events.stream().filter(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE).toList();
            assertEquals(2, route.size());
            assertEquals("first", route.get(0).getMeta("fromModel"));
            assertEquals("second", route.get(0).getMeta("toModel"));
            assertEquals("LLM_HTTP_503", route.get(0).getMeta("reason"));
            assertEquals("second", route.get(1).getMeta("fromModel"));
            assertEquals("third", route.get(1).getMeta("toModel"));

            attempts.clear();
            events.clear();
            String switchedAnswer = runtime.processDirectStream("hello", List.of(), List.of(), "web:route-manual-failure",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection("second", null, routing));
            assertEquals("fallback reply", switchedAnswer);
            assertEquals(List.of("second", "first", "third"), attempts);
            var manualSwitch = events.stream().filter(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE).findFirst().orElseThrow();
            assertEquals("second", manualSwitch.getMeta("fromModel"));
            assertEquals("first", manualSwitch.getMeta("toModel"));

            attempts.clear();
            events.clear();
            String selectedAnswer = runtime.processDirectStream("hello", List.of(), List.of(), "web:route-selected",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection("third", null, routing));
            assertEquals("fallback reply", selectedAnswer);
            assertEquals(List.of("third"), attempts);
            assertTrue(events.stream().noneMatch(event -> event.getType() == StreamEvent.EventType.MODEL_ROUTE));

            attempts.clear();
            events.clear();
            runtime.processDirectStream("hello", List.of(), List.of(), "web:route-alias",
                    (LLMProvider.EnhancedStreamCallback) events::add, null, null, null,
                    new ModelSelection("selected-alias", null, routing));
            assertEquals(List.of("third"), attempts);
            var info = events.stream().filter(event -> event.getType() == StreamEvent.EventType.MODEL_INFO).findFirst().orElseThrow();
            assertEquals("selected-alias", info.getMeta("modelDisplayName"));
            assertEquals("third", info.getMeta("effectiveModelId"));

            attempts.clear();
            routing.setPrimaryModel("");
            routing.setFallbackModels(List.of("third"));
            assertEquals("fallback reply", runtime.processDirectStream("hello", List.of(), List.of(), "web:route-no-preferred",
                    (LLMProvider.EnhancedStreamCallback) event -> {}, null, null, null,
                    new ModelSelection(null, null, routing)));
            assertEquals(List.of("first", "third"), attempts);

            // 曾经的"单轮最多尝试 N 次"会把候选截断：3 个候选只试前 2 个就放弃。
            // 现在候选数只由备选列表决定，前面都失败时必须能走到最后一个。
            attempts.clear();
            routing.setPrimaryModel("second");
            routing.setFallbackModels(List.of("third"));
            assertEquals("fallback reply", runtime.processDirectStream("hello", List.of(), List.of(),
                    "web:route-no-attempt-cap",
                    (LLMProvider.EnhancedStreamCallback) event -> {}, null, null, null,
                    new ModelSelection(null, null, routing)));
            assertEquals(List.of("first", "second", "third"), attempts);
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    @Test void routeExhaustionReportsAllAttemptedModels() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("first");
        config.getAgent().setCompressionEnabled(false);
        for (String name : List.of("first", "second")) {
            var model = new ModelsConfig.ModelDefinition();
            model.setProvider("test-provider");
            model.setModel(name);
            config.getModels().getDefinitions().put(name, model);
        }
        var providerConfig = new ProvidersConfig.ProviderConfig();
        providerConfig.setApiKey("test-key");
        providerConfig.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", providerConfig);
        LLMProvider provider = new LLMProvider() {
            public String getDefaultModel() { return "first"; }
            public String getName() { return "test-provider"; }
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) { return new LLMResponse("ok"); }
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options, StreamCallback callback) {
                throw new LLMException("dns failure", "LLM_DNS");
            }
        };
        var routing = new DesktopModelRoutingConfig();
        routing.setPrimaryModel("first");
        routing.setFallbackModels(List.of("second"));
        routing.setPerModelTimeoutSeconds(config.getAgent().getReadTimeoutSeconds());
        var runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(provider);
        try {
            Exception ex = assertThrows(Exception.class, () -> runtime.processDirectStream(
                    "hello", List.of(), List.of(), "web:route-exhausted",
                    (LLMProvider.EnhancedStreamCallback) event -> {}, null, null, null,
                    new ModelSelection(null, null, routing)));
            var llm = (com.zl.ai.gladosclaw.providers.LLMException)
                    (ex instanceof com.zl.ai.gladosclaw.providers.LLMException ? ex : ex.getCause());
            assertEquals("LLM_ROUTE_EXHAUSTED", llm.getErrorCode());
            assertTrue(llm.getMessage().contains("first"));
            assertTrue(llm.getMessage().contains("second"));
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    /**
     * 回归：用户配满 20 个备选时，必须能依次试到第 21 个候选（主模型 + 20 个备选）。
     *
     * <p>3.0.x 之前这里被 {@code maxAttempts}（默认 3）截断，报错文案还写"已尝试全部 3 个
     * 模型"，用户看到的现象就是"配了 20 个只路由 3 个就终止"。</p>
     */
    @Test void allConfiguredFallbacksAreAttemptedWithoutAnAttemptCap() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("m0");
        config.getAgent().setCompressionEnabled(false);
        for (int i = 0; i <= 20; i++) {
            var model = new ModelsConfig.ModelDefinition();
            model.setProvider("test-provider");
            model.setModel("m" + i);
            config.getModels().getDefinitions().put("m" + i, model);
        }
        var providerConfig = new ProvidersConfig.ProviderConfig();
        providerConfig.setApiKey("test-key");
        providerConfig.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", providerConfig);
        var attempts = new ArrayList<String>();
        LLMProvider provider = new LLMProvider() {
            public String getDefaultModel() { return "m0"; }
            public String getName() { return "test-provider"; }
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) { return new LLMResponse("ok"); }
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options, StreamCallback callback) {
                attempts.add(model);
                throw new LLMException("rate limited", "LLM_HTTP_429");
            }
        };
        var routing = new DesktopModelRoutingConfig();
        List<String> fallbacks = new ArrayList<>();
        for (int i = 1; i <= 20; i++) fallbacks.add("m" + i);
        routing.setFallbackModels(fallbacks);
        routing.setPerModelTimeoutSeconds(config.getAgent().getReadTimeoutSeconds());
        var runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(provider);
        try {
            Exception ex = assertThrows(Exception.class, () -> runtime.processDirectStream(
                    "hello", List.of(), List.of(), "web:route-many-fallbacks",
                    (LLMProvider.EnhancedStreamCallback) event -> {}, null, null, null,
                    new ModelSelection(null, null, routing)));
            var llm = (LLMException) (ex instanceof LLMException ? ex : ex.getCause());
            assertEquals("LLM_ROUTE_EXHAUSTED", llm.getErrorCode());
            assertEquals(21, attempts.size(), "20 个备选都应被尝试，实际：" + attempts);
            assertEquals("m20", attempts.get(attempts.size() - 1));
            assertTrue(llm.getMessage().contains("已尝试全部 21 个模型"), llm.getMessage());
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }

    @Test void priorProgressResetsTotalTimeoutBudgetBeforeSwitching() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("first");
        config.getAgent().setCompressionEnabled(false);
        for (String name : List.of("first", "second")) {
            var model = new ModelsConfig.ModelDefinition();
            model.setProvider("test-provider");
            model.setModel(name);
            config.getModels().getDefinitions().put(name, model);
        }
        var providerConfig = new ProvidersConfig.ProviderConfig();
        providerConfig.setApiKey("test-key");
        providerConfig.setApiBase("http://127.0.0.1:1");
        config.getProviders().addProvider("test-provider", providerConfig);
        LLMProvider provider = new LLMProvider() {
            public String getDefaultModel() { return "first"; }
            public String getName() { return "test-provider"; }
            public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options) { return new LLMResponse("ok"); }
            public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model, Map<String, Object> options, StreamCallback callback) {
                if (model.equals("first")) {
                    // 模拟长耗时的正常工作（已超过总超时预算下限 10s），随后才失败。
                    callback.onChunk("partial progress");
                    try { Thread.sleep(10_500); } catch (InterruptedException ignored) {}
                    throw new LLMException("dns failure", "LLM_DNS");
                }
                callback.onChunk("second model reply");
                return new LLMResponse("second model reply");
            }
        };
        var routing = new DesktopModelRoutingConfig();
        routing.setPrimaryModel("first");
        routing.setFallbackModels(List.of("second"));
        routing.setPerModelTimeoutSeconds(config.getAgent().getReadTimeoutSeconds());
        routing.setTotalTimeoutSeconds(10); // 允许的最小值：验证"有进展"会重置该预算，而非被整轮耗时打满
        var runtime = new AgentRuntime(config, new MessageBus(), null);
        runtime.setProvider(provider);
        try {
            String answer = runtime.processDirectStream("hello", List.of(), List.of(), "web:route-progress-reset",
                    (LLMProvider.EnhancedStreamCallback) event -> {}, null, null, null,
                    new ModelSelection(null, null, routing));
            // 第一个模型已输出的内容按续写模式保留，第二个模型接着写完：证明总超时预算
            // 被"有进展"重置了，没有在切换前就被整轮耗时打满而直接判死。
            assertEquals("partial progresssecond model reply", answer);
        } finally {
            runtime.stop();
            runtime.getSessionManager().close();
        }
    }
}
