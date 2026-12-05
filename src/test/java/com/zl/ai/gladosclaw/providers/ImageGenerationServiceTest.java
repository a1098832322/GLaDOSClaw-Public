package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ImageGenerationService 单元测试：
 * T2I/I2I 判定、模型选型（能力过滤 / 本地优先 / 指定不回退）、成本计算与失败汇总。
 */
@DisplayName("ImageGenerationService 生图服务测试")
class ImageGenerationServiceTest {

    private static ModelsConfig configWith(ModelsConfig.ModelDefinition... definitions) {
        ModelsConfig models = new ModelsConfig();
        for (ModelsConfig.ModelDefinition definition : definitions) {
            models.getDefinitions().put(definition.getModel(), definition);
        }
        return models;
    }

    private static ModelsConfig.ModelDefinition imageModel(String name, String provider,
                                                           String capability, ImageGenerationProtocol protocol) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider(provider);
        definition.setModel(name);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(List.of(capability));
        definition.setImageProtocol(protocol);
        return definition;
    }

    private static ProvidersConfig.ProviderConfig provider(String name, String apiKey, String apiBase) {
        ProvidersConfig.ProviderConfig config = new ProvidersConfig.ProviderConfig();
        config.setApiKey(apiKey);
        config.setApiBase(apiBase);
        config.setDisplayName(name);
        return config;
    }

    private static ProvidersConfig providersWith(String name, String apiKey, String apiBase) {
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider(name, provider(name, apiKey, apiBase));
        return providers;
    }

    @Test
    @DisplayName("无参考图判为文生图，带参考图判为图生图")
    void t2iI2iClassification() {
        ImageGenerationRequest t2i = new ImageGenerationRequest("a cat");
        assertFalse(t2i.isImageToImage());

        ImageGenerationRequest i2i = new ImageGenerationRequest("make it cartoon");
        i2i.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", "x")));
        assertTrue(i2i.isImageToImage());
    }

    @Test
    @DisplayName("没有可用生图模型时返回可操作的配置指引")
    void noCandidateGivesActionableError() {
        ImageGenerationService service = new ImageGenerationService(new ModelsConfig(), new ProvidersConfig());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.generate(new ImageGenerationRequest("a cat")));
        assertTrue(error.getMessage().contains("图像模型"));
    }

    @Test
    @DisplayName("按能力过滤：t2i 场景不选中只声明 i2i 的模型")
    void capabilityFiltering() {
        ModelsConfig.ModelDefinition i2iOnly = imageModel("i2i-only", "prov", "i2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ModelsConfig models = configWith(i2iOnly);
        ProvidersConfig providers = providersWith("prov", "key", "http://x");

        ImageGenerationService service = new ImageGenerationService(models, providers, (req, def, prov) -> {
            throw new AssertionError("不应该发起请求");
        });
        assertThrows(IllegalArgumentException.class, () -> service.generate(new ImageGenerationRequest("a cat")));
    }

    @Test
    @DisplayName("本地提供商（无 apiKey）优先于云端")
    void localFirstSelection() {
        ModelsConfig.ModelDefinition cloud = imageModel("cloud-model", "cloud", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ModelsConfig.ModelDefinition local = imageModel("local-model", "local", "t2i", ImageGenerationProtocol.SD_WEBUI);
        ModelsConfig models = configWith(cloud, local);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("cloud", provider("cloud", "sk-key", "https://cloud"));
        providers.addProvider("local", provider("local", "", "http://localhost:7860/sdapi/v1"));

        ImageGenerationService service = new ImageGenerationService(models, providers, (req, def, prov) ->
                new ImageGenerationResult(List.of(new ImageGenerationResult.ImageOutput("image/png", "ZmFrZQ==")),
                        def.getModel(), null));

        ImageGenerationResult result = service.generate(new ImageGenerationRequest("a cat"));
        assertEquals("local-model", result.getModelUsed());
    }

    @Test
    @DisplayName("指定模型失败时不回退其他模型（点名就如实报错）")
    void namedModelDoesNotFallback() {
        ModelsConfig.ModelDefinition local = imageModel("local-model", "local", "t2i", ImageGenerationProtocol.SD_WEBUI);
        ModelsConfig.ModelDefinition cloud = imageModel("cloud-model", "cloud", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ModelsConfig models = configWith(local, cloud);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("local", provider("local", "", "http://localhost:7860/sdapi/v1"));
        providers.addProvider("cloud", provider("cloud", "sk", "https://cloud"));

        ImageGenerationService service = new ImageGenerationService(models, providers, (req, def, prov) -> {
            assertEquals("local-model", def.getModel());
            throw new java.io.IOException("connection refused");
        });
        ImageGenerationRequest request = new ImageGenerationRequest("a cat");
        request.setModelName("local-model");
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> service.generate(request));
        assertTrue(error.getMessage().contains("connection refused"));
    }

    @Test
    @DisplayName("云端回退：本地失败后自动尝试下一个候选")
    void cloudFallbackAfterLocalFailure() {
        ModelsConfig.ModelDefinition local = imageModel("local-model", "local", "t2i", ImageGenerationProtocol.SD_WEBUI);
        ModelsConfig.ModelDefinition cloud = imageModel("cloud-model", "cloud", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ModelsConfig models = configWith(local, cloud);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("local", provider("local", "", "http://localhost:7860/sdapi/v1"));
        providers.addProvider("cloud", provider("cloud", "sk", "https://cloud"));

        ImageGenerationService service = new ImageGenerationService(models, providers, (req, def, prov) -> {
            if ("local-model".equals(def.getModel())) throw new java.io.IOException("connection refused");
            return new ImageGenerationResult(List.of(new ImageGenerationResult.ImageOutput("image/png", "ZmFrZQ==")),
                    def.getModel(), null);
        });

        ImageGenerationResult result = service.generate(new ImageGenerationRequest("a cat"));
        assertEquals("cloud-model", result.getModelUsed());
    }

    @Test
    @DisplayName("配置了单张成本时按张数计费；未配置则不返回成本")
    void costCalculation() {
        ModelsConfig.ModelDefinition priced = imageModel("priced", "prov", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        priced.setCostPerImage(0.02);
        ModelsConfig.ModelDefinition free = imageModel("free", "prov2", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("prov", provider("prov", "sk", "https://x"));
        providers.addProvider("prov2", provider("prov2", "", "http://localhost:1"));

        ImageGenerationService service = new ImageGenerationService(configWith(free, priced), providers, (req, def, prov) -> {
            int n = req.getCount() == null ? 1 : req.getCount();
            List<ImageGenerationResult.ImageOutput> images = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) images.add(new ImageGenerationResult.ImageOutput("image/png", "ZmFrZQ=="));
            return new ImageGenerationResult(images, def.getModel(), null);
        });

        ImageGenerationRequest request = new ImageGenerationRequest("a cat");
        request.setCount(3);
        request.setModelName("priced");
        ImageGenerationResult result = service.generate(request);
        assertEquals(3, result.getImages().size());
        assertEquals(0.06, result.getEstimatedCost(), 1e-9);

        // 未配置成本 → 结果不带成本
        ImageGenerationRequest freeRequest = new ImageGenerationRequest("a cat");
        freeRequest.setModelName("free");
        assertNull(service.generate(freeRequest).getEstimatedCost());
    }

    @Test
    @DisplayName("费用三态：未配单价 → 未知（不是 0）；本地提供商不要求确认，云端要求")
    void costQuoteTriState() {
        ModelsConfig.ModelDefinition priced = imageModel("priced", "prov", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        priced.setCostPerImage(0.02);
        ModelsConfig.ModelDefinition unpricedRemote = imageModel("unpriced", "prov", "t2i", ImageGenerationProtocol.OPENAI_IMAGES);
        ModelsConfig.ModelDefinition unpricedLocal = imageModel("local", "localprov", "t2i", ImageGenerationProtocol.SD_WEBUI);

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("prov", provider("prov", "sk", "https://img.example.com/v1"));
        providers.addProvider("localprov", provider("localprov", "", "http://127.0.0.1:7860"));

        ImageGenerationService service = new ImageGenerationService(
                configWith(priced, unpricedRemote, unpricedLocal), providers, (req, def, prov) -> {
                    throw new UnsupportedOperationException("本用例不应发起生图");
                });

        // 有单价 → 确定预估（单价 × 张数），不要求人工确认
        ImageGenerationRequest pricedRequest = new ImageGenerationRequest("a cat");
        pricedRequest.setModelName("priced");
        pricedRequest.setCount(3);
        CostQuote known = service.quoteCost(pricedRequest);
        assertTrue(known.isKnown());
        assertEquals(0.06, known.amount(), 1e-9);
        assertFalse(service.requiresCostConfirmation(pricedRequest));
        assertEquals(known.amount(), service.estimateCost(pricedRequest));

        // 云端未配单价 → 费用未知：金额为 null（绝不为 0），必须人工确认
        ImageGenerationRequest remoteRequest = new ImageGenerationRequest("a cat");
        remoteRequest.setModelName("unpriced");
        CostQuote unknown = service.quoteCost(remoteRequest);
        assertFalse(unknown.isKnown());
        assertNull(unknown.amount());
        assertTrue(unknown.display().contains("费用未知"));
        assertTrue(service.requiresCostConfirmation(remoteRequest));
        assertNull(service.estimateCost(remoteRequest));

        // 本机提供商（loopback）：同样未知，但没有可供不确定的账单 → 不要求逐次确认
        ImageGenerationRequest localRequest = new ImageGenerationRequest("a cat");
        localRequest.setModelName("local");
        assertFalse(service.quoteCost(localRequest).isKnown());
        assertFalse(service.requiresCostConfirmation(localRequest));

        // 选不到模型 → 未知且要求确认（fail closed）
        ImageGenerationRequest missing = new ImageGenerationRequest("a cat");
        missing.setModelName("not-configured");
        assertFalse(service.quoteCost(missing).isKnown());
        assertTrue(service.requiresCostConfirmation(missing));
    }

    @Test
    @DisplayName("loopback 判定只看字面地址，不触发 DNS")
    void loopbackDetectionIsLiteral() {
        assertTrue(ImageGenerationService.isLoopback("http://localhost:7860"));
        assertTrue(ImageGenerationService.isLoopback("http://127.0.0.1:8188/"));
        assertTrue(ImageGenerationService.isLoopback("http://127.0.0.5:1"));
        assertFalse(ImageGenerationService.isLoopback("https://img.example.com/v1"));
        assertFalse(ImageGenerationService.isLoopback("https://localhost.example.com/v1"));
        assertFalse(ImageGenerationService.isLoopback(null));
        assertFalse(ImageGenerationService.isLoopback("   "));
    }

    @Test
    @DisplayName("带遮罩时只尝试 OpenAI Images 协议候选")
    void maskFiltersToOpenAiImagesProtocol() {
        ModelsConfig.ModelDefinition google = imageModel("google-image", "prov", "i2i",
                ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT);
        ModelsConfig.ModelDefinition openAi = imageModel("openai-image", "prov", "i2i",
                ImageGenerationProtocol.OPENAI_IMAGES);
        ProvidersConfig providers = providersWith("prov", "key", "https://x");
        List<String> invoked = new java.util.ArrayList<>();
        ImageGenerationService service = new ImageGenerationService(configWith(google, openAi), providers,
                (req, def, prov) -> {
                    invoked.add(def.getModel());
                    return new ImageGenerationResult(List.of(
                            new ImageGenerationResult.ImageOutput("image/png", "ZmFrZQ==")), def.getModel(), null);
                });
        ImageGenerationRequest request = new ImageGenerationRequest("edit");
        request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", "a")));
        request.setMaskImage(ImageGenerationRequest.ImageInput.fromBase64("image/png", "b"));

        assertEquals("openai-image", service.generate(request).getModelUsed());
        assertEquals(List.of("openai-image"), invoked);
    }

    @Test
    @DisplayName("没有 OpenAI Images 协议时拒绝遮罩请求")
    void maskWithoutCompatibleProtocolFailsClosed() {
        ModelsConfig.ModelDefinition google = imageModel("google-image", "prov", "i2i",
                ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT);
        ImageGenerationService service = new ImageGenerationService(configWith(google),
                providersWith("prov", "key", "https://x"), (req, def, prov) -> {
                    throw new AssertionError("mask 不兼容时不得发请求");
                });
        ImageGenerationRequest request = new ImageGenerationRequest("edit");
        request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", "a")));
        request.setMaskImage(ImageGenerationRequest.ImageInput.fromBase64("image/png", "b"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.generate(request));
        assertTrue(error.getMessage().contains("没有兼容的图像模型"));
    }

    @Test
    @DisplayName("文本模型不参与生图选型（type 缺省 = text）")
    void textModelsExcluded() {
        ModelsConfig.ModelDefinition text = new ModelsConfig.ModelDefinition("prov", "gpt-x", 128000);
        ModelsConfig models = configWith(text);
        ProvidersConfig providers = providersWith("prov", "key", "https://x");

        ImageGenerationService service = new ImageGenerationService(models, providers, (req, def, prov) -> {
            throw new AssertionError("文本模型不应被选中");
        });
        assertThrows(IllegalArgumentException.class, () -> service.generate(new ImageGenerationRequest("a cat")));
    }
}
