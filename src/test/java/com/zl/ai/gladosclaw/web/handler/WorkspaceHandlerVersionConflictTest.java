package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作空间写入的版本冲突、原子保存与路径边界（UX-03 / SAFE-04）。
 *
 * <p>对应需求文档「可直接定位的重点问题」中 WorkspaceHandler 一行：两个写入口
 * 原先是裸 {@code Files.writeString}，没有版本比较、没有原子替换、没有符号链接
 * 归属校验。本测试锁定修复后的行为，防止回退。</p>
 */
class WorkspaceHandlerVersionConflictTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());

        WorkspaceHandler handler = new WorkspaceHandler(config, new SecurityMiddleware(config));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/workspace", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    // ---------- HTTP 助手 ----------

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String jsonContent(String content) {
        // 内容里可能含引号/换行，交给 Jackson 太绕；这里只测 ASCII 内容。
        return "{\"content\":\"" + content.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
    }

    private static String jsonContentWithVersion(String content, String baseVersion) {
        return "{\"content\":\"" + content.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\",\"baseVersion\":\"" + baseVersion + "\"}";
    }

    /** /content 入口需要显式 path 字段（相对工作空间根）。 */
    private static String jsonPathContentVersion(String path, String content, String baseVersion) {
        return "{\"path\":\"" + path + "\",\"content\":\""
                + content.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\",\"baseVersion\":\"" + baseVersion + "\"}";
    }

    /** 从响应 JSON 中取出某个字段的原始值（字符串或字面量），够用即可。 */
    private static String field(String json, String name) {
        String marker = "\"" + name + "\":\"";
        int start = json.indexOf(marker);
        if (start >= 0) {
            start += marker.length();
            int end = json.indexOf('"', start);
            return end < 0 ? null : json.substring(start, end);
        }
        String literal = "\"" + name + "\":";
        int at = json.indexOf(literal);
        if (at < 0) return null;
        at += literal.length();
        int end = at;
        while (end < json.length() && json.charAt(end) != ',' && json.charAt(end) != '}') end++;
        return json.substring(at, end).trim();
    }

    // ---------- 版本冲突 ----------

    @Test
    void secondWriteWithStaleVersionReturns409AndKeepsServerContent() throws Exception {
        Files.writeString(workspace.resolve("NOTE.md"), "v1");

        HttpResponse<String> read = get("/api/workspace/files/NOTE.md");
        assertEquals(200, read.statusCode());
        String version = field(read.body(), "version");
        assertNotNull(version, "读取必须回版本号，否则前端无法做冲突检测");

        // 客户端 A 用读到的版本写入成功
        assertEquals(200, put("/api/workspace/files/NOTE.md",
                jsonContentWithVersion("A-wins", version)).statusCode());

        // 客户端 B 拿着同一个（已过期的）版本写入：必须 409，而不是静默覆盖 A
        HttpResponse<String> conflict = put("/api/workspace/files/NOTE.md",
                jsonContentWithVersion("B-loses", version));
        assertEquals(409, conflict.statusCode());
        assertEquals("true", field(conflict.body(), "conflict"),
                "冲突响应必须带 conflict 标记");
        assertNotNull(field(conflict.body(), "currentVersion"), "冲突响应必须带当前版本供前端对比");

        // 服务端内容保持 A 写入的值，B 的内容没有落盘
        assertEquals("A-wins", Files.readString(workspace.resolve("NOTE.md")));
    }

    @Test
    void writeWithCurrentVersionSucceeds() throws Exception {
        Files.writeString(workspace.resolve("NOTE.md"), "v1");
        String version = field(get("/api/workspace/files/NOTE.md").body(), "version");

        HttpResponse<String> response = put("/api/workspace/files/NOTE.md",
                jsonContentWithVersion("v2", version));

        assertEquals(200, response.statusCode());
        assertEquals("v2", Files.readString(workspace.resolve("NOTE.md")));
        assertNotNull(field(response.body(), "version"), "保存成功也要回新版本，供下一次保存使用");
    }

    @Test
    void writeWithoutBaseVersionKeepsLegacyBehavior() throws Exception {
        Files.writeString(workspace.resolve("NOTE.md"), "v1");

        // 不带 baseVersion：兼容 CLI/脚本调用，不做冲突检测但仍走原子替换
        assertEquals(200, put("/api/workspace/files/NOTE.md", jsonContent("v2")).statusCode());

        assertEquals("v2", Files.readString(workspace.resolve("NOTE.md")));
    }

    @Test
    void createNewFileWithBaseVersionIsAllowed() throws Exception {
        // 文件不存在时版本为 null，允许创建
        HttpResponse<String> response = put("/api/workspace/files/NEW.md",
                jsonContentWithVersion("fresh", "deadbeef"));

        assertEquals(200, response.statusCode());
        assertEquals("fresh", Files.readString(workspace.resolve("NEW.md")));
    }

    @Test
    void contentEndpointAlsoEnforcesVersionConflict() throws Exception {
        Files.writeString(workspace.resolve("NOTE.md"), "v1");
        // /content 的 path 参数相对工作空间根解析，不像 /files/{name} 那样隐式加前缀
        HttpResponse<String> read = get("/api/workspace/content?path=NOTE.md");
        assertEquals(200, read.statusCode(), read.body());
        String version = field(read.body(), "version");
        assertNotNull(version, "/content 读取也必须回版本号：" + read.body());

        assertEquals(200, put("/api/workspace/content",
                jsonPathContentVersion("NOTE.md", "A", version)).statusCode());
        assertEquals(409, put("/api/workspace/content",
                jsonPathContentVersion("NOTE.md", "B", version)).statusCode());
        assertEquals("A", Files.readString(workspace.resolve("NOTE.md")));
    }

    // ---------- 并发写入 ----------

    @Test
    void concurrentWritesWithSameVersionOnlyOneSucceeds() throws Exception {
        Files.writeString(workspace.resolve("RACE.md"), "base");
        String version = field(get("/api/workspace/files/RACE.md").body(), "version");

        int writers = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            final int index = i;
            tasks.add(() -> {
                start.await();
                return put("/api/workspace/files/RACE.md",
                        jsonContentWithVersion("writer-" + index, version)).statusCode();
            });
        }
        List<Future<Integer>> futures = new ArrayList<>();
        for (Callable<Integer> task : tasks) futures.add(pool.submit(task));
        start.countDown();

        int ok = 0;
        int conflicts = 0;
        for (Future<Integer> future : futures) {
            int status = future.get(30, TimeUnit.SECONDS);
            if (status == 200) ok++;
            else if (status == 409) conflicts++;
        }
        pool.shutdown();

        // 版本比较与写入在同一把锁内：只有一个能赢，其余全部 409，不会互相覆盖。
        assertEquals(1, ok, "同一版本并发写入只能有一个成功");
        assertEquals(writers - 1, conflicts, "其余写入必须报告冲突而不是静默覆盖");
        String finalContent = Files.readString(workspace.resolve("RACE.md"));
        assertTrue(finalContent.startsWith("writer-"), "最终内容必须是某一次完整写入，不能撕裂");
    }

    // ---------- 原子保存 ----------

    @Test
    void failedWriteLeavesOriginalContentAndNoTempFile() throws Exception {
        Path target = workspace.resolve("KEEP.md");
        Files.writeString(target, "original");

        // 目标路径被一个目录占用：原子替换必然失败
        Files.createDirectory(workspace.resolve("BLOCKED.md"));

        HttpResponse<String> response = put("/api/workspace/files/BLOCKED.md", jsonContent("nope"));
        assertNotEquals(200, response.statusCode(), "写入到目录必须失败而不是报告成功");
        assertTrue(Files.isDirectory(workspace.resolve("BLOCKED.md")), "失败后原目标保持为目录");

        assertEquals("original", Files.readString(target), "无关文件不受影响");

        // 没有临时文件残留
        try (var stream = Files.list(workspace)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().startsWith(".glados-write-")),
                    "失败写入必须清理临时文件");
        }
    }

    @Test
    void successfulWriteLeavesNoTempFile() throws Exception {
        Files.writeString(workspace.resolve("OK.md"), "v1");
        assertEquals(200, put("/api/workspace/files/OK.md", jsonContent("v2")).statusCode());

        try (var stream = Files.list(workspace)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().startsWith(".glados-write-")),
                    "成功写入也必须清理临时文件");
        }
    }

    // ---------- 路径边界 ----------

    @Test
    void rejectsSymlinkedDirectoryEscapingWorkspace() throws Exception {
        Path outside = Files.createTempDirectory("glados-outside");
        try {
            Path link = workspace.resolve("escape");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | IOException e) {
                return; // 平台不支持符号链接则跳过
            }

            HttpResponse<String> response = put("/api/workspace/files/escape/evil.md",
                    jsonContent("pwned"));

            assertEquals(403, response.statusCode(), "经符号链接目录写到工作空间外必须被拒");
            assertFalse(Files.exists(outside.resolve("evil.md")), "外部目录不得被写入");
        } finally {
            try (var stream = Files.walk(outside)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    @Test
    void rejectsSymlinkedFilePointingOutsideWorkspace() throws Exception {
        Path outside = Files.createTempFile("glados-outside", ".md");
        try {
            Files.writeString(outside, "secret");
            Path link = workspace.resolve("link.md");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | IOException e) {
                return;
            }

            HttpResponse<String> response = put("/api/workspace/files/link.md", jsonContent("overwrite"));

            assertEquals(403, response.statusCode(), "写穿指向外部的链接文件必须被拒");
            assertEquals("secret", Files.readString(outside), "外部文件内容不得被改写");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void rejectsTraversalOutsideWorkspace() throws Exception {
        Files.writeString(workspace.getParent().resolve("outside.md"), "x");

        assertEquals(403, put("/api/workspace/files/../outside.md", jsonContent("pwned")).statusCode());
    }

    @Test
    void missingWorkspaceRootReturnsServiceUnavailableNotInternalError() throws Exception {
        Config broken = new Config();
        broken.getAgent().setWorkspace(workspace.resolve("does-not-exist").toString());
        HttpServer brokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        brokenServer.createContext("/api/workspace",
                new WorkspaceHandler(broken, new SecurityMiddleware(broken))::handle);
        brokenServer.start();
        try {
            String brokenBase = "http://127.0.0.1:" + brokenServer.getAddress().getPort();
            // 用 /content 而不是 /files：/files 无 query 时走的是「预定义文件列表」，
            // 它按文件名逐个 exists 检查，不解析根目录，因此不触发根目录缺失分支。
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create(brokenBase + "/api/workspace/content?path=NOTE.md"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            // 配置的工作空间不存在是配置问题，必须与真正的服务故障区分开
            assertEquals(503, response.statusCode());
            assertTrue(response.body().contains("工作空间目录不存在"), response.body());
        } finally {
            brokenServer.stop(0);
        }
    }
}
