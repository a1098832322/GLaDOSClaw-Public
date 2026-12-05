package com.zl.ai.gladosclaw.web.handler;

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
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code GET /api/workspace/raw} 只读预览路由的闸门。
 *
 * <p>这条路由把工作空间里的文件原样吐字节，是本仓库里唯一这么做的地方
 * （{@code /api/workspace/content} 对二进制不下发内容字段），所以它的每道
 * 限制都要有测试压住：类型白名单、uploads 归属、DREAMS.md 隔离、路径逃逸、
 * 大小上限。任何一道被删掉都不该是静默的。</p>
 */
@DisplayName("工作空间原始字节预览路由的类型与隔离闸门")
class WorkspaceRawPreviewTest {

    @TempDir
    Path workspace;
    @TempDir
    Path customWorkspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private com.zl.ai.gladosclaw.session.SessionManager conversationSessions;

    /** 真实 PNG 头部 + 一段含 NUL 的负载：确保它不是"碰巧没有空字节的假二进制"。 */
    private static final byte[] PNG_BYTES = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 'I', 'H', 'D', 'R', 0x00, 0x00, 0x01, 0x00};

    private static final byte[] PDF_BYTES = {
            '%', 'P', 'D', 'F', '-', '1', '.', '7', '\n', '%', (byte) 0xE2, 0x00, 0x00};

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
        TeamConfig.TeamUser isolated = new TeamConfig.TeamUser();
        isolated.setRole("isolated");
        isolated.setEnabled(true);
        team.getUsers().put("charlie", isolated);
        team.getRoles().put("isolated", TeamConfig.TeamRole.of("none", java.util.List.of("operator.read"), "inherit"));

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        conversationSessions = new com.zl.ai.gladosclaw.session.SessionManager(workspace.resolve("sessions").toString());
        conversationSessions.getOrCreate("web:private").metadata().setWorkspacePath(customWorkspace.toString());
        TeamSessionStore teamSessions = new TeamSessionStore(workspace.toString());
        teamSessions.ensure("web:private", "alice");
        WorkspaceHandler handler = new WorkspaceHandler(config,
                new SecurityMiddleware(config, sessions),
                teamSessions, conversationSessions);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_WORKSPACE, handler::handle);
        server.createContext(WebUtils.API_LOCAL_FILE, handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (conversationSessions != null) conversationSessions.close();
    }

    private HttpResponse<byte[]> getBytes(String path, String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> get(String path, String username) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Authorization", "Bearer " + sessions.create(username))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String rawUrl(String relative) {
        return "/api/workspace/raw?path="
                + java.net.URLEncoder.encode(relative, StandardCharsets.UTF_8);
    }

    private static String localUrl(Path file) {
        return "/api/local-file?path=" + java.net.URLEncoder.encode(file.toString(), StandardCharsets.UTF_8);
    }

    @Test
    void localImagesAreAuthenticatedBoundedAndDoNotBypassAttachments() throws Exception {
        Path image = Files.write(workspace.resolve("image.png"), PNG_BYTES);
        HttpResponse<byte[]> ok = getBytes(localUrl(image), "alice");
        assertEquals(200, ok.statusCode());
        assertArrayEquals(PNG_BYTES, ok.body());
        assertEquals("nosniff", header(ok, "X-Content-Type-Options"));
        assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + localUrl(image))).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        Path upload = Files.createDirectories(workspace.resolve("uploads")).resolve("private.png");
        Files.write(upload, PNG_BYTES);
        assertEquals(403, getBytes(localUrl(upload), "alice").statusCode());
        assertEquals(404, getBytes(localUrl(image) + "&sessionKey=web%3Amissing", "alice").statusCode());
        Path huge = workspace.resolve("huge.png");
        try (var out = Files.newOutputStream(huge)) { out.write(new byte[20 * 1024 * 1024 + 1]); }
        assertEquals(413, getBytes(localUrl(huge), "alice").statusCode());
    }

    @Test
    void localMediaRespectsAccessAndValidatesFormat() throws Exception {
        byte[] videoBytes = Files.readAllBytes(Path.of("src/test/resources/media/sample.mp4"));
        Path video = Files.write(workspace.resolve("clip.mp4"), videoBytes);
        HttpResponse<byte[]> ok = getBytes(localUrl(video), "alice");
        assertEquals(200, ok.statusCode());
        assertEquals("video/mp4", header(ok, "Content-Type"));
        assertArrayEquals(videoBytes, ok.body());
        byte[] audioBytes = Files.readAllBytes(Path.of("src/test/resources/media/sample.wav"));
        Path audio = Files.write(workspace.resolve("voice.wav"), audioBytes);
        HttpResponse<byte[]> audioResponse = getBytes(localUrl(audio), "alice");
        assertEquals(200, audioResponse.statusCode());
        assertEquals("audio/wav", header(audioResponse, "Content-Type"));
        assertArrayEquals(audioBytes, audioResponse.body());
        Path webm = Files.copy(Path.of("src/test/resources/media/audio.webm"), workspace.resolve("audio.webm"));
        assertEquals("audio/webm", header(getBytes(localUrl(webm), "alice"), "Content-Type"));
        assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + localUrl(video))).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        Path upload = Files.createDirectories(workspace.resolve("uploads")).resolve("private.mp4");
        Files.write(upload, videoBytes);
        assertEquals(403, getBytes(localUrl(upload), "alice").statusCode());
        Path invalid = Files.writeString(workspace.resolve("invalid.mp3"), "not a media file");
        assertEquals(415, getBytes(localUrl(invalid), "alice").statusCode());
        Path custom = Files.write(customWorkspace.resolve("custom.mp4"), videoBytes);
        assertEquals(200, getBytes(localUrl(custom) + "&sessionKey=web%3Aprivate", "alice").statusCode());
        assertEquals(403, getBytes(localUrl(custom) + "&sessionKey=web%3Aprivate", "charlie").statusCode());
    }

    @Test
    void localSvgHasRestrictiveSecurityPolicy() throws Exception {
        Path svg = Files.writeString(workspace.resolve("image.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        HttpResponse<byte[]> response = getBytes(localUrl(svg), "alice");
        assertEquals(200, response.statusCode());
        assertEquals("image/svg+xml", header(response, "Content-Type"));
        assertTrue(header(response, "Content-Security-Policy").contains("default-src 'none'"));
        assertTrue(header(response, "Content-Security-Policy").contains("sandbox"));
        Path attachment = Files.createDirectories(workspace.resolve("uploads")).resolve("private.svg");
        Files.writeString(attachment, "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(workspace.toString())
                .record("uploads/private.svg", "alice", "private.svg");
        assertEquals(200, getBytes(localUrl(attachment), "alice").statusCode());
        assertEquals(403, getBytes(localUrl(attachment), "charlie").statusCode());
    }

    @Test
    void localImagesRespectSessionWorkspaceAndTeamAccess() throws Exception {
        Path image = Files.write(customWorkspace.resolve("private.png"), PNG_BYTES);
        String url = localUrl(image) + "&sessionKey=web%3Aprivate";
        assertEquals(200, getBytes(url, "alice").statusCode());
        assertEquals(403, getBytes(url, "charlie").statusCode());
        assertEquals(403, getBytes(localUrl(image), "alice").statusCode());
        Path uploaded = Files.createDirectories(customWorkspace.resolve("uploads")).resolve("private.png");
        Files.write(uploaded, PNG_BYTES);
        assertEquals(403, getBytes(localUrl(uploaded) + "&sessionKey=web%3Aprivate", "alice").statusCode());
    }

    private String header(HttpResponse<?> resp, String name) {
        return resp.headers().firstValue(name).orElse(null);
    }

    // ==================== 放行的类型 ====================

    @Test
    void pngIsServedInlineWithImageContentType() throws Exception {
        Files.write(workspace.resolve("chart.png"), PNG_BYTES);

        HttpResponse<byte[]> resp = getBytes(rawUrl("chart.png"), "alice");

        assertEquals(200, resp.statusCode());
        assertArrayEquals(PNG_BYTES, resp.body(), "必须原样回字节，不能做任何转码");
        assertEquals("image/png", header(resp, "Content-Type"));
        assertTrue(header(resp, "Content-Disposition").startsWith("inline"),
                "预览必须内联，否则 <img> 拿不到图：" + header(resp, "Content-Disposition"));
    }

    @Test
    void pdfIsServedInline() throws Exception {
        Files.write(workspace.resolve("report.pdf"), PDF_BYTES);

        HttpResponse<byte[]> resp = getBytes(rawUrl("report.pdf"), "alice");

        assertEquals(200, resp.statusCode());
        assertArrayEquals(PDF_BYTES, resp.body());
        assertEquals("application/pdf", header(resp, "Content-Type"));
        assertTrue(header(resp, "Content-Disposition").startsWith("inline"));
    }

    @Test
    void previewCarriesNosniffAgainstSniffingAttacks() throws Exception {
        Files.write(workspace.resolve("chart.png"), PNG_BYTES);

        HttpResponse<byte[]> resp = getBytes(rawUrl("chart.png"), "alice");

        assertEquals("nosniff", header(resp, "X-Content-Type-Options"),
                "缺 nosniff 时，伪装成图片的 HTML 会被浏览器嗅探成可执行内容");
    }

    @Test
    void nestedTeamOutputIsPreviewable() throws Exception {
        // 真实场景就是团队产出目录：teams/<team>/<project>/reports/x.png
        Path dir = workspace.resolve("teams/team-1/demo/reports");
        Files.createDirectories(dir);
        Files.write(dir.resolve("ind_resize_720x480.png"), PNG_BYTES);

        HttpResponse<byte[]> resp = getBytes(
                rawUrl("teams/team-1/demo/reports/ind_resize_720x480.png"), "alice");

        assertEquals(200, resp.statusCode());
        assertArrayEquals(PNG_BYTES, resp.body());
    }

    // ==================== 类型闸门 ====================

    @Test
    void nonPreviewableTypesAreRejected() throws Exception {
        Files.writeString(workspace.resolve("notes.md"), "# 标题");
        Files.writeString(workspace.resolve("data.txt"), "纯文本");
        Files.writeString(workspace.resolve("conf.json"), "{}");
        Files.write(workspace.resolve("payload.exe"), PNG_BYTES);
        Files.write(workspace.resolve("noext"), PNG_BYTES);

        for (String name : new String[] { "notes.md", "data.txt", "conf.json", "payload.exe", "noext" }) {
            assertEquals(415, getBytes(rawUrl(name), "alice").statusCode(),
                    name + " 不在预览白名单内，必须拒绝");
        }
    }

    /**
     * SVG 是可执行的 XML：同源内联展示等于把工作空间里任意一个文件变成
     * 存储型 XSS 的载荷。FilesHandler 早已按这条政策不接受 SVG 内联，
     * 预览路由不能反过来把它放进来。
     */
    @Test
    void svgIsRefusedEvenThoughItLooksLikeAnImage() throws Exception {
        Files.writeString(workspace.resolve("evil.svg"),
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>");

        assertEquals(415, getBytes(rawUrl("evil.svg"), "alice").statusCode(),
                "SVG 不得内联，否则是存储型 XSS 入口");
    }

    // ==================== 附件归属 ====================

    /**
     * uploads/ 位于工作空间根下，但另有一套按用户归属的读取校验（N-02，
     * 由 /api/files/... 承担）。预览路由若按"工作空间内即可读"放行，
     * 任何团队成员都能按路径读走他人上传的图片，把归属模型整个绕过去。
     */
    @Test
    void uploadsAreNotReadableThroughPreviewRoute() throws Exception {
        Path uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);
        Files.write(uploads.resolve("bob-private.png"), PNG_BYTES);

        HttpResponse<byte[]> resp = getBytes(rawUrl("uploads/bob-private.png"), "alice");

        assertEquals(403, resp.statusCode(), "附件必须走 /api/files/ 的归属校验");
        assertFalse(Arrays.equals(PNG_BYTES, resp.body()), "响应里不得出现附件字节");
    }

    // ==================== 日记隔离 ====================

    @Test
    void dreamDiaryAndItsArtifactsAreRefused() throws Exception {
        DreamDiaryStore diary = new DreamDiaryStore(workspace.toString());
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("alice", "2026-09-25", "alice 的私密日记");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");
        Files.writeString(workspace.resolve("DREAMS.md.bak-20260928120000"),
                Files.readString(workspace.resolve("DREAMS.md")));

        for (String name : new String[] { "DREAMS.md", "DREAMS.md.bak-20260928120000", "DREAMS.md.tmp" }) {
            HttpResponse<byte[]> resp = getBytes(rawUrl(name), "alice");
            assertEquals(403, resp.statusCode(), name + " 必须被拒绝");
            assertFalse(new String(resp.body(), StandardCharsets.UTF_8).contains("bob 的私密日记"),
                    name + " 不得泄露他人日记分区");
        }
    }

    // ==================== 路径与大小 ====================

    @Test
    void pathTraversalOutsideWorkspaceIsRefused() throws Exception {
        HttpResponse<byte[]> resp = getBytes(rawUrl("../../etc/passwd"), "alice");

        assertEquals(403, resp.statusCode());
    }

    @Test
    void missingFileIs404() throws Exception {
        assertEquals(404, getBytes(rawUrl("nope.png"), "alice").statusCode());
    }

    @Test
    void directoryIs404RatherThanAReadError() throws Exception {
        Files.createDirectories(workspace.resolve("folder.png"));
        assertEquals(404, getBytes(rawUrl("folder.png"), "alice").statusCode());
    }

    @Test
    void oversizedFileIsRejected() throws Exception {
        byte[] huge = new byte[(int) WebUtils.MAX_WORKSPACE_FILE_READ_SIZE + 1];
        Files.write(workspace.resolve("huge.png"), huge);

        assertEquals(413, getBytes(rawUrl("huge.png"), "alice").statusCode());
    }

    @Test
    void blankPathIs400() throws Exception {
        assertEquals(400, getBytes("/api/workspace/raw?path=", "alice").statusCode());
    }

    @Test
    void unauthenticatedRequestIsRefused() throws Exception {
        Files.write(workspace.resolve("chart.png"), PNG_BYTES);

        HttpResponse<String> anonymous = client.send(
                HttpRequest.newBuilder(URI.create(base + rawUrl("chart.png"))).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertTrue(anonymous.statusCode() == 401 || anonymous.statusCode() == 403,
                "匿名请求必须被拒绝，实际 " + anonymous.statusCode());
    }
}
