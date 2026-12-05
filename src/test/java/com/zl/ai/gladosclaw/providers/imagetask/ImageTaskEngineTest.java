package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 通用任务引擎（需求 §11.2）：本地 HttpServer 模拟 CCTQ/RightAPI 形态的
 * 异步生图接口，覆盖提交、轮询状态机、结果提取、下载校验与资源上限。
 */
@DisplayName("声明式异步生图任务引擎")
class ImageTaskEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 1x1 PNG。 */
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private HttpServer server;
    private final AtomicInteger submitCount = new AtomicInteger();
    private final AtomicInteger pollCount = new AtomicInteger();
    private final AtomicReference<String> authHeader = new AtomicReference<>();
    private final AtomicReference<String> submitRequestBody = new AtomicReference<>();
    private final AtomicReference<String> submitAsyncHeader = new AtomicReference<>();
    private final ConcurrentHashMap<String, byte[]> downloads = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        submitCount.set(0);
        pollCount.set(0);
        authHeader.set(null);
        submitAsyncHeader.set(null);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ==================== 场景辅助 ====================

    /** CCTQ 形态：202 提交 + poll_url，轮询 queued → in_progress → completed。 */
    private void stubCctq(String errorPath) {
        var pollScript = new AtomicReference<>(List.of("queued", "in_progress"));
        server.createContext("/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            submitRequestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("id", "task-123")
                    .put("poll_url", baseUrl() + "/v1/images/tasks/task-123")
                    .put("status", "queued"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/images/tasks/task-123", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode();
            if (!pollScript.get().isEmpty()) {
                node.put("status", pollScript.get().get(0));
                pollScript.set(pollScript.get().subList(1, pollScript.get().size()));
            } else {
                node.put("status", "completed");
                node.put("expires_at", "2100-01-01T00:00:00Z");
                node.putObject("result").putArray("data").addObject()
                        .put("url", baseUrl() + "/images/a.png")
                        .put("mime_type", "image/png");
            }
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/images/a.png", "image/png");
        if (errorPath != null) {
            // 预留：个别用例改写脚本
        }
    }

    private void stubImage(String path, String contentType) {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        downloads.put(path, png);
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            byte[] body = downloads.get(path);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    /** RightAPI 形态：提交与轮询不同 base，processing 映射为 pending，结果 $.data。 */
    private void stubRightApi() {
        server.createContext("/draw/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("task_id", "rt-1").put("status", "processing"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/tasks/rt-1", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode().put("status", "completed");
            node.putArray("data").addObject().put("url", baseUrl() + "/img/b.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/img/b.png", "image/png");
    }

    private ImageTaskSpec spec(String apiBase) {
        return new ImageTaskSpec("test-model", "test-model", config(), apiBase, "sk-secret-key",
                "req-correlation-1");
    }

    private ImageExecutionConfig config() {
        return cctqConfig("/v1/images/generations", null);
    }

    private ImageExecutionConfig cctqConfig(String submitPath, String pollBaseUrl) {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath(submitPath);
        submit.setAddJsonFields(Map.of("async", BooleanNode.TRUE));
        task.setSubmit(submit);
        // 测试桩是本地 HTTP 服务：显式允许 HTTP（生产默认仅 HTTPS）
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        response.setPollUrlPath("$.poll_url");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/images/tasks/{task_id}");
        if (pollBaseUrl != null) poll.setPollBaseUrl(pollBaseUrl);
        poll.setIntervalMs(200L);
        poll.setTimeoutMs(10_000L);
        poll.setMaxAttempts(20);
        poll.setPendingStatuses(List.of("queued", "in_progress"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        result.setMimeTypePath("$.mime_type");
        result.setExpiresAtPath("$.expires_at");
        result.setErrorPath("$.error.message");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    private ObjectNode baseBody() {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", "test-model");
        body.put("prompt", "a test prompt");
        body.put("n", 1);
        return body;
    }

    private ImageGenerationRequest request() {
        ImageGenerationRequest request = new ImageGenerationRequest("a test prompt");
        request.setCount(1);
        return request;
    }

    private ImageTaskEngine engine() {
        return new ImageTaskEngine(new TaskHttpClient());
    }

    // ==================== 用例 ====================

    @Test
    void cctqScenarioSubmitsOncePollsAndDownloads() throws Exception {
        stubCctq(null);
        ImageGenerationResult result = engine().execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals(1, submitCount.get(), "提交只发生一次（需求 §9.3）");
        assertTrue(pollCount.get() >= 2, "覆盖 queued → in_progress → completed");
        assertEquals("Bearer sk-secret-key", authHeader.get(), "鉴权走请求头");
        assertTrue(submitRequestBody.get().contains("\"async\":true"),
                "异步标记必须注入提交 JSON（需求 §6.3）：" + submitRequestBody.get());
        assertEquals("test-model", result.getModelUsed());
        assertEquals(1, result.getImages().size());
        assertEquals("image/png", result.getImages().get(0).getMimeType());
        byte[] png = java.util.Base64.getDecoder().decode(result.getImages().get(0).getBase64Data());
        assertTrue(GeneratedImageStore.matchesFormat(png, "image/png"), "下载内容必须是真实图片");
    }

    @Test
    void rightApiScenarioUsesSeparatePollBaseAndProcessingMapping() throws Exception {
        stubRightApi();
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/v1/images/generations");
        submit.setAddJsonFields(Map.of("async", BooleanNode.TRUE));
        task.setSubmit(submit);
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.task_id");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/tasks/{task_id}");
        poll.setPollBaseUrl(baseUrl());
        poll.setIntervalMs(200L);
        poll.setPendingStatuses(List.of("queued", "in_progress", "processing"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.data");
        task.setResult(result);
        config.setAsyncTask(task);

        ImageTaskSpec rightSpec = new ImageTaskSpec("test-model", "test-model", config,
                baseUrl() + "/draw", "sk-key", "req-1");
        ImageGenerationResult out = engine().execute(rightSpec, baseBody(), request(), null);
        assertEquals(1, submitCount.get());
        assertEquals(1, pollCount.get());
        assertEquals(1, out.getImages().size(), "processing 映射为 pending 后到达 completed");
    }

    @Test
    void submitWithoutTaskIdFailsAndNeverRetriesThePost() {
        server.createContext("/submit", exchange -> {
            submitCount.incrementAndGet();
            byte[] body = "{\"status\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        ImageTaskSpec s = spec(baseUrl());
        s.execution().getAsyncTask().getSubmit().setPath("/submit");
        s.execution().getAsyncTask().getResponse().setPollUrlPath(null);

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(s, baseBody(), request(), null));
        assertEquals(ImageTaskState.SUBMIT_FAILED, e.state());
        assertFalse(e.afterSubmission(), "未创建任务，不禁止换候选");
        assertEquals(1, submitCount.get(), "提交失败绝不自动重发 POST（需求 §9.3）");
    }

    @Test
    void unknownStatusFailsClosedInsteadOfPollingForever() throws IOException {
        stubPolling("{\"status\":\"weird_state\"}");
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.POLL_FAILED, e.state());
        assertTrue(e.getMessage().contains("未知状态"));
        assertTrue(e.afterSubmission());
    }

    @Test
    void failureStatusExtractsSanitizedErrorMessage() throws IOException {
        stubPolling("{\"status\":\"failed\",\"error\":{\"message\":\"prompt violated policy <sk-abc123def456>\"}}");
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.TASK_FAILED, e.state());
        assertFalse(e.getMessage().contains("sk-abc123def456"), "错误摘录必须脱敏：" + e.getMessage());
        assertTrue(e.getMessage().contains("redacted") || e.getMessage().contains("失败"),
                e.getMessage());
    }

    @Test
    void rateLimitIsRetriedWithinBoundsThenSucceeds() throws IOException {
        // 独立场景：提交成功后，前两次轮询 429，第三次完成
        server.createContext("/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("id", "task-123")
                    .put("poll_url", baseUrl() + "/v1/images/tasks/task-123"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/v1/images/tasks/task-123", exchange -> {
            pollCount.incrementAndGet();
            if (hits.incrementAndGet() <= 2) {
                exchange.sendResponseHeaders(429, -1);
                exchange.close();
                return;
            }
            ObjectNode node = MAPPER.createObjectNode().put("status", "completed");
            node.put("expires_at", "2100-01-01T00:00:00Z");
            node.putObject("result").putArray("data").addObject()
                    .put("url", baseUrl() + "/images/a.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/images/a.png", "image/png");

        ImageGenerationResult result = engine().execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals(1, submitCount.get(), "429 只重试轮询 GET，不重提 POST");
        assertTrue(pollCount.get() >= 3);
        assertEquals(1, result.getImages().size());
    }

    @Test
    void timeoutIsBoundedByConfiguredDeadline() throws IOException {
        stubPolling("{\"status\":\"queued\"}");
        ImageTaskSpec s = spec(baseUrl());
        s.execution().getAsyncTask().getPoll().setTimeoutMs(1_200L);
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(s, baseBody(), request(), null));
        assertEquals(ImageTaskState.TIMEOUT, e.state());
    }

    @Test
    void cancellationStopsPollingWithCancelledState() throws IOException {
        stubPolling("{\"status\":\"queued\"}");
        com.zl.ai.gladosclaw.runtime.CancellationToken token = new com.zl.ai.gladosclaw.runtime.CancellationToken();
        token.cancel();
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), token));
        assertEquals(ImageTaskState.CANCELLED, e.state());
    }

    @Test
    void base64ResultsAreDecodedAndMagicChecked() throws IOException {
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}}");
        ImageGenerationResult result = engine().execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals("image/png", result.getImages().get(0).getMimeType());
    }

    @Test
    void emptyResultsAreResultInvalid() throws IOException {
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[]}}");
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.RESULT_INVALID, e.state());
    }

    @Test
    void nonImageDownloadFailsMagicValidation() throws IOException {
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\""
                + baseUrl() + "/images/fake.png\"}]}}");
        stubImage("/images/fake.png", "text/html");
        downloads.put("/images/fake.png", "<html>not an image</html>".getBytes(StandardCharsets.UTF_8));
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.RESULT_INVALID, e.state());
        assertTrue(e.getMessage().contains("图片格式"));
    }

    @Test
    void expiredImageUrlFailsBeforeDownloading() throws IOException {
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\""
                + baseUrl() + "/images/a.png\"}]},\"expires_at\":\"2000-01-01T00:00:00Z\"}");
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.DOWNLOAD_FAILED, e.state());
        assertTrue(e.getMessage().contains("过期"));
    }

    @Test
    void crossHostImageUrlIsRejected() throws IOException {
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\"https://evil.example.com/x.png\"}]}}");
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.DOWNLOAD_FAILED, e.state());
        assertTrue(e.getMessage().contains("允许列表"), e.getMessage());
    }

    @Test
    void taskPathInjectionIsEncodedNotFollowed() throws IOException {
        // 提交响应恶意构造含路径穿越的 poll_url：host 合法但 path 指向别处——
        // poll_url 整段替换是设计行为，这里验证模板场景的 task_id 编码。
        server.createContext("/v1/submit", exchange -> {
            submitCount.incrementAndGet();
            byte[] body = "{\"id\":\"../../admin\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        ImageTaskSpec s = spec(baseUrl());
        s.execution().getAsyncTask().getSubmit().setPath("/v1/submit");
        s.execution().getAsyncTask().getResponse().setPollUrlPath(null);
        s.execution().getAsyncTask().getPoll().setPathTemplate("/v1/images/tasks/{task_id}");

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(s, baseBody(), request(), null));
        // 编码后的 task_id 不命中任何已注册 context → 404 → POLL_FAILED，而不是路径穿越
        assertEquals(ImageTaskState.POLL_FAILED, e.state());
    }

    @Test
    void extraImagesBeyondCountAreTruncated() throws IOException {
        StringBuilder data = new StringBuilder("[");
        for (int i = 0; i < 6; i++) {
            if (i > 0) data.append(",");
            data.append("{\"url\":\"").append(baseUrl()).append("/images/a.png\"}");
        }
        data.append("]");
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":" + data + "}}");
        ImageGenerationResult result = engine().execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals(1, result.getImages().size(), "结果数量不得超过请求 count（需求 §6.2）");
    }

    // ==================== 并发闸门与批次总字节（需求 §9.3）====================

    @Test
    void sameTaskIdIsPolledBySingleActivePollerOnly() throws IOException {
        stubCctq(null);
        ImageTaskGate gate = new ImageTaskGate(2);
        // 先用别的调用占住同一 task ID：第二次执行必须在登记处 fail closed
        assertTrue(gate.tryRegisterTask("task-123"));

        ImageTaskEngine busy = new ImageTaskEngine(new TaskHttpClient(), gate,
                ImageTaskLimits.MAX_BATCH_TOTAL_BYTES);
        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> busy.execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.POLL_FAILED, e.state());
        assertTrue(e.getMessage().contains("活动轮询者"), "错误必须说明单轮询者约束：" + e.getMessage());
        assertTrue(e.afterSubmission(), "任务已提交，不得换模型重试");
        assertEquals(1, submitCount.get(), "被拒绝的执行也不得重复提交");

        // 轮询者释放后，同一任务 ID 可正常执行
        gate.releaseTask("task-123");
        ImageGenerationResult result = busy.execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals(1, result.getImages().size());
    }

    @Test
    void concurrentTasksBoundedByGateSlots() throws Exception {
        stubCctq(null);
        ImageTaskGate gate = new ImageTaskGate(1);
        ImageTaskGate.Handle handle = gate.acquire(null);
        ImageTaskEngine engine = new ImageTaskEngine(new TaskHttpClient(), gate,
                ImageTaskLimits.MAX_BATCH_TOTAL_BYTES);

        java.util.concurrent.CompletableFuture<ImageGenerationResult> future =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return engine.execute(spec(baseUrl()), baseBody(), request(), null);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        Thread.sleep(500);
        assertEquals(0, submitCount.get(), "并发槽位饱和时不得提交任务（需求 §9.3）");

        handle.close();
        ImageGenerationResult result = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, result.getImages().size(), "槽位释放后任务应正常完成");
    }

    @Test
    void batchTotalBytesOverLimitFailsWholeBatch() throws IOException {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        // 两张图片单张都合规，但合计超过注入的小上限 → 整批失败
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[" +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}," +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}]}}");
        ImageTaskEngine engine = new ImageTaskEngine(new TaskHttpClient(), ImageTaskGate.shared(),
                png.length * 2L - 1);
        ImageGenerationRequest two = request();
        two.setCount(2);

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine.execute(spec(baseUrl()), baseBody(), two, null));
        assertEquals(ImageTaskState.RESULT_INVALID, e.state());
        assertTrue(e.getMessage().contains("总大小"), "错误必须说明批次总字节数上限：" + e.getMessage());
    }

    @Test
    void batchWithinTotalLimitSucceeds() throws IOException {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[" +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}," +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}]}}");
        ImageTaskEngine engine = new ImageTaskEngine(new TaskHttpClient(), ImageTaskGate.shared(),
                png.length * 2L);
        ImageGenerationRequest two = request();
        two.setCount(2);
        assertEquals(2, engine.execute(spec(baseUrl()), baseBody(), two, null).getImages().size(),
                "合计未超上限的批次应正常返回");
    }

    @Test
    void downloadRetriesTransientFailureThenSucceeds() throws IOException {
        AtomicInteger downloadAttempts = new AtomicInteger();
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[" +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}]}}");
        // 覆盖同一 context 路径：先 503 一次，再返回图片
        server.removeContext("/images/a.png");
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        server.createContext("/images/a.png", exchange -> {
            if (downloadAttempts.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });

        ImageGenerationResult result = engine().execute(spec(baseUrl()), baseBody(), request(), null);
        assertEquals(1, result.getImages().size(), "下载 5xx 瞬断重试后应成功（需求 §9.3）");
        assertEquals(2, downloadAttempts.get(), "第二次尝试应取回图片");
    }

    @Test
    void downloadStopsAfterLimitedRetries() throws IOException {
        AtomicInteger downloadAttempts = new AtomicInteger();
        stubPolling("{\"status\":\"completed\",\"result\":{\"data\":[" +
                "{\"url\":\"" + baseUrl() + "/images/a.png\"}]}}");
        server.removeContext("/images/a.png");
        server.createContext("/images/a.png", exchange -> {
            downloadAttempts.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(spec(baseUrl()), baseBody(), request(), null));
        assertEquals(ImageTaskState.DOWNLOAD_FAILED, e.state());
        assertEquals(ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS, downloadAttempts.get(),
                "下载重试必须有界，且绝不重发任务提交（需求 §9.3）");
        assertEquals(1, submitCount.get());
    }

    // ==================== 辅助 ====================

    /** 简单轮询桩：恒定返回给定 JSON。 */
    private void stubPolling(String pollJson) throws IOException {
        server.createContext("/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("id", "task-123")
                    .put("poll_url", baseUrl() + "/v1/images/tasks/task-123"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/images/tasks/task-123", exchange -> {
            pollCount.incrementAndGet();
            byte[] body = pollJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/images/a.png", "image/png");
    }

    @Test
    @DisplayName("结构化进度：progress_path 命中 0..100 数值时按 STRUCTURED_PROVIDER 上报，越界/倒退退回不定进度（§7.2）")
    void structuredProgressGuardrails() throws Exception {
        // 轮询脚本：queued(progress=10) → in_progress(50) → in_progress(999 越界) → in_progress(20 倒退) → completed
        stubCctqWithProgress(List.of(10, 50, 999, 20));
        ImageExecutionConfig config = cctqConfig("/v1/images/generations", null);
        config.getAsyncTask().getPoll().setProgressPath("$.progress");

        record Emitted(String phase, Integer progress, String source) {}
        List<Emitted> emitted = new java.util.concurrent.CopyOnWriteArrayList<>();
        com.zl.ai.gladosclaw.providers.ImagePhaseListener listener = new com.zl.ai.gladosclaw.providers.ImagePhaseListener() {
            @Override
            public void onPhase(String phase, String label) {
                emitted.add(new Emitted(phase, null, "LOCAL"));
            }

            @Override
            public void onPhase(String phase, String label, Integer progress, String progressSource) {
                emitted.add(new Emitted(phase, progress, progressSource));
            }
        };
        ImageTaskEngine engine = new ImageTaskEngine(new TaskHttpClient());
        ImageGenerationResult result = engine.execute(
                new ImageTaskSpec("test-model", "test-model", config, baseUrl(), "sk-secret-key", "req-1"),
                baseBody(), request(), null, listener);

        assertEquals(1, result.getImages().size());
        List<Integer> structured = emitted.stream()
                .filter(e -> "STRUCTURED_PROVIDER".equals(e.source()))
                .map(Emitted::progress).toList();
        assertEquals(List.of(10, 50), structured,
                "越界(999)与倒退(20)不得上报结构化进度：" + emitted);
        assertTrue(emitted.stream().anyMatch(e -> "LOCAL".equals(e.source())),
                "状态变化仍以不定进度上报");
    }

    /** stubCctq 变体：每次轮询响应附带 progress 字段（脚本驱动，最后 completed）。 */
    private void stubCctqWithProgress(List<Integer> progressScript) {
        var statuses = new AtomicReference<>(List.of("queued", "in_progress", "in_progress", "in_progress"));
        var progress = new AtomicReference<>(progressScript);
        server.createContext("/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("id", "task-123")
                    .put("poll_url", baseUrl() + "/v1/images/tasks/task-123")
                    .put("status", "queued"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/images/tasks/task-123", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode();
            if (!statuses.get().isEmpty()) {
                node.put("status", statuses.get().get(0));
                statuses.set(statuses.get().subList(1, statuses.get().size()));
                Integer value = progress.get().isEmpty() ? null : progress.get().get(0);
                progress.set(progress.get().subList(1, progress.get().size()));
                if (value != null) node.put("progress", value);
            } else {
                node.put("status", "completed");
                node.put("expires_at", "2100-01-01T00:00:00Z");
                node.putObject("result").putArray("data").addObject()
                        .put("url", baseUrl() + "/images/a.png")
                        .put("mime_type", "image/png");
            }
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/images/a.png", "image/png");
    }

    // ==================== dashscope_mm 异步 ====================

    /** DashScope 新版多模态异步：提交 image-generation/generation，轮询 /tasks/{id}，结果 choices[].content[]。 */
    private void stubDashscopeMm() {
        server.createContext("/services/aigc/image-generation/generation", exchange -> {
            submitCount.incrementAndGet();
            submitAsyncHeader.set(exchange.getRequestHeaders().getFirst("X-DashScope-Async"));
            ObjectNode resp = MAPPER.createObjectNode();
            resp.putObject("output").put("task_id", "ds-1");
            byte[] body = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/tasks/ds-1", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode();
            ObjectNode output = node.putObject("output");
            output.put("task_status", "SUCCEEDED");
            var content = output.putArray("choices").addObject().putObject("message").putArray("content");
            content.addObject().put("type", "text").put("text", "描述");
            content.addObject().put("type", "image").put("image", baseUrl() + "/img/q.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/img/q.png", "image/png");
    }

    private ImageExecutionConfig dashscopeMmConfig() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/services/aigc/image-generation/generation");
        submit.setAddHeaders(Map.of("X-DashScope-Async", "enable"));
        task.setSubmit(submit);
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.output.task_id");
        response.setPendingStatusPath("$.output.task_status");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/tasks/{task_id}");
        poll.setIntervalMs(200L);
        poll.setTimeoutMs(10_000L);
        poll.setMaxAttempts(20);
        poll.setPendingStatuses(List.of("PENDING", "RUNNING"));
        poll.setSuccessStatuses(List.of("SUCCEEDED"));
        poll.setFailureStatuses(List.of("FAILED", "CANCELED", "UNKNOWN"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.output.choices[0].message.content");
        result.setImageUrlPath("$.image");
        result.setFilterPath("$.type");
        result.setFilterValue("image");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    @Test
    void dashscopeMmAsyncInjectsAsyncHeaderAndFiltersContentArray() throws Exception {
        stubDashscopeMm();
        ImageTaskSpec dsSpec = new ImageTaskSpec("qwen-image-3.0", "qwen-image-3.0",
                dashscopeMmConfig(), baseUrl(), "sk-secret", "req-ds");
        // 基础提交体为多模态结构（input.messages），而非 OpenAI prompt 平铺
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", "qwen-image-3.0");
        body.putObject("input").putArray("messages").addObject()
                .put("role", "user").putArray("content").addObject().put("text", "一只猫");
        body.putObject("parameters").put("n", 1);

        ImageGenerationResult out = engine().execute(dsSpec, body, request(), null);
        assertEquals(1, submitCount.get());
        assertEquals("enable", submitAsyncHeader.get(), "提交必须带 X-DashScope-Async: enable");
        assertEquals(1, out.getImages().size(), "choices[].content[] 只取 type=image，过滤 text");
        assertEquals("image/png", out.getImages().get(0).getMimeType());
    }

    /**
     * 回归：T2I 与 I2I 在 OpenAI Images 形态下是两个端点
     * （{@code /images/generations} 与 {@code /images/edits}），
     * {@code submit.i2i_path} 必须让图生图落到 edits，否则一侧必然 404。
     */
    @Test
    void i2iUsesDedicatedSubmitPath() throws Exception {
        AtomicReference<String> hitPath = new AtomicReference<>();
        server.createContext("/v1/images/generations", exchange -> {
            submitCount.incrementAndGet();
            hitPath.set("/v1/images/generations");
            exchange.getRequestBody().readAllBytes();
            // cctqConfig 默认按 $.id 解析任务号、轮询 /v1/images/tasks/{task_id}；
            // 这里两个字段都给，让 T2I（$.id）与 I2I（$.task_id）共用同一份桩
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("id", "gen-1").put("task_id", "gen-1").put("status", "processing"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/tasks/gen-1", exchange -> {
            ObjectNode node = MAPPER.createObjectNode().put("status", "completed");
            node.putArray("data").addObject().put("url", baseUrl() + "/img/edit.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/images/edits", exchange -> {
            submitCount.incrementAndGet();
            hitPath.set("/v1/images/edits");
            submitRequestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("task_id", "edit-1").put("status", "processing"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/tasks/edit-1", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode().put("status", "completed");
            node.putArray("data").addObject().put("url", baseUrl() + "/img/edit.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/img/edit.png", "image/png");

        ImageExecutionConfig config = cctqConfig("/v1/images/generations", null);
        config.getAsyncTask().getSubmit().setI2iPath("/v1/images/edits");
        config.getAsyncTask().getResponse().setTaskIdPath("$.task_id");
        config.getAsyncTask().getResponse().setPollUrlPath(null);
        config.getAsyncTask().getPoll().setPathTemplate("/v1/tasks/{task_id}");
        config.getAsyncTask().getPoll().setSuccessStatuses(List.of("completed"));
        config.getAsyncTask().getPoll().setPendingStatuses(List.of("queued", "in_progress", "processing"));
        config.getAsyncTask().getResult().setImagesPath("$.data");

        ImageGenerationRequest i2i = request();
        i2i.setReferenceImages(List.of(ImageGenerationRequest.ImageInput
                .fromBase64("image/png", TINY_PNG_B64)));

        // 真实链路由 ImageRequestBuilder.buildAsyncSubmitBody 生成提交体（含 image 数组），
        // 这里直接复用它，确保测的是生产方式而不是手写 JSON
        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition def =
                new com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition("p", "test-model", null);
        def.setImageProtocol(com.zl.ai.gladosclaw.config.ImageGenerationProtocol.OPENAI_IMAGES);
        ObjectNode i2iBody = com.zl.ai.gladosclaw.providers.ImageRequestBuilder
                .buildAsyncSubmitBody(i2i, def);
        assertTrue(i2iBody.path("image").isArray() && !i2iBody.path("image").isEmpty(),
                "构建出的异步提交体必须携带参考图: " + i2iBody);

        ImageGenerationResult out = engine().execute(
                new ImageTaskSpec("test-model", "test-model", config, baseUrl(), "sk-secret-key",
                        "req-correlation-1"), i2iBody, i2i, null);
        assertEquals("/v1/images/edits", hitPath.get(), "图生图必须走 i2i_path");
        assertTrue(submitRequestBody.get().contains("data:image/png;base64,"),
                "参考图必须以 data URL 进入提交体: " + submitRequestBody.get());
        assertEquals(1, out.getImages().size());

        // 文生图仍走 path，不受 i2i_path 影响
        hitPath.set(null);
        submitCount.set(0);
        engine().execute(new ImageTaskSpec("test-model", "test-model", config, baseUrl(),
                "sk-secret-key", "req-correlation-1"), baseBody(), request(), null);
        assertEquals("/v1/images/generations", hitPath.get(), "文生图必须仍走 path");
    }

    /**
     * RightCode 的 nano-banana 系列走 Gemini {@code generateContent}：提交与轮询
     * 都在站点级 {@code /v1beta} 下，结果藏在 {@code candidates[].content.parts[].text}
     * （文本即图片 URL），与 OpenAI 形态的 {@code data[].url} 完全不同。
     */
    @Test
    void geminiScenarioReadsImageUrlFromCandidateParts() throws Exception {
        server.createContext("/v1beta/models/gemini-test:generateContent", exchange -> {
            submitCount.incrementAndGet();
            submitRequestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("task_id", "gem-1").put("status", "processing"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/tasks/gem-1", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode node = MAPPER.createObjectNode().put("status", "completed");
            node.putArray("candidates").addObject().putObject("content")
                    .putArray("parts").addObject()
                    .put("text", baseUrl() + "/img/gem.png");
            byte[] body = MAPPER.writeValueAsBytes(node);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stubImage("/img/gem.png", "image/png");

        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/v1beta/models/gemini-test:generateContent");
        task.setSubmit(submit);
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.task_id");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/tasks/{task_id}");
        poll.setIntervalMs(200L);
        poll.setPendingStatuses(List.of("queued", "processing"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed", "expired", "canceled"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        // Gemini 形态没有 data[]，图片 URL 是被当成文本返回的 parts[].text
        result.setImagesPath("$.candidates[0].content.parts");
        result.setImageUrlPath("$.text");
        task.setResult(result);
        config.setAsyncTask(task);

        // 提交体由 GoogleGenerateContentAdapter.buildBody 生成：参考图走 inline_data
        ObjectNode geminiBody = com.zl.ai.gladosclaw.providers.adapter
                .GoogleGenerateContentAdapter.buildBody(request());
        assertTrue(geminiBody.path("contents").isArray(), "必须是 Gemini contents 结构");

        ImageTaskSpec gemSpec = new ImageTaskSpec("gemini-test", "gemini-test", config,
                baseUrl(), "sk-gem", "req-gem");
        ImageGenerationResult out = engine().execute(gemSpec, geminiBody, request(), null);
        assertEquals(1, submitCount.get());
        assertEquals(1, pollCount.get());
        assertEquals(1, out.getImages().size(), "parts[].text 里的 URL 必须被当作图片取回");
        byte[] png = java.util.Base64.getDecoder().decode(out.getImages().get(0).getBase64Data());
        assertTrue(GeneratedImageStore.matchesFormat(png, "image/png"));
    }
}
