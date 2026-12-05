package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ProviderManagerChatProtocolTest {
    @TempDir Path workspace;
    @Test void sameProviderAndSameActualModelUseIndependentWireRoutes() throws Exception {
        Config config = Config.defaultConfig(); config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setModel("chat");
        var pc = new ProvidersConfig.ProviderConfig(); pc.setApiKey("k"); pc.setApiBase("https://example.com/v1");
        config.getProviders().addProvider("p", pc);
        var chat = new ModelsConfig.ModelDefinition("p", "same-upstream", 8192);
        var responses = new ModelsConfig.ModelDefinition("p", "same-upstream", 8192);
        responses.setChatProtocol(LLMProtocol.RESPONSES); responses.setUnsupportedParams(List.of("temperature"));
        config.getModels().getDefinitions().put("chat", chat);
        config.getModels().getDefinitions().put("responses", responses);
        ProviderManager manager = new ProviderManager(config, new ContextBuilder(workspace.toString()),
                new ToolRegistry(), new SessionManager(workspace.toString()), workspace.toString());
        manager.reloadModel();
        try {
            var base = manager.captureExecutionContext();
            var selected = manager.applyModelSelection(base, new ModelSelection("responses"));
            assertNotSame(base.provider(), selected.provider());
            assertEquals(LLMProtocol.CHAT_COMPLETIONS, ((HTTPProvider) base.provider()).getChatProtocol());
            assertEquals(LLMProtocol.RESPONSES, ((HTTPProvider) selected.provider()).getChatProtocol());
            assertSame(selected.provider(), manager.applyModelSelection(base, new ModelSelection("responses")).provider());
            assertSame(base.provider(), manager.applyModelSelection(base, new ModelSelection("chat")).provider());
            assertEquals(LLMProtocol.RESPONSES, ((HTTPProvider) manager.resolve("responses").provider()).getChatProtocol());
            ((HTTPProvider) selected.provider()).close();
        } finally { manager.shutdown(); }
    }
}
