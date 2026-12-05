package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
 * 需求 §10 / §15.2：{@code DREAMS.md} 工作空间集成。
 *
 * <p>覆盖文件存在性、可读可写、后台梦境写入与编辑器保存的冲突保护。</p>
 */
class DreamDiaryWorkspaceTest {

    @TempDir Path workspace;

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

    private static String field(String json, String name) {
        String marker = "\"" + name + "\":\"";
        int start = json.indexOf(marker);
        if (start < 0) return null;
        start += marker.length();
        int end = json.indexOf('"', start);
        return end < 0 ? null : json.substring(start, end);
    }

    @Test
    void dreamsMdAppearsInTheCoreFileListOnlyWhenItExists() throws Exception {
        // 尚未产生日记：不显示、也不强行创建
        String empty = get("/api/workspace/files").body();
        assertFalse(empty.contains("DREAMS.md"));
        assertFalse(Files.exists(workspace.resolve("DREAMS.md")));

        new DreamDiaryStore(workspace.toString()).append("Deep Sleep", "- outcome: completed");

        String listed = get("/api/workspace/files").body();
        assertTrue(listed.contains("DREAMS.md"), "存在时必须与核心 Markdown 文件并列展示：" + listed);
    }

    @Test
    void dreamsMdCanBeReadAndEditedThroughTheWorkspaceEditor() throws Exception {
        new DreamDiaryStore(workspace.toString()).append("Deep Sleep", "- outcome: completed");

        HttpResponse<String> read = get("/api/workspace/files/DREAMS.md");
        assertEquals(200, read.statusCode());
        String version = field(read.body(), "version");
        assertNotNull(version, "读取必须回版本号，否则编辑器无法做冲突检测");

        HttpResponse<String> save = put("/api/workspace/files/DREAMS.md",
                "{\"content\":\"# Dream Diary\\n\\n手改内容\\n\",\"baseVersion\":\"" + version + "\"}");
        assertEquals(200, save.statusCode(), save.body());
        assertEquals("# Dream Diary\n\n手改内容\n", Files.readString(workspace.resolve("DREAMS.md")));
    }

    @Test
    void backgroundDreamWriteIsNotSilentlyOverwrittenByAStaleEditorSave() throws Exception {
        DreamDiaryStore store = new DreamDiaryStore(workspace.toString());
        store.append("Deep Sleep", "- 第一次整理");

        // 编辑器读到版本后停在这里
        String staleVersion = field(get("/api/workspace/files/DREAMS.md").body(), "version");

        // 后台梦境整理写入新内容
        store.append("Deep Sleep", "- 第二次整理");
        store.writeDiarySection("2026-09-25", "### 今天聊了什么\n- 后台生成");

        HttpResponse<String> save = put("/api/workspace/files/DREAMS.md",
                "{\"content\":\"用户草稿\",\"baseVersion\":\"" + staleVersion + "\"}");

        assertEquals(409, save.statusCode(), "过期版本必须冲突而不是静默覆盖");
        assertTrue(save.body().contains("梦境整理更新"), "DREAMS.md 的冲突原因要说清楚：" + save.body());
        String content = Files.readString(workspace.resolve("DREAMS.md"));
        assertTrue(content.contains("第二次整理"), "后台写入的内容不得被覆盖");
        assertTrue(content.contains("后台生成"));
        assertFalse(content.contains("用户草稿"));
    }

    @Test
    void savingWithTheFreshVersionAfterADreamWriteSucceeds() throws Exception {
        DreamDiaryStore store = new DreamDiaryStore(workspace.toString());
        store.append("Deep Sleep", "- 第一次整理");
        store.append("Deep Sleep", "- 第二次整理");

        String version = field(get("/api/workspace/files/DREAMS.md").body(), "version");
        HttpResponse<String> save = put("/api/workspace/files/DREAMS.md",
                "{\"content\":\"# Dream Diary\\n用户重写\\n\",\"baseVersion\":\"" + version + "\"}");

        assertEquals(200, save.statusCode(), "重新读取后保存必须成功，不能被永久挡住");
    }

    @Test
    void nonDreamFilesKeepTheGenericConflictMessage() throws Exception {
        Files.writeString(workspace.resolve("NOTE.md"), "v1");
        String version = field(get("/api/workspace/files/NOTE.md").body(), "version");
        put("/api/workspace/files/NOTE.md", "{\"content\":\"A\",\"baseVersion\":\"" + version + "\"}");

        HttpResponse<String> conflict = put("/api/workspace/files/NOTE.md",
                "{\"content\":\"B\",\"baseVersion\":\"" + version + "\"}");

        assertEquals(409, conflict.statusCode());
        assertTrue(conflict.body().contains("已被其他会话修改"));
        assertFalse(conflict.body().contains("梦境整理更新"));
    }
}
