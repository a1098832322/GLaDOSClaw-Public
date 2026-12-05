package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.capability.CapabilityPackScope;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 能力包提前固化空会话后，首条消息仍须使用用户后来选择的工作空间。 */
class MessageRouterSessionWorkspaceTest {

    @TempDir Path temp;

    @Test
    void changedWorkspaceIsResolvedForTheActualTurnExecutor() throws Exception {
        Path defaultWorkspace = Files.createDirectories(temp.resolve("default"));
        Path selectedWorkspace = Files.createDirectories(temp.resolve("selected"));
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(defaultWorkspace.toString());
        try (SessionManager sessions = new SessionManager(temp.resolve("sessions").toString())) {
            String key = "web:pack-before-first-message";
            Session session = sessions.getOrCreate(key);
            // 建会话时未指定目录，之后用户显式选择。与能力包绑定的调用顺序一致。
            session.metadata().setWorkspacePath(selectedWorkspace.toString());
            sessions.save(session);

            ProviderManager providers = mock(ProviderManager.class);
            when(providers.isConfigured()).thenReturn(true);
            CapabilityPackService packs = mock(CapabilityPackService.class);
            when(packs.snapshot(key)).thenReturn(CapabilityPackScope.Snapshot.empty());
            when(providers.getCapabilityPackService()).thenReturn(packs);
            when(providers.getComponents()).thenReturn(null);
            ContextBuilder context = mock(ContextBuilder.class);
            when(context.buildMessagesWithComposition(any(), any(), anyString(), any(), anyString(), anyString(),
                    anyString(), org.mockito.ArgumentMatchers.anyBoolean(), any(), anyString(), any(), any()))
                    .thenReturn(new ContextBuilder.BuiltContext(new ArrayList<>(List.of(
                            com.zl.ai.gladosclaw.providers.Message.user("检查目录"))), null));
            ProviderComponents components = mock(ProviderComponents.class);
            java.util.concurrent.atomic.AtomicReference<ReActExecutor> actualExecutor =
                    new java.util.concurrent.atomic.AtomicReference<>();
            when(providers.acquireExecution(isNull(), isNull(), isNull(), isNull(), anyString()))
                    .thenAnswer(invocation -> {
                        var provider = new ToolProvider();
                        ReActExecutor realExecutor = new ReActExecutor(provider,
                                selectedToolRegistry(), sessions,
                                "fixture", "fixture", 2, 1024);
                        realExecutor.setExecutionWorkspace(invocation.getArgument(4));
                        realExecutor.setExecutionContext(new AgentExecutionContext(provider, "fixture", "fixture",
                                1, 1024, 100_000, false, 0.0, 1, null, null, 0L,
                                new com.zl.ai.gladosclaw.runtime.CancellationToken(), null,
                                "turn-test", "", "turn-test", "owner", "", "", key,
                                null, null, java.util.List.of(), null, "", "", false,
                                invocation.getArgument(4)));
                        actualExecutor.set(realExecutor);
                        return new ProviderExecution(components, realExecutor, null, "turn-test", null);
                    });
            ActiveExecutionRegistry active = mock(ActiveExecutionRegistry.class);
            when(active.register(anyString(), any())).thenReturn(mock(ActiveExecutionRegistry.Registration.class));
            MessageRouter router = new MessageRouter(providers, mock(MessageBus.class), sessions,
                    context, config, active);

            InboundMessage message = new InboundMessage("web", "owner", key.substring(4), "检查目录");
            message.setSessionKey(key);
            assertEquals("完成", router.route(message));
            assertEquals("selected workspace", Files.readString(selectedWorkspace.resolve("result.txt")));
            org.junit.jupiter.api.Assertions.assertFalse(Files.exists(defaultWorkspace.resolve("result.txt")),
                    "真实 write_file 工具不得写到默认工作空间");

            // 这是交给真实 ProviderManager 创建本轮执行器的目录，不是 API 响应或界面标签。
            verify(providers).acquireExecution(isNull(), isNull(), isNull(), isNull(),
                    org.mockito.ArgumentMatchers.eq(selectedWorkspace.toString()));
            assertEquals(selectedWorkspace.toString(), actualExecutor.get().getExecutionContext().sessionWorkspace());
        }
    }

    private static com.zl.ai.gladosclaw.tools.ToolRegistry selectedToolRegistry() {
        var registry = new com.zl.ai.gladosclaw.tools.ToolRegistry();
        registry.register(new com.zl.ai.gladosclaw.tools.WriteFileTool());
        return registry;
    }

    /** 无网络夹具：只驱动真实执行器调用一次真实 write_file 工具。 */
    private static final class ToolProvider implements com.zl.ai.gladosclaw.providers.LLMProvider {
        private int calls;

        private com.zl.ai.gladosclaw.providers.LLMResponse next() {
            if (calls++ == 0) {
                var response = new com.zl.ai.gladosclaw.providers.LLMResponse("准备写入");
                response.setToolCalls(java.util.List.of(new com.zl.ai.gladosclaw.providers.ToolCall(
                        "write-1", "write_file", java.util.Map.of(
                                "path", "result.txt", "content", "selected workspace"))));
                return response;
            }
            return new com.zl.ai.gladosclaw.providers.LLMResponse("完成");
        }

        @Override public com.zl.ai.gladosclaw.providers.LLMResponse chat(
                java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, java.util.Map<String, Object> options) { return next(); }

        @Override public com.zl.ai.gladosclaw.providers.LLMResponse chatStream(
                java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, java.util.Map<String, Object> options, StreamCallback callback) { return next(); }

        @Override public String getDefaultModel() { return "fixture"; }
        @Override public String getName() { return "fixture"; }
    }
}
