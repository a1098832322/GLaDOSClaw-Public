package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型生命周期状态与变更审计（通用生图架构 Phase 4）：
 *
 * <ul>
 *   <li><b>保存 ≠ 启用</b>：显式声明 enabled/verified 时必须能拿出自检凭据，
 *       否则 400 并给出可操作提示；</li>
 *   <li><b>旧配置零迁移</b>：不传 status 的保存既不写 status，也不改变有效状态；</li>
 *   <li><b>分级自检端点</b>：static 档零外网，通过后记 last_self_check 并把草稿推进到
 *       verified（<b>不</b>等于启用）；</li>
 *   <li><b>变更审计</b>：create/update/delete/self-check 各留一行，脱敏不含凭证；</li>
 *   <li>旧 test-image 端点保留但显式标注废弃。</li>
 * </ul>
 */
@DisplayName("模型状态门禁与变更审计")
class ModelsHandlerImageStatusTest {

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

    private static final String IMAGE_MODEL = """
            {"name":"image-a","provider":"cctq","model":"gpt-image-1",
             "type":"image","imageCapabilities":["t2i"],"imageProtocol":"openai_images"%s}""";

    private static String imageModelBody(String extraFields) {
        return String.format(IMAGE_MODEL, extraFields == null || extraFields.isBlank()
                ? "" : "," + extraFields);
    }

    private JsonNode modelNode(String name) throws Exception {
        JsonNode list = WebUtils.MAPPER.readTree(send("GET", "/api/models", null).body());
        for (JsonNode node : list) {
            if (name.equals(node.get("name").asText())) return node;
        }
        fail("列表中缺少模型 " + name + "：" + list);
        return null;
    }

    private Path changelogFile() {
        return workspace.resolve("config").resolve("models-changelog.jsonl");
    }

    private List<JsonNode> changelog() throws Exception {
        List<JsonNode> lines = new ArrayList<>();
        if (!Files.exists(changelogFile())) return lines;
        for (String line : Files.readAllLines(changelogFile(), StandardCharsets.UTF_8)) {
            if (!line.isBlank()) lines.add(WebUtils.MAPPER.readTree(line));
        }
        return lines;
    }

    // ==================== 保存 ≠ 启用 ====================

    @Test
    @DisplayName("不传 status 的保存保持旧行为：有效状态 enabled，且 config.json 里不写 status")
    void legacySaveWithoutStatusStaysEnabled() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());

        JsonNode node = modelNode("image-a");
        assertEquals("enabled", node.get("status").asText());
        assertFalse(node.get("statusExplicit").asBoolean(), "未显式配置过就不该声称显式");
        assertFalse(node.get("selfCheckPassed").asBoolean());

        JsonNode persisted = WebUtils.MAPPER.readTree(
                Files.readString(tempHome.resolve(".glados").resolve("config.json")));
        JsonNode stored = persisted.get("models").get("definitions").get("image-a");
        assertFalse(stored.has("status"),
                "旧前端不传 status，就不该凭空写入该字段：" + stored);
    }

    @Test
    @DisplayName("未自检就显式启用：400 且提示要做什么（保存≠启用）")
    void explicitEnableWithoutSelfCheckIsRejected() throws Exception {
        HttpResponse<String> response =
                send("POST", "/api/models", imageModelBody("\"status\":\"enabled\""));

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("保存≠启用"), response.body());
        assertTrue(response.body().contains("force=true"), "必须给出强制启用的出路：" + response.body());
        assertTrue(response.body().contains("自检"), response.body());
        assertNull(config.getModels().getDefinitions().get("image-a"), "被拒的模型不得入配置");
    }

    @Test
    @DisplayName("status 取值非法：400 且不静默兜底")
    void invalidStatusIsRejected() throws Exception {
        HttpResponse<String> response =
                send("POST", "/api/models", imageModelBody("\"status\":\"beta\""));

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("status 取值非法"), response.body());
        assertNull(config.getModels().getDefinitions().get("image-a"));
    }

    @Test
    @DisplayName("带 force 的显式启用：接受并落盘")
    void forceEnableIsAccepted() throws Exception {
        HttpResponse<String> response =
                send("POST", "/api/models", imageModelBody("\"status\":\"enabled\",\"force\":true"));

        assertEquals(201, response.statusCode(), response.body());
        JsonNode node = modelNode("image-a");
        assertEquals("enabled", node.get("status").asText());
        assertTrue(node.get("statusExplicit").asBoolean());
        JsonNode persisted = WebUtils.MAPPER.readTree(
                Files.readString(tempHome.resolve(".glados").resolve("config.json")));
        assertEquals("enabled", persisted.get("models").get("definitions")
                .get("image-a").get("status").asText(), "显式启用必须落盘");
    }

    // ==================== 分级自检 ====================

    @Test
    @DisplayName("草稿 → 静态自检通过 → 自动推进 verified（仍未启用）→ 显式启用")
    void draftSelfCheckThenExplicitEnable() throws Exception {
        assertEquals(201, send("POST", "/api/models",
                imageModelBody("\"status\":\"draft\"")).statusCode());
        assertEquals("draft", modelNode("image-a").get("status").asText());

        HttpResponse<String> checked =
                send("POST", "/api/models/image-a/self-check", "{\"mode\":\"static\"}");
        assertEquals(200, checked.statusCode(), checked.body());
        JsonNode result = WebUtils.MAPPER.readTree(checked.body());
        assertTrue(result.get("ok").asBoolean(), checked.body());
        assertEquals("OK", result.get("category").asText());
        assertFalse(result.get("networkSent").asBoolean(), "静态干跑零外网");
        assertFalse(result.get("details").get("preview").asText().isBlank(),
                "应返回将发送的请求预览");

        JsonNode afterSelfCheck = modelNode("image-a");
        assertEquals("verified", afterSelfCheck.get("status").asText(),
                "自检通过只推进到 verified");
        assertTrue(afterSelfCheck.get("selfCheckPassed").asBoolean());
        assertEquals("static", afterSelfCheck.get("lastSelfCheck").get("mode").asText());
        assertTrue(afterSelfCheck.get("lastSelfCheck").get("ok").asBoolean());
        // verified ≠ enabled：显式启用这一步不能被自检偷偷带走
        assertEquals(0, config.getModels().getDefinitions().get("image-a").isAutoSelectable() ? 1 : 0,
                "verified 不得参与自动选型");

        HttpResponse<String> enabled =
                send("PUT", "/api/models/image-a", "{\"status\":\"enabled\"}");
        assertEquals(200, enabled.statusCode(), enabled.body());
        assertEquals("enabled", modelNode("image-a").get("status").asText());
    }

    @Test
    @DisplayName("等待确认的自检不覆盖已有记录：记录的是「跑过什么」，不是「我没确认」")
    void awaitingConfirmDoesNotClobberEvidence() throws Exception {
        assertEquals(201, send("POST", "/api/models",
                imageModelBody("\"status\":\"draft\"")).statusCode());
        assertEquals(200, send("POST", "/api/models/image-a/self-check",
                "{\"mode\":\"static\"}").statusCode());
        assertEquals("static", modelNode("image-a").get("lastSelfCheck").get("mode").asText());

        // 云协议连通性探测：第一段只该回来"要确认"，一个请求都不发
        HttpResponse<String> probe = send("POST", "/api/models/image-a/self-check",
                "{\"mode\":\"connectivity\",\"confirm\":false}");
        assertEquals(200, probe.statusCode(), probe.body());
        JsonNode result = WebUtils.MAPPER.readTree(probe.body());
        assertEquals("CONFIRM_REQUIRED", result.get("category").asText(), probe.body());
        assertFalse(result.get("networkSent").asBoolean(), probe.body());

        // 记的是"没确认"而不是"配置有问题"：上一次通过的自检与状态必须原样还在，
        // 否则用户点一下再取消，就要重新自检才能启用
        JsonNode afterProbe = modelNode("image-a");
        assertEquals("static", afterProbe.get("lastSelfCheck").get("mode").asText(),
                "等待确认不该改写 last_self_check：" + afterProbe);
        assertTrue(afterProbe.get("selfCheckPassed").asBoolean());
        assertEquals("verified", afterProbe.get("status").asText());
        assertTrue(changelog().stream().noneMatch(line -> line.get("changedFields").has("last_self_check")
                        && line.get("changedFields").get("last_self_check").asText().contains("connectivity")),
                "审计里不该出现这次没跑起来的自检：" + changelog());
    }

    @Test
    @DisplayName("自检档位非法 → 400；模型不存在 → 404；非图像模型 → 400（不是 500）")
    void selfCheckRejectsBadRequests() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());
        assertEquals(201, send("POST", "/api/models",
                "{\"name\":\"text-a\",\"provider\":\"cctq\",\"model\":\"gpt-4o\"}").statusCode());

        HttpResponse<String> badMode =
                send("POST", "/api/models/image-a/self-check", "{\"mode\":\"deep\"}");
        assertEquals(400, badMode.statusCode(), badMode.body());
        assertTrue(badMode.body().contains("自检档位非法"), badMode.body());

        assertEquals(404, send("POST", "/api/models/nope/self-check", "{\"mode\":\"static\"}").statusCode());

        HttpResponse<String> notImage =
                send("POST", "/api/models/text-a/self-check", "{\"mode\":\"static\"}");
        assertEquals(400, notImage.statusCode(), notImage.body());
        assertTrue(notImage.body().contains("不是图像模型"), notImage.body());

        assertEquals(405, send("GET", "/api/models/image-a/self-check", null).statusCode());
    }

    @Test
    @DisplayName("最小真实生成第一步只报计划与费用：未配置单价时显式标记未知，不显示 ¥0")
    void minimalPreviewReportsUnknownCost() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());

        HttpResponse<String> response = send("POST", "/api/models/image-a/self-check",
                "{\"mode\":\"minimal\"}");
        assertEquals(200, response.statusCode(), response.body());

        JsonNode preview = WebUtils.MAPPER.readTree(response.body());
        assertEquals("gpt-image-1", preview.get("model").asText());
        assertEquals("image-a", preview.get("configName").asText());
        assertEquals(1, preview.get("count").asInt());
        assertTrue(preview.get("costUnknown").asBoolean(), response.body());
        assertTrue(preview.get("cost").get("amount").isNull(), "未知费用必须为 null：" + response.body());
        assertFalse(preview.get("cost").get("display").asText().contains("¥0"),
                "未知费用不得显示为 0：" + response.body());
        assertFalse(preview.get("confirmToken").asText().isBlank());
    }

    @Test
    @DisplayName("最小真实生成缺令牌 → 400，不会真的发起生成")
    void minimalWithoutTokenIsRejected() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());

        HttpResponse<String> response = send("POST", "/api/models/image-a/self-check",
                "{\"mode\":\"minimal\",\"confirmToken\":\"forged\"}");
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("令牌"), response.body());
    }

    // ==================== 变更审计 ====================

    @Test
    @DisplayName("create / update / delete 各留一行审计，含字段 diff，且不含凭证值")
    void changelogRecordsLifecycle() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());
        assertEquals(200, send("PUT", "/api/models/image-a",
                "{\"description\":\"生产用生图模型\"}").statusCode());
        assertEquals(200, send("DELETE", "/api/models/image-a", null).statusCode());

        List<JsonNode> lines = changelog();
        assertEquals(3, lines.size(), "审计行数：" + changelogFile());

        assertEquals("create", lines.get(0).get("action").asText());
        assertEquals("image-a", lines.get(0).get("model").asText());
        assertFalse(lines.get(0).get("actor").asText().isBlank(), "必须记录操作者");
        assertTrue(lines.get(0).get("changedFields").has("image_protocol"),
                lines.get(0).toString());

        assertEquals("update", lines.get(1).get("action").asText());
        assertEquals("生产用生图模型",
                lines.get(1).get("changedFields").get("description").asText());
        assertFalse(lines.get(1).get("changedFields").has("provider"),
                "未变更的字段不应出现在 diff 里：" + lines.get(1));

        assertEquals("delete", lines.get(2).get("action").asText());
        for (JsonNode line : lines) {
            assertFalse(line.toString().contains("sk-test"), "审计日志不得出现凭证：" + line);
        }
    }

    @Test
    @DisplayName("自检结果也进审计（action=self-check）")
    void changelogRecordsSelfCheck() throws Exception {
        assertEquals(201, send("POST", "/api/models",
                imageModelBody("\"status\":\"draft\"")).statusCode());
        assertEquals(200, send("POST", "/api/models/image-a/self-check",
                "{\"mode\":\"static\"}").statusCode());

        List<JsonNode> lines = changelog();
        JsonNode last = lines.get(lines.size() - 1);
        assertEquals("self-check", last.get("action").asText());
        assertEquals("ok:static", last.get("changedFields").get("last_self_check").asText());
        assertEquals("verified", last.get("changedFields").get("status").asText(),
                "状态推进也要如实记下来：" + last);
    }

    // ==================== 旧端点 ====================

    @Test
    @DisplayName("旧 test-image 端点保留但标注废弃（同步模型直接 400，零外网）")
    void testImageEndpointIsMarkedDeprecated() throws Exception {
        assertEquals(201, send("POST", "/api/models", imageModelBody(null)).statusCode());

        HttpResponse<String> response = send("POST", "/api/models/image-a/test-image", "{}");
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("同步模式"), response.body());

        JsonNode payload = WebUtils.MAPPER.readTree(response.body());
        assertTrue(payload.get("deprecated").asBoolean(), response.body());
        assertEquals("POST /api/models/{name}/self-check", payload.get("deprecatedBy").asText());
    }
}
