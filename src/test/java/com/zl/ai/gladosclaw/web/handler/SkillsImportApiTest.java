package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** POST /api/skills/import 的路由、编码与响应契约。 */
class SkillsImportApiTest {

    private SkillsHandler handler;

    @TempDir Path temp;

    @BeforeEach
    void setUp() {
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(temp.toString());
        SkillsLoader loader = new SkillsLoader(temp.toString(), null, null);
        handler = new SkillsHandler(config, loader, new NoopSecurity(config));
    }

    @Test void dryRunListsDetectedSkillsWithoutWriting() throws Exception {
        FakeExchange exchange = post(Map.of("dryRun", true, "filename", "bundle.zip",
                "data", base64(zip(Map.of(
                        "repo-main/skills/alpha/SKILL.md", skillMd("alpha", "第一个技能"),
                        "repo-main/skills/beta/SKILL.md", skillMd("beta", "第二个技能"))))));

        assertEquals(200, exchange.statusCode);
        JsonNode json = WebUtils.MAPPER.readTree(exchange.responseBody());
        assertTrue(json.path("ok").asBoolean());
        assertTrue(json.path("dryRun").asBoolean());
        assertEquals(2, json.path("skills").size());
        assertEquals("alpha", json.path("skills").get(0).path("name").asText());
        assertEquals("第一个技能", json.path("skills").get(0).path("description").asText());
        assertEquals(1, json.path("skills").get(0).path("files").asInt());
        assertFalse(json.path("skills").get(0).path("conflict").asBoolean());
        assertFalse(Files.exists(temp.resolve("skills/alpha")), "预检不得写入");
    }

    @Test void installWritesSkillAndReportsReplaced() throws Exception {
        Path existing = temp.resolve("skills/alpha");
        Files.createDirectories(existing);
        Files.writeString(existing.resolve("SKILL.md"), skillMd("alpha", "旧描述"));
        String archive = base64(zip(Map.of("alpha/SKILL.md", skillMd("alpha", "新描述"))));

        FakeExchange dryRun = post(Map.of("dryRun", true, "data", archive, "filename", "alpha.zip"));
        assertTrue(WebUtils.MAPPER.readTree(dryRun.responseBody()).path("skills").get(0).path("conflict").asBoolean());

        FakeExchange install = post(Map.of("data", archive, "filename", "alpha.zip", "policy", "overwrite"));
        assertEquals(200, install.statusCode);
        JsonNode json = WebUtils.MAPPER.readTree(install.responseBody());
        assertEquals("alpha", json.path("installed").get(0).path("name").asText());
        assertTrue(json.path("installed").get(0).path("replaced").asBoolean());
        assertTrue(Files.readString(existing.resolve("SKILL.md")).contains("新描述"));

        FakeExchange list = new FakeExchange("GET", "/api/skills", null);
        handler.handle(list);
        assertEquals(200, list.statusCode);
        assertTrue(list.responseBody().contains("\"alpha\""));
    }

    @Test void skipPolicyReportsSkippedNames() throws Exception {
        Path existing = temp.resolve("skills/alpha");
        Files.createDirectories(existing);
        Files.writeString(existing.resolve("SKILL.md"), skillMd("alpha", "旧描述"));
        FakeExchange exchange = post(Map.of("policy", "skip", "filename", "alpha.zip",
                "data", base64(zip(Map.of("alpha/SKILL.md", skillMd("alpha", "新描述"))))));

        assertEquals(200, exchange.statusCode);
        JsonNode json = WebUtils.MAPPER.readTree(exchange.responseBody());
        assertEquals(0, json.path("installed").size());
        assertEquals("alpha", json.path("skipped").get(0).asText());
        assertTrue(Files.readString(existing.resolve("SKILL.md")).contains("旧描述"));
    }

    @Test void missingDataIsRejectedWithReadableMessage() throws Exception {
        FakeExchange exchange = post(Map.of("filename", "x.zip"));
        assertEquals(400, exchange.statusCode);
        assertTrue(errorMessage(exchange).contains("缺少压缩包内容"));
    }

    @Test void invalidZipAndInvalidBase64AreRejected() throws Exception {
        FakeExchange notZip = post(Map.of("data", base64("这不是压缩包".getBytes(StandardCharsets.UTF_8))));
        assertEquals(400, notZip.statusCode);
        assertTrue(errorMessage(notZip).contains("ZIP"), errorMessage(notZip));

        FakeExchange badBase64 = post(Map.of("data", "@@@not-base64@@@"));
        assertEquals(400, badBase64.statusCode);
        assertTrue(errorMessage(badBase64).contains("Base64"), errorMessage(badBase64));
    }

    @Test void packageWithoutSkillMdExplainsExpectedStructure() throws Exception {
        FakeExchange exchange = post(Map.of("data", base64(zip(Map.of("docs/readme.md", "# 没有技能")))));
        assertEquals(400, exchange.statusCode);
        assertTrue(errorMessage(exchange).contains("SKILL.md"), errorMessage(exchange));
    }

    @Test void dataUriPrefixIsAccepted() throws Exception {
        String archive = "data:application/zip;base64," + base64(zip(Map.of("alpha/SKILL.md", skillMd("alpha", "前缀"))));
        FakeExchange exchange = post(Map.of("dryRun", true, "data", archive));
        assertEquals(200, exchange.statusCode);
        assertEquals("alpha", WebUtils.MAPPER.readTree(exchange.responseBody()).path("skills").get(0).path("name").asText());
    }

    // ==================== 辅助 ====================

    private FakeExchange post(Map<String, Object> payload) throws IOException {
        FakeExchange exchange = new FakeExchange("POST", "/api/skills/import",
                WebUtils.MAPPER.writeValueAsString(payload));
        handler.handle(exchange);
        return exchange;
    }

    private static String errorMessage(FakeExchange exchange) throws IOException {
        return WebUtils.MAPPER.readTree(exchange.responseBody()).path("error").asText();
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String skillMd(String name, String description) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n\n# 技能\n";
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : new LinkedHashMap<>(entries).entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static class NoopSecurity extends SecurityMiddleware {
        NoopSecurity(Config config) { super(config); }
        @Override public boolean preCheck(HttpExchange exchange) { return true; }
    }

    /** 最小 HttpExchange：只覆盖路由与 JSON 读写。 */
    private static class FakeExchange extends HttpExchange {
        private final String method;
        private final URI uri;
        private final Headers requestHeaders = new Headers();
        private final Headers responseHeaders = new Headers();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final InputStream requestBody;
        int statusCode = 0;

        FakeExchange(String method, String path, String requestBody) {
            this.method = method;
            this.uri = URI.create("http://127.0.0.1" + path);
            this.requestBody = new ByteArrayInputStream(
                    (requestBody == null ? "" : requestBody).getBytes(StandardCharsets.UTF_8));
        }

        String responseBody() { return body.toString(StandardCharsets.UTF_8); }

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return requestBody; }
        @Override public OutputStream getResponseBody() { return body; }
        @Override public void sendResponseHeaders(int code, long length) { this.statusCode = code; }
        @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 12345); }
        @Override public int getResponseCode() { return statusCode; }
        @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 8080); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { }
        @Override public void setStreams(InputStream i, OutputStream o) { }
        @Override public com.sun.net.httpserver.HttpPrincipal getPrincipal() { return null; }
    }
}
