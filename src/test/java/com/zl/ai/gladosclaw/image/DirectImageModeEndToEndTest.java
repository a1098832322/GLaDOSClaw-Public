package com.zl.ai.gladosclaw.image;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.handler.ImageGenerationHandler;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AI 生图模式端到端（需求 §14 FR-09~FR-12）：真实 HTTP 入口 → 直连图像服务 →
 * 落盘登记 → 写入同一会话历史，全程不经过主聊天模型。
 *
 * <p>断言到"出站图像请求的实际字段"一级：提示词逐字一致、尺寸/数量、参考图与遮罩
 * 的图像字节都真实进入协议层（FR-10.1 / FR-11.4）。</p>
 */
@DisplayName("AI 生图模式端到端")
class DirectImageModeEndToEndTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer provider;
    private HttpServer console;
    private HttpClient client;
    private String base;
    private Config config;
    private SessionManager sessions;
    private AttachmentOwnershipStore ownership;
    private AuthSessionStore authSessions;

    private final List<String> generationBodies = new CopyOnWriteArrayList<>();
    private final List<byte[]> editBodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger submitCount = new AtomicInteger();
    private final AtomicInteger pollCount = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/images/generations", exchange -> {
            generationBodies.add(readBody(exchange));
            respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
        });
        provider.createContext("/v1/images/edits", exchange -> {
            editBodies.add(exchange.getRequestBody().readAllBytes());
            respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
        });
        provider.createContext("/v1/async/generations", exchange -> {
            submitCount.incrementAndGet();
            generationBodies.add(readBody(exchange));
            respond(exchange, 202, "{\"id\":\"task-1\",\"poll_url\":\""
                    + providerBase() + "/v1/async/tasks/task-1\",\"status\":\"queued\"}");
        });
        provider.createContext("/v1/async/tasks/task-1", exchange -> {
            pollCount.incrementAndGet();
            respond(exchange, 200, "{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\""
                    + providerBase() + "/img.png\"}]}}");
        });
        provider.createContext("/img.png", exchange -> {
            byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        provider.start();

        config = configWithImageModels();
        sessions = new SessionManager(workspace.toString());
        ownership = AttachmentOwnershipStore.shared(workspace.toString());
        authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, authSessions);
        TeamSessionStore teamSessionStore = new TeamSessionStore(workspace.toString());
        // 会话归属登记：团队模式下"无归属记录"按历史兼容放行，因此必须显式登记
        teamSessionStore.ensure("web:alice-1", "alice");

        var imageService = new ImageGenerationService(config.getModels(), config.getProviders());
        var modeService = new DirectImageModeService(imageService,
                new GeneratedImageStore(workspace.toString(), ownership), sessions);

        console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        console.createContext(WebUtils.API_IMAGE_GENERATE,
                new ImageGenerationHandler(config, security, imageService, modeService,
                        teamSessionStore)::handle);
        console.start();
        base = "http://127.0.0.1:" + console.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (provider != null) provider.stop(0);
        if (console != null) console.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private String providerBase() {
        return "http://127.0.0.1:" + provider.getAddress().getPort();
    }

    private Config configWithImageModels() {
        Config cfg = Config.defaultConfig();
        cfg.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = cfg.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", teamUser("owner"));
        team.getUsers().put("bob", teamUser("isolated"));
        team.getRoles().put("isolated", TeamConfig.TeamRole.of("none",
                List.of("operator.read", "operator.write"), "inherit"));

        ProvidersConfig.ProviderConfig p = new ProvidersConfig.ProviderConfig();
        p.setApiBase(providerBase() + "/v1");
        p.setApiKey("sk-image-mode");
        cfg.getProviders().addProvider("img", p);

        ModelsConfig.ModelDefinition sync = new ModelsConfig.ModelDefinition("img", "gpt-image-2", null);
        sync.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        sync.setImageCapabilities(List.of("t2i", "i2i"));
        sync.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        sync.setCostPerImage(0.02);
        cfg.getModels().getDefinitions().put("gpt-image-2", sync);

        ImageExecutionConfig execution = new ImageExecutionConfig();
        execution.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/async/generations");
        submit.setAddJsonFields(Map.of("async", com.fasterxml.jackson.databind.node.BooleanNode.TRUE));
        task.setSubmit(submit);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        response.setPollUrlPath("$.poll_url");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/async/tasks/{task_id}");
        poll.setIntervalMs(50L);
        poll.setPendingStatuses(List.of("queued"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        task.setResult(result);
        execution.setAsyncTask(task);

        ModelsConfig.ModelDefinition async = new ModelsConfig.ModelDefinition("img", "async-image", null);
        async.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        async.setImageCapabilities(List.of("t2i"));
        async.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        async.setImageExecution(execution);
        cfg.getModels().getDefinitions().put("async-image", async);
        return cfg;
    }

    private static TeamConfig.TeamUser teamUser(String role) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> post(String body, String username) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + WebUtils.API_IMAGE_GENERATE))
                .header("Content-Type", "application/json");
        if (username != null) builder.header("Authorization", "Bearer " + authSessions.create(username));
        return client.send(builder.method("POST", HttpRequest.BodyPublishers.ofString(body,
                StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static ObjectNode t2iBody(String sessionId, String prompt, int count, String size) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("sessionId", sessionId);
        body.put("prompt", prompt);
        body.put("model", "gpt-image-2");
        body.put("count", count);
        body.put("size", size);
        return body;
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("文生图直连：提示词逐字直达、落盘登记、写入带模式标记的历史消息")
    void textToImageDirectMode() throws Exception {
        // 含换行与标点的原始提示词必须逐字提交（FR-10.1）
        String prompt = "一只戴墨镜的橘猫\n背景：霓虹雨夜，不要文字。";
        HttpResponse<String> response = post(t2iBody("web:alice-1", prompt, 2, "1024x1024").toString(), "alice");
        assertEquals(200, response.statusCode(), response.body());

        // 1. 出站请求体：提示词逐字一致 + 尺寸/数量真实下发
        assertEquals(1, generationBodies.size());
        String sent = generationBodies.get(0);
        assertTrue(sent.contains(MAPPER.writeValueAsString(prompt).replace("\"", "")), sent);
        assertTrue(sent.contains("1024x1024"), sent);
        assertTrue(sent.contains("\"n\":2"), sent);

        // 2. 响应返回工作空间引用（而不是内联 dataUrl），并回报提示词元数据
        var json = MAPPER.readTree(response.body());
        assertTrue(json.path("success").asBoolean());
        assertEquals("image", json.path("mode").asText());
        assertEquals(prompt, json.path("prompt").asText());
        assertEquals(prompt, json.path("promptOriginal").asText());
        assertFalse(json.path("promptOptimized").asBoolean());
        var images = json.path("images");
        // 桩服务固定返回一张图；数量参数已在上面按请求体断言（n=2）
        assertEquals(1, images.size());
        for (var image : images) {
            String reference = image.path("reference").asText();
            assertTrue(reference.startsWith("uploads/generated-images/"), reference);
            assertFalse(image.has("dataUrl"), "生图模式不得只返回内联 dataUrl");
            assertTrue(Files.exists(workspace.resolve(reference)), "图片必须落盘：" + reference);
            assertEquals("alice", ownership.ownerOf(reference));
        }

        // 3. 历史必须按 user → assistant 保存；提示词属于用户消息，生成结果属于助手消息
        List<Message> history = sessions.getHistory("web:alice-1");
        assertEquals(2, history.size(), history.toString());
        assertEquals("user", history.get(0).getRole());
        assertEquals(prompt, history.get(0).getContent());
        Message message = history.get(1);
        assertEquals("assistant", message.getRole());
        assertEquals("", message.getContent());
        assertEquals(Message.MODE_IMAGE, message.getMode());
        assertEquals(prompt, message.getImagePrompt());
        assertEquals(prompt, message.getImagePromptOriginal());
        assertEquals(1, message.getImages().size());
        assertEquals(1, message.getImageMetas().size());
        assertEquals("gpt-image-2", message.getImageMetas().get(0).getModel());

        // 4. 聊天链路完全未被调用（本测试的 provider 桩只有图像端点，任何聊天请求都会 404）
        assertEquals(1, generationBodies.size());
    }

    @Test
    @DisplayName("智能修图：参考图与遮罩的图像字节真实进入协议层")
    void editModeSendsReferenceAndMaskBytes() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("sessionId", "web:alice-1");
        body.put("mode", "edit");
        body.put("prompt", "只把背景换成雪山，人物保持不变");
        body.put("model", "gpt-image-2");
        body.putArray("referenceImages").add("data:image/png;base64," + TINY_PNG_B64);
        ObjectNode mask = body.putObject("mask");
        mask.put("mimeType", "image/png");
        mask.put("base64Data", TINY_PNG_B64);

        HttpResponse<String> response = post(body.toString(), "alice");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("image_edit", MAPPER.readTree(response.body()).path("mode").asText());

        assertEquals(1, editBodies.size(), "图生图必须走 /images/edits");
        byte[] rawEdit = editBodies.get(0);
        String sent = new String(rawEdit, StandardCharsets.UTF_8);
        assertTrue(sent.contains("name=\"image\"; filename=\"reference-1.png\""), sent);
        assertTrue(sent.contains("name=\"mask\"; filename=\"mask.png\""), sent);
        assertTrue(sent.contains("只把背景换成雪山，人物保持不变"), sent);
        // 图像字节真实传输（multipart 里是原始 PNG 字节，不是路径字符串）
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        assertTrue(indexOfBytes(rawEdit, png) >= 0, "参考图必须以图像数据进入协议层");
        assertTrue(indexOfBytes(rawEdit, png, indexOfBytes(rawEdit, png) + 1) >= 0,
                "遮罩也必须以图像数据进入协议层");

        List<Message> history = sessions.getHistory("web:alice-1");
        assertEquals(2, history.size(), history.toString());
        assertEquals("user", history.get(0).getRole());
        assertEquals("只把背景换成雪山，人物保持不变", history.get(0).getContent());
        assertEquals(1, history.get(0).getReferenceImages().size());
        assertTrue(history.get(0).getReferenceImages().get(0).startsWith("uploads/reference-images/"));
        assertEquals("assistant", history.get(1).getRole());
        assertEquals(Message.MODE_IMAGE_EDIT, history.get(1).getMode());

        // 模拟桌面后端重启：重新从同一份 JSON 读取，角色、顺序、提示词和参考图都必须保留。
        try (SessionManager restarted = new SessionManager(workspace.toString())) {
            List<Message> restored = restarted.getHistory("web:alice-1");
            assertEquals(2, restored.size(), restored.toString());
            assertEquals(List.of("user", "assistant"), restored.stream().map(Message::getRole).toList());
            assertEquals("只把背景换成雪山，人物保持不变", restored.get(0).getContent());
            assertEquals(1, restored.get(0).getReferenceImages().size());
            assertEquals(history.get(0).getReferenceImages(), restored.get(0).getReferenceImages());
            assertEquals("", restored.get(1).getContent());
            assertEquals(Message.MODE_IMAGE_EDIT, restored.get(1).getMode());
        }
    }

    @Test
    @DisplayName("参数越界直接拒绝，不静默截断（FR-11.1）")
    void outOfRangeParametersAreRejected() throws Exception {
        // 点名模型：数量上限来自该模型能力 Schema（openai_images 实际发送 n，派生上限为 6），
        // 与 GenerateImageTool.MAX_N 收敛到同一份规范
        HttpResponse<String> tooMany = post(
                t2iBody("web:alice-1", "一张图", 9, "1024x1024").toString(), "alice");
        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertTrue(tooMany.body().contains("生成数量必须在 1~6 之间"), tooMany.body());

        // 未点名模型：无模型上下文，回落到全局默认上限 4（保持旧行为）
        ObjectNode unnamed = t2iBody("web:alice-1", "一张图", 9, "1024x1024");
        unnamed.remove("model");
        HttpResponse<String> unnamedTooMany = post(unnamed.toString(), "alice");
        assertEquals(400, unnamedTooMany.statusCode(), unnamedTooMany.body());
        assertTrue(unnamedTooMany.body().contains("生成数量必须在 1~4 之间"), unnamedTooMany.body());

        HttpResponse<String> badSize = post(
                t2iBody("web:alice-1", "一张图", 1, "huge").toString(), "alice");
        assertEquals(400, badSize.statusCode(), badSize.body());
        assertTrue(badSize.body().contains("画面尺寸格式非法"), badSize.body());

        HttpResponse<String> emptyPrompt = post(t2iBody("web:alice-1", "   ", 1, null).toString(), "alice");
        assertEquals(400, emptyPrompt.statusCode(), emptyPrompt.body());

        assertTrue(generationBodies.isEmpty(), "被拒绝的请求不得发出任何上游调用");
        assertTrue(sessions.getHistory("web:alice-1").isEmpty(), "失败不写历史");
    }

    @Test
    @DisplayName("上游失败：不写历史、不留孤儿文件（不产生假成功）")
    void upstreamFailureLeavesNoHistoryAndNoOrphanFiles() throws Exception {
        provider.stop(0);
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/images/generations",
                exchange -> respond(exchange, 500, "{\"error\":{\"message\":\"boom\"}}"));
        provider.start();

        HttpResponse<String> response = post(
                t2iBody("web:alice-1", "一张图", 1, null).toString(), "alice");
        assertEquals(502, response.statusCode(), response.body());
        assertTrue(sessions.getHistory("web:alice-1").isEmpty(), "失败不得写入任何历史消息");
        Path generated = workspace.resolve("uploads/generated-images");
        assertTrue(Files.notExists(generated) || listFiles(generated).isEmpty(),
                "失败不得留下未登记孤儿文件");
    }

    @Test
    @DisplayName("异步模型走同一直连入口：提交一次、轮询完成、历史写入一次")
    void asyncModelThroughDirectMode() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("sessionId", "web:alice-1");
        body.put("prompt", "异步生图测试");
        body.put("model", "async-image");
        body.put("count", 1);

        HttpResponse<String> response = post(body.toString(), "alice");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(1, submitCount.get(), "任务只提交一次");
        assertTrue(pollCount.get() >= 1, "必须轮询任务结果");
        assertTrue(generationBodies.get(0).contains("\"async\":true"), generationBodies.get(0));

        List<Message> history = sessions.getHistory("web:alice-1");
        assertEquals(2, history.size());
        assertEquals("user", history.get(0).getRole());
        assertEquals("异步生图测试", history.get(0).getContent());
        assertEquals("assistant", history.get(1).getRole());
        assertEquals(Message.MODE_IMAGE, history.get(1).getMode());
        assertEquals("异步生图测试", history.get(1).getImagePrompt());
    }

    @Test
    @DisplayName("团队模式下无权写该会话时 403，且不落任何数据")
    void sessionWritePermissionIsEnforced() throws Exception {
        HttpResponse<String> denied = post(
                t2iBody("web:alice-1", "越权生图", 1, null).toString(), "bob");
        assertEquals(403, denied.statusCode(), denied.body());
        assertTrue(generationBodies.isEmpty(), "越权请求不得触发上游调用");
        assertTrue(sessions.getHistory("web:alice-1").isEmpty());
    }

    @Test
    @DisplayName("不带 sessionId 时保持内联契约（不写历史、返回 dataUrl）")
    void inlineModeKeepsLegacyContract() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("prompt", "内联调用");
        body.put("model", "gpt-image-2");

        HttpResponse<String> response = post(body.toString(), "alice");
        assertEquals(200, response.statusCode(), response.body());
        var json = MAPPER.readTree(response.body());
        assertTrue(json.path("images").get(0).path("dataUrl").asText().startsWith("data:image/png;base64,"));
        assertTrue(sessions.getHistory("web:alice-1").isEmpty(), "内联模式不写会话历史");
        assertFalse(Files.exists(workspace.resolve("uploads/generated-images")),
                "内联模式不落盘");
    }

    /** 在字节数组里查找子序列（用于断言 multipart 里真实携带图像字节）。 */
    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        return indexOfBytes(haystack, needle, 0);
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static List<Path> listFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (var stream = Files.list(dir)) {
            return stream.toList();
        }
    }
}
