package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生成图的读取授权（需求 §4.4 / §6）。
 *
 * <p>{@code uploads/generated-images/} 是本次改造新增的目录，不存在"登记功能上线前
 * 的历史文件"，因此认证开启时缺少归属记录一律拒绝；普通上传附件保留原有的历史文件
 * 兼容语义（无记录即放行已认证用户），两类路径的回归都在这里锁定。</p>
 */
@DisplayName("生成图读取授权测试")
class GeneratedImageAccessTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore sessions;
    private Path uploads;
    private AttachmentOwnershipStore ownership;

    private static final byte[] PNG = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};

    @BeforeEach
    void setUp() throws Exception {
        uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);

        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        sessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        SecurityMiddleware security = new SecurityMiddleware(config, sessions);
        ownership = new AttachmentOwnershipStore(workspace.toString());

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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

    /** 通过真正的落盘存储生成一张图并登记归属，避免手写文件名与登记格式不一致。 */
    private String storeGeneratedImage(String owner) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), ownership);
        return store.store("image/png", Base64.getEncoder().encodeToString(PNG), owner).reference();
    }

    @Test
    @DisplayName("归属者本人可读生成图，且按私有缓存返回")
    void ownerCanReadGeneratedImage() throws Exception {
        String reference = storeGeneratedImage("alice");

        HttpResponse<byte[]> response = get("/api/files/" + reference, bearer("alice"));

        assertEquals(200, response.statusCode());
        assertArrayEquals(PNG, response.body());
        assertEquals("inline", response.headers().firstValue("Content-Disposition").orElse(""));
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").startsWith("private"));
    }

    @Test
    @DisplayName("非归属者读取生成图被拒")
    void otherUserCannotReadGeneratedImage() throws Exception {
        String reference = storeGeneratedImage("alice");

        assertEquals(403, get("/api/files/" + reference, bearer("bob")).statusCode());
    }

    @Test
    @DisplayName("生成图缺少归属记录时 fail closed（不套用上传目录的历史文件兼容）")
    void generatedImageWithoutOwnershipRecordIsDenied() throws Exception {
        // 文件存在但从未登记归属：模拟登记环节失败或归属表损坏
        String reference = GeneratedImageStore.RELATIVE_PREFIX + "orphan.png";
        Files.createDirectories(uploads.resolve(GeneratedImageStore.GENERATED_DIR));
        Files.write(workspace.resolve(reference), PNG);

        assertEquals(403, get("/api/files/" + reference, bearer("alice")).statusCode(),
                "生成图目录没有历史文件，缺记录必须拒绝");
    }

    @Test
    @DisplayName("普通上传附件无归属记录时仍按历史文件语义放行（不被新规则误伤）")
    void uploadedFileWithoutRecordKeepsLegacyBehaviour() throws Exception {
        Files.write(uploads.resolve("legacy-upload.png"), PNG);

        assertEquals(200, get("/api/files/uploads/legacy-upload.png", bearer("bob")).statusCode());
    }

    @Test
    @DisplayName("登记归属的上传附件仍按归属校验（两类路径互不影响）")
    void recordedUploadStillEnforcesOwnership() throws Exception {
        Files.write(uploads.resolve("owned-upload.png"), PNG);
        ownership.record("uploads/owned-upload.png", "alice", "owned-upload.png");

        assertEquals(200, get("/api/files/uploads/owned-upload.png", bearer("alice")).statusCode());
        assertEquals(403, get("/api/files/uploads/owned-upload.png", bearer("bob")).statusCode());
    }

    @Test
    @DisplayName("认证关闭时生成图按匿名部署策略放行（不伪造多用户隔离）")
    void authDisabledAllowsGeneratedImage() throws Exception {
        String reference = storeGeneratedImage("alice");
        Config open = new Config();
        open.getAgent().setWorkspace(workspace.toString());
        HttpServer openServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        openServer.createContext("/api/files", new FilesHandler(open,
                new SecurityMiddleware(open), ownership)::handle);
        openServer.start();
        try {
            String openBase = "http://127.0.0.1:" + openServer.getAddress().getPort();
            HttpResponse<byte[]> response = client.send(
                    HttpRequest.newBuilder(URI.create(openBase + "/api/files/" + reference)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
        } finally {
            openServer.stop(0);
        }
    }

    @Test
    @DisplayName("生成图路径判定只认前缀，普通上传目录不受影响")
    void generatedPathDetection() {
        assertTrue(AttachmentOwnershipStore.isGeneratedImagePath(
                "uploads/generated-images/a.png"));
        assertFalse(AttachmentOwnershipStore.isGeneratedImagePath("uploads/a.png"));
        assertFalse(AttachmentOwnershipStore.isGeneratedImagePath("uploads/generated-images"));
        assertFalse(AttachmentOwnershipStore.isGeneratedImagePath(null));
    }
}
