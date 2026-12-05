package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.image.ImageGenerationTaskService;
import com.zl.ai.gladosclaw.image.ImageTaskRegistry;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import com.zl.ai.gladosclaw.providers.ImagePhaseListener;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一生图任务 API 端到端（需求 §8.2）：创建/查询/取消/事件流走真实 HTTP，
 * 执行器用桩替换（不发起真实上游请求）。
 */
@DisplayName("ImageTaskHandler：统一生图任务 API 端到端")
class ImageTaskEndToEndTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REFERENCE = "uploads/generated-images/taskapi01.png";
    private static final String BIG_BASE64 = "iVBORw0KGgo".concat("A".repeat(4096));
    private static final String LARGE_BASE64 = "iVBORw0KGgo".concat("A".repeat(1_100_000));

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer console;
    private HttpClient client;
    private String base;
    private AuthSessionStore authSessions;
    private ImageTaskLifecycleStub executor;

    /** 生命周期可控的执行器桩。 */
    static final class ImageTaskLifecycleStub implements ImageGenerationTaskService.Executor {
        final AtomicReference<CountDownLatch> gate = new AtomicReference<>(new CountDownLatch(0));
        final java.util.concurrent.atomic.AtomicInteger generateCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean cancelBeforeReturn;

        @Override
        public List<String> persistReferenceImages(DirectImageModeService.Request request) {
            return List.of();
        }

        @Override
        public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                       CancellationToken token,
                                                       ImagePhaseListener phaseListener,
                                                       List<String> persistedReferences) {
            generateCalls.incrementAndGet();
            CountDownLatch latch = gate.get();
            try {
                if (latch != null && latch.getCount() > 0 && !latch.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("测试桩等待超时");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("测试桩被中断", interrupted);
            }
            if (cancelBeforeReturn) {
                token.cancel();
                throw new IllegalStateException("生图已被用户取消");
            }
            return new DirectImageModeService.Outcome("msg-1", "img-model", 0.02,
                    List.of(new GeneratedImageStore.StoredImage(REFERENCE, "image/png", 70)),
                    request.prompt(), request.prompt(), false);
        }

        @Override
        public void recordFailure(String sessionKey, String mode, String originalPrompt,
                                  String finalPrompt, boolean promptOptimized,
                                  String status, String errorCode, String message,
                                  List<String> referenceImages) {
            // HTTP E2E 不经过 SessionManager，无需断言历史；生命周期测试覆盖
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        executor = new ImageTaskLifecycleStub();
        Config config = configWithImageModels();
        SessionManager sessions = new SessionManager(workspace.toString());
        AttachmentOwnershipStore ownership = AttachmentOwnershipStore.shared(workspace.toString());
        authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, authSessions);
        TeamSessionStore teamSessionStore = new TeamSessionStore(workspace.toString());
        teamSessionStore.ensure("web:alice-2", "alice");

        var imageService = new ImageGenerationService(config.getModels(), config.getProviders());
        var directModeService = new DirectImageModeService(imageService,
                new GeneratedImageStore(workspace.toString(), ownership), sessions);
        var registry = new ImageTaskRegistry(workspace.toString());
        // 测试里把执行器换成可控桩：与 WebConsoleServer 相同的构造路径，仅 Executor 不同
        var taskService = new ImageGenerationTaskService(executor, imageService, registry,
                workspace.toString());
        var handler = new ImageTaskHandler(config, security, directModeService,
                taskService, registry, teamSessionStore);

        console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        console.createContext(WebUtils.API_IMAGE_TASKS, handler::handle);
        console.start();
        base = "http://127.0.0.1:" + console.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (console != null) console.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private Config configWithImageModels() {
        Config cfg = Config.defaultConfig();
        cfg.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = cfg.getTeam();
        team.setEnabled(true);
        TeamConfig.TeamUser alice = new TeamConfig.TeamUser();
        alice.setRole("owner");
        alice.setEnabled(true);
        team.getUsers().put("alice", alice);
        TeamConfig.TeamUser bob = new TeamConfig.TeamUser();
        bob.setRole("viewer");
        bob.setEnabled(true);
        team.getUsers().put("bob", bob);
        team.getRoles().put("viewer", TeamConfig.TeamRole.of("none",
                List.of("operator.read"), "inherit"));

        ProvidersConfig.ProviderConfig p = new ProvidersConfig.ProviderConfig();
        p.setApiBase("https://img.example.com/v1");
        p.setApiKey("sk-image-task-test");
        cfg.getProviders().addProvider("img", p);

        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition("img", "img-model", null);
        model.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        model.setImageCapabilities(List.of("t2i", "i2i"));
        model.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        // 配了单价 → 费用确定 → 直接授权执行（下面那条链路不需要费用确认）
        model.setCostPerImage(0.02);
        cfg.getModels().getDefinitions().put("img-model", model);

        // 未配单价的云端模型：费用未知 ≠ 0，创建后停在等待确认
        ModelsConfig.ModelDefinition unpriced =
                new ModelsConfig.ModelDefinition("img", "img-model-unpriced", null);
        unpriced.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        unpriced.setImageCapabilities(List.of("t2i", "i2i"));
        unpriced.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        cfg.getModels().getDefinitions().put("img-model-unpriced", unpriced);
        return cfg;
    }

    private HttpRequest.Builder authed(String method, String uri, String username) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + uri));
        if (username != null) builder.header("Authorization", "Bearer " + authSessions.create(username));
        return builder;
    }

    private HttpResponse<String> createTask(String username) throws Exception {
        return createTask(username, "img-model");
    }

    private HttpResponse<String> createTask(String username, String model) throws Exception {
        return createTask(username, model, BIG_BASE64);
    }

    private HttpResponse<String> createTask(String username, String model, String referenceBase64) throws Exception {
        String body = "{\"sessionId\":\"web:alice-2\",\"mode\":\"image\",\"prompt\":\"画一只戴墨镜的橘猫\","
                + "\"model\":\"" + model + "\",\"referenceImages\":[\"data:image/png;base64," + referenceBase64 + "\"]}";
        return client.send(authed("POST", WebUtils.API_IMAGE_TASKS, username)
                        .header("Content-Type", "application/json")
                        .method("POST", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("媒体任务允许超过旧 1MB 上限的 Base64 参考图")
    void mediaTaskAcceptsLargeInlineReferenceImage() throws Exception {
        executor.gate.set(new CountDownLatch(1));
        HttpResponse<String> created = createTask("alice", "img-model", LARGE_BASE64);
        assertEquals(200, created.statusCode());
        assertFalse(created.body().contains(LARGE_BASE64), "任务响应不得携带参考图字节");
    }

    private HttpResponse<String> confirmTask(String taskId, String planHash, String username)
            throws Exception {
        return client.send(authed("POST", WebUtils.API_IMAGE_TASKS + "/" + taskId + "/confirm", username)
                        .header("Content-Type", "application/json")
                        .method("POST", HttpRequest.BodyPublishers.ofString(
                                "{\"planHash\":\"" + planHash + "\"}", StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("创建返回 taskId 与初始状态；详情幂等且脱敏（不含参考图字节）")
    void createAndQueryTask() throws Exception {
        executor.gate.set(new CountDownLatch(1));
        HttpResponse<String> created = createTask("alice");
        assertEquals(200, created.statusCode());
        JsonNode task = MAPPER.readTree(created.body());
        assertTrue(task.path("taskId").asText().startsWith("img-"));
        // 请求体带参考图 → 图生图操作；创建响应返回的是初始状态（§8.2）
        assertEquals("I2I", task.path("operation").asText());
        assertEquals("SYNC", task.path("executionMode").asText());
        assertEquals("CREATED", task.path("status").asText());
        assertFalse(created.body().contains(BIG_BASE64), "任务响应不得携带参考图字节");

        // 详情幂等（§8.2）
        String taskId = task.path("taskId").asText();
        HttpResponse<String> detail1 = client.send(
                authed("GET", WebUtils.API_IMAGE_TASKS + "/" + taskId, "alice").GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        HttpResponse<String> detail2 = client.send(
                authed("GET", WebUtils.API_IMAGE_TASKS + "/" + taskId, "alice").GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, detail1.statusCode());
        assertEquals(200, detail2.statusCode());
        assertEquals(MAPPER.readTree(detail1.body()).path("status").asText(),
                MAPPER.readTree(detail2.body()).path("status").asText());

        // 活动任务列表（刷新恢复）
        String encodedSession = java.net.URLEncoder.encode("web:alice-2", StandardCharsets.UTF_8);
        HttpResponse<String> list = client.send(
                authed("GET", WebUtils.API_IMAGE_TASKS + "?sessionId=" + encodedSession, "alice")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, list.statusCode());
        JsonNode listJson = MAPPER.readTree(list.body());
        assertEquals(taskId, listJson.path("tasks").get(0).path("taskId").asText());

        // 释放闸门 → 终态
        executor.gate.get().countDown();
        awaitTaskStatus(taskId, "SUCCEEDED");
        HttpResponse<String> done = client.send(
                authed("GET", WebUtils.API_IMAGE_TASKS + "/" + taskId, "alice").GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode doneJson = MAPPER.readTree(done.body());
        assertEquals("SUCCEEDED", doneJson.path("status").asText());
        assertEquals(REFERENCE, doneJson.path("images").get(0).path("reference").asText());
    }

    @Test
    @DisplayName("事件流：先回放后直播，只发 IMAGE_* 结构化事件并以 [DONE] 结束")
    void eventsStreamDeliversStructuredEvents() throws Exception {
        executor.gate.set(new CountDownLatch(1));
        HttpResponse<String> created = createTask("alice");
        String taskId = MAPPER.readTree(created.body()).path("taskId").asText();

        HttpRequest request = authed("GET", WebUtils.API_IMAGE_TASKS + "/" + taskId + "/events", "alice")
                .GET().build();
        HttpResponse<java.io.InputStream> stream = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, stream.statusCode());
        assertEquals("text/event-stream; charset=utf-8",
                stream.headers().firstValue("Content-Type").orElse(""));

        // 订阅期间任务已在执行：事件至少包含 CREATED 与 SUBMITTING（回放或直播）
        executor.gate.get().countDown();
        List<String> events = readSseEvents(stream.body(), 15_000);
        assertTrue(events.stream().anyMatch(e -> e.contains("\"IMAGE_TASK_CREATED\"")),
                "事件流应包含 IMAGE_TASK_CREATED：" + events);
        assertTrue(events.stream().anyMatch(e -> e.contains("\"IMAGE_PHASE\"")),
                "事件流应包含 IMAGE_PHASE：" + events);
        // 只允许结构化 IMAGE_* 事件（§8.2：不转发供应商原始响应）
        assertTrue(events.stream().allMatch(e -> e.contains("\"type\":\"IMAGE_")),
                "事件流只允许 IMAGE_* 事件：" + events);
        // 结果事件只带工作区引用
        String resultEvent = events.stream().filter(e -> e.contains("\"IMAGE_RESULT\""))
                .findFirst().orElse("");
        assertTrue(resultEvent.contains(REFERENCE), "结果事件应携带工作区引用：" + resultEvent);
        assertFalse(String.join("", events).contains("sk-image-task-test"));
    }

    @Test
    @DisplayName("取消：运行中任务接受取消并落 CANCELLED 终态；终态任务不伪造取消成功")
    void cancelTaskEndToEnd() throws Exception {
        executor.cancelBeforeReturn = true;
        executor.gate.set(new CountDownLatch(1));
        HttpResponse<String> created = createTask("alice");
        String taskId = MAPPER.readTree(created.body()).path("taskId").asText();

        HttpResponse<String> cancel = client.send(
                authed("POST", WebUtils.API_IMAGE_TASKS + "/" + taskId + "/cancel", "alice")
                        .header("Content-Type", "application/json")
                        .method("POST", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, cancel.statusCode());
        JsonNode cancelJson = MAPPER.readTree(cancel.body());
        assertTrue(cancelJson.path("accepted").asBoolean(), "运行中任务应接受取消请求");

        executor.gate.get().countDown();
        awaitTaskStatus(taskId, "CANCELLED");

        // 终态任务再取消：返回实际状态，不伪造成功
        HttpResponse<String> lateCancel = client.send(
                authed("POST", WebUtils.API_IMAGE_TASKS + "/" + taskId + "/cancel", "alice")
                        .header("Content-Type", "application/json")
                        .method("POST", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode lateJson = MAPPER.readTree(lateCancel.body());
        assertFalse(lateJson.path("accepted").asBoolean());
        assertEquals("CANCELLED", lateJson.path("status").asText());
    }

    @Test
    @DisplayName("费用未知：停在等待确认且不发上游；计划指纹不符拒绝，指纹一致才执行")
    void costConfirmationEndToEnd() throws Exception {
        executor.gate.set(new CountDownLatch(0));
        HttpResponse<String> created = createTask("alice", "img-model-unpriced");
        assertEquals(200, created.statusCode());
        JsonNode task = MAPPER.readTree(created.body());
        String taskId = task.path("taskId").asText();
        assertEquals("AWAITING_AUTHORIZATION", task.path("phase").asText());
        // 未结束的任务仍按 RUNNING 对外，刷新恢复才能重新挂回占位卡
        assertEquals("RUNNING", task.path("status").asText());
        // 未知 ≠ 0：金额必须是 null，展示文案不得出现 ¥0
        JsonNode cost = task.path("cost");
        assertEquals("UNKNOWN", cost.path("kind").asText());
        assertTrue(cost.path("amount").isNull(), "费用未知不得携带金额：" + cost);
        assertFalse(cost.path("display").asText().contains("¥0"), cost.path("display").asText());
        String planHash = task.path("planHash").asText();
        assertFalse(planHash.isBlank(), "费用确认必须带计划指纹");
        // 确认前一个上游请求都不发（§8.4：未知费用不得静默按 0 执行）
        assertEquals(0, executor.generateCalls.get());

        // 计划指纹不符：拒绝，且依然不发上游请求
        HttpResponse<String> stale = confirmTask(taskId, "deadbeef", "alice");
        assertEquals(409, stale.statusCode());
        assertFalse(MAPPER.readTree(stale.body()).path("accepted").asBoolean());
        assertEquals(0, executor.generateCalls.get());

        // 指纹一致：接受并真正开始执行
        HttpResponse<String> ok = confirmTask(taskId, planHash, "alice");
        assertEquals(200, ok.statusCode());
        assertTrue(MAPPER.readTree(ok.body()).path("accepted").asBoolean());
        // 重复确认不会再投递一次（幂等）
        HttpResponse<String> again = confirmTask(taskId, planHash, "alice");
        assertFalse(MAPPER.readTree(again.body()).path("accepted").asBoolean());
        awaitTaskStatus(taskId, "SUCCEEDED");
        assertEquals(1, executor.generateCalls.get());
    }

    @Test
    @DisplayName("团队权限：无写权限用户 403；未知任务 404")
    void authorizationAndNotFound() throws Exception {
        HttpResponse<String> forbidden = client.send(
                authed("POST", WebUtils.API_IMAGE_TASKS, "bob")
                        .header("Content-Type", "application/json")
                        .method("POST", HttpRequest.BodyPublishers.ofString(
                                "{\"sessionId\":\"web:alice-2\",\"prompt\":\"画一只猫\"}",
                                StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, forbidden.statusCode());

        HttpResponse<String> missing = client.send(
                authed("GET", WebUtils.API_IMAGE_TASKS + "/img-not-exist", "alice").GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(404, missing.statusCode());

        HttpResponse<String> unauthenticated = client.send(
                HttpRequest.newBuilder(URI.create(base + WebUtils.API_IMAGE_TASKS))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":\"web:alice-2\"}",
                                StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertTrue(unauthenticated.statusCode() == 401 || unauthenticated.statusCode() == 403,
                "未认证请求必须被拒绝");
    }

    private void awaitTaskStatus(String taskId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> detail = client.send(
                    authed("GET", WebUtils.API_IMAGE_TASKS + "/" + taskId, "alice").GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (detail.statusCode() == 200 && expected.equals(
                    MAPPER.readTree(detail.body()).path("status").asText())) {
                return;
            }
            Thread.sleep(50);
        }
        fail("任务未在超时前进入 " + expected + " 状态");
    }

    /** 从 SSE 输入流读取 data 载荷列表（含事件 JSON 全文），直到 [DONE] 或超时。 */
    private static List<String> readSseEvents(java.io.InputStream input, long timeoutMs)
            throws IOException {
        List<String> payloads = new java.util.ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while (System.currentTimeMillis() < deadline) {
                line = reader.readLine();
                if (line == null) break;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).replaceFirst("^ ", "");
                if ("[DONE]".equals(data)) break;
                if (!data.isBlank()) payloads.add(data);
            }
        }
        return payloads;
    }
}
