package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.VisionModelRouter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 识图模型独立路由解析（VRT-04/05/06）。
 *
 * <p>回归背景：{@code d5e937c} 曾让识图回退借用主对话 Provider，出现
 * 「GPT 端点 + DeepSeek 识图模型名」的 503 串路由。本测试锁定：登记名 →
 * 模型定义 → 该模型自己的 Provider + 实际模型 ID，缺一环即人话失败，绝不兜底回主 Provider。</p>
 */
@DisplayName("识图模型独立路由解析")
class ProviderManagerVisionRouteTest {

    @TempDir
    Path tempDir;

    private Config config;

    private ProviderManager newManager() {
        config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getAgent().setModel("main-model");
        config.getAgent().setVisionModel("deepseek-vision");
        ProvidersConfig.ProviderConfig p1 = new ProvidersConfig.ProviderConfig();
        p1.setApiKey("sk-main");
        p1.setApiBase("https://gpt.example.com/v1");
        config.getProviders().addProvider("gpt", p1);
        ProvidersConfig.ProviderConfig p2 = new ProvidersConfig.ProviderConfig();
        p2.setApiKey("sk-deepseek");
        p2.setApiBase("https://deepseek.example.com/v1");
        config.getProviders().addProvider("deepseek", p2);
        return new ProviderManager(config, new ContextBuilder(tempDir.toString()), new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                tempDir.toString());
    }

    private void addDefinition(String name, String provider, String upstreamModel) {
        ModelsConfig.ModelDefinition def =
                new ModelsConfig.ModelDefinition(provider, upstreamModel, 128000);
        config.getModels().getDefinitions().put(name, def);
    }

    @Test
    @DisplayName("登记名 → 该模型自己的 Provider + 实际模型 ID（登记名 ≠ 实际 ID）")
    void resolve_byDefinitionName_returnsOwnProviderAndActualId() {
        ProviderManager manager = newManager();
        addDefinition("deepseek-vision", "deepseek", "official-deepseek-v4-flash");

        VisionModelRouter.VisionRoute route = manager.resolve("deepseek-vision");

        assertEquals("deepseek-vision", route.definitionName());
        assertEquals("official-deepseek-v4-flash", route.actualModelId());
        assertEquals("deepseek", route.provider().getName());
    }

    @Test
    @DisplayName("登记名未登记 → 人话失败，不模糊回退")
    void resolve_missingDefinition_failsReadable() {
        ProviderManager manager = newManager();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> manager.resolve("no-such-vision"));
        assertEquals(true, e.getMessage().contains("未在模型管理登记"));
    }

    @Test
    @DisplayName("识图模型的提供商未配置 → 人话失败，不换主 Provider 兜底")
    void resolve_providerUnconfigured_failsReadable() {
        ProviderManager manager = newManager();
        addDefinition("deepseek-vision", "ghost-provider", "official-deepseek-v4-flash");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> manager.resolve("deepseek-vision"));
        assertEquals(true, e.getMessage().contains("提供商未配置"));
    }

    @Test
    @DisplayName("识图模型被配成仅生图模型 → 人话失败，不发起调用")
    void resolve_imageOnlyModel_failsReadable() {
        ProviderManager manager = newManager();
        ModelsConfig.ModelDefinition def =
                new ModelsConfig.ModelDefinition("deepseek", "seedream-x", 128000);
        def.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        config.getModels().getDefinitions().put("deepseek-vision", def);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> manager.resolve("deepseek-vision"));
        assertEquals(true, e.getMessage().contains("仅生图模型"));
    }

    @Test
    @DisplayName("缓存生命周期：同 Provider 名复用实例；热重载（setProvider）后失效重建")
    void visionProviderCache_invalidatedOnHotReload() {
        ProviderManager manager = newManager();
        addDefinition("deepseek-vision", "deepseek", "official-deepseek-v4-flash");
        addDefinition("main-model", "gpt", "gpt-6.1-sol");

        VisionModelRouter.VisionRoute first = manager.resolve("deepseek-vision");
        VisionModelRouter.VisionRoute second = manager.resolve("deepseek-vision");
        assertSame(first.provider(), second.provider(), "同 Provider 名应复用缓存实例");

        // 热重载：setProvider 清空全部 Provider 缓存（VRT-05 统一失效点）
        LLMProvider newMain = new HTTPProvider("sk-main", "https://gpt.example.com/v1", "gpt", 30);
        manager.setProvider(newMain);

        VisionModelRouter.VisionRoute rebuilt = manager.resolve("deepseek-vision");
        assertNotSame(first.provider(), rebuilt.provider(), "热重载后不得复用已关闭的旧实例");
        assertEquals("official-deepseek-v4-flash", rebuilt.actualModelId());
    }
}
