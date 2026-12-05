package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.testsupport.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 异步生图链路的日志脱敏（需求 §9.2 / §11.4.2）：日志只允许出现关联 ID、
 * 任务 ID、状态、耗时与脱敏错误摘录；不得出现 API Key、提示词、请求体或图片正文。
 */
@DisplayName("异步生图日志脱敏")
class ImageTaskLogRedactionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "sk-live-abcdef1234567890";
    private static final String PROMPT = "一只戴墨镜的橘猫在霓虹雨夜";
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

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

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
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
        poll.setIntervalMs(200L);
        poll.setTimeoutMs(5_000L);
        poll.setMaxAttempts(5);
        poll.setPendingStatuses(List.of("queued"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        result.setErrorPath("$.error.message");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    private ImageTaskSpec spec() {
        return new ImageTaskSpec("log-model", "log-model", config(), baseUrl(), SECRET, "req-log-1");
    }

    private static ImageGenerationRequest request() {
        ImageGenerationRequest request = new ImageGenerationRequest(PROMPT);
        request.setCount(1);
        return request;
    }

    @Test
    @DisplayName("成功链路日志不含 Key、提示词、请求体与图片正文")
    void successfulFlowLogsNoSecrets() throws Exception {
        stub.createContext("/v1/images/generations", exchange -> respond(exchange, 202,
                "{\"id\":\"t-log\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-log\"}"));
        stub.createContext("/v1/images/tasks/t-log", exchange -> respond(exchange, 200,
                "{\"status\":\"completed\",\"result\":{\"data\":[{\"url\":\"" + baseUrl() + "/i.png\"}]}}"));
        stub.createContext("/i.png", exchange -> {
            byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });

        try (LogCapture capture = LogCapture.attach("gladosclaw.agent.image.task")) {
            new ImageTaskEngine().execute(spec(),
                    baseBody(), request(), null);
            String logs = capture.text();
            assertTrue(logs.contains("req-log-1"), "日志应带关联 ID 便于诊断：" + logs);
            assertFalse(logs.contains(SECRET), "日志不得出现 API Key：" + logs);
            assertFalse(logs.contains(PROMPT), "日志不得出现提示词：" + logs);
            assertFalse(logs.contains(TINY_PNG_B64), "日志不得出现图片正文：" + logs);
            assertFalse(logs.contains("\"model\""), "日志不得出现完整请求体：" + logs);
        }
    }

    @Test
    @DisplayName("失败链路日志的脱敏错误摘录不含 Key 与原始 payload")
    void failureFlowLogsSanitizedError() throws Exception {
        stub.createContext("/v1/images/generations", exchange -> respond(exchange, 202,
                "{\"id\":\"t-fail\",\"poll_url\":\"" + baseUrl() + "/v1/images/tasks/t-fail\"}"));
        stub.createContext("/v1/images/tasks/t-fail", exchange -> respond(exchange, 200,
                "{\"status\":\"failed\",\"error\":{\"message\":\"bad request with key " + SECRET + "\"}}"));

        try (LogCapture capture = LogCapture.attach("gladosclaw.agent.image.task")) {
            ImageTaskException e = assertThrows(ImageTaskException.class,
                    () -> new ImageTaskEngine().execute(spec(), baseBody(), request(), null));
            String logs = capture.text();
            assertFalse(logs.contains(SECRET), "日志不得出现 API Key：" + logs);
            assertFalse(e.getMessage().contains(SECRET), "异常消息不得出现 API Key：" + e.getMessage());
        }
    }

    /** 提交体来自既有协议构建器；这里直接给出等价的最小 JSON 体。 */
    private static com.fasterxml.jackson.databind.node.ObjectNode baseBody() {
        var body = MAPPER.createObjectNode();
        body.put("model", "log-model");
        body.put("prompt", PROMPT);
        body.put("n", 1);
        return body;
    }
}
