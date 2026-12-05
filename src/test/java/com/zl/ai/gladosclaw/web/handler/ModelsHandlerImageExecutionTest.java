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
 * 模型管理 API 的 image_execution 字段（需求 §6.1 / §11.1）：
 * 保存校验矩阵、显式清空与"缺失=保持"语义、列表回显。
 */
@DisplayName("模型 API 异步执行配置")
class ModelsHandlerImageExecutionTest {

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
        provider.setApiBase("https://api.example.com");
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

    private static String asyncModelJson(String name, String extraExecutionFields) {
        return """
                {"name":"%s","provider":"cctq","model":"%s","type":"image",
                 "imageCapabilities":["t2i"],"imageProtocol":"openai_images",
                 "imageExecution":{"mode":"async","async_task":{"protocol":"rest_json_task",
                   "submit":{"method":"POST","path":"/v1/images/generations","add_json_fields":{"async":true}},
                   "response":{"task_id_path":"$.id","poll_url_path":"$.poll_url"},
                   "poll":{"method":"GET","path_template":"/v1/images/tasks/{task_id}",
                     "pending_statuses":["queued","in_progress"],"success_statuses":["completed"],
                     "failure_statuses":["failed"]},
                   "result":{"images_path":"$.result.data"}%s}}}"""
                .formatted(name, name, extraExecutionFields == null ? "" : "," + extraExecutionFields);
    }

    // ==================== 保存校验矩阵 ====================

    @Test
    @DisplayName("合法的 CCTQ 异步配置可保存并原样回显")
    void validAsyncConfigIsSavedAndEchoed() throws Exception {
        HttpResponse<String> created = send("POST", "/api/models", asyncModelJson("cctq-image", null));
        assertEquals(201, created.statusCode(), created.body());

        String list = send("GET", "/api/models", null).body();
        assertTrue(list.contains("\"imageExecution\""), list);
        assertTrue(list.contains("\"task_id_path\":\"$.id\""), list);
        assertTrue(list.contains("\"rest_json_task\""), list);
        assertTrue(list.contains("\"async\":true"), list);
        // 落盘配置同样保留（旧字段与新增字段共存）
        assertEquals(2, config.getModels().getDefinitions().get("cctq-image")
                .getImageExecution().getAsyncTask().getPoll().getPendingStatuses().size());
    }

    @Test
    @DisplayName("不兼容组合与结构错误在保存阶段被拒绝，不静默转模式")
    void invalidConfigurationsAreRejected() throws Exception {
        // 非 openai_images 协议 + async
        String wrongProtocol = """
                {"name":"bad-1","provider":"cctq","model":"m","type":"image",
                 "imageCapabilities":["t2i"],"imageProtocol":"dashscope",
                 "imageExecution":{"mode":"async","async_task":{"protocol":"rest_json_task",
                   "submit":{"path":"/x"},"response":{"task_id_path":"$.id"},
                   "poll":{"path_template":"/t/{task_id}","pending_statuses":["q"],
                     "success_statuses":["c"],"failure_statuses":["f"]},
                   "result":{"images_path":"$.data"}}}}""";
        HttpResponse<String> rejected = send("POST", "/api/models", wrongProtocol);
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("openai_images"), rejected.body());

        // 缺 task_id_path
        String missingTaskId = asyncModelJson("bad-2", null)
                .replace("\"task_id_path\":\"$.id\"", "\"task_id_path\":\"\"");
        assertTrue(send("POST", "/api/models", missingTaskId).body().contains("task_id_path"));

        // 状态集合重叠
        String overlapping = asyncModelJson("bad-3", null)
                .replace("\"pending_statuses\":[\"queued\",\"in_progress\"]",
                        "\"pending_statuses\":[\"completed\"]");
        assertTrue(send("POST", "/api/models", overlapping).body().contains("重叠"));

        // 非法字段路径（通配符仍拒绝）
        String badPath = asyncModelJson("bad-4", null)
                .replace("\"images_path\":\"$.result.data\"", "\"images_path\":\"$.data[*]\"");
        assertTrue(send("POST", "/api/models", badPath).body().contains("images_path"));

        // 未知 mode 必须拒绝
        String unknownMode = asyncModelJson("bad-5", null).replace("\"mode\":\"async\"", "\"mode\":\"auto\"");
        assertEquals(400, send("POST", "/api/models", unknownMode).statusCode());

        // 全部被拒绝，配置里不得留下任何模型
        for (String name : new String[]{"bad-1", "bad-2", "bad-3", "bad-4", "bad-5"}) {
            assertNull(config.getModels().getDefinitions().get(name), name + " 不得被写入配置");
        }
    }

    @Test
    @DisplayName("sync 模式不得携带 async_task；文本模型不得配置 image_execution")
    void syncAndTextCombinationsAreRejected() throws Exception {
        String syncWithTask = """
                {"name":"bad-sync","provider":"cctq","model":"m","type":"image",
                 "imageCapabilities":["t2i"],"imageProtocol":"openai_images",
                 "imageExecution":{"mode":"sync","async_task":{"protocol":"rest_json_task"}}}""";
        assertTrue(send("POST", "/api/models", syncWithTask).body().contains("不得配置 async_task"));

        String textWithExecution = """
                {"name":"bad-text","provider":"cctq","model":"m","type":"text",
                 "imageExecution":{"mode":"async"}}""";
        assertTrue(send("POST", "/api/models", textWithExecution).body().contains("图像模型"));
    }

    // ==================== 更新语义 ====================

    @Test
    @DisplayName("更新：显式 null 清空回同步，字段缺失保持现状")
    void updateClearsOnlyWhenExplicitlyNull() throws Exception {
        assertEquals(201, send("POST", "/api/models", asyncModelJson("cctq-image", null)).statusCode());

        // 字段缺失：只改描述，异步配置必须保持
        HttpResponse<String> kept = send("PUT", "/api/models/cctq-image",
                "{\"description\":\"只改描述\"}");
        assertEquals(200, kept.statusCode(), kept.body());
        assertTrue(config.getModels().getDefinitions().get("cctq-image").isAsyncExecution(),
                "缺失 imageExecution 时必须保持现状");
        assertTrue(send("GET", "/api/models", null).body().contains("\"mode\":\"async\""));

        // 显式 null：清空回同步
        HttpResponse<String> cleared = send("PUT", "/api/models/cctq-image",
                "{\"imageExecution\":null}");
        assertEquals(200, cleared.statusCode(), cleared.body());
        assertFalse(config.getModels().getDefinitions().get("cctq-image").isAsyncExecution(),
                "显式 null 必须清空回同步");
        String list = send("GET", "/api/models", null).body();
        assertFalse(list.contains("\"imageExecution\""), "清空后不再回显：" + list);

        // 切回同步后再次更新仍保持同步（不复活）
        assertEquals(200, send("PUT", "/api/models/cctq-image",
                "{\"description\":\"再次更新\"}").statusCode());
        assertFalse(config.getModels().getDefinitions().get("cctq-image").isAsyncExecution());
    }

    @Test
    @DisplayName("文本模型改类型为 image 时不会继承残留的执行配置")
    void textModelNeverCarriesExecutionConfig() throws Exception {
        assertEquals(201, send("POST", "/api/models", """
                {"name":"plain-text","provider":"cctq","model":"m","type":"text"}""").statusCode());
        assertNull(config.getModels().getDefinitions().get("plain-text").getImageExecution());

        // 显式给文本模型塞 imageExecution：拒绝而不是静默丢弃（需求 §10.5）
        HttpResponse<String> rejected = send("PUT", "/api/models/plain-text", """
                {"imageExecution":{"mode":"async","async_task":{"protocol":"rest_json_task"}}}""");
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("图像模型"), rejected.body());
        assertNull(config.getModels().getDefinitions().get("plain-text").getImageExecution());
    }

    // ==================== 测试配置端点 ====================

    @Test
    @DisplayName("test-image 对非异步/不存在模型给出可操作错误")
    void testImageEndpointRejectsIneligibleModels() throws Exception {
        assertEquals(201, send("POST", "/api/models", """
                {"name":"sync-image","provider":"cctq","model":"m","type":"image",
                 "imageCapabilities":["t2i"],"imageProtocol":"openai_images"}""").statusCode());

        HttpResponse<String> syncModel = send("POST", "/api/models/sync-image/test-image", "{}");
        assertEquals(400, syncModel.statusCode(), syncModel.body());
        assertTrue(syncModel.body().contains("同步模式"), syncModel.body());

        HttpResponse<String> missing = send("POST", "/api/models/nope/test-image", "{}");
        assertEquals(400, missing.statusCode(), missing.body());
        assertTrue(missing.body().contains("不存在"), missing.body());
    }
}
