package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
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
 * 验收 §1 P0：通用 {@code /api/workspace/content} 路由不能成为读取/覆盖他人日记的旁路。
 *
 * <p>专用 {@code /api/workspace/files/DREAMS.md} 路由早已按 actor 过滤，但通用 content
 * 路由此前直接读写文件，普通已认证用户即可读到原始 DREAMS.md、读到其他用户的日记
 * 分区，或用整体写入删掉他人分区。本测试锁定修复后的三条性质：读取过滤、保存合并、
 * 过期视图版本仍冲突；并覆盖大小写、相对/绝对路径与 URL 编码等路径变体。</p>
 */
@DisplayName("通用 workspace content 路由的 DREAMS.md 隔离")
class WorkspaceContentDreamDiaryIsolationTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        for (String name : new String[] { "alice", "bob" }) {
            TeamConfig.TeamUser user = new TeamConfig.TeamUser();
            user.setRole("owner");
            user.setEnabled(true);
            team.getUsers().put(name, user);
        }

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        WorkspaceHandler handler = new WorkspaceHandler(config,
                new SecurityMiddleware(config, sessions),
                new TeamSessionStore(workspace.toString()));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_WORKSPACE, handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private HttpResponse<String> get(String path, String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> putJson(String path, String username, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> deleteJson(String path, String username, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .header("Content-Type", "application/json")
                        .method("DELETE", HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 用 Jackson 解析响应字段：content 含换行，必须走真正的 JSON 解码而不是字符串截取。 */
    private static String field(String json, String name) {
        try {
            JsonNode node = WebUtils.MAPPER.readTree(json).path(name);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private static String contentBody(String content) {
        return "{\"path\":\"DREAMS.md\",\"content\":"
                + WebUtils.MAPPER.valueToTree(content) + "}";
    }

    private void seedDiaries() {
        DreamDiaryStore diary = new DreamDiaryStore(workspace.toString());
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("alice", "2026-09-25", "alice 的私密日记");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");
    }

    // ==================== 读取 ====================

    @Test
    void contentReadHidesOtherUsersDiaryPartitions() throws Exception {
        seedDiaries();

        HttpResponse<String> alice = get("/api/workspace/content?path=DREAMS.md", "alice");
        assertEquals(200, alice.statusCode(), alice.body());
        assertTrue(alice.body().contains("alice 的私密日记"), alice.body());
        assertFalse(alice.body().contains("bob 的私密日记"),
                "通用 content 路由不得泄露他人日记：" + alice.body());
        assertTrue(alice.body().contains("共享运行流水"), "共享内容仍然可见");

        // 另一半对称成立
        assertTrue(get("/api/workspace/content?path=DREAMS.md", "bob").body().contains("bob 的私密日记"));
    }

    @Test
    void contentReadFiltersCaseAndPathVariants() throws Exception {
        seedDiaries();

        for (String path : new String[] {
                "/api/workspace/content?path=DREAMS.md",
                "/api/workspace/content?path=dreams.md",
                "/api/workspace/content?path=Dreams.Md",
                "/api/workspace/content?path=" + java.net.URLEncoder.encode("DREAMS.md", StandardCharsets.UTF_8),
                "/api/workspace/content?path=" + java.net.URLEncoder.encode("./DREAMS.md", StandardCharsets.UTF_8),
                "/api/workspace/content?path=" + java.net.URLEncoder.encode(
                        workspace.resolve("DREAMS.md").toString(), StandardCharsets.UTF_8) }) {
            String body = get(path, "alice").body();
            assertFalse(body.contains("bob 的私密日记"),
                    "路径变体 " + path + " 必须归入同一保护逻辑：" + body);
        }
    }

    @Test
    void contentReadReportsTheFilteredViewVersion() throws Exception {
        seedDiaries();

        String filtered = field(get("/api/workspace/content?path=DREAMS.md", "alice").body(), "version");
        String dedicated = field(get("/api/workspace/files/DREAMS.md", "alice").body(), "version");

        assertNotNull(filtered);
        assertEquals(dedicated, filtered,
                "两条路由必须对同一用户回同一个可见视图版本，否则保存校验口径不一致");
    }

    // ==================== 保存 ====================

    @Test
    void contentSaveKeepsOtherUsersDiaryPartitions() throws Exception {
        seedDiaries();
        String version = field(get("/api/workspace/content?path=DREAMS.md", "alice").body(), "version");
        String visible = field(get("/api/workspace/content?path=DREAMS.md", "alice").body(), "content");
        assertNotNull(visible);

        // 在 alice 自己的日记分区里改内容 + 写一句备注：只应对 alice 可见
        String submitted = visible
                .replace("alice 的私密日记", "alice 改写的私密日记")
                .replace(DreamDiaryStore.RUN_LOG_END, "- alice 的补充\n" + DreamDiaryStore.RUN_LOG_END);
        HttpResponse<String> save = putJson("/api/workspace/content", "alice",
                "{\"path\":\"DREAMS.md\",\"content\":"
                        + WebUtils.MAPPER.valueToTree(submitted)
                        + ",\"baseVersion\":\"" + version + "\"}");
        assertEquals(200, save.statusCode(), save.body());

        String onDisk = Files.readString(workspace.resolve("DREAMS.md"));
        assertTrue(onDisk.contains("bob 的私密日记"), "通用保存不得删掉他人分区：" + onDisk);
        assertTrue(onDisk.contains("alice 改写的私密日记"));
        assertTrue(onDisk.contains("共享运行流水"));
        // bob 仍然只看得到自己的
        String bobView = get("/api/workspace/content?path=DREAMS.md", "bob").body();
        assertTrue(bobView.contains("bob 的私密日记"));
        assertFalse(bobView.contains("alice 改写的私密日记"), bobView);
    }

    @Test
    void contentSaveWithStaleFilteredVersionConflicts() throws Exception {
        seedDiaries();
        String stale = field(get("/api/workspace/content?path=DREAMS.md", "alice").body(), "version");

        // 后台梦境整理更新了 alice 自己的分区
        new DreamDiaryStore(workspace.toString())
                .writeDiarySection("alice", "2026-09-25", "alice 的私密日记（第二版）");

        HttpResponse<String> save = putJson("/api/workspace/content", "alice",
                "{\"path\":\"DREAMS.md\",\"content\":\"用户草稿\",\"baseVersion\":\"" + stale + "\"}");

        assertEquals(409, save.statusCode(), "过期视图版本必须冲突而不是静默覆盖");
        assertTrue(save.body().contains("梦境整理更新"), save.body());
        String onDisk = Files.readString(workspace.resolve("DREAMS.md"));
        assertFalse(onDisk.contains("用户草稿"));
        assertTrue(onDisk.contains("alice 的私密日记（第二版）"));
    }

    @Test
    void contentSaveRejectsOverwriteThatOnlyKeepsTheActorsOwnView() throws Exception {
        seedDiaries();

        // 不带 baseVersion 的整体写入：仍必须保留他人分区（合并保护不依赖版本字段）
        HttpResponse<String> save = putJson("/api/workspace/content", "alice",
                contentBody("# Dream Diary\n\nalice 重写\n"));
        assertEquals(200, save.statusCode(), save.body());

        String onDisk = Files.readString(workspace.resolve("DREAMS.md"));
        assertTrue(onDisk.contains("bob 的私密日记"), "缺少版本字段也不能绕过合并保护：" + onDisk);
        assertTrue(onDisk.contains("alice 重写"));
    }

    // ==================== 删除 / 重命名 ====================

    @Test
    void deleteOfSharedDreamDiaryIsRefusedInTeamMode() throws Exception {
        seedDiaries();

        HttpResponse<String> denied = deleteJson("/api/workspace/delete", "alice",
                "{\"path\":\"DREAMS.md\"}");

        assertEquals(403, denied.statusCode(), denied.body());
        assertTrue(Files.exists(workspace.resolve("DREAMS.md")), "拒绝后文件必须原样保留");
        assertTrue(Files.readString(workspace.resolve("DREAMS.md")).contains("bob 的私密日记"));
    }

    @Test
    void renameOfSharedDreamDiaryIsRefusedInTeamMode() throws Exception {
        seedDiaries();

        HttpResponse<String> moving = putJson("/api/workspace/rename", "alice",
                "{\"path\":\"DREAMS.md\",\"newName\":\"ARCHIVE.md\"}");
        assertEquals(403, moving.statusCode(), moving.body());
        assertTrue(Files.exists(workspace.resolve("DREAMS.md")));

        // 反向：把别的文件改名成 DREAMS.md 会整体替换共享内容，同样拒绝
        Files.writeString(workspace.resolve("OTHER.md"), "别的文件");
        HttpResponse<String> landing = putJson("/api/workspace/rename", "alice",
                "{\"path\":\"OTHER.md\",\"newName\":\"DREAMS.md\"}");
        assertEquals(403, landing.statusCode(), landing.body());
        assertTrue(Files.readString(workspace.resolve("DREAMS.md")).contains("bob 的私密日记"));
    }

    // ==================== 日记派生文件（备份 / 临时） ====================

    /**
     * 回归：{@code DREAMS.md.bak-*} 是认领流程生成的整份备份，含每个用户的日记分区。
     * 它此前不在隔离判定范围内（判定只认文件名恰为 DREAMS.md），任何团队成员都能
     * 通过通用 content 路由读到所有人的日记原文。
     */
    @Test
    void dreamDiaryBackupIsNotReadableThroughContentRoute() throws Exception {
        seedDiaries();
        String backupName = "DREAMS.md.bak-20260928120000";
        Files.writeString(workspace.resolve(backupName),
                Files.readString(workspace.resolve("DREAMS.md")), StandardCharsets.UTF_8);

        HttpResponse<String> read = get("/api/workspace/content?path=" + backupName, "alice");

        assertEquals(403, read.statusCode(), read.body());
        assertNull(field(read.body(), "content"), "备份内容绝不能出现在响应里");
        assertFalse(read.body().contains("bob 的私密日记"), "不得泄露他人日记分区：" + read.body());
    }

    @Test
    void dreamDiaryTempFileIsNotReadableThroughContentRoute() throws Exception {
        seedDiaries();
        Files.writeString(workspace.resolve("DREAMS.md.tmp"),
                Files.readString(workspace.resolve("DREAMS.md")), StandardCharsets.UTF_8);

        HttpResponse<String> read = get("/api/workspace/content?path=DREAMS.md.tmp", "alice");

        assertEquals(403, read.statusCode(), read.body());
        assertFalse(read.body().contains("bob 的私密日记"), read.body());
    }

    @Test
    void dreamDiaryArtifactsAreHiddenFromDirectoryListing() throws Exception {
        seedDiaries();
        Files.writeString(workspace.resolve("DREAMS.md.bak-20260928120000"), "备份");
        Files.writeString(workspace.resolve("DREAMS.md.tmp"), "临时");

        HttpResponse<String> listing = get("/api/workspace/files?path=.", "alice");

        assertEquals(200, listing.statusCode(), listing.body());
        assertFalse(listing.body().contains("DREAMS.md.bak-"), "备份不应出现在列表：" + listing.body());
        assertFalse(listing.body().contains("DREAMS.md.tmp"), "临时文件不应出现在列表：" + listing.body());
        assertTrue(listing.body().contains("DREAMS.md"), "DREAMS.md 本身仍应可见");
    }

    @Test
    void dreamDiaryArtifactsCannotBeWrittenOrDeleted() throws Exception {
        seedDiaries();
        String backupName = "DREAMS.md.bak-20260928120000";
        Files.writeString(workspace.resolve(backupName), "备份原文");

        HttpResponse<String> write = putJson("/api/workspace/content", "alice",
                "{\"path\":\"" + backupName + "\",\"content\":\"替换\"}");
        assertEquals(403, write.statusCode(), write.body());
        assertEquals("备份原文", Files.readString(workspace.resolve(backupName)));

        HttpResponse<String> delete = deleteJson("/api/workspace/delete", "alice",
                "{\"path\":\"" + backupName + "\"}");
        assertEquals(403, delete.statusCode(), delete.body());
        assertTrue(Files.exists(workspace.resolve(backupName)), "拒绝后备份必须原样保留");
    }

    // ==================== 整体工作空间操作 ====================

    /**
     * 回归：{@code {"path":"."}} 会解析到工作空间根。根不是 DREAMS.md 本身
     * （文件名是目录名），因此此前不触发 DREAMS.md 的删除保护，递归删除会连带
     * 删掉 DREAMS.md 与所有用户的日记分区。
     */
    @Test
    void deleteOfWorkspaceRootIsRefusedInTeamMode() throws Exception {
        seedDiaries();

        HttpResponse<String> denied = deleteJson("/api/workspace/delete", "alice", "{\"path\":\".\"}");

        assertEquals(403, denied.statusCode(), denied.body());
        assertTrue(Files.exists(workspace.resolve("DREAMS.md")), "工作空间不得被整体删除");
        assertTrue(Files.readString(workspace.resolve("DREAMS.md")).contains("bob 的私密日记"));
    }

    @Test
    void deleteOfWorkspaceRootViaTraversalIsRefusedInTeamMode() throws Exception {
        seedDiaries();
        Files.createDirectories(workspace.resolve("sub"));

        HttpResponse<String> denied = deleteJson("/api/workspace/delete", "alice",
                "{\"path\":\"sub/..\"}");

        assertEquals(403, denied.statusCode(), denied.body());
        assertTrue(Files.exists(workspace.resolve("DREAMS.md")));
    }

    @Test
    void renameOfWorkspaceRootIsRefusedInTeamMode() throws Exception {
        seedDiaries();

        HttpResponse<String> denied = putJson("/api/workspace/rename", "alice",
                "{\"path\":\".\",\"newName\":\"ws2\"}");

        assertEquals(403, denied.statusCode(), denied.body());
        assertTrue(Files.exists(workspace.resolve("DREAMS.md")));
    }

    /**
     * 回归：提交体里伪造的<b>他人</b>分区必须被丢弃。他人内容只能以磁盘为准，
     * 由合并流程重新插入；否则任何用户都能把内容塞进别人的日记分区，
     * 且因分区定位只认第一次出现，对方后续正常写入也清不掉伪造块。
     */
    @Test
    void forgedForeignDiarySectionIsRejected() throws Exception {
        seedDiaries();
        String forged = """
                # Dream Diary

                <!-- diary:bob:2026-09-25:start -->
                ## 2026-09-25 对话日记

                alice 伪造的 bob 日记
                <!-- diary:2026-09-25:end -->
                """;

        HttpResponse<String> save = putJson("/api/workspace/content", "alice",
                contentBody(forged));
        assertEquals(200, save.statusCode(), save.body());

        // bob 读自己的日记：磁盘原文必须胜出，伪造块不得出现
        HttpResponse<String> bobView = get("/api/workspace/content?path=DREAMS.md", "bob");
        assertEquals(200, bobView.statusCode(), bobView.body());
        String bobContent = field(bobView.body(), "content");
        assertNotNull(bobContent, bobView.body());
        assertFalse(bobContent.contains("alice 伪造的 bob 日记"),
                "伪造的他人分区内容不得进入对方的日记：" + bobContent);
        assertTrue(bobContent.contains("bob 的私密日记"),
                "磁盘上 bob 的真实内容必须保留：" + bobContent);
    }

    @Test
    void forgedForeignSectionIsNotPersistedToDisk() throws Exception {
        seedDiaries();
        String forged = """
                <!-- diary:bob:2026-09-25:start -->
                alice 伪造的 bob 日记
                <!-- diary:2026-09-25:end -->
                """;

        assertEquals(200, putJson("/api/workspace/content", "alice",
                contentBody(forged)).statusCode());

        String onDisk = Files.readString(workspace.resolve("DREAMS.md"));
        assertFalse(onDisk.contains("alice 伪造的 bob 日记"), "伪造块不得落盘：" + onDisk);
        assertTrue(onDisk.contains("bob 的私密日记"), onDisk);
    }

    // ==================== 单用户部署不受影响 ====================

    @Test
    void singleUserDeploymentKeepsTheRawContentBehaviour() throws Exception {
        Config solo = new Config();
        solo.getAgent().setWorkspace(workspace.toString());
        AuthSessionStore soloSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        HttpServer soloServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        soloServer.createContext(WebUtils.API_WORKSPACE, new WorkspaceHandler(solo,
                new SecurityMiddleware(solo, soloSessions), new TeamSessionStore(workspace.toString()))::handle);
        soloServer.start();
        try {
            DreamDiaryStore diary = new DreamDiaryStore(workspace.toString());
            diary.append("Deep Sleep", "- 共享运行流水");
            diary.writeDiarySection("2026-09-25", "旧式共享日记");
            String soloBase = "http://127.0.0.1:" + soloServer.getAddress().getPort();

            HttpResponse<String> read = client.send(HttpRequest.newBuilder(
                            URI.create(soloBase + "/api/workspace/content?path=DREAMS.md")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, read.statusCode(), read.body());
            assertTrue(read.body().contains("旧式共享日记"),
                    "未启用团队时不得过滤任何内容：" + read.body());

            // 删除也不再被拦截
            HttpResponse<String> removed = client.send(HttpRequest.newBuilder(
                            URI.create(soloBase + "/api/workspace/delete"))
                            .header("Content-Type", "application/json")
                            .method("DELETE", HttpRequest.BodyPublishers.ofString("{\"path\":\"DREAMS.md\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, removed.statusCode(), removed.body());
            assertFalse(Files.exists(workspace.resolve("DREAMS.md")));
        } finally {
            soloServer.stop(0);
        }
    }
}
