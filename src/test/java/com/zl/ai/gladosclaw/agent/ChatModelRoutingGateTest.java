package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型分流门禁（需求 FR-02 / 阶段 0）：仅生图模型不得被当作对话模型。
 *
 * <p>两条防线：启动期 {@code Config.validate()} 拒绝把 {@code agent.model} /
 * {@code agent.subagentModel} 指向 type=image 模型；请求期模型选择直接拒绝并给出
 * 可操作错误。multimodal（识图+生图）保留对话能力，不受影响。</p>
 */
@DisplayName("图片模型与对话模型分流门禁")
class ChatModelRoutingGateTest {

    @TempDir
    Path workspace;

    private Config configWithModels() {
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("sk-test");
        provider.setApiBase("https://api.example.com");
        config.getProviders().addProvider("p", provider);

        ModelsConfig.ModelDefinition text = new ModelsConfig.ModelDefinition("p", "text-model", 8192);
        text.setType(ModelsConfig.ModelDefinition.TYPE_TEXT);
        config.getModels().getDefinitions().put("text-model", text);

        ModelsConfig.ModelDefinition multimodal =
                new ModelsConfig.ModelDefinition("p", "vision-model", 8192);
        multimodal.setType(ModelsConfig.ModelDefinition.TYPE_MULTIMODAL);
        config.getModels().getDefinitions().put("vision-model", multimodal);

        ModelsConfig.ModelDefinition image = new ModelsConfig.ModelDefinition("p", "draw-model", null);
        image.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        image.setImageCapabilities(List.of("t2i"));
        image.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        config.getModels().getDefinitions().put("draw-model", image);
        // 全新安装不再预置默认模型，这里显式指定一个可对话模型作为基线
        config.getAgent().setModel("text-model");
        return config;
    }

    private ProviderManager newManager(Config config) {
        AgentConfig agent = config.getAgent();
        agent.setWorkspace(workspace.toString());
        ProviderManager manager = new ProviderManager(config, new ContextBuilder(workspace.toString()),
                new ToolRegistry(), new SessionManager(workspace.toString()), workspace.toString());
        manager.setProvider(new com.zl.ai.gladosclaw.providers.HTTPProvider(
                "sk-test", "https://api.example.com/v1", "p", 60));
        return manager;
    }

    @Test
    @DisplayName("isChatCapable：text/multimodal 可对话，image 不可")
    void chatCapabilityFlag() {
        Config config = configWithModels();
        assertTrue(config.getModels().getDefinitions().get("text-model").isChatCapable());
        assertTrue(config.getModels().getDefinitions().get("vision-model").isChatCapable());
        assertFalse(config.getModels().getDefinitions().get("draw-model").isChatCapable());
    }

    @Test
    @DisplayName("启动校验：主模型/子代理模型指向仅生图模型时拒绝启动")
    void configValidationRejectsImageOnlyChatModel() {
        Config config = configWithModels();
        config.getAgent().setModel("draw-model");
        String error = config.validate().orElseThrow();
        assertTrue(error.contains("agent.model"), error);
        assertTrue(error.contains("仅生图模型"), error);

        config.getAgent().setModel("text-model");
        assertTrue(config.validate().isEmpty(), "text 模型应通过");

        config.getAgent().setModel("vision-model");
        assertTrue(config.validate().isEmpty(), "multimodal 模型保留对话能力");

        config.getAgent().setModel("text-model");
        config.getAgent().setSubagentModel("draw-model");
        String subagentError = config.validate().orElseThrow();
        assertTrue(subagentError.contains("agent.subagentModel"), subagentError);
    }

    @Test
    @DisplayName("请求期选择：仅生图模型被拒绝，且错误可操作")
    void runtimeSelectionRejectsImageOnlyModel() {
        Config config = configWithModels();
        ProviderManager manager = newManager(config);

        AgentExecutionContext base = manager.captureExecutionContext();
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> manager.applyModelSelection(base, new ModelSelection("draw-model", null)));
        assertTrue(error.getMessage().contains("仅生图模型"), error.getMessage());
        assertTrue(error.getMessage().contains("不能用于对话"), error.getMessage());

        // 对话模型照常可选
        assertNotNull(manager.applyModelSelection(base, new ModelSelection("text-model", null)));
    }
}
