package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 异步生图的结构化阶段上报（需求 §6.3）。
 *
 * <p>阶段只来自任务状态机的真实变化；供应商文本里的百分比永远不会进入阶段文案，
 * 因此前端不可能显示伪造进度。</p>
 */
@DisplayName("异步生图阶段上报")
class ImageTaskPhaseReportingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    private HttpServer stub;
    private final List<String> phases = new CopyOnWriteArrayList<>();
    private final List<String> labels = new CopyOnWriteArrayList<>();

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

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private ImageExecutionConfig config() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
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
        poll.setIntervalMs(50L);
        poll.setPendingStatuses(List.of("queued", "in_progress"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    @Test
    @DisplayName("阶段按 SUBMITTED → 排队/生成中 → DOWNLOADING 推进，且文案不含百分比")
    void reportsStructuredPhasesInOrder() throws Exception {
        stub.createContext("/v1/images/generations", exchange -> respond(exchange, 202,
                "{\"id\":\"t-phase\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-phase\"}"));
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        stub.createContext("/v1/images/tasks/t-phase", exchange -> {
            if (polls.incrementAndGet() <= 1) {
                respond(exchange, 200, "{\"status\":\"queued\"}");
                return;
            }
            if (polls.get() == 2) {
                respond(exchange, 200, "{\"status\":\"in_progress\"}");
                return;
            }
            respond(exchange, 200, "{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\""
                    + baseUrl() + "/i.png\"}]}}");
        });
        stub.createContext("/i.png", exchange -> {
            byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });

        ImageGenerationRequest request = new ImageGenerationRequest("a cat");
        request.setCount(1);
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", "phase-model");
        body.put("prompt", "a cat");
        body.put("n", 1);

        new ImageTaskEngine().execute(
                new ImageTaskSpec("phase-model", "phase-model", config(), baseUrl(), "sk", "req-phase"),
                body, request, null,
                (phase, label) -> {
                    phases.add(phase);
                    labels.add(label);
                });

        assertEquals(List.of("SUBMITTED", "QUEUED", "IN_PROGRESS", "DOWNLOADING"), phases,
                "阶段必须按任务状态机推进：" + phases);
        assertTrue(labels.stream().noneMatch(label -> label.contains("%")),
                "阶段文案不得包含百分比（不得伪造进度）：" + labels);
        assertTrue(labels.contains("任务排队中") && labels.contains("正在取回图片"), labels.toString());
    }

    @Test
    @DisplayName("失败路径不产生伪造的完成阶段")
    void failedTaskDoesNotReportCompletion() throws Exception {
        stub.createContext("/v1/images/generations", exchange -> respond(exchange, 202,
                "{\"id\":\"t-fail\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-fail\"}"));
        stub.createContext("/v1/images/tasks/t-fail", exchange -> respond(exchange, 200,
                "{\"status\":\"failed\",\"error\":{\"message\":\"boom\"}}"));

        ImageGenerationRequest request = new ImageGenerationRequest("a cat");
        request.setCount(1);
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", "phase-model");
        body.put("prompt", "a cat");
        body.put("n", 1);

        assertThrows(ImageTaskException.class, () -> new ImageTaskEngine().execute(
                new ImageTaskSpec("phase-model", "phase-model", config(), baseUrl(), "sk", "req-fail"),
                body, request, null,
                (phase, label) -> {
                    phases.add(phase);
                    labels.add(label);
                }));

        assertEquals(List.of("SUBMITTED"), phases, "失败任务只应上报已提交，不得出现下载/完成阶段");
    }
}
