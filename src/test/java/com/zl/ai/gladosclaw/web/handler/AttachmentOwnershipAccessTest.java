package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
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
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-02：附件归属授权的端到端边界（团队认证模式）。
 *
 * <p>授权契约（2026-09-22 用户拍板）：上传者本人、operator.admin（owner 角色）、
 * 角色允许查看他人会话（sessionsOthers != "none"）可读他人附件；收紧角色拒绝；
 * 无归属记录的历史文件放行已认证用户；拒绝时无内容泄露。</p>
 */
class AttachmentOwnershipAccessTest {
    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private Path uploads;

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    @BeforeEach
    void setUp() throws Exception {
        uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);

        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("admin", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        // 收紧角色：不能查看他人会话，也没有 admin scope。
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        AttachmentOwnershipStore ownership = new AttachmentOwnershipStore(workspace.toString());

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/upload", new UploadHandler(config, security, ownership)::handle);
        server.createContext("/api/files", new FilesHandler(config, security, ownership)::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }

    private String bearer(String username) {
        return "Bearer " + sessions.create(username);
    }

    private HttpResponse<byte[]> get(String path, String auth) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path)).GET();
        if (auth != null) builder.header("Authorization", auth);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> postUpload(String auth, String name) throws Exception {
        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG);
        String body = "{\"images\":[{\"data\":\"" + dataUri + "\",\"name\":\"" + name + "\",\"type\":\"image/png\"}]}";
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/upload"))
                        .header("Authorization", auth)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void uploadRegistersOwnerAndOnlyPermittedUsersCanRead() throws Exception {
        HttpResponse<byte[]> upload = postUpload(bearer("alice"), "photo.png");
        assertEquals(200, upload.statusCode());
        String savedPath = new String(upload.body(), StandardCharsets.UTF_8);
        assertTrue(savedPath.contains("uploads/"), savedPath);
        String relative = savedPath.replaceAll(".*?(uploads/[a-z0-9]+\\.png).*", "$1");

        // 上传者本人可读
        assertEquals(200, get("/api/files/" + relative, bearer("alice")).statusCode());
        // 同角色 owner（operator.admin scope）可读
        assertEquals(200, get("/api/files/" + relative, bearer("admin")).statusCode());
        // 收紧角色（sessionsOthers=none 且无 admin scope）拒绝，且无内容泄露
        HttpResponse<byte[]> denied = get("/api/files/" + relative, bearer("bob"));
        assertEquals(403, denied.statusCode());
        String deniedBody = new String(denied.body(), StandardCharsets.UTF_8);
        assertFalse(deniedBody.contains("PNG"), () -> "拒绝响应不得泄露文件内容: " + deniedBody);
        assertFalse(java.util.Arrays.equals(denied.body(), PNG), "拒绝响应不得泄露文件字节");
        // 未认证拒绝（团队认证已启用）
        assertEquals(401, get("/api/files/" + relative, null).statusCode());
    }

    @Test
    void unregisteredLegacyFileStaysReadableToAuthenticatedUsers() throws Exception {
        Files.write(uploads.resolve("legacy.png"), PNG);
        // 历史文件无归属记录：放行已认证用户（用户拍板），含收紧角色。
        assertEquals(200, get("/api/files/uploads/legacy.png", bearer("bob")).statusCode());
        assertEquals(401, get("/api/files/uploads/legacy.png", null).statusCode());
    }

    @Test
    void ownershipRegistrySurvivesRestart() throws Exception {
        HttpResponse<byte[]> upload = postUpload(bearer("alice"), "kept.png");
        assertEquals(200, upload.statusCode());
        String savedPath = new String(upload.body(), StandardCharsets.UTF_8);
        String relative = savedPath.replaceAll(".*?(uploads/[a-z0-9]+\\.png).*", "$1");

        // 重启（新实例从 state/ 重新加载）后归属仍然生效。
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        AttachmentOwnershipStore restarted = new AttachmentOwnershipStore(workspace.toString());
        assertEquals("alice", restarted.ownerOf(relative));
        assertFalse(restarted.canRead(config, "bob", relative));
        assertTrue(restarted.canRead(config, "alice", relative));
    }

    @Test
    void servedBytesAreIdenticalToUploadedOnes() throws Exception {
        HttpResponse<byte[]> upload = postUpload(bearer("alice"), "same.png");
        assertEquals(200, upload.statusCode());
        String savedPath = new String(upload.body(), StandardCharsets.UTF_8);
        String relative = savedPath.replaceAll(".*?(uploads/[a-z0-9]+\\.png).*", "$1");
        HttpResponse<byte[]> served = get("/api/files/" + relative, bearer("alice"));
        assertEquals(200, served.statusCode());
        assertArrayEquals(PNG, served.body());
    }

    @Test
    void generatedVideoRequiresOwnershipIncludingForRangeRequests() throws Exception {
        String relative = "uploads/generated-videos/result.mp4";
        Path video = workspace.resolve(relative);
        Files.createDirectories(video.getParent());
        try (var stream = getClass().getResourceAsStream("/media/sample.mp4")) {
            Files.write(video, java.util.Objects.requireNonNull(stream).readAllBytes());
        }
        assertEquals(403, get("/api/files/" + relative, bearer("alice")).statusCode());
        new AttachmentOwnershipStore(workspace.toString()).record(relative, "alice", "result.mp4");
        assertEquals(200, get("/api/files/" + relative, bearer("alice")).statusCode());
        HttpResponse<byte[]> denied = client.send(HttpRequest.newBuilder(URI.create(base + "/api/files/" + relative))
                        .header("Authorization", bearer("bob")).header("Range", "bytes=0-3").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(403, denied.statusCode());
        assertEquals(401, get("/api/files/" + relative, null).statusCode());
        try {
            Files.createSymbolicLink(uploads.resolve("alias.mp4"), video);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            return;
        }
        assertEquals(403, get("/api/files/uploads/alias.mp4", bearer("bob")).statusCode());
        assertEquals(200, get("/api/files/uploads/alias.mp4", bearer("alice")).statusCode());
    }

    @Test
    void uploadedMediaValidatesDeclaredTypeAndPreservesOwnership() throws Exception {
        byte[] content;
        try (var stream = getClass().getResourceAsStream("/media/audio.webm")) {
            content = java.util.Objects.requireNonNull(stream).readAllBytes();
        }
        String encoded = Base64.getEncoder().encodeToString(content);
        String good = "{\"images\":[{\"name\":\"audio.webm\",\"type\":\"audio/webm\",\"data\":\"data:audio/webm;base64," + encoded + "\"}]}";
        HttpResponse<byte[]> upload = client.send(HttpRequest.newBuilder(URI.create(base + "/api/upload"))
                        .header("Authorization", bearer("alice")).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(good)).build(), HttpResponse.BodyHandlers.ofByteArray());
        String response = new String(upload.body(), StandardCharsets.UTF_8);
        String relative = response.replaceAll(".*?(uploads/[a-z0-9]+\\.webm).*", "$1");
        assertTrue(relative.startsWith("uploads/"), response);
        assertEquals("audio/webm", get("/api/files/" + relative, bearer("alice"))
                .headers().firstValue("Content-Type").orElse(""));
        assertEquals(403, get("/api/files/" + relative, bearer("bob")).statusCode());

        String mismatch = good.replace("audio/webm", "video/webm");
        HttpResponse<byte[]> rejected = client.send(HttpRequest.newBuilder(URI.create(base + "/api/upload"))
                        .header("Authorization", bearer("alice")).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mismatch)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertFalse(new String(rejected.body(), StandardCharsets.UTF_8).contains("uploads/"));
    }
}
