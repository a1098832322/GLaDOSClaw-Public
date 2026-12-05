package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.VideoGenerationProtocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * VideoGenerationService 接入声明式 VIDEO 集成（WT-01）：清单追加（配置模型 + 集成）、
 * 点名直连、resolvePlan/estimateCost 对集成返回未知、未点名不进入自动选型。
 */
@DisplayName("视频服务接入声明式集成")
class VideoGenerationServiceMediaIntegrationTest {

    private static final String CONFIGURED = "configured-video";
    private static final String INTEGRATION = "integration-video";

    static class FakeBridge implements MediaGenerationBridge {
        int generateCalls;
        String lastModel;
        VideoGenerationResult result = new VideoGenerationResult(
                List.of(new VideoGenerationResult.VideoOutput("video/mp4", "ZmFrZQ==")),
                INTEGRATION, null);

        @Override public List<ImageGenerationService.ImageModelInfo> listImageModels() {
            return List.of();
        }

        @Override
        public List<VideoGenerationService.VideoModelInfo> listVideoModels() {
            return List.of(new VideoGenerationService.VideoModelInfo(
                    INTEGRATION, "集成视频", "集成视频",
                    List.of("t2v", "i2v", "r2v", "video_edit"),
                    "declarative", null, true, true));
        }

        @Override public boolean supportsImageModel(String modelName) { return false; }
        @Override public boolean supportsVideoModel(String modelName) {
            return INTEGRATION.equals(modelName);
        }
        @Override public boolean isAsyncImageModel(String modelName) { return false; }
        @Override public boolean isAsyncVideoModel(String modelName) {
            return INTEGRATION.equals(modelName);
        }
        @Override public ImageGenerationResult generateImage(String modelName,
                                                             ImageGenerationRequest request) {
            throw new AssertionError("视频服务不应调用生图集成");
        }

        @Override
        public VideoGenerationResult generateVideo(String modelName, VideoGenerationRequest request) {
            generateCalls++;
            lastModel = modelName;
            return result;
        }
    }

    private static ModelsConfig modelsWithConfiguredVideo() {
        ModelsConfig models = new ModelsConfig();
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider("p");
        definition.setModel("upstream-video-model");
        definition.setType(ModelsConfig.ModelDefinition.TYPE_VIDEO);
        definition.setVideoCapabilities(List.of("t2v"));
        definition.setVideoProtocol(VideoGenerationProtocol.DASHSCOPE_VIDEO);
        models.getDefinitions().put(CONFIGURED, definition);
        return models;
    }

    private static ProvidersConfig providers() {
        ProvidersConfig providers = new ProvidersConfig();
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("sk-test");
        provider.setApiBase("https://video.example.com");
        providers.addProvider("p", provider);
        return providers;
    }

    private static VideoGenerationService service(FakeBridge bridge) {
        VideoGenerationService service = new VideoGenerationService(modelsWithConfiguredVideo(),
                providers(), (spec, body, request, token, listener) -> {
                    throw new AssertionError("点名集成时不得回退到配置模型");
                });
        service.setMediaGenerationBridge(bridge);
        return service;
    }

    @Test
    @DisplayName("listVideoModels 追加集成并保留配置模型口径")
    void listAppendsIntegration() {
        List<VideoGenerationService.VideoModelInfo> models = service(new FakeBridge()).listVideoModels();
        assertEquals(2, models.size());
        assertEquals(CONFIGURED, models.get(0).name());
        VideoGenerationService.VideoModelInfo integration = models.get(1);
        assertEquals(INTEGRATION, integration.name());
        assertEquals("declarative", integration.protocol());
        assertNull(integration.costPerSecond());
        assertTrue(integration.async());
        assertTrue(integration.authorized());
        assertTrue(integration.capabilities().contains("i2v"));
    }

    @Test
    @DisplayName("点名集成：resolvePlan 返回 id、estimateCost 为 null、执行走 bridge")
    void namedIntegrationUsesBridge() {
        FakeBridge bridge = new FakeBridge();
        VideoGenerationService service = service(bridge);
        VideoGenerationRequest request = new VideoGenerationRequest("一只猫在奔跑");
        request.setModelName(INTEGRATION);

        VideoGenerationService.VideoExecutionPlan plan = service.resolvePlan(request);
        assertEquals(INTEGRATION, plan.modelName());
        assertNull(plan.violation());
        assertNull(service.estimateCost(request), "集成成本未知，必须返回 null 让工具确认");

        VideoGenerationResult result = service.generate(request);
        assertEquals(1, bridge.generateCalls);
        assertEquals(INTEGRATION, bridge.lastModel);
        assertEquals(INTEGRATION, result.getModelUsed());
        assertNull(result.getEstimatedCost());
        assertEquals(1, result.getVideos().size());
    }

    @Test
    @DisplayName("未点名时集成不参与自动选型")
    void unnamedRequestIgnoresIntegration() {
        FakeBridge bridge = new FakeBridge();
        VideoGenerationService service = service(bridge);
        VideoGenerationRequest request = new VideoGenerationRequest("一只猫在奔跑");

        VideoGenerationService.VideoExecutionPlan plan = service.resolvePlan(request);
        assertEquals(CONFIGURED, plan.modelName(), "自动选型只使用配置模型");
        assertEquals(0, bridge.generateCalls);
    }

    @Test
    @DisplayName("集成失败抛 IllegalStateException 且不换模型")
    void failureDoesNotFallBack() {
        FakeBridge bridge = new FakeBridge() {
            @Override
            public VideoGenerationResult generateVideo(String modelName,
                                                       VideoGenerationRequest request) {
                generateCalls++;
                throw new IllegalStateException("上游超时");
            }
        };
        VideoGenerationRequest request = new VideoGenerationRequest("一只猫在奔跑");
        request.setModelName(INTEGRATION);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service(bridge).generate(request));
        assertTrue(error.getMessage().contains(INTEGRATION), error.getMessage());
        assertTrue(error.getMessage().contains("上游超时"), error.getMessage());
        assertEquals(1, bridge.generateCalls);
    }

    @Test
    @DisplayName("未点名且没有配置视频模型时不会因为有集成而成功")
    void noConfiguredModelsStillFailsWithoutName() {
        FakeBridge bridge = new FakeBridge();
        VideoGenerationService service = new VideoGenerationService(new ModelsConfig(),
                new ProvidersConfig(),
                (spec, body, request, token, listener) -> {
                    throw new AssertionError("不应执行");
                });
        service.setMediaGenerationBridge(bridge);

        assertThrows(IllegalArgumentException.class,
                () -> service.generate(new VideoGenerationRequest("一只猫在奔跑")));
        assertEquals(0, bridge.generateCalls);
        assertFalse(service.listVideoModels().isEmpty(), "清单仍应展示可点名的集成");
    }
}
