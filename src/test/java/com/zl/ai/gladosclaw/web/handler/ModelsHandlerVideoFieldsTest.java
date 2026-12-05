package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型管理 API 视频扩展字段的线上契约（VGI-01）。
 *
 * <p>前端（Web 控制台「视频模型」表单）提交 camelCase 的
 * {@code videoCapabilities / videoProtocol / costPerSecond / videoExecution}，
 * 后端解析为 {@code video_capabilities / video_protocol / cost_per_second /
 * video_execution} 落盘。这里用前端实际构造的请求体覆盖这条契约：
 * 字段名一旦对不上，用户就会看到"必须至少声明一项视频能力"这种
 * 与操作无关的报错（能力确实勾了，但服务端读不到）。</p>
 */
@DisplayName("模型 API 视频字段契约（VGI-01）")
class ModelsHandlerVideoFieldsTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private HttpClient client;
    private String base;
    private Config config;

    @BeforeEach
    void setUp() throws Exception {
        // 纵深防御：全局 home 沙箱之外再收敛一次，任何 saveConfig 分支都不碰真实配置
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("sk-test");
        provider.setApiBase("https://dashscope.aliyuncs.com");
        config.getProviders().addProvider("cctq", provider);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        SecurityMiddleware security = new SecurityMiddleware(config,
                new AuthSessionStore(3_600_000L, 3_600_000L));
        ModelsHandler handler = new ModelsHandler(config, security,
                new ProvidersHandler(config, security, null), null);
        server.createContext(WebUtils.API_MODELS, handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * 与前端「填入阿里云百炼视频样例 + 勾选能力」后 POST 的请求体逐字段一致：
     * 包括固定结果路径 {@code $.output.video_url}（视频表单不暴露该输入框）。
     */
    private static String videoModelJson(String name, String type, String capabilities, String execution) {
        return """
                {"name":"%s","provider":"cctq","model":"%s","type":"%s",
                 "videoCapabilities":%s,"videoProtocol":"dashscope_video","costPerSecond":0.5,
                 "videoExecution":%s}"""
                .formatted(name, name, type, capabilities, execution);
    }

    private static final String VIDEO_EXECUTION = """
            {"mode":"async","async_task":{"protocol":"rest_json_task",
              "submit":{"method":"POST","path":"/api/v1/services/aigc/video-generation/video-synthesis",
                "add_headers":{"X-DashScope-Async":"enable"},"add_json_fields":{}},
              "response":{"task_id_path":"$.output.task_id","pending_status_path":"$.output.task_status"},
              "poll":{"method":"GET","path_template":"/api/v1/tasks/{task_id}","interval_ms":3000,
                "timeout_ms":600000,"max_attempts":200,
                "pending_statuses":["PENDING","RUNNING"],"success_statuses":["SUCCEEDED"],
                "failure_statuses":["FAILED","CANCELED"]},
              "result":{"images_path":"$.output.video_url"},
              "extra_allowed_hosts":[],"allow_insecure_http":false}}""";

    @Test
    @DisplayName("前端提交的视频请求体可保存、落盘并按 camelCase 回显")
    void frontendVideoPayloadIsAcceptedAndEchoed() throws Exception {
        HttpResponse<String> created = send("POST", "/api/models",
                videoModelJson("wan3-video-plus", "video", "[\"t2v\",\"i2v\"]", VIDEO_EXECUTION));
        assertEquals(201, created.statusCode(), created.body());

        String list = send("GET", "/api/models", null).body();
        assertTrue(list.contains("\"videoCapabilities\":[\"t2v\",\"i2v\"]"), list);
        assertTrue(list.contains("\"videoProtocol\":\"dashscope_video\""), list);
        assertTrue(list.contains("\"costPerSecond\":0.5"), list);
        assertTrue(list.contains("\"images_path\":\"$.output.video_url\""), list);

        ModelsConfig.ModelDefinition saved = config.getModels().getDefinitions().get("wan3-video-plus");
        assertEquals(ModelsConfig.ModelDefinition.TYPE_VIDEO, saved.getType());
        assertEquals(java.util.List.of("t2v", "i2v"), saved.getVideoCapabilities());
        assertTrue(saved.isVideoCapable());
        assertTrue(saved.getVideoExecution().isAsync());
        assertTrue(saved.videoExecutionViolation().isEmpty(),
                saved.videoExecutionViolation().orElse(""));
    }

    @Test
    @DisplayName("能力为空数组时后端才给出「至少声明一项视频能力」并整体拒绝（不落盘）")
    void emptyCapabilitiesIsTheOnlyWayToTriggerThatMessage() throws Exception {
        HttpResponse<String> rejected = send("POST", "/api/models",
                videoModelJson("no-cap-video", "video", "[]", VIDEO_EXECUTION));
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("至少声明一项视频能力"), rejected.body());
        assertNull(config.getModels().getDefinitions().get("no-cap-video"), "被拒绝的模型不得写入配置");
    }

    @Test
    @DisplayName("视频模型缺执行配置 / 非视频模型带视频字段都被明确拒绝")
    void inconsistentVideoFieldsAreRejected() throws Exception {
        // 有协议无执行配置
        String noExecution = """
                {"name":"no-exec-video","provider":"cctq","model":"no-exec-video","type":"video",
                 "videoCapabilities":["t2v"],"videoProtocol":"dashscope_video"}""";
        HttpResponse<String> missingExecution = send("POST", "/api/models", noExecution);
        assertEquals(400, missingExecution.statusCode(), missingExecution.body());
        assertTrue(missingExecution.body().contains("video_execution"), missingExecution.body());

        // 文本模型塞视频字段：拒绝而不是静默丢弃
        HttpResponse<String> textWithVideo = send("POST", "/api/models",
                videoModelJson("text-with-video", "text", "[\"t2v\"]", VIDEO_EXECUTION));
        assertEquals(400, textWithVideo.statusCode(), textWithVideo.body());
        assertTrue(textWithVideo.body().contains("仅对视频模型"), textWithVideo.body());
    }

    @Test
    @DisplayName("已有模型可通过 PUT 转为视频模型，视频字段整组生效")
    void existingModelCanBeConvertedToVideo() throws Exception {
        assertEquals(201, send("POST", "/api/models", """
                {"name":"convert-me","provider":"cctq","model":"convert-me","type":"text"}""").statusCode());

        HttpResponse<String> updated = send("PUT", "/api/models/convert-me",
                videoModelJson("convert-me", "video", "[\"r2v\",\"extend\"]", VIDEO_EXECUTION));
        assertEquals(200, updated.statusCode(), updated.body());

        ModelsConfig.ModelDefinition converted = config.getModels().getDefinitions().get("convert-me");
        assertEquals(ModelsConfig.ModelDefinition.TYPE_VIDEO, converted.getType());
        assertEquals(java.util.List.of("r2v", "extend"), converted.getVideoCapabilities());
        assertTrue(converted.videoExecutionViolation().isEmpty());

        // 转回文本模型：视频字段被清空，不残留脏配置
        HttpResponse<String> reverted = send("PUT", "/api/models/convert-me", """
                {"name":"convert-me","provider":"cctq","model":"convert-me","type":"text"}""");
        assertEquals(200, reverted.statusCode(), reverted.body());
        ModelsConfig.ModelDefinition back = config.getModels().getDefinitions().get("convert-me");
        assertEquals(ModelsConfig.ModelDefinition.TYPE_TEXT, back.getType());
        assertTrue(back.getVideoCapabilities().isEmpty(), "转回文本模型必须清空视频能力");
        assertNull(back.getVideoExecution());
    }
}
