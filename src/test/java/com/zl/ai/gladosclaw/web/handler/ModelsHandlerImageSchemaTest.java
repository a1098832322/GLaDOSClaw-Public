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

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型 API 的能力与参数 Schema（通用生图架构 Phase 1）：
 *
 * <ul>
 *   <li>{@code GET /api/models/image-schema/catalog} 只读模板目录并如实标注证据等级；</li>
 *   <li>{@code POST /api/models/image-schema/preview} 是 dry-run：返回将采用的 Schema、
 *       字段级 diff 与模板匹配，<b>绝不写 config.json</b>；</li>
 *   <li>保存阶段的 Schema 结构与协议一致性校验（不一致直接 400，不静默改写）；</li>
 *   <li>旧配置（无 image_parameter_schema）读取时按"派生"回显。</li>
 * </ul>
 */
@DisplayName("模型 API 能力与参数 Schema")
class ModelsHandlerImageSchemaTest {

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

    private Path configFile() {
        return tempHome.resolve(".glados").resolve("config.json");
    }

    private String configFileSnapshot() throws Exception {
        return Files.exists(configFile()) ? Files.readString(configFile()) : null;
    }

    // ==================== 模板目录 ====================

    @Test
    @DisplayName("模板目录只读返回，证据等级如实标注")
    void catalogReturnsTemplatesWithEvidence() throws Exception {
        HttpResponse<String> response = send("GET", "/api/models/image-schema/catalog", null);
        assertEquals(200, response.statusCode(), response.body());

        JsonNode payload = WebUtils.MAPPER.readTree(response.body());
        JsonNode templates = payload.get("templates");
        assertNotNull(templates);
        assertTrue(templates.size() >= 7, "至少覆盖 Phase 0 矩阵的 7 个协议：" + response.body());

        JsonNode qwen = null;
        for (JsonNode template : templates) {
            assertFalse(template.get("id").asText().isBlank());
            assertFalse(template.get("label").asText().isBlank());
            assertFalse(template.get("source").asText().isBlank());
            // 模板携带的 schema 协议必须与模板声明一致
            assertEquals(template.get("protocol").asText(),
                    template.get("schema").get("protocol").asText(), template.get("id").asText());
            assertNotNull(template.get("schema").get("capabilities"), template.get("id").asText());
            if ("qwen-image".equals(template.get("id").asText())) qwen = template;
        }
        assertNotNull(qwen, "应包含 qwen-image 模板");
        assertEquals("tested", qwen.get("evidence").asText(),
                "有 QWI 测试覆盖的模板才可标 tested");
    }

    @Test
    @DisplayName("模板目录不接受写方法")
    void catalogRejectsWrites() throws Exception {
        assertEquals(405, send("POST", "/api/models/image-schema/catalog", "{}").statusCode());
        assertEquals(405, send("GET", "/api/models/image-schema/preview", null).statusCode());
    }

    // ==================== dry-run 预览 ====================

    @Test
    @DisplayName("预览未显式配置 Schema 的模型：返回派生 Schema 且不写配置")
    void previewDerivesSchemaWithoutWritingConfig() throws Exception {
        // 先落一个真实模型，确保 config.json 已存在——否则"没写文件"的断言会退化为恒真
        String seed = """
                {"name":"seed-model","provider":"cctq","model":"sd-model",
                 "type":"image","imageCapabilities":["t2i"],"imageProtocol":"sd_webui"}""";
        assertEquals(201, send("POST", "/api/models", seed).statusCode());
        assertTrue(Files.exists(configFile()), "前置条件：config.json 应已写入");

        String before = configFileSnapshot();
        int definitionsBefore = config.getModels().getDefinitions().size();

        String body = """
                {"name":"preview-only","provider":"cctq","model":"qwen-image-3.0",
                 "type":"image","imageCapabilities":["t2i","i2i"],"imageProtocol":"dashscope_mm"}""";
        HttpResponse<String> response = send("POST", "/api/models/image-schema/preview", body);
        assertEquals(200, response.statusCode(), response.body());

        JsonNode payload = WebUtils.MAPPER.readTree(response.body());
        assertTrue(payload.get("ok").asBoolean(), response.body());
        assertEquals("derived", payload.get("schemaSource").asText());
        assertEquals("dashscope_mm", payload.get("schema").get("protocol").asText());
        assertEquals("qwen-image", payload.get("templateId").asText());
        assertEquals(0, payload.get("errors").size(), response.body());

        // dry-run：既不落盘、也不进内存配置
        assertEquals(before, configFileSnapshot(), "preview 不得写 config.json");
        assertEquals(definitionsBefore, config.getModels().getDefinitions().size(),
                "preview 不得改动内存配置");
        assertNull(config.getModels().getDefinitions().get("preview-only"));
    }

    @Test
    @DisplayName("预览与现存模型比对时返回字段级 diff")
    void previewReportsFieldLevelChanges() throws Exception {
        String create = """
                {"name":"image-a","provider":"cctq","model":"qwen-image-3.0",
                 "type":"image","imageCapabilities":["t2i","i2i"],"imageProtocol":"dashscope_mm"}""";
        assertEquals(201, send("POST", "/api/models", create).statusCode());

        String update = """
                {"name":"image-a","provider":"cctq","model":"qwen-image-3.0",
                 "type":"image","imageCapabilities":["t2i","i2i"],"imageProtocol":"dashscope_mm",
                 "imageParameterSchema":{"schema_version":1,"protocol":"dashscope_mm",
                   "capabilities":{"tasks":["t2i","i2i"],"mask_edit":true,
                     "batch_count":{"min":1,"max":2},
                     "reference_images":{"min":0,"max":1},"evidence":"configured",
                     "source":"管理员确认"},
                   "parameters":{"prompt":{"name":"prompt","type":"string","supported":true,"required":true},
                     "seed":{"name":"seed","type":"integer","supported":false}}}}""";
        HttpResponse<String> response = send("POST", "/api/models/image-schema/preview", update);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode payload = WebUtils.MAPPER.readTree(response.body());
        assertEquals("explicit", payload.get("schemaSource").asText());

        JsonNode changes = payload.get("changes");
        assertNotNull(changes, response.body());
        assertTrue(changes.size() >= 3, "应按字段输出 diff：" + response.body());
        boolean sawBatch = false;
        boolean sawMask = false;
        for (JsonNode change : changes) {
            if ("capabilities.batch_count.max".equals(change.get("field").asText())) {
                assertEquals("6", change.get("from").asText());
                assertEquals("2", change.get("to").asText());
                sawBatch = true;
            }
            if ("capabilities.mask_edit".equals(change.get("field").asText())) sawMask = true;
        }
        assertTrue(sawBatch, response.body());
        assertTrue(sawMask, "mask 能力变化必须出现在 diff 中：" + response.body());
    }

    @Test
    @DisplayName("预览不合法 Schema 时返回 400，且不写配置")
    void previewRejectsIllegalSchema() throws Exception {
        String seed = """
                {"name":"seed-model","provider":"cctq","model":"gpt-image-1",
                 "type":"image","imageCapabilities":["t2i"],"imageProtocol":"openai_images"}""";
        assertEquals(201, send("POST", "/api/models", seed).statusCode());
        assertTrue(Files.exists(configFile()), "前置条件：config.json 应已写入");

        String before = configFileSnapshot();
        String body = """
                {"name":"bad-preview","provider":"cctq","model":"gpt-image-1",
                 "type":"image","imageCapabilities":["t2i"],"imageProtocol":"openai_images",
                 "imageParameterSchema":{"protocol":"sd_webui","capabilities":{"tasks":["t2i"]},
                   "parameters":{}}}""";
        HttpResponse<String> response = send("POST", "/api/models/image-schema/preview", body);
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("不一致"), response.body());
        assertEquals(before, configFileSnapshot(), "预览失败也不得写配置");
    }

    // ==================== 保存阶段校验 ====================

    @Test
    @DisplayName("保存时 Schema 协议与 image_protocol 不一致 → 400，模型不入配置")
    void saveRejectsProtocolMismatch() throws Exception {
        String body = """
                {"name":"mismatch","provider":"cctq","model":"gpt-image-1",
                 "type":"image","imageCapabilities":["t2i"],"imageProtocol":"openai_images",
                 "imageParameterSchema":{"protocol":"sd_webui","capabilities":{"tasks":["t2i"]},
                   "parameters":{}}}""";
        HttpResponse<String> response = send("POST", "/api/models", body);
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("不一致"), response.body());
        assertNull(config.getModels().getDefinitions().get("mismatch"));
    }

    @Test
    @DisplayName("保存时 Schema 缺少已声明的图像能力 → 400（Schema 与 image_capabilities 必须一致）")
    void saveRejectsCapabilityMismatch() throws Exception {
        String body = """
                {"name":"task-mismatch","provider":"cctq","model":"gpt-image-1",
                 "type":"image","imageCapabilities":["t2i","i2i"],"imageProtocol":"openai_images",
                 "imageParameterSchema":{"protocol":"openai_images",
                   "capabilities":{"tasks":["t2i"],"evidence":"configured"},"parameters":{}}}""";
        HttpResponse<String> response = send("POST", "/api/models", body);
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("i2i"), response.body());
    }

    @Test
    @DisplayName("文本模型不得携带 Schema")
    void textModelRejectsSchema() throws Exception {
        String body = """
                {"name":"text-with-schema","provider":"cctq","model":"gpt-4o",
                 "type":"text",
                 "imageParameterSchema":{"protocol":"openai_images",
                   "capabilities":{"tasks":["t2i"],"evidence":"configured"},"parameters":{}}}""";
        HttpResponse<String> response = send("POST", "/api/models", body);
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("图像模型"), response.body());
    }

    @Test
    @DisplayName("合法 Schema 保存后原样回显并标记 explicit；未配置的标记 derived")
    void savedSchemaIsEchoedWithSource() throws Exception {
        String explicit = """
                {"name":"image-explicit","provider":"cctq","model":"qwen-image-3.0",
                 "type":"image","imageCapabilities":["t2i","i2i"],"imageProtocol":"dashscope_mm",
                 "imageParameterSchema":{"schema_version":1,"protocol":"dashscope_mm",
                   "capabilities":{"tasks":["t2i","i2i"],"mask_edit":false,
                     "batch_count":{"min":1,"max":6},"evidence":"configured","source":"管理员确认"},
                   "parameters":{"prompt":{"name":"prompt","type":"string","supported":true,"required":true}}}}""";
        assertEquals(201, send("POST", "/api/models", explicit).statusCode());

        String legacy = """
                {"name":"image-derived","provider":"cctq","model":"gpt-image-1",
                 "type":"image","imageCapabilities":["t2i"],"imageProtocol":"openai_images"}""";
        assertEquals(201, send("POST", "/api/models", legacy).statusCode());

        // 落盘保留显式 Schema（旧配置读取侧按派生，两者共存不互相改写）
        assertNotNull(config.getModels().getDefinitions().get("image-explicit").getImageParameterSchema());
        assertNull(config.getModels().getDefinitions().get("image-derived").getImageParameterSchema());

        JsonNode list = WebUtils.MAPPER.readTree(send("GET", "/api/models", null).body());
        JsonNode explicitNode = modelNode(list, "image-explicit");
        JsonNode derivedNode = modelNode(list, "image-derived");
        assertEquals("explicit", explicitNode.get("imageParameterSchemaSource").asText());
        assertEquals("configured",
                explicitNode.get("imageParameterSchema").get("capabilities").get("evidence").asText());
        // 派生 Schema 也回显（供前端渲染动态表单），但标记来源为 derived
        assertEquals("derived", derivedNode.get("imageParameterSchemaSource").asText());
        assertEquals("openai_images", derivedNode.get("imageParameterSchema").get("protocol").asText());
        assertEquals("derived",
                derivedNode.get("imageParameterSchema").get("capabilities").get("evidence").asText());
    }

    private static JsonNode modelNode(JsonNode list, String name) {
        for (JsonNode node : list) {
            if (name.equals(node.get("name").asText())) return node;
        }
        fail("列表中缺少模型 " + name + "：" + list);
        return null;
    }
}
