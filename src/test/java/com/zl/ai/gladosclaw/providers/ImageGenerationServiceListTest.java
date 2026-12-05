package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ImageGenerationService#listImageModels 单元测试：
 * 过滤口径（图像模型 + 生图协议 + provider 有 apiBase）、能力/成本/异步/授权标记与本地优先排序。
 */
@DisplayName("生图模型清单（listImageModels）")
class ImageGenerationServiceListTest {

    private static ModelsConfig.ModelDefinition imageModel(String name, String provider,
                                                           List<String> capabilities,
                                                           ImageGenerationProtocol protocol, String type) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider(provider);
        definition.setModel(name);
        definition.setType(type);
        definition.setImageCapabilities(capabilities);
        definition.setImageProtocol(protocol);
        return definition;
    }

    private static ProvidersConfig.ProviderConfig provider(String apiKey, String apiBase) {
        ProvidersConfig.ProviderConfig config = new ProvidersConfig.ProviderConfig();
        config.setApiKey(apiKey);
        config.setApiBase(apiBase);
        return config;
    }

    private static ImageGenerationService service(ModelsConfig models, ProvidersConfig providers) {
        return new ImageGenerationService(models, providers, (req, def, prov) -> {
            throw new AssertionError("清单查询不得发起生图请求");
        });
    }

    @Test
    @DisplayName("只列出：图像模型 + 配置生图协议 + provider 有 apiBase")
    void filtersNonImageOrUnconfigured() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("t2i-model", imageModel("t2i-model", "p",
                List.of("t2i"), ImageGenerationProtocol.OPENAI_IMAGES, ModelsConfig.ModelDefinition.TYPE_IMAGE));
        // 协议 NONE：不可用
        models.getDefinitions().put("no-protocol", imageModel("no-protocol", "p",
                List.of("t2i"), ImageGenerationProtocol.NONE, ModelsConfig.ModelDefinition.TYPE_IMAGE));
        // 无 apiBase 的 provider：排除
        models.getDefinitions().put("no-base", imageModel("no-base", "empty",
                List.of("t2i"), ImageGenerationProtocol.OPENAI_IMAGES, ModelsConfig.ModelDefinition.TYPE_IMAGE));
        // 文本模型：排除
        models.getDefinitions().put("text-model", new ModelsConfig.ModelDefinition("p", "text-model", 128000));

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider("sk", "https://x"));
        providers.addProvider("empty", provider("sk", ""));

        List<ImageGenerationService.ImageModelInfo> list = service(models, providers).listImageModels();
        assertEquals(1, list.size());
        assertEquals("t2i-model", list.get(0).name());
    }

    @Test
    @DisplayName("能力全量列出（不按 t2i/i2i 过滤），并标记协议/成本/异步/授权")
    void exposesFullCapabilitiesAndFlags() {
        ModelsConfig models = new ModelsConfig();
        ModelsConfig.ModelDefinition dual = imageModel("dual", "cloud",
                List.of("t2i", "i2i"), ImageGenerationProtocol.OPENAI_IMAGES,
                ModelsConfig.ModelDefinition.TYPE_MULTIMODAL);
        dual.setCostPerImage(0.02);
        models.getDefinitions().put("dual", dual);

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("cloud", provider("sk-key", "https://cloud"));

        List<ImageGenerationService.ImageModelInfo> list = service(models, providers).listImageModels();
        assertEquals(1, list.size());
        ImageGenerationService.ImageModelInfo info = list.get(0);
        assertTrue(info.capabilities().contains("t2i"));
        assertTrue(info.capabilities().contains("i2i"), "清单必须展示全部能力，不按操作过滤");
        assertEquals("openai_images", info.protocol());
        assertEquals(0.02, info.costPerImage(), 1e-9);
        assertFalse(info.async());
        assertTrue(info.authorized());
    }

    @Test
    @DisplayName("本地（无 apiKey）优先排序，云端随后")
    void localFirstOrdering() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("cloud-model", imageModel("cloud-model", "cloud",
                List.of("t2i"), ImageGenerationProtocol.OPENAI_IMAGES, ModelsConfig.ModelDefinition.TYPE_IMAGE));
        models.getDefinitions().put("local-model", imageModel("local-model", "local",
                List.of("t2i"), ImageGenerationProtocol.SD_WEBUI, ModelsConfig.ModelDefinition.TYPE_IMAGE));

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("cloud", provider("sk-key", "https://cloud"));
        providers.addProvider("local", provider("", "http://localhost:7860/sdapi/v1"));

        List<ImageGenerationService.ImageModelInfo> list = service(models, providers).listImageModels();
        assertEquals(List.of("local-model", "cloud-model"),
                list.stream().map(ImageGenerationService.ImageModelInfo::name).toList());
    }

    @Test
    @DisplayName("无成本配置时 costPerImage 为 null；本地服务无 apiKey 仍视为可用")
    void costNullWhenNotConfigured() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("free", imageModel("free", "local",
                List.of("t2i"), ImageGenerationProtocol.SD_WEBUI, ModelsConfig.ModelDefinition.TYPE_IMAGE));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("local", provider("", "http://localhost:1"));

        ImageGenerationService.ImageModelInfo info = service(models, providers).listImageModels().get(0);
        assertNull(info.costPerImage());
        assertTrue(info.authorized(), "本地服务无 apiKey 也应视为可用");
    }
}
