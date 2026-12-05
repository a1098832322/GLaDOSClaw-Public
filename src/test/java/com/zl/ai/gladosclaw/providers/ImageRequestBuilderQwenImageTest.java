package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * QWI-01~16 单元与端到端：dashscope_mm 新版多模态协议的请求体构造、响应解析、
 * 参数校验、旧版 wanx 部分成功，以及同步端到端（loopback）。
 */
@DisplayName("阿里云百炼新版多模态协议（dashscope_mm）")
class ImageRequestBuilderQwenImageTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static ModelsConfig.ModelDefinition imageModel(String model, ImageGenerationProtocol protocol) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("p", model, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageProtocol(protocol);
        return definition;
    }

    private void servePng(String path) throws IOException {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
    }

    private void serveJson(String path, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    // ==================== 请求体构造 ====================

    @Test
    @DisplayName("T2I：input.messages[].content 仅一个 text，parameters 映射 n/size 用 * 分隔")
    void buildQwenImageBodyT2I() throws Exception {
        ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
        request.setCount(2);
        request.setSize("1024x1024");
        ObjectNode body = ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM));

        assertEquals("qwen-image-3.0", body.path("model").asText());
        var message = body.path("input").path("messages").path(0);
        assertEquals("user", message.path("role").asText());
        var content = message.path("content");
        assertEquals(1, content.size());
        assertEquals("一只猫", content.path(0).path("text").asText());
        assertEquals(2, body.path("parameters").path("n").asInt());
        assertEquals("1024*1024", body.path("parameters").path("size").asText());
    }

    @Test
    @DisplayName("I2I 多图：参考图按顺序映射为 image 节点，text 放在末尾")
    void buildQwenImageBodyI2IMultiImage() throws Exception {
        ImageGenerationRequest request = new ImageGenerationRequest("改成猫");
        request.setReferenceImages(List.of(
                ImageGenerationRequest.ImageInput.fromUrl("http://x/a.png"),
                ImageGenerationRequest.ImageInput.fromBase64("image/png", "AA==")));
        ObjectNode body = ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("qwen-image-2.1-turbo", ImageGenerationProtocol.DASHSCOPE_MM));

        var content = body.path("input").path("messages").path(0).path("content");
        assertEquals(3, content.size());
        assertEquals("http://x/a.png", content.path(0).path("image").asText());
        assertEquals("data:image/png;base64,AA==", content.path(1).path("image").asText());
        assertEquals("改成猫", content.path(2).path("text").asText());
    }

    @Test
    @DisplayName("专有参数透传：negative_prompt/prompt_extend/prompt_extend_mode/enable_thinking/seed/watermark")
    void buildQwenImageBodyPassthrough() throws Exception {
        ImageGenerationRequest request = new ImageGenerationRequest("猫");
        request.setNegativePrompt("低质量");
        request.setPromptExtend(false);
        request.setPromptExtendMode("direct");
        request.setEnableThinking(true);
        request.setSeed(42L);
        request.setWatermark(true);
        ObjectNode body = ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM));

        var parameters = body.path("parameters");
        assertEquals("低质量", parameters.path("negative_prompt").asText());
        assertFalse(parameters.path("prompt_extend").asBoolean());
        assertEquals("direct", parameters.path("prompt_extend_mode").asText());
        assertTrue(parameters.path("enable_thinking").asBoolean());
        assertEquals(42L, parameters.path("seed").asLong());
        assertTrue(parameters.path("watermark").asBoolean());
    }

    @Test
    @DisplayName("negative_prompt 对 qwen-image 2.1 不可用：不写入请求体")
    void negativePromptOmittedForQwen21() throws Exception {
        ImageGenerationRequest request = new ImageGenerationRequest("猫");
        request.setNegativePrompt("低质量");
        ObjectNode body = ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("qwen-image-2.1-turbo", ImageGenerationProtocol.DASHSCOPE_MM));
        assertFalse(body.path("parameters").has("negative_prompt"));
    }

    @Test
    @DisplayName("buildAsyncSubmitBody：dashscope_mm 走多模态体，openai_images 走 OpenAI 体")
    void buildAsyncSubmitBodyDispatch() throws Exception {
        ObjectNode qwen = ImageRequestBuilder.buildAsyncSubmitBody(
                new ImageGenerationRequest("猫"),
                imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM));
        assertTrue(qwen.path("input").isObject());
        assertFalse(qwen.has("prompt"));

        ObjectNode openai = ImageRequestBuilder.buildAsyncSubmitBody(
                new ImageGenerationRequest("猫"),
                imageModel("gpt-image-1", ImageGenerationProtocol.OPENAI_IMAGES));
        assertEquals("猫", openai.path("prompt").asText());
    }

    // ==================== 响应解析 ====================

    @Test
    @DisplayName("响应解析：choices[].message.content[] 只取 type=image，下载落本地")
    void parseQwenImageResponseFiltersTextAndDownloads() throws Exception {
        servePng("/img/ok.png");
        ObjectNode node = mapper.createObjectNode();
        ArrayNode content = node.putObject("output").putArray("choices")
                .addObject().putObject("message").putArray("content");
        content.addObject().put("type", "text").put("text", "描述");
        content.addObject().put("type", "image").put("image", base() + "/img/ok.png");

        List<ImageGenerationResult.ImageOutput> images =
                ImageRequestBuilder.parseQwenImageResponse(node, "qwen-image-3.0");
        assertEquals(1, images.size());
        assertEquals("image/png", images.get(0).getMimeType());
        assertEquals(TINY_PNG_B64, images.get(0).getBase64Data());
    }

    // ==================== 参数校验 ====================

    @Test
    @DisplayName("I2I 多图数量：qwen 3.0 ≤3、2.1 ≤10，超限抛错")
    void validateI2IReferenceCount() {
        ImageGenerationRequest request = new ImageGenerationRequest("猫");
        request.setReferenceImages(java.util.Collections.nCopies(4,
                ImageGenerationRequest.ImageInput.fromUrl("http://x/a.png")));
        IOException qwen30 = assertThrows(IOException.class, () -> ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM)));
        assertTrue(qwen30.getMessage().contains("3"), qwen30.getMessage());

        ImageGenerationRequest tooMany = new ImageGenerationRequest("猫");
        tooMany.setReferenceImages(java.util.Collections.nCopies(11,
                ImageGenerationRequest.ImageInput.fromUrl("http://x/a.png")));
        IOException qwen21 = assertThrows(IOException.class, () -> ImageRequestBuilder.buildQwenImageBody(
                tooMany, imageModel("qwen-image-2.1-turbo", ImageGenerationProtocol.DASHSCOPE_MM)));
        assertTrue(qwen21.getMessage().contains("10"), qwen21.getMessage());
    }

    @Test
    @DisplayName("wan2.6 不支持 I2I：抛错")
    void validateWan26RejectsI2I() {
        ImageGenerationRequest request = new ImageGenerationRequest("猫");
        request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromUrl("http://x/a.png")));
        IOException e = assertThrows(IOException.class, () -> ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("wan2.6-t2i", ImageGenerationProtocol.DASHSCOPE_MM)));
        assertTrue(e.getMessage().contains("仅支持文生图"), e.getMessage());
    }

    @Test
    @DisplayName("size 分组：wan2.6 尺寸越界抛错")
    void validateSizeRange() {
        ImageGenerationRequest request = new ImageGenerationRequest("猫");
        request.setSize("512x512");
        IOException e = assertThrows(IOException.class, () -> ImageRequestBuilder.buildQwenImageBody(
                request, imageModel("wan2.6-t2i", ImageGenerationProtocol.DASHSCOPE_MM)));
        assertTrue(e.getMessage().contains("1280"), e.getMessage());
    }

    // ==================== 同步端到端 ====================

    @Test
    @DisplayName("同步端到端：multimodal-generation/generation 返回 choices[]，图片下载落本地")
    void generateQwenImageSyncEndToEnd() throws Exception {
        servePng("/img/ok.png");
        serveJson("/services/aigc/multimodal-generation/generation",
                "{\"output\":{\"choices\":[{\"message\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"ok\"},"
                        + "{\"type\":\"image\",\"image\":\"" + base() + "/img/ok.png\"}]}}]}}");
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase(base());

        ImageGenerationResult result = ImageRequestBuilder.generate(
                new ImageGenerationRequest("一只猫"),
                imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM), provider);
        assertEquals(1, result.getImages().size());
        assertEquals("image/png", result.getImages().get(0).getMimeType());
    }

    // ==================== 旧版 wanx 部分成功 ====================

    @Test
    @DisplayName("旧版 wanx 部分成功：成功项取图、失败项记录，全部失败才抛错")
    void generateDashscopePartialSuccess() throws Exception {
        servePng("/img/ok.png");
        serveJson("/services/aigc/text2image/image-synthesis",
                "{\"output\":{\"task_id\":\"task-1\"}}");
        serveJson("/tasks/task-1",
                "{\"output\":{\"task_status\":\"SUCCEEDED\",\"results\":["
                        + "{\"url\":\"" + base() + "/img/ok.png\"},"
                        + "{\"code\":\"failed\",\"message\":\"生成失败\"}]}}");
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase(base());

        ImageGenerationResult result = ImageRequestBuilder.generate(
                new ImageGenerationRequest("一只猫"),
                imageModel("wan2.5-t2i-preview", ImageGenerationProtocol.DASHSCOPE), provider);
        assertEquals(1, result.getImages().size());
    }
}
