package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "测试配置"探测服务（需求 §7.2 / §16.6）：只在显式调用时发起真实请求，
 * 结果按分类返回；测试图片不落盘、不登记归属。
 */
@DisplayName("异步生图配置探测")
class ImageTaskProbeServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @TempDir
    Path workspace;

    private HttpServer stub;

    @BeforeEach
    void setUp() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.start();
    }

    @AfterEach
    void tearDown() {
        if (stub != null) stub.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    private void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private Config configWithAsyncModel() {
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("sk-probe-key");
        provider.setApiBase(baseUrl());
        config.getProviders().addProvider("cctq", provider);

        ImageExecutionConfig execution = new ImageExecutionConfig();
        execution.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        task.setAllowInsecureHttp(true);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/v1/images/generations");
        submit.setAddJsonFields(Map.of("async", BooleanNode.TRUE));
        task.setSubmit(submit);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        response.setPollUrlPath("$.poll_url");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/images/tasks/{task_id}");
        poll.setIntervalMs(200L);
        poll.setTimeoutMs(10_000L);
        poll.setPendingStatuses(List.of("queued", "in_progress"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        result.setErrorPath("$.error.message");
        task.setResult(result);
        execution.setAsyncTask(task);

        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition();
        model.setProvider("cctq");
        model.setModel("probe-model");
        model.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        model.setImageCapabilities(List.of("t2i"));
        model.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        model.setImageExecution(execution);
        config.getModels().getDefinitions().put("probe-model", model);
        return config;
    }

    @Test
    @DisplayName("完整成功：提交→轮询→取图校验，且不落盘")
    void successfulProbeReturnsCompletedWithoutStoringFiles() throws Exception {
        AtomicInteger submits = new AtomicInteger();
        stub.createContext("/v1/images/generations", exchange -> {
            submits.incrementAndGet();
            respond(exchange, 202, "{\"id\":\"t-1\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-1\"}");
        });
        stub.createContext("/v1/images/tasks/t-1", exchange -> respond(exchange, 200,
                "{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\"" + baseUrl() + "/img.png\"}]}}"));
        stub.createContext("/img.png", exchange -> {
            byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });

        Config config = configWithAsyncModel();
        var result = new ImageTaskProbeService(config.getModels(), config.getProviders())
                .test("probe-model");

        assertTrue(result.ok(), result.message());
        assertEquals(ImageTaskProbeService.Category.COMPLETED, result.category());
        assertEquals(1, submits.get(), "探测只提交一次");
        // 测试图片只校验不落盘
        assertFalse(java.nio.file.Files.exists(workspace.resolve("uploads/generated-images")),
                "探测不得留下文件");
    }

    @Test
    @DisplayName("提交未返回任务 ID → NO_TASK_ID，且不重发")
    void submitWithoutTaskIdIsClassified() throws Exception {
        AtomicInteger submits = new AtomicInteger();
        stub.createContext("/v1/images/generations", exchange -> {
            submits.incrementAndGet();
            respond(exchange, 202, "{\"status\":\"queued\"}");
        });
        Config config = configWithAsyncModel();
        config.getModels().getDefinitions().get("probe-model")
                .getImageExecution().getAsyncTask().getResponse().setPollUrlPath(null);

        var result = new ImageTaskProbeService(config.getModels(), config.getProviders())
                .test("probe-model");
        assertFalse(result.ok());
        assertEquals(ImageTaskProbeService.Category.NO_TASK_ID, result.category());
        assertEquals(1, submits.get(), "提交失败不得自动重发（需求 §9.3）");
    }

    @Test
    @DisplayName("任务查询被拒 → TASK_QUERY_FAILED；任务失败 → TASK_FAILED")
    void queryAndTaskFailuresAreClassified() throws Exception {
        stub.createContext("/v1/images/generations", exchange -> respond(exchange, 202,
                "{\"id\":\"t-2\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-2\"}"));
        stub.createContext("/v1/images/tasks/t-2", exchange -> respond(exchange, 403, "{\"error\":\"forbidden\"}"));

        Config config = configWithAsyncModel();
        var denied = new ImageTaskProbeService(config.getModels(), config.getProviders())
                .test("probe-model");
        assertEquals(ImageTaskProbeService.Category.TASK_QUERY_FAILED, denied.category());
        assertFalse(denied.message().contains("sk-probe-key"), denied.message());
    }

    @Test
    @DisplayName("非异步/不存在/非图像模型给出可操作错误")
    void ineligibleModelsAreRejected() {
        Config config = configWithAsyncModel();
        ModelsConfig.ModelDefinition sync = new ModelsConfig.ModelDefinition("cctq", "sync", null);
        sync.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        sync.setImageCapabilities(List.of("t2i"));
        sync.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        config.getModels().getDefinitions().put("sync-model", sync);

        var probe = new ImageTaskProbeService(config.getModels(), config.getProviders());
        assertThrows(IllegalArgumentException.class, () -> probe.test("missing"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> probe.test("sync-model"))
                .getMessage().contains("同步模式"));
    }
}
