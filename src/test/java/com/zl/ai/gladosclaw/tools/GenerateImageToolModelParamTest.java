package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * generate_image 工具的点名能力（需求：AI 可查询已配置生图模型并指定模型）：
 * 描述动态注入清单、model 参数存在、点名解析（命中/未命中/兜底/自动）。
 */
@DisplayName("generate_image 点名模型能力")
class GenerateImageToolModelParamTest {

    private static ImageGenerationService.ImageModelInfo model(String name, String provider, String... caps) {
        return new ImageGenerationService.ImageModelInfo(name, name, provider,
                List.of(caps), "openai_images", null, false, true);
    }

    /** 桩服务：只提供清单读取，绝无真实生图（ProtocolExecutor 是包内可见，测试改用 mock）。 */
    private static ImageGenerationService serviceWith(ImageGenerationService.ImageModelInfo... models) {
        ImageGenerationService service = mock(ImageGenerationService.class);
        when(service.listImageModels()).thenReturn(List.of(models));
        return service;
    }

    /** description()/parameters() 不触碰 config/guard/store/router，可传 null。 */
    private static GenerateImageTool toolWith(ImageGenerationService service) {
        return new GenerateImageTool(null, null, service, null, null);
    }

    @Test
    @DisplayName("描述动态注入当前已配置的生图模型清单")
    void descriptionListsConfiguredModels() {
        GenerateImageTool tool = toolWith(serviceWith(
                model("seedream-5.0", "volcengine", "t2i", "i2i"),
                model("gpt-image-1", "openai", "t2i", "i2i")));
        String desc = tool.description();
        assertTrue(desc.contains("当前已配置的生图模型"), desc);
        assertTrue(desc.contains("seedream-5.0"), desc);
        assertTrue(desc.contains("gpt-image-1"), desc);
        assertTrue(desc.contains("文生图"), desc);
    }

    @Test
    @DisplayName("没有可用生图模型时给出配置指引")
    void descriptionWithoutModels() {
        assertTrue(toolWith(serviceWith()).description().contains("没有可用的生图模型"));
    }

    @Test
    @DisplayName("无法读取清单时降级为自动选型提示，不影响工具可用")
    void descriptionDegradesWhenCatalogUnavailable() {
        ImageGenerationService broken = mock(ImageGenerationService.class);
        when(broken.listImageModels()).thenThrow(new IllegalStateException("boom"));
        String desc = toolWith(broken).description();
        assertTrue(desc.contains("生成或修改图片"), desc);
        assertTrue(desc.contains("自动选型"), desc);
    }

    @Test
    @DisplayName("参数声明里包含可选的 model")
    @SuppressWarnings("unchecked")
    void parametersIncludeModel() {
        GenerateImageTool tool = toolWith(serviceWith(model("m1", "p", "t2i")));
        Map<String, Object> params = tool.parameters();
        Map<String, Object> properties = (Map<String, Object>) params.get("properties");
        assertTrue(properties.containsKey("model"), "generate_image 必须暴露 model 参数");
        assertEquals(List.of("prompt"), params.get("required"), "model 为可选，不能进 required");
    }

    @Test
    @DisplayName("点名解析：命中即透传")
    void resolveHitsConfiguredModel() {
        assertEquals("m1", GenerateImageTool.resolveImageModel("m1", null, List.of("m1", "m2")));
    }

    @Test
    @DisplayName("点名解析：显式 model 优先于会话级 preferred")
    void explicitWinsOverPreferred() {
        assertEquals("m2", GenerateImageTool.resolveImageModel("m2", "m1", List.of("m1", "m2")));
    }

    @Test
    @DisplayName("点名解析：未显式时回落到 preferred")
    void preferredFallback() {
        assertEquals("m1", GenerateImageTool.resolveImageModel(null, "m1", List.of("m1")));
    }

    @Test
    @DisplayName("点名解析：两者都空则走自动选型（返回 null）")
    void blankMeansAutoSelection() {
        assertNull(GenerateImageTool.resolveImageModel(null, null, List.of("m1")));
        assertNull(GenerateImageTool.resolveImageModel("  ", "  ", List.of("m1")));
    }

    @Test
    @DisplayName("点名解析：未配置的模型名给出可读错误并列出可用模型")
    void unknownNameFailsReadable() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> GenerateImageTool.resolveImageModel("ghost", null, List.of("m1", "m2")));
        assertTrue(error.getMessage().contains("ghost"), error.getMessage());
        assertTrue(error.getMessage().contains("m1"), error.getMessage());
        assertTrue(error.getMessage().contains("m2"), error.getMessage());
    }
}
