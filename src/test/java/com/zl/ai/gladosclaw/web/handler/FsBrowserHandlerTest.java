package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Assumptions;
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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** /api/fs 目录浏览接口：只列一层、限范围、限条目、mkdir 校验。 */
class FsBrowserHandlerTest {

    @TempDir Path temp;

    private FsBrowserHandler handler;
    private Path workspace;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(temp.resolve("ws"));
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        handler = new FsBrowserHandler(config, new NoopSecurity(config));
    }

    @Test void listReturnsDirectoriesOnlySortedByName() throws Exception {
        Files.createDirectories(workspace.resolve("zeta"));
        Files.createDirectories(workspace.resolve("alpha"));
        Files.writeString(workspace.resolve("readme.md"), "# 文件不返回");

        JsonNode json = ok(list(workspace));

        assertTrue(json.path("ok").asBoolean());
        assertEquals(workspace.toRealPath().toString(), json.path("path").asText());
        assertEquals(List.of("alpha", "zeta"), names(json));
        assertFalse(json.path("truncated").asBoolean());
        assertTrue(json.path("roots").size() >= 1, "响应需带可浏览根，供选择器做快捷入口");
        assertTrue(json.path("entries").get(0).path("lastModified").asLong() > 0);
    }

    @Test void oversizedDirectoryIsTruncatedAtEntryLimit() throws Exception {
        for (int i = 0; i < FsBrowserHandler.MAX_ENTRIES + 5; i++) {
            Files.createDirectory(workspace.resolve(String.format("d%04d", i)));
        }

        JsonNode json = ok(list(workspace));

        assertEquals(FsBrowserHandler.MAX_ENTRIES, json.path("entries").size());
        assertTrue(json.path("truncated").asBoolean(), "超出上限必须标记 truncated，前端才能提示");
    }

    @Test void hiddenAndSystemDirectoriesAreNotListed() throws Exception {
        Files.createDirectories(workspace.resolve(".git"));
        Files.createDirectories(workspace.resolve("$RECYCLE.BIN"));
        Files.createDirectories(workspace.resolve("normal"));

        assertEquals(List.of("normal"), names(ok(list(workspace))));
    }

    @Test void symlinkPointingOutsideScopeIsHidden() throws Exception {
        assumePosix();
        Files.createDirectories(workspace.resolve("inside"));
        try {
            Files.createSymbolicLink(workspace.resolve("escape"), Path.of("/etc"));
        } catch (IOException | UnsupportedOperationException e) {
            return; // 环境不允许建符号链接（Windows 非开发者模式）时跳过
        }

        assertEquals(List.of("inside"), names(ok(list(workspace))));
    }

    @Test void missingDirectoryReportsPathNotAccessible() throws Exception {
        FakeExchange exchange = list(workspace.resolve("nope"));
        assertEquals(404, exchange.statusCode);
        JsonNode json = json(exchange);
        assertEquals("PATH_NOT_ACCESSIBLE", json.path("code").asText());
        assertFalse(json.path("ok").asBoolean());
        assertTrue(json.path("error").asText().contains("不存在"));
    }

    @Test void pathOutsideBrowseScopeIsRejected() throws Exception {
        assumePosix();
        FakeExchange exchange = get("/api/fs/list?path=" + encode("/etc"));
        handler.handle(exchange);
        assertEquals(403, exchange.statusCode);
        assertEquals("PATH_OUT_OF_SCOPE", json(exchange).path("code").asText());
    }

    @Test void filePathReportsNotADirectory() throws Exception {
        Path file = Files.writeString(workspace.resolve("note.txt"), "x");
        FakeExchange exchange = list(file);
        assertEquals(400, exchange.statusCode);
        assertEquals("PATH_NOT_DIRECTORY", json(exchange).path("code").asText());
    }

    @Test void statReportsCountForLargeDirectoryWarning() throws Exception {
        Files.createDirectories(workspace.resolve("projects"));
        Files.writeString(workspace.resolve("projects/a.txt"), "x");
        Files.writeString(workspace.resolve("projects/b.txt"), "x");

        JsonNode json = ok(stat("/api/fs/stat?path=" + encode(workspace.resolve("projects").toString()) + "&count=1"));

        assertTrue(json.path("exists").asBoolean());
        assertTrue(json.path("isDirectory").asBoolean());
        assertEquals(2, json.path("entryCount").asInt());
        assertFalse(json.path("entryCountTruncated").asBoolean());
        assertTrue(json.path("writable").asBoolean());
    }

    @Test void statWithoutCountSkipsEnumeration() throws Exception {
        JsonNode json = ok(stat("/api/fs/stat?path=" + encode(workspace.toString())));
        assertFalse(json.has("entryCount"), "默认不统计条目数，避免大目录上多花一次 readdir");
    }

    @Test void mkdirCreatesSingleLevelDirectory() throws Exception {
        JsonNode json = ok(mkdir(workspace, "new-folder"));

        Path created = workspace.toRealPath().resolve("new-folder");
        assertEquals(created.toString(), json.path("created").asText());
        assertTrue(Files.isDirectory(created));
    }

    @Test void mkdirRejectsExistingNameAndIllegalNames() throws Exception {
        Files.createDirectories(workspace.resolve("exists"));

        FakeExchange existing = mkdir(workspace, "exists");
        assertEquals(409, existing.statusCode);
        assertEquals("MKDIR_FAILED", json(existing).path("code").asText());

        for (String bad : List.of("..", "a/b", "a\\b", "", "con:", "x".repeat(101))) {
            FakeExchange exchange = mkdir(workspace, bad);
            assertEquals(400, exchange.statusCode, "非法名称应拒绝：" + bad);
            assertEquals("MKDIR_FAILED", json(exchange).path("code").asText());
        }
    }

    @Test void mkdirOutsideScopeIsRejected() throws Exception {
        assumePosix();
        FakeExchange exchange = new FakeExchange("POST", "/api/fs/mkdir",
                WebUtils.MAPPER.writeValueAsString(Map.of("path", "/etc", "name", "glados-test")));
        handler.handle(exchange);
        assertEquals(403, exchange.statusCode);
        assertEquals("PATH_OUT_OF_SCOPE", json(exchange).path("code").asText());
    }

    @Test void unknownFsRouteFallsThroughTo404() throws Exception {
        FakeExchange exchange = get("/api/fs/unknown");
        handler.handle(exchange);
        assertEquals(404, exchange.statusCode);
    }

    // ==================== 辅助 ====================

    private static void assumePosix() {
        Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"),
                "Windows 上盘符根覆盖全部路径，越界场景不成立");
    }

    private FakeExchange list(Path path) throws IOException {
        FakeExchange exchange = get("/api/fs/list?path=" + encode(path.toString()));
        handler.handle(exchange);
        return exchange;
    }

    private JsonNode ok(FakeExchange exchange) throws IOException {
        assertEquals(200, exchange.statusCode, exchange.responseBody());
        return json(exchange);
    }

    private static JsonNode json(FakeExchange exchange) throws IOException {
        return WebUtils.MAPPER.readTree(exchange.responseBody());
    }

    private static List<String> names(JsonNode json) {
        List<String> names = new ArrayList<>();
        json.path("entries").forEach((entry) -> names.add(entry.path("name").asText()));
        return names;
    }

    private static FakeExchange get(String pathAndQuery) throws IOException {
        return new FakeExchange("GET", pathAndQuery, null);
    }

    private FakeExchange stat(String pathAndQuery) throws IOException {
        FakeExchange exchange = get(pathAndQuery);
        handler.handle(exchange);
        return exchange;
    }

    private FakeExchange mkdir(Path parent, String name) throws IOException {
        FakeExchange exchange = new FakeExchange("POST", "/api/fs/mkdir",
                WebUtils.MAPPER.writeValueAsString(Map.of("path", parent.toString(), "name", name)));
        handler.handle(exchange);
        return exchange;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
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
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
