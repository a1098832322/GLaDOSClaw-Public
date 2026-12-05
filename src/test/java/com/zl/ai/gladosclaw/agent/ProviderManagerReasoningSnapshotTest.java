package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THINK-02：思考协议与档位必须随配置代一起捕获。
 *
 * <p>回归背景：{@code acquireExecution()} 在 providerLock 内捕获 base 后退出锁，
 * 再调用 {@code resolveReasoning()} 重新读取 {@code config.agent.model} 与模型定义。
 * 热切换模型时，旧模型的执行上下文会配上新模型的协议/档位。</p>
 */
class ProviderManagerReasoningSnapshotTest {

    @TempDir Path tempDir;

    private Config newConfig(String modelName) {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getAgent().setProvider("test");
        config.getAgent().setModel(modelName);
        return config;
    }

    private static ModelsConfig.ModelDefinition definition(String provider, String model,
                                                          ReasoningProtocol protocol, List<String> levels) {
        ModelsConfig.ModelDefinition def = new ModelsConfig.ModelDefinition(provider, model, 8192);
        def.setSupportsThinking(true);
        def.setThinkingProtocol(protocol);
        def.setThinkingLevels(levels);
        return def;
    }

    private ProviderManager newManager(Config config) {
        return new ProviderManager(config, new ContextBuilder(tempDir.toString()), new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                tempDir.toString());
    }

    @Test
    void capturedGenerationKeepsItsOwnProtocolAndLevelsAfterAModelSwitch() throws Exception {
        Config config = newConfig("model-a");
        config.getModels().getDefinitions().put("model-a",
                definition("test", "model-a", ReasoningProtocol.THINKING_OBJECT, List.of("default")));
        config.getModels().getDefinitions().put("model-b",
                definition("test", "model-b", ReasoningProtocol.REASONING_EFFORT, List.of("low", "high")));

        ProviderManager manager = newManager(config);
        manager.setProvider(new FakeProvider("test"));

        // 捕获 A 代（协议 THINKING_OBJECT，档位集合只有 default）。
        ProviderExecution captured;
        try (ProviderExecution execution = manager.acquireExecution(null, new ReasoningSelection(true, "high"))) {
            captured = execution;
            AgentExecutionContext context = execution.executor().getExecutionContext();
            assertEquals("model-a", context.actualModel());
            assertEquals(ReasoningProtocol.THINKING_OBJECT, context.reasoningProtocol());
            assertEquals(List.of("default"), context.reasoningLevels());
        }

        // 热切换到 B：全局配置与 provider 代都变成 B。
        config.getAgent().setModel("model-b");
        manager.setProvider(new FakeProvider("test"));

        // 已捕获的 A 代请求覆盖必须仍然基于 A 的协议与档位，不得被 B 污染。
        try (ProviderExecution afterSwitch = manager.acquireExecution(null, new ReasoningSelection(true, "high"))) {
            AgentExecutionContext context = afterSwitch.executor().getExecutionContext();
            assertEquals("model-b", context.actualModel());
            assertEquals(ReasoningProtocol.REASONING_EFFORT, context.reasoningProtocol());
            assertEquals(List.of("low", "high"), context.reasoningLevels());
        }
        assertNotNull(captured);
        assertEquals("model-a", captured.executor().getExecutionContext().actualModel());
    }

    @Test
    void concurrentModelSwitchNeverMixesProtocolWithAnotherGenerationModel() throws Exception {
        Config config = newConfig("model-a");
        config.getModels().getDefinitions().put("model-a",
                definition("test", "model-a", ReasoningProtocol.THINKING_OBJECT, List.of("default")));
        config.getModels().getDefinitions().put("model-b",
                definition("test", "model-b", ReasoningProtocol.REASONING_EFFORT, List.of("low", "high")));

        ProviderManager manager = newManager(config);
        manager.setProvider(new FakeProvider("test"));

        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<String> mismatch = new AtomicReference<>();

        Thread switcher = new Thread(() -> {
            await(start);
            for (int i = 0; i < 200 && mismatch.get() == null; i++) {
                String target = i % 2 == 0 ? "model-b" : "model-a";
                config.getAgent().setModel(target);
                manager.setProvider(new FakeProvider("test"));
            }
        });
        switcher.start();

        Thread acquirer = new Thread(() -> {
            await(start);
            for (int i = 0; i < 200 && mismatch.get() == null; i++) {
                try (ProviderExecution execution = manager.acquireExecution(null, new ReasoningSelection(true, "high"))) {
                    AgentExecutionContext context = execution.executor().getExecutionContext();
                    ReasoningProtocol expected = "model-a".equals(context.actualModel())
                            ? ReasoningProtocol.THINKING_OBJECT : ReasoningProtocol.REASONING_EFFORT;
                    if (context.reasoningProtocol() != expected) {
                        mismatch.set("model=" + context.actualModel()
                                + " protocol=" + context.reasoningProtocol() + " expected=" + expected);
                    }
                } catch (Exception e) {
                    mismatch.set("acquire failed: " + e);
                }
            }
        });
        acquirer.start();
        start.countDown();
        switcher.join(TimeUnit.SECONDS.toMillis(30));
        acquirer.join(TimeUnit.SECONDS.toMillis(30));

        assertNull(mismatch.get(), "在途请求不得配上另一代的协议/档位: " + mismatch.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 不发起真实请求的测试 Provider。 */
    private static final class FakeProvider implements LLMProvider, AutoCloseable {
        private final String name;

        FakeProvider(String name) {
            this.name = name;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDefaultModel() {
            return "model-a";
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public void close() {
        }
    }
}
