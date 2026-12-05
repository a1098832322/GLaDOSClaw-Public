package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 专家模型/Provider 契约（验收 §3 P1 / 关闭门禁 3）。
 *
 * <p>契约：专家的 model 必须引用一个已登记模型，由模型定义唯一决定 Provider；
 * 专家的 provider 字段只作一致性声明。未知模型、Provider 不匹配、Provider 未配置/
 * 未授权都必须明确报错，不得静默改用全局默认。</p>
 */
@DisplayName("专家模型契约测试")
class ExpertModelContractTest {

    @TempDir
    Path tempDir;

    private ExpertIdentityService service(Config config) {
        ExpertIdentityService service = new ExpertIdentityService(
                new SessionManager(tempDir.resolve("sessions").toString()), config);
        service.setAgentRegistry(new AgentRegistry(tempDir.resolve("agents").toString()));
        return service;
    }

    /** 登记一个模型：provider + model 都填好，provider 已授权。 */
    private static void registerModel(Config config, String name, String provider) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider(provider);
        definition.setModel(name + "-upstream");
        config.getModels().getDefinitions().put(name, definition);
        if (config.getProviders().getByName(provider) == null) {
            ProvidersConfig.ProviderConfig providerConfig = new ProvidersConfig.ProviderConfig();
            providerConfig.setApiKey("test-key");
            providerConfig.setApiBase("http://127.0.0.1:1");
            config.getProviders().addProvider(provider, providerConfig);
        }
    }

    private static Config baseConfig() {
        Config config = new Config();
        config.getAgent().setModel("default-model");
        config.getAgent().setProvider("p-default");
        registerModel(config, "default-model", "p-default");
        registerModel(config, "expert-model", "p-expert");
        return config;
    }

    private static AgentDefinition expert(String provider, String model) {
        return AgentDefinition.builder("sec", "安全专家", "你是安全专家。")
                .description("测试专家").provider(provider).model(model)
                .status("idle").allowedTools(java.util.List.of("read_file")).build();
    }

    // ==================== 校验规则 ====================

    @Test
    @DisplayName("模型与 Provider 一致时校验通过")
    void matchingProviderAndModelPasses() {
        assertNull(service(baseConfig()).modelBindingError(expert("p-expert", "expert-model")));
    }

    @Test
    @DisplayName("只声明 Provider、没有模型时明确报错（Provider-only 行为已定义）")
    void providerOnlyIsRejected() {
        String error = service(baseConfig()).modelBindingError(expert("p-expert", ""));

        assertNotNull(error);
        assertTrue(error.contains("只配置了提供商"), error);
        assertTrue(error.contains("p-expert"), error);
    }

    @Test
    @DisplayName("模型未登记时明确报错")
    void unknownModelIsRejected() {
        String error = service(baseConfig()).modelBindingError(expert("p-expert", "not-registered"));

        assertNotNull(error);
        assertTrue(error.contains("未登记"), error);
        assertTrue(error.contains("not-registered"), error);
    }

    @Test
    @DisplayName("专家声明的 Provider 与模型定义不一致时报错（不静默按模型定义路由）")
    void providerMismatchIsRejected() {
        String error = service(baseConfig()).modelBindingError(expert("p-other", "expert-model"));

        assertNotNull(error);
        assertTrue(error.contains("不一致"), error);
        assertTrue(error.contains("p-other"), error);
        assertTrue(error.contains("p-expert"), error);
    }

    @Test
    @DisplayName("模型定义的 Provider 未配置或未授权时报错")
    void unconfiguredProviderIsRejected() {
        Config config = baseConfig();
        config.getProviders().removeProvider("p-expert");

        String error = service(config).modelBindingError(expert("p-expert", "expert-model"));

        assertNotNull(error);
        assertTrue(error.contains("未配置或未授权"), error);
    }

    @Test
    @DisplayName("模型定义不完整时报错")
    void incompleteModelDefinitionIsRejected() {
        Config config = baseConfig();
        config.getModels().getDefinitions().put("broken-model", new ModelsConfig.ModelDefinition());

        String error = service(config).modelBindingError(expert("", "broken-model"));

        assertNotNull(error);
        assertTrue(error.contains("定义不完整"), error);
    }

    @Test
    @DisplayName("模型与 Provider 都留空表示沿用全局默认，校验通过")
    void blankModelAndProviderFallsBackToGlobalDefault() {
        assertNull(service(baseConfig()).modelBindingError(expert("", "")));
        assertNull(service(baseConfig()).modelBindingError(expert(null, null)));
    }

    // ==================== 实际生效绑定 ====================

    @Test
    @DisplayName("生效绑定：专家模型由模型定义决定 Provider，并标注来源")
    void effectiveBindingFollowsModelDefinition() {
        ExpertIdentityService service = service(baseConfig());
        var view = new ExpertIdentityService.ExpertView("sec", "安全专家", "", "prompt",
                "1", "p-expert", "expert-model", java.util.List.of("read_file"));

        var effective = service.effectiveBinding(view);

        assertEquals("expert-model", effective.model());
        assertEquals("p-expert", effective.provider());
        assertEquals("expert", effective.source());
    }

    @Test
    @DisplayName("生效绑定：专家没有指定模型时沿用全局默认并标注来源")
    void effectiveBindingFallsBackToGlobalDefault() {
        ExpertIdentityService service = service(baseConfig());
        var view = new ExpertIdentityService.ExpertView("sec", "安全专家", "", "prompt",
                "1", "", "", java.util.List.of());

        var effective = service.effectiveBinding(view);

        assertEquals("default-model", effective.model());
        assertEquals("p-default", effective.provider());
        assertEquals("global-default", effective.source());
    }
}
