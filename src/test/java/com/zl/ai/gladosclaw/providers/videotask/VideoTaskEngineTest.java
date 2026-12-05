package com.zl.ai.gladosclaw.providers.videotask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageExecutionMode;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient;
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
 * 视频异步任务引擎（需求 VGI-05）：本地 HttpServer 模拟阿里云百炼视频合成接口，
 * 覆盖提交、轮询状态机、video_url 提取、下载与 MP4 魔数校验。
 */
@DisplayName("声明式异步视频任务引擎")
class VideoTaskEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 最小 MP4 ftyp 盒（本测试只做魔数校验）。 */
    private static final byte[] MP4 = {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    private HttpServer server;
    private final AtomicInteger submitCount = new AtomicInteger();
    private final AtomicInteger pollCount = new AtomicInteger();
    private final AtomicReference<String> asyncHeader = new AtomicReference<>();
    private final AtomicReference<String> submitBody = new AtomicReference<>();
    private final ConcurrentHashMap<String, byte[]> downloads = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        submitCount.set(0);
        pollCount.set(0);
        asyncHeader.set(null);
        submitBody.set(null);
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

    /** 模拟百炼视频合成：提交返回 task_id，轮询 PENDING→RUNNING→SUCCEEDED，下载返回 MP4。 */
    private void stubDashscopeVideo() {
        AtomicReference<List<String>> script = new AtomicReference<>(List.of("PENDING", "RUNNING"));
        server.createContext("/api/v1/services/aigc/video-generation/video-synthesis", exchange -> {
            submitCount.incrementAndGet();
            asyncHeader.set(exchange.getRequestHeaders().getFirst("X-DashScope-Async"));
            submitBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ObjectNode root = MAPPER.createObjectNode();
            root.putObject("output").put("task_id", "v-task-1").put("task_status", "PENDING");
            byte[] body = MAPPER.writeValueAsBytes(root);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v1/tasks/v-task-1", exchange -> {
            pollCount.incrementAndGet();
            ObjectNode output = MAPPER.createObjectNode();
            if (!script.get().isEmpty()) {
                output.put("task_status", script.get().get(0));
                script.set(script.get().subList(1, script.get().size()));
            } else {
                output.put("task_status", "SUCCEEDED");
                output.put("video_url", baseUrl() + "/videos/out.mp4");
                output.putObject("usage").put("video_duration", "5");
            }
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().set("output", output));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        downloads.put("/videos/out.mp4", MP4);
        server.createContext("/videos/out.mp4", exchange -> {
            byte[] body = downloads.get("/videos/out.mp4");
            exchange.getResponseHeaders().add("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    private ImageTaskSpec videoSpec() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        task.setAllowInsecureHttp(true);

        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/api/v1/services/aigc/video-generation/video-synthesis");
        submit.setAddHeaders(Map.of("X-DashScope-Async", "enable"));
        task.setSubmit(submit);

        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.output.task_id");
        response.setPendingStatusPath("$.output.task_status");
        task.setResponse(response);

        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/api/v1/tasks/{task_id}");
        poll.setIntervalMs(200L);
        poll.setTimeoutMs(10_000L);
        poll.setMaxAttempts(20);
        poll.setPendingStatuses(List.of("PENDING", "RUNNING"));
        poll.setSuccessStatuses(List.of("SUCCEEDED"));
        poll.setFailureStatuses(List.of("FAILED", "CANCELED", "UNKNOWN"));
        task.setPoll(poll);

        // 视频结果提取不依赖 ResultConfig.images_path（单段 video_url），提交/轮询仍走声明式配置
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.output.video_url");
        result.setErrorPath("$.output.message");
        task.setResult(result);

        config.setAsyncTask(task);
        return new ImageTaskSpec("wan3.0-video", "wan3.0-video", config, baseUrl(), "sk-secret", "req-1");
    }

    private ObjectNode videoBaseBody() {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", "wan3.0-video");
        body.putObject("input").put("prompt", "一只猫在奔跑");
        body.putObject("parameters").put("duration", 5);
        return body;
    }

    private VideoGenerationRequest videoRequest() {
        VideoGenerationRequest r = new VideoGenerationRequest("一只猫在奔跑");
        r.setDuration(5);
        return r;
    }

    private VideoTaskEngine engine() {
        return new VideoTaskEngine(new TaskHttpClient());
    }

    @Test
    void persistenceFailureStopsBeforePollingAndForbidsResubmission() {
        stubDashscopeVideo();
        var listener = new com.zl.ai.gladosclaw.providers.ImagePhaseListener() {
            @Override public void onPhase(String phase, String label) { }
            @Override public void onVideoSubmitted(String id, String requestId, String model) throws IOException {
                assertEquals("v-task-1", id);
                assertEquals(0, pollCount.get());
                throw new IOException("disk unavailable");
            }
        };
        ImageTaskException error = assertThrows(ImageTaskException.class,
                () -> engine().execute(videoSpec(), videoBaseBody(), videoRequest(), null, listener));
        assertEquals(ImageTaskState.PERSISTENCE_FAILED, error.state());
        assertTrue(error.afterSubmission());
        assertEquals(1, submitCount.get());
        assertEquals(0, pollCount.get());
    }

    @Test
    @DisplayName("全链路：提交携带 X-DashScope-Async，轮询后下载并校验 MP4")
    void fullChainSubmitsPollsAndDownloads() throws Exception {
        stubDashscopeVideo();
        VideoGenerationResult result = engine().execute(videoSpec(), videoBaseBody(), videoRequest(), null, null);

        assertEquals(1, submitCount.get(), "提交只发生一次");
        assertEquals("enable", asyncHeader.get(), "必须携带 X-DashScope-Async: enable（调研 §2.1）");
        assertTrue(pollCount.get() >= 2, "覆盖 PENDING → RUNNING → SUCCEEDED");
        assertTrue(submitBody.get().contains("\"wan3.0-video\""), submitBody.get());
        assertEquals(1, result.getVideos().size());
        assertEquals("video/mp4", result.getVideos().get(0).getMimeType());
        assertEquals(5, result.getVideos().get(0).getDurationSeconds());
        assertEquals(30, result.getVideos().get(0).getFps(), "万相 3.0 默认 30fps");
        byte[] bytes = java.util.Base64.getDecoder().decode(result.getVideos().get(0).getBase64Data());
        assertTrue(com.zl.ai.gladosclaw.tools.GeneratedVideoStore.matchesVideoFormat(bytes, "video/mp4"),
                "下载内容必须是真实 MP4");
    }

    @Test
    @DisplayName("成功但无 video_url 时按 RESULT_INVALID 失败")
    void succeedsButNoVideoUrlFails() throws IOException {
        server.createContext("/api/v1/services/aigc/video-generation/video-synthesis", exchange -> {
            submitCount.incrementAndGet();
            ObjectNode root = MAPPER.createObjectNode();
            root.putObject("output").put("task_id", "v-task-2").put("task_status", "PENDING");
            byte[] body = MAPPER.writeValueAsBytes(root);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v1/tasks/v-task-2", exchange -> {
            ObjectNode root = MAPPER.createObjectNode();
            root.putObject("output").put("task_status", "SUCCEEDED");
            byte[] body = MAPPER.writeValueAsBytes(root);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(videoSpec(), videoBaseBody(), videoRequest(), null, null));
        assertEquals(ImageTaskState.RESULT_INVALID, e.state());
        assertTrue(e.afterSubmission());
    }

    @Test
    @DisplayName("任务在供应商侧失败（FAILED）时按 TASK_FAILED 失败且不回退")
    void supplierFailureFailsClosed() throws IOException {
        server.createContext("/api/v1/services/aigc/video-generation/video-synthesis", exchange -> {
            submitCount.incrementAndGet();
            ObjectNode root = MAPPER.createObjectNode();
            root.putObject("output").put("task_id", "v-task-3").put("task_status", "PENDING");
            byte[] body = MAPPER.writeValueAsBytes(root);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v1/tasks/v-task-3", exchange -> {
            ObjectNode root = MAPPER.createObjectNode();
            root.putObject("output").put("task_status", "FAILED").put("message", "内容审核未通过");
            byte[] body = MAPPER.writeValueAsBytes(root);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        ImageTaskException e = assertThrows(ImageTaskException.class,
                () -> engine().execute(videoSpec(), videoBaseBody(), videoRequest(), null, null));
        assertEquals(ImageTaskState.TASK_FAILED, e.state());
        assertTrue(e.afterSubmission(), "任务已创建，禁止换模型重提（需求 D4 禁自动重试）");
        assertTrue(e.getMessage().contains("内容审核未通过"));
    }
}
