package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 声明式 IMAGE / VIDEO 集成接入生成运行时（验收 WT-01）。
 *
 * <p>用本地 HttpServer 模拟同步 IMAGE 与异步 VIDEO；引擎注入 {@code null} 策略
 * （{@code new DeclarativeHttpEngine(null, null)}），避免回环地址触发内网确认。</p>
 */
@DisplayName("声明式生图/视频集成运行时")
class MediaIntegrationServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] PNG =
            Base64.getDecoder().decode(MediaIntegrationService.SAMPLE_1X1_PNG_BASE64);
    /** 最小 MP4 ftyp 盒（满足视频魔数校验）。 */
    private static final byte[] MP4 = {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    @TempDir
    Path tempDir;

    private HttpServer server;
    private String base;
    private IntegrationStore store;
    private MediaIntegrationService service;

    private final AtomicReference<String> imageSubmitBody = new AtomicReference<>();
    private final AtomicReference<String> videoSubmitBody = new AtomicReference<>();
    private final AtomicInteger pollCount = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/img", exchange -> respond(exchange, 200, "image/png", PNG));
        server.createContext("/video/file", exchange -> respond(exchange, 200, "video/mp4", MP4));
        server.createContext("/empty", exchange -> respondJson(exchange, "{}"));
        server.createContext("/redirect-img", exchange -> redirect(exchange, "/img"));
        server.createContext("/redirect-meta",
                exchange -> redirect(exchange, "http://169.254.169.254/latest/meta-data/"));
        server.createContext("/submit", exchange -> {
            imageSubmitBody.set(readBody(exchange));
            respondJson(exchange, "{\"data\":[{\"url\":\"" + base + "/img\"}]}");
        });
        server.createContext("/submit-redirect", exchange -> respondJson(exchange,
                "{\"data\":[{\"url\":\"" + base + "/redirect-img\"}]}"));
        server.createContext("/submit-redirect-meta", exchange -> respondJson(exchange,
                "{\"data\":[{\"url\":\"" + base + "/redirect-meta\"}]}"));
        server.createContext("/video/submit", exchange -> {
            videoSubmitBody.set(readBody(exchange));
            respondJson(exchange, "{\"taskId\":\"task-1\"}");
        });
        server.createContext("/video/poll", exchange -> {
            if (pollCount.incrementAndGet() == 1) {
                respondJson(exchange, "{\"status\":\"RUNNING\"}");
            } else {
                respondJson(exchange, "{\"status\":\"SUCCESS\",\"result\":{\"video_url\":\""
                        + base + "/video/file\"}}");
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        Config config = new Config();
        store = new IntegrationStore(tempDir);
        SecretStore secretStore = new SecretStore(tempDir);
        DeclarativeHttpEngine engine = new DeclarativeHttpEngine(null, null);
        WebToolHolder holder = new WebToolHolder(config, store, secretStore, engine);
        service = new MediaIntegrationService(holder);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("同步 IMAGE：按描述符映射并类型化参数，URL 下载后校验 PNG")
    void syncImageMapsArgumentsAndDownloadsResult() throws Exception {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("sync-image");
        descriptor.setDisplayName("同步生图");
        descriptor.setCategory(IntegrationCategory.IMAGE);
        descriptor.setRequest(request("POST", "/submit",
                body("prompt", "{arg.prompt}", "negative_prompt", "{arg.negative_prompt}",
                        "n", "{arg.n}", "width", "{arg.width}", "height", "{arg.height}",
                        "seed", "{arg.seed}", "watermark", "{arg.watermark}")));
        descriptor.getArguments().add(arg("prompt", "string", true));
        descriptor.getArguments().add(arg("negative_prompt", "string", false));
        descriptor.getArguments().add(arg("n", "integer", true));
        descriptor.getArguments().add(arg("width", "integer", false));
        descriptor.getArguments().add(arg("height", "integer", false));
        descriptor.getArguments().add(arg("seed", "integer", false));
        descriptor.getArguments().add(arg("watermark", "boolean", false));
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("url", "$.data[0].url");
        descriptor.setResponse(response);
        store.save(descriptor);

        ImageGenerationRequest request = new ImageGenerationRequest("一只橘猫");
        request.setNegativePrompt("模糊");
        request.setCount(2);
        request.setSize("64x32");
        request.setSeed(42L);
        request.setWatermark(true);

        ImageGenerationResult result = service.generateImage("sync-image", request);

        assertEquals("sync-image", result.getModelUsed());
        assertNull(result.getEstimatedCost(), "未声明价格时必须未知（null），不得当作 0");
        assertEquals(1, result.getImages().size());
        assertEquals("image/png", result.getImages().get(0).getMimeType());
        assertTrue(MediaIntegrationService.samplePngBytes().length > 0);
        assertEquals(Base64.getEncoder().encodeToString(PNG),
                result.getImages().get(0).getBase64Data());

        JsonNode submitted = MAPPER.readTree(imageSubmitBody.get());
        assertEquals("一只橘猫", submitted.path("prompt").asText());
        assertEquals("模糊", submitted.path("negative_prompt").asText());
        assertTrue(submitted.path("n").isIntegralNumber(), "integer 参数应类型化为数字");
        assertEquals(2, submitted.path("n").asInt());
        assertEquals(64, submitted.path("width").asInt());
        assertEquals(32, submitted.path("height").asInt());
        assertTrue(submitted.path("seed").isIntegralNumber());
        assertEquals(42, submitted.path("seed").asLong());
        assertTrue(submitted.path("watermark").isBoolean(), "boolean 参数应类型化为布尔");
        assertTrue(submitted.path("watermark").asBoolean());
        assertFalse(submitted.has("size"), "描述符未声明的参数不应被传递");
    }

    @Test
    @DisplayName("同步 IMAGE：跟随一次相对路径重定向并成功下载 PNG")
    void syncImageFollowsRelativeRedirect() throws Exception {
        IntegrationDescriptor descriptor = imageDescriptor("redirect-image", "/submit-redirect");
        store.save(descriptor);

        ImageGenerationResult result = service.generateImage("redirect-image",
                new ImageGenerationRequest("一只橘猫"));

        assertEquals(1, result.getImages().size());
        assertEquals("image/png", result.getImages().get(0).getMimeType());
        assertEquals(Base64.getEncoder().encodeToString(PNG),
                result.getImages().get(0).getBase64Data());
    }

    @Test
    @DisplayName("重定向到云元数据地址：逐跳校验拒绝，不发起请求")
    void redirectToMetadataAddressIsBlocked() throws Exception {
        Config config = new Config();
        PrivateNetworkPolicy policy = new RedirectPolicy(config);
        WebToolHolder redirectHolder = new WebToolHolder(config, store,
                new SecretStore(tempDir), new DeclarativeHttpEngine(policy, null));
        MediaIntegrationService redirectService = new MediaIntegrationService(redirectHolder);
        store.save(imageDescriptor("redirect-meta-image", "/submit-redirect-meta"));

        Exception error = assertThrows(Exception.class,
                () -> redirectService.generateImage("redirect-meta-image",
                        new ImageGenerationRequest("一只橘猫")));

        String messages = messages(error);
        assertTrue(messages.contains("拒绝下载厂商返回的外部地址"), messages);
        assertTrue(messages.contains("云元数据"), messages);
    }

    @Test
    @DisplayName("异步 VIDEO：submit → 两次 poll → 下载 mp4，媒体映射为 data URL")
    void asyncVideoPollsAndDownloadsResult() throws Exception {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("async-video");
        descriptor.setDisplayName("异步视频");
        descriptor.setCategory(IntegrationCategory.VIDEO);
        descriptor.setRequest(request("POST", "/video/submit",
                body("prompt", "{arg.prompt}", "duration", "{arg.duration}",
                        "resolution", "{arg.resolution}",
                        "first_frame_image", "{arg.first_frame_image}",
                        "audio", "{arg.audio}")));
        descriptor.getArguments().add(arg("prompt", "string", true));
        descriptor.getArguments().add(arg("duration", "integer", false));
        descriptor.getArguments().add(arg("resolution", "string", false));
        descriptor.getArguments().add(arg("first_frame_image", "string", false));
        descriptor.getArguments().add(arg("audio", "boolean", false));

        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        poll.setTaskIdPath("$.taskId");
        IntegrationDescriptor.RequestSpec pollRequest =
                request("GET", "/video/poll", null);
        pollRequest.setQuery(new LinkedHashMap<>(Map.of("taskId", "{taskId}")));
        poll.setRequest(pollRequest);
        poll.setStatusPath("$.status");
        poll.getStatusMapping().put("RUNNING", "RUNNING");
        poll.getStatusMapping().put("SUCCESS", "SUCCESS");
        poll.getResultFields().put("video_url", "$.result.video_url");
        poll.setIntervalMs(10);
        poll.setMaxAttempts(10);
        poll.setMaxWaitMs(5000);
        descriptor.setPoll(poll);
        store.save(descriptor);

        VideoGenerationRequest request = new VideoGenerationRequest("一只猫在奔跑");
        request.setDuration(5);
        request.setResolution("720P");
        request.setAudio(true);
        request.setMedia(List.of(VideoGenerationRequest.VideoMedia.image(
                VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png",
                Base64.getEncoder().encodeToString(PNG))));

        VideoGenerationResult result = service.generateVideo("async-video", request);

        assertEquals("async-video", result.getModelUsed());
        assertNull(result.getEstimatedCost());
        assertEquals(1, result.getVideos().size());
        assertEquals("video/mp4", result.getVideos().get(0).getMimeType());
        assertEquals(Base64.getEncoder().encodeToString(MP4),
                result.getVideos().get(0).getBase64Data());
        assertTrue(pollCount.get() >= 2, "RUNNING 后必须继续轮询到 SUCCESS");

        JsonNode submitted = MAPPER.readTree(videoSubmitBody.get());
        assertEquals("一只猫在奔跑", submitted.path("prompt").asText());
        assertTrue(submitted.path("duration").isIntegralNumber());
        assertEquals(5, submitted.path("duration").asInt());
        assertEquals("720P", submitted.path("resolution").asText());
        assertTrue(submitted.path("audio").asBoolean());
        assertTrue(submitted.path("first_frame_image").asText()
                .startsWith("data:image/png;base64,"), "参考图无 URL 时应使用 data URL");
        assertTrue(service.isAsyncVideoModel("async-video"));
        assertFalse(service.isAsyncImageModel("async-image-missing"));
    }

    @Test
    @DisplayName("没有任何结果时抛出可读异常")
    void missingResultThrowsReadableError() throws Exception {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("empty-image");
        descriptor.setDisplayName("空结果");
        descriptor.setCategory(IntegrationCategory.IMAGE);
        IntegrationDescriptor.RequestSpec request = request("POST", "/empty", null);
        descriptor.setRequest(request);
        descriptor.getArguments().add(arg("prompt", "string", true));
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("url", "$.not.there");
        descriptor.setResponse(response);
        store.save(descriptor);

        WebToolException error = assertThrows(WebToolException.class,
                () -> service.generateImage("empty-image",
                        new ImageGenerationRequest("测试")));
        assertTrue(error.getMessage().contains("未返回可用的图片结果"), error.getMessage());
    }

    @Test
    @DisplayName("能力推断与 /test 样例参数")
    void capabilitiesAndSampleArguments() throws Exception {
        IntegrationDescriptor image = new IntegrationDescriptor();
        image.setId("cap-image");
        image.setCategory(IntegrationCategory.IMAGE);
        image.getArguments().add(arg("prompt", "string", true));
        image.getArguments().add(arg("image_url", "string", false));
        store.save(image);
        assertTrue(service.supportsImageModel("cap-image"));
        assertEquals(List.of("t2i", "i2i"),
                service.listImageModels().stream()
                        .filter(info -> info.name().equals("cap-image"))
                        .findFirst().orElseThrow().capabilities());

        IntegrationDescriptor video = new IntegrationDescriptor();
        video.setId("cap-video");
        video.setCategory(IntegrationCategory.VIDEO);
        video.getArguments().add(arg("prompt", "string", true));
        video.getArguments().add(arg("first_frame_image", "string", false));
        video.getArguments().add(arg("reference_video", "string", false));
        store.save(video);
        assertTrue(service.supportsVideoModel("cap-video"));
        List<String> capabilities = service.listVideoModels().stream()
                .filter(info -> info.name().equals("cap-video"))
                .findFirst().orElseThrow().capabilities();
        assertTrue(capabilities.contains("t2v"));
        assertTrue(capabilities.contains("i2v"));
        assertTrue(capabilities.contains("r2v"));
        assertTrue(capabilities.contains("video_edit"));

        IntegrationDescriptor sample = new IntegrationDescriptor();
        sample.getArguments().add(arg("prompt", "string", true));
        sample.getArguments().add(arg("image", "string", true));
        IntegrationDescriptor.ArgumentSpec count = arg("count", "integer", true);
        count.setMinimum(2.0);
        sample.getArguments().add(count);
        IntegrationDescriptor.ArgumentSpec flag = arg("flag", "boolean", true);
        sample.getArguments().add(flag);
        IntegrationDescriptor.ArgumentSpec mode = arg("mode", "string", true);
        mode.setEnumValues(List.of("fast", "slow"));
        sample.getArguments().add(mode);
        sample.getArguments().add(arg("optional", "string", false));
        IntegrationDescriptor.ArgumentSpec withDefault = arg("with_default", "string", true);
        withDefault.setDefaultValue("x");
        sample.getArguments().add(withDefault);

        Map<String, Object> samples = MediaIntegrationService.sampleArguments(sample);
        assertEquals("测试", samples.get("prompt"));
        assertEquals(MediaIntegrationService.SAMPLE_1X1_PNG_DATA_URL, samples.get("image"));
        assertEquals(2L, samples.get("count"));
        assertEquals(false, samples.get("flag"));
        assertEquals("fast", samples.get("mode"));
        assertFalse(samples.containsKey("optional"), "非必填参数不填，让 default 生效");
        assertFalse(samples.containsKey("with_default"), "有 default 的参数不填");
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 最小同步 IMAGE 描述符：prompt 必填，响应 {@code data[0].url} 指向下载地址。 */
    private IntegrationDescriptor imageDescriptor(String id, String path) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId(id);
        descriptor.setDisplayName(id);
        descriptor.setCategory(IntegrationCategory.IMAGE);
        descriptor.setRequest(request("POST", path, body("prompt", "{arg.prompt}")));
        descriptor.getArguments().add(arg("prompt", "string", true));
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("url", "$.data[0].url");
        descriptor.setResponse(response);
        return descriptor;
    }

    /** 汇总异常链上的所有消息，便于断言被包装的安全错误。 */
    private static String messages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getMessage() != null) {
                messages.append(current.getMessage()).append('\n');
            }
        }
        return messages.toString();
    }

    private static IntegrationDescriptor.ArgumentSpec arg(String name, String type,
                                                           boolean required) {
        IntegrationDescriptor.ArgumentSpec spec = new IntegrationDescriptor.ArgumentSpec();
        spec.setName(name);
        spec.setType(type);
        spec.setRequired(required);
        return spec;
    }

    private IntegrationDescriptor.RequestSpec request(String method, String path,
                                                       Object body) {
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod(method);
        request.setPath(path);
        request.setBaseUrl(base);
        request.setBody(body);
        return request;
    }

    /** 先构造 body 模板；baseUrl 在 setUp 结束后统一补上。 */
    private Map<String, Object> body(String... keyValues) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            body.put(keyValues[i], keyValues[i + 1]);
        }
        return body;
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respondJson(HttpExchange exchange, String json) throws IOException {
        respond(exchange, 200, "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String contentType,
                                byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    /** 元数据硬阻断 + 回环放行；其余地址沿用真实策略（测试不触达）。 */
    private static final class RedirectPolicy extends PrivateNetworkPolicy {

        RedirectPolicy(Config config) {
            super(config, null, null);
        }

        @Override
        public Assessment assess(String url) {
            URI target;
            try {
                target = URI.create(url);
            } catch (RuntimeException e) {
                return super.assess(url);
            }
            String host = target.getHost();
            if (host == null) {
                return super.assess(url);
            }
            if ("169.254.169.254".equals(host)) {
                return new Assessment(host, target.getPort(), host,
                        AddressType.LINK_LOCAL, Decision.BLOCKED, host,
                        "云元数据地址，永久禁止访问");
            }
            if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
                return new Assessment(host, target.getPort(), host,
                        AddressType.LOOPBACK, Decision.ALLOW, host, "回环地址");
            }
            return super.assess(url);
        }
    }
}
