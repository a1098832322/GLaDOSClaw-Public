package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ImageGenerationService 接入声明式 IMAGE 集成（WT-01）：清单追加、点名直连、
 * 未点名不参与自动选型、费用未知必须人工确认、mask 明确拒绝。
 */
@DisplayName("生图服务接入声明式集成")
class ImageGenerationServiceMediaIntegrationTest {

    private static final String MODEL = "integration-image";

    static final class FakeBridge implements MediaGenerationBridge {
        boolean supports = true;
        boolean async;
        int generateCalls;
        String lastModel;
        ImageGenerationRequest lastRequest;
        RuntimeException failure;
        ImageGenerationResult result = new ImageGenerationResult(
                List.of(new ImageGenerationResult.ImageOutput("image/png", "ZmFrZQ==")),
                MODEL, null);

        @Override
        public List<ImageGenerationService.ImageModelInfo> listImageModels() {
            return supports ? List.of(new ImageGenerationService.ImageModelInfo(
                    MODEL, "集成生图", "集成生图", List.of("t2i", "i2i"),
                    "declarative", null, async, true)) : List.of();
        }

        @Override
        public List<VideoGenerationService.VideoModelInfo> listVideoModels() {
            return List.of();
        }

        @Override public boolean supportsImageModel(String modelName) {
            return supports && MODEL.equals(modelName);
        }

        @Override public boolean supportsVideoModel(String modelName) { return false; }
        @Override public boolean isAsyncImageModel(String modelName) { return async; }
        @Override public boolean isAsyncVideoModel(String modelName) { return false; }

        @Override
        public ImageGenerationResult generateImage(String modelName, ImageGenerationRequest request) {
            generateCalls++;
            lastModel = modelName;
            lastRequest = request;
            if (failure != null) throw failure;
            return result;
        }

        @Override
        public VideoGenerationResult generateVideo(String modelName, VideoGenerationRequest request) {
            throw new AssertionError("生图服务不应调用视频集成");
        }
    }

    private static ImageGenerationService service(FakeBridge bridge) {
        ImageGenerationService service = new ImageGenerationService(
                new ModelsConfig(), new ProvidersConfig(),
                (request, definition, provider) -> {
                    throw new AssertionError("点名集成时不得回退到配置模型");
                });
        service.setMediaGenerationBridge(bridge);
        return service;
    }

    @Test
    @DisplayName("listImageModels 在配置模型之后追加集成")
    void listAppendsIntegrations() {
        FakeBridge bridge = new FakeBridge();
        List<ImageGenerationService.ImageModelInfo> models = service(bridge).listImageModels();
        assertEquals(1, models.size());
        assertEquals(MODEL, models.get(0).name());
        assertEquals("declarative", models.get(0).protocol());
        assertNull(models.get(0).costPerImage());
        assertTrue(models.get(0).authorized());
    }

    @Test
    @DisplayName("点名集成直连 bridge，modelUsed=集成 id、成本=null")
    void namedModelGoesToBridge() {
        FakeBridge bridge = new FakeBridge();
        ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
        request.setModelName(MODEL);

        ImageGenerationResult result = service(bridge).generate(request);

        assertEquals(1, bridge.generateCalls);
        assertEquals(MODEL, bridge.lastModel);
        assertEquals(MODEL, result.getModelUsed());
        assertNull(result.getEstimatedCost(), "集成未声明价格，成本必须未知");
        assertEquals(1, result.getImages().size());
    }

    @Test
    @DisplayName("未点名时集成不参与自动选型，也不触达 bridge")
    void unnamedRequestDoesNotUseIntegration() {
        FakeBridge bridge = new FakeBridge();
        ImageGenerationService service = service(bridge);
        assertThrows(IllegalArgumentException.class,
                () -> service.generate(new ImageGenerationRequest("一只猫")));
        assertEquals(0, bridge.generateCalls);
    }

    @Test
    @DisplayName("集成报价未知，必须人工确认")
    void integrationCostIsUnknownAndNeedsConfirmation() {
        FakeBridge bridge = new FakeBridge();
        ImageGenerationService service = service(bridge);
        ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
        request.setModelName(MODEL);

        CostQuote quote = service.quoteCost(request);
        assertFalse(quote.isKnown());
        assertNull(quote.amount());
        assertTrue(quote.note().contains(MODEL), quote.note());
        assertTrue(service.requiresCostConfirmation(request));
    }

    @Test
    @DisplayName("resolvePlan 返回集成 id 与 poll 决定的异步标记")
    void resolvePlanUsesIntegrationAsyncFlag() {
        FakeBridge bridge = new FakeBridge();
        bridge.async = true;
        ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
        request.setModelName(MODEL);

        ImageGenerationService.ImageExecutionPlan plan = service(bridge).resolvePlan(request);
        assertEquals(MODEL, plan.modelName());
        assertTrue(plan.async());
        assertNull(plan.violation());
    }

    @Test
    @DisplayName("集成拒绝 mask 编辑，不发起请求")
    void maskIsRejected() {
        FakeBridge bridge = new FakeBridge();
        ImageGenerationRequest request = new ImageGenerationRequest("改图");
        request.setModelName(MODEL);
        request.setMaskImage(ImageGenerationRequest.ImageInput.fromBase64("image/png", "ZmFrZQ=="));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service(bridge).generate(request));
        assertTrue(error.getMessage().contains("mask"), error.getMessage());
        assertEquals(0, bridge.generateCalls);
    }

    @Test
    @DisplayName("集成失败抛 IllegalStateException 且不换模型")
    void integrationFailureDoesNotFallBack() {
        FakeBridge bridge = new FakeBridge();
        bridge.failure = new RuntimeException("上游 500");
        ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
        request.setModelName(MODEL);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service(bridge).generate(request));
        assertTrue(error.getMessage().contains(MODEL), error.getMessage());
        assertTrue(error.getMessage().contains("上游 500"), error.getMessage());
        assertEquals(1, bridge.generateCalls);
    }
}
