package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生图协议线上报文契约（通用生图架构 Phase 2 §4.2）。
 *
 * <p>本测试是协议适配器重构的<b>逐字节安全网</b>：它对 7 个协议分别起一个本地
 * HttpServer 桩，断言实际发出的 method / path / header / body 字段。适配器迁移
 * 前后该测试不得有任何改动——一旦报文漂移，这里先红。</p>
 *
 * <p>期望值来源为重构前的 {@code ImageRequestBuilder} 实现（行号见各断言注释），
 * 并参考 Phase 0 协议差异矩阵。</p>
 */
@DisplayName("生图协议线上报文契约")
class ImageProtocolContractTest {

    /** 1×1 真实 PNG：下载型路径会做格式嗅探，必须给真图。 */
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
    private static final byte[] TINY_PNG = Base64.getDecoder().decode(TINY_PNG_B64);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String base;
    private String apiBase;
    private final List<Captured> requests = new CopyOnWriteArrayList<>();

    /** 一次被捕获的请求。 */
    private record Captured(String method, String path, String query,
                            Map<String, String> headers, byte[] body, String contentType) {

        String header(String name) {
            return headers.get(name);
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() throws IOException {
            return MAPPER.readTree(body);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        requests.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::route);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        apiBase = base + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    // ==================== 桩 ====================

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((key, values) ->
                headers.put(key, values.isEmpty() ? "" : values.get(0)));
        String contentType = headers.get("Content-Type");
        byte[] body = exchange.getRequestBody().readAllBytes();
        requests.add(new Captured(exchange.getRequestMethod(), path, query, headers, body, contentType));

        switch (path) {
            case "/v1/images/generations", "/v1/images/edits" ->
                    respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
            case "/v1/services/aigc/text2image/image-synthesis",
                 "/v1/services/aigc/image2image/image-synthesis" ->
                    respond(exchange, 200, "{\"output\":{\"task_id\":\"t1\"}}");
            case "/v1/tasks/t1" -> respond(exchange, 200, "{\"output\":{\"task_status\":\"SUCCEEDED\","
                    + "\"results\":[{\"url\":\"" + apiBase + "/img/1.png\"}]}}");
            case "/v1/services/aigc/multimodal-generation/generation" ->
                    respond(exchange, 200, "{\"output\":{\"choices\":[{\"message\":{\"content\":["
                            + "{\"type\":\"image\",\"image\":\"" + apiBase + "/img/1.png\"}]}}]},"
                            + "\"usage\":{\"image_count\":1,\"total_tokens\":10}}");
            case "/v1/img/1.png" -> respondBytes(exchange, 200, "image/png", TINY_PNG);
            case "/v1/txt2img", "/v1/img2img" -> respond(exchange, 200, "{\"images\":[\"" + TINY_PNG_B64 + "\"]}");
            case "/v1/object_info/CheckpointLoaderSimple" -> respond(exchange, 200,
                    "{\"CheckpointLoaderSimple\":{\"input\":{\"required\":"
                            + "{\"ckpt_name\":[[\"ckpt.safetensors\"]]}}}}");
            case "/v1/upload/image" -> respond(exchange, 200, "{\"name\":\"reference.png\"}");
            case "/v1/prompt" -> respond(exchange, 200, "{\"prompt_id\":\"p1\"}");
            case "/v1/history/p1" -> respond(exchange, 200, "{\"p1\":{\"outputs\":[{\"images\":["
                    + "{\"filename\":\"gladosclaw_00001_.png\",\"subfolder\":\"\",\"type\":\"output\"}]}]}}");
            case "/v1/view" -> respondBytes(exchange, 200, "image/png", TINY_PNG);
            default -> {
                if (path.startsWith("/v1/models/") && path.endsWith(":generateContent")) {
                    respond(exchange, 200, "{\"candidates\":[{\"content\":{\"parts\":["
                            + "{\"inline_data\":{\"mime_type\":\"image/png\",\"data\":\"" + TINY_PNG_B64 + "\"}}]}}]}");
                } else {
                    respond(exchange, 404, "{\"error\":{\"message\":\"unexpected " + path + "\"}}");
                }
            }
        }
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        respondBytes(exchange, status, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void respondBytes(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private Captured requestTo(String path) {
        return requests.stream().filter(r -> path.equals(r.path())).findFirst()
                .orElseThrow(() -> new AssertionError("未收到请求 " + path + "，实际：" + requests.stream()
                        .map(Captured::path).toList()));
    }

    private Captured onlyRequest() {
        assertEquals(1, requests.size(), "期望恰好一个请求，实际："
                + requests.stream().map(Captured::path).toList());
        return requests.get(0);
    }

    // ==================== 夹具 ====================

    private ProvidersConfig.ProviderConfig provider() {
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase(apiBase);
        provider.setApiKey("sk-test");
        return provider;
    }

    private static ModelsConfig.ModelDefinition model(String name, ImageGenerationProtocol protocol) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("p", name, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(new ArrayList<>(List.of("t2i", "i2i")));
        definition.setImageProtocol(protocol);
        return definition;
    }

    private static ImageGenerationRequest t2i(String prompt) {
        return new ImageGenerationRequest(prompt);
    }

    private static ImageGenerationRequest i2i(String prompt) {
        ImageGenerationRequest request = new ImageGenerationRequest(prompt);
        request.setReferenceImages(List.of(
                ImageGenerationRequest.ImageInput.fromBase64("image/png", TINY_PNG_B64)));
        return request;
    }

    private ImageGenerationResult generate(ImageGenerationRequest request,
                                           ModelsConfig.ModelDefinition definition) throws IOException {
        return ImageRequestBuilder.generate(request, definition, provider());
    }

    // ==================== OpenAI Images ====================

    @Nested
    @DisplayName("openai_images")
    class OpenAiImages {

        @Test
        @DisplayName("T2I：POST /images/generations，Bearer 鉴权，body 只含 model/prompt/n/size")
        void textToImage() throws Exception {
            ImageGenerationRequest request = t2i("一只猫");
            request.setCount(2);
            request.setSize("1024x768");

            ImageGenerationResult result = generate(request, model("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES));
            assertEquals(1, result.getImages().size());
            assertNull(result.getEstimatedCost(), "成本由服务层回填，协议层不猜");

            Captured captured = onlyRequest();
            assertEquals("POST", captured.method());
            assertEquals("Bearer sk-test", captured.header("Authorization"));
            assertTrue(captured.contentType().startsWith("application/json"), captured.contentType());

            JsonNode body = captured.json();
            assertEquals("gpt-image-1", body.get("model").asText());
            assertEquals("一只猫", body.get("prompt").asText());
            assertEquals(2, body.get("n").asInt());
            assertEquals("1024x768", body.get("size").asText());
            assertEquals(4, body.size(), "T2I 不得多送字段：" + body);
        }

        @Test
        @DisplayName("I2I：走 /images/edits multipart，参考图与遮罩以原始字节上传")
        void imageToImageWithMask() throws Exception {
            ImageGenerationRequest request = i2i("把背景换成雪山");
            request.setMaskImage(ImageGenerationRequest.ImageInput.fromBase64("image/png", TINY_PNG_B64));

            generate(request, model("gpt-image-1", ImageGenerationProtocol.OPENAI_IMAGES));

            Captured captured = onlyRequest();
            assertEquals("POST", captured.method());
            assertTrue(captured.contentType().startsWith("multipart/form-data"), captured.contentType());
            String text = captured.text();
            assertTrue(text.contains("name=\"model\""), text);
            assertTrue(text.contains("name=\"prompt\""), text);
            assertTrue(text.contains("name=\"n\""), text);
            assertTrue(text.contains("name=\"image\"; filename=\"reference-1.png\""), text);
            assertTrue(text.contains("name=\"mask\"; filename=\"mask.png\""), text);
            assertTrue(text.contains("把背景换成雪山"), text);
            assertTrue(indexOf(captured.body(), TINY_PNG) >= 0, "参考图必须以原始字节上传");
        }

        @Test
        @DisplayName("5xx 映射为可读错误并带脱敏摘录")
        void httpErrorIsMapped() {
            ModelsConfig.ModelDefinition definition = model("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES);
            server.removeContext("/");
            server.createContext("/", exchange -> respond(exchange, 500, "{\"error\":\"boom\"}"));

            IOException error = assertThrows(IOException.class, () -> generate(t2i("一只猫"), definition));
            assertTrue(error.getMessage().contains("500"), error.getMessage());
            assertTrue(error.getMessage().contains("boom"), error.getMessage());
        }
    }

    // ==================== 火山方舟 Seedream ====================

    @Nested
    @DisplayName("volc_seedream")
    class VolcSeedream {

        @Test
        @DisplayName("T2I：POST /images/generations，body 带 response_format=b64_json 与 watermark=false")
        void textToImage() throws Exception {
            generate(t2i("雪山"), model("seedream-3.0", ImageGenerationProtocol.VOLC_SEEDREAM));

            JsonNode body = onlyRequest().json();
            assertEquals("seedream-3.0", body.get("model").asText());
            assertEquals("b64_json", body.get("response_format").asText());
            assertFalse(body.get("watermark").asBoolean());
            assertFalse(body.has("image"), "T2I 不得带参考图数组");
        }

        @Test
        @DisplayName("I2I：参考图以 data URL 数组走 image 字段（不走 /images/edits）")
        void imageToImage() throws Exception {
            generate(i2i("改成油画"), model("seedream-3.0", ImageGenerationProtocol.VOLC_SEEDREAM));

            JsonNode body = onlyRequest().json();
            assertEquals(1, body.get("image").size());
            assertTrue(body.get("image").get(0).asText().startsWith("data:image/png;base64,"),
                    body.get("image").get(0).asText());
            assertFalse(onlyRequest().contentType().contains("multipart"));
        }
    }

    // ==================== 阿里云百炼（旧异步任务协议） ====================

    @Nested
    @DisplayName("dashscope")
    class DashScope {

        @Test
        @DisplayName("T2I：提交 text2image 并带 X-DashScope-Async，轮询 /tasks/{id} 取 url 结果")
        void textToImage() throws Exception {
            ImageGenerationRequest request = t2i("山水画");
            request.setSize("1024x1024");
            request.setNegativePrompt("模糊");

            ImageGenerationResult result = generate(request, model("wanx-v1",
                    ImageGenerationProtocol.DASHSCOPE));
            assertEquals(1, result.getImages().size());
            assertTrue(result.getImages().get(0).getBase64Data().startsWith("iVBOR"), "下载后转 base64");

            Captured submit = requestTo("/v1/services/aigc/text2image/image-synthesis");
            assertEquals("Bearer sk-test", submit.header("Authorization"));
            assertEquals("enable", submit.header("X-DashScope-Async"));
            JsonNode body = submit.json();
            assertEquals("wanx-v1", body.get("model").asText());
            assertEquals("山水画", body.get("input").get("prompt").asText());
            assertEquals("模糊", body.get("input").get("negative_prompt").asText());
            assertEquals(1, body.get("parameters").get("n").asInt());
            // dashscope 用 * 分隔（与 openai 的 x 不同）
            assertEquals("1024*1024", body.get("parameters").get("size").asText());

            Captured poll = requestTo("/v1/tasks/t1");
            assertEquals("GET", poll.method());
            assertEquals("Bearer sk-test", poll.header("Authorization"));
        }

        @Test
        @DisplayName("I2I：走 image2image 端点，base_image_url 用 data URL")
        void imageToImage() throws Exception {
            generate(i2i("改成水墨"), model("wanx-v1", ImageGenerationProtocol.DASHSCOPE));

            Captured submit = requestTo("/v1/services/aigc/image2image/image-synthesis");
            String baseImage = submit.json().get("input").get("base_image_url").asText();
            assertTrue(baseImage.startsWith("data:image/png;base64,"), baseImage);
            assertTrue(requests.stream().noneMatch(r -> r.path().contains("edits")),
                    "不得走 OpenAI 的 /images/edits");
        }

        @Test
        @DisplayName("FAILED 状态映射为可读错误")
        void failedStatusIsMapped() {
            server.removeContext("/");
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("image-synthesis")) {
                    respond(exchange, 200, "{\"output\":{\"task_id\":\"t9\"}}");
                } else {
                    respond(exchange, 200, "{\"output\":{\"task_status\":\"FAILED\",\"message\":\"内容不合规\"}}");
                }
            });
            IOException error = assertThrows(IOException.class,
                    () -> generate(t2i("x"), model("wanx-v1", ImageGenerationProtocol.DASHSCOPE)));
            assertTrue(error.getMessage().contains("FAILED"), error.getMessage());
            assertTrue(error.getMessage().contains("内容不合规"), error.getMessage());
        }
    }

    // ==================== 百炼新版多模态（qwen-image / wan2.6） ====================

    @Nested
    @DisplayName("dashscope_mm")
    class DashScopeMm {

        @Test
        @DisplayName("T2I：multimodal-generation 体，参数平铺 parameters 且 size 用 * 分隔")
        void textToImage() throws Exception {
            ImageGenerationRequest request = t2i("一只猫");
            request.setSize("1024x1024");
            request.setNegativePrompt("模糊");
            request.setSeed(42L);
            request.setWatermark(Boolean.TRUE);

            ImageGenerationResult result = generate(request, model("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM));
            assertEquals(1, result.getImages().size());

            Captured captured = requestTo("/v1/services/aigc/multimodal-generation/generation");
            assertEquals("Bearer sk-test", captured.header("Authorization"));
            JsonNode body = captured.json();
            assertEquals("qwen-image-3.0", body.get("model").asText());
            JsonNode content = body.get("input").get("messages").get(0).get("content");
            assertEquals(1, content.size());
            assertEquals("一只猫", content.get(0).get("text").asText());
            JsonNode parameters = body.get("parameters");
            assertEquals(1, parameters.get("n").asInt());
            assertEquals("1024*1024", parameters.get("size").asText());
            assertEquals("模糊", parameters.get("negative_prompt").asText());
            assertEquals(42, parameters.get("seed").asLong());
            assertTrue(parameters.get("watermark").asBoolean());
        }

        @Test
        @DisplayName("I2I：参考图排在文本之前，逐张 image 项")
        void imageToImage() throws Exception {
            generate(i2i("改成油画"), model("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM));

            JsonNode content = requestTo("/v1/services/aigc/multimodal-generation/generation")
                    .json().get("input").get("messages").get(0).get("content");
            assertEquals(2, content.size(), content.toString());
            assertTrue(content.get(0).get("image").asText().startsWith("data:image/png;base64,"),
                    content.get(0).toString());
            assertEquals("改成油画", content.get(1).get("text").asText());
        }

        @Test
        @DisplayName("4xx 按 DashScope 错误码映射（QWI-22）")
        void errorCodeIsMapped() {
            server.removeContext("/");
            server.createContext("/", exchange -> respond(exchange, 401,
                    "{\"code\":\"InvalidApiKey\",\"message\":\"Invalid API-key provided.\"}"));
            IOException error = assertThrows(IOException.class, () -> generate(t2i("x"),
                    model("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM)));
            assertTrue(error.getMessage().contains("API Key 无效或缺失"), error.getMessage());
        }
    }

    // ==================== Google Gemini ====================

    @Nested
    @DisplayName("google_generate_content")
    class Google {

        @Test
        @DisplayName("T2I：POST /models/{model}:generateContent，用 x-goog-api-key 而非 Bearer")
        void textToImage() throws Exception {
            ImageGenerationResult result = generate(t2i("一只猫"), model("gemini-2.5-flash-image",
                    ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT));
            assertEquals(1, result.getImages().size());
            assertEquals("image/png", result.getImages().get(0).getMimeType());

            Captured captured = onlyRequest();
            assertEquals("/v1/models/gemini-2.5-flash-image:generateContent", captured.path());
            assertEquals("sk-test", captured.header("x-goog-api-key"));
            assertNull(captured.header("Authorization"), "Google 原生端点不得用 Bearer");

            JsonNode body = captured.json();
            assertEquals("一只猫", body.get("contents").get(0).get("parts").get(0).get("text").asText());
            JsonNode modalities = body.get("generationConfig").get("responseModalities");
            assertEquals("TEXT", modalities.get(0).asText());
            assertEquals("IMAGE", modalities.get(1).asText());
            // 无 n / size 字段（Gemini 不支持）
            assertFalse(body.has("n"));
            assertFalse(body.has("size"));
        }

        @Test
        @DisplayName("I2I：参考图以 inline_data 追加在文本之后")
        void imageToImage() throws Exception {
            generate(i2i("改成油画"), model("gemini-2.5-flash-image",
                    ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT));

            JsonNode parts = onlyRequest().json().get("contents").get(0).get("parts");
            assertEquals(2, parts.size(), parts.toString());
            assertEquals("image/png", parts.get(1).get("inline_data").get("mime_type").asText());
            assertEquals(TINY_PNG_B64, parts.get(1).get("inline_data").get("data").asText());
        }
    }

    // ==================== Stable Diffusion WebUI ====================

    @Nested
    @DisplayName("sd_webui")
    class SdWebui {

        @Test
        @DisplayName("T2I：POST /txt2img，width/height 拆开且无 n 字段")
        void textToImage() throws Exception {
            ImageGenerationRequest request = t2i("一只猫");
            request.setSize("512x768");
            request.setNegativePrompt("模糊");
            request.setCount(3);

            ImageGenerationResult result = generate(request, model("sd-model",
                    ImageGenerationProtocol.SD_WEBUI));
            assertEquals(1, result.getImages().size());

            Captured captured = requestTo("/v1/txt2img");
            assertNull(captured.header("Authorization"), "本地 WebUI 不需要鉴权头");
            JsonNode body = captured.json();
            assertEquals("一只猫", body.get("prompt").asText());
            assertEquals("模糊", body.get("negative_prompt").asText());
            assertEquals(512, body.get("width").asInt());
            assertEquals(768, body.get("height").asInt());
            assertFalse(body.has("n"), "WebUI 无 n 参数，固定单张");
        }

        @Test
        @DisplayName("I2I：POST /img2img，init_images 为 base64 且带 denoising_strength")
        void imageToImage() throws Exception {
            generate(i2i("改成油画"), model("sd-model", ImageGenerationProtocol.SD_WEBUI));

            JsonNode body = requestTo("/v1/img2img").json();
            assertEquals(TINY_PNG_B64, body.get("init_images").get(0).asText());
            assertEquals(0.75, body.get("denoising_strength").asDouble());
        }
    }

    // ==================== ComfyUI ====================

    @Nested
    @DisplayName("comfyui")
    class Comfyui {

        @Test
        @DisplayName("T2I：提交 /prompt 工作流（batch_size 承载 n），轮询 /history 后经 /view 取图")
        void textToImage() throws Exception {
            ImageGenerationRequest request = t2i("一只猫");
            request.setSize("512x768");
            request.setCount(4);

            ImageGenerationResult result = generate(request, model("sdxl",
                    ImageGenerationProtocol.COMFYUI));
            assertEquals(1, result.getImages().size());

            Captured submit = requestTo("/v1/prompt");
            assertEquals("POST", submit.method());
            JsonNode body = submit.json();
            assertTrue(body.get("client_id").asText().startsWith("glados-"), body.get("client_id").asText());
            JsonNode workflow = body.get("prompt");
            assertEquals("ckpt.safetensors", workflow.get("1").get("ckpt_name").asText());
            assertEquals("CheckpointLoaderSimple", workflow.get("1").get("class_type").asText());
            assertEquals("一只猫", workflow.get("2").get("text").asText());
            assertEquals("CLIPTextEncode", workflow.get("2").get("class_type").asText());
            assertEquals("EmptyLatentImage", workflow.get("4").get("class_type").asText());
            assertEquals(512, workflow.get("4").get("width").asInt());
            assertEquals(768, workflow.get("4").get("height").asInt());
            assertEquals(4, workflow.get("4").get("batch_size").asInt());
            assertEquals("KSampler", workflow.get("5").get("class_type").asText());
            assertEquals("SaveImage", workflow.get("7").get("class_type").asText());

            Captured view = requestTo("/v1/view");
            assertTrue(view.query().contains("filename=gladosclaw_00001_.png"), view.query());
            assertTrue(view.query().contains("type=output"), view.query());
        }

        @Test
        @DisplayName("I2I：先 POST /upload/image 上传参考图，工作流改用 LoadImage + VAEEncode")
        void imageToImage() throws Exception {
            generate(i2i("改成油画"), model("sdxl", ImageGenerationProtocol.COMFYUI));

            Captured upload = requestTo("/v1/upload/image");
            assertTrue(upload.contentType().startsWith("multipart/form-data"), upload.contentType());
            String text = upload.text();
            assertTrue(text.contains("name=\"image\"; filename=\"reference.png\""), text);
            assertTrue(text.contains("name=\"overwrite\""), text);
            assertTrue(indexOf(upload.body(), TINY_PNG) >= 0, "参考图必须以原始字节上传");

            JsonNode workflow = requestTo("/v1/prompt").json().get("prompt");
            assertEquals("LoadImage", workflow.get("4").get("class_type").asText());
            assertEquals("reference.png", workflow.get("4").get("image").asText());
            assertEquals("VAEEncode", workflow.get("10").get("class_type").asText());
            assertEquals("10", workflow.get("5").get("latent_image").get(0).asText());
            assertEquals(0.75, workflow.get("5").get("denoise").asDouble());
        }
    }

    // ==================== 辅助 ====================

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
