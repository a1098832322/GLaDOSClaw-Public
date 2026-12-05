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

import static org.junit.jupiter.api.Assertions.*;

/**
 * /api/files 的访问边界与缓存策略（SEC-P2-02）。
 *
 * <p>认证由 {@code security.preCheck} 统一承担（浏览器 {@code <img src>} 经同源
 * HttpOnly Cookie 自动携带会话），归属授权（N-02）在
 * {@code AttachmentOwnershipAccessTest} 覆盖。本测试在认证未启用模式下锁定：
 * 路径白名单、符号链接解析、扩展名白名单、Content-Disposition 与缓存指令。</p>
 */
class FilesHandlerAccessTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private Path uploads;

    @BeforeEach
    void setUp() throws Exception {
        uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);

        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());

        FilesHandler handler = new FilesHandler(config, new SecurityMiddleware(config));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/files", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private void write(String relative, byte[] content) throws IOException {
        Path target = uploads.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.write(target, content);
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
    private static byte[] sample(String name) throws IOException {
        try (var stream = FilesHandlerAccessTest.class.getResourceAsStream("/media/" + name)) {
            return java.util.Objects.requireNonNull(stream).readAllBytes();
        }
    }

    private HttpResponse<byte[]> getRange(String path, String range) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Range", range).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void generatedMp4IsStreamedAndSupportsSeeking() throws Exception {
        byte[] mp4 = sample("sample.mp4");
        write("generated-videos/result.mp4", mp4);
        String path = "/api/files/uploads/generated-videos/result.mp4";
        HttpResponse<byte[]> full = get(path);
        assertEquals(200, full.statusCode());
        assertEquals("video/mp4", full.headers().firstValue("Content-Type").orElse(""));
        assertEquals("inline", full.headers().firstValue("Content-Disposition").orElse(""));
        assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElse(""));
        assertArrayEquals(mp4, full.body());

        HttpResponse<byte[]> partial = getRange(path, "bytes=4-7");
        assertEquals(206, partial.statusCode());
        assertEquals("bytes 4-7/" + mp4.length, partial.headers().firstValue("Content-Range").orElse(""));
        assertArrayEquals(new byte[]{'f', 't', 'y', 'p'}, partial.body());
        byte[] tail = java.util.Arrays.copyOfRange(mp4, mp4.length - 2, mp4.length);
        assertArrayEquals(tail, getRange(path, "bytes=-2").body());
        assertArrayEquals(tail, getRange(path, "bytes=" + (mp4.length - 2) + "-").body());
        for (String invalid : new String[]{"bytes=" + mp4.length + "-", "bytes=4-2", "bytes=-0", "bytes=0-1,3-4", "bytes=999999999999999999999-"}) {
            HttpResponse<byte[]> response = getRange(path, invalid);
            assertEquals(416, response.statusCode(), invalid);
            assertEquals("bytes */" + mp4.length, response.headers().firstValue("Content-Range").orElse(""));
        }
    }

    @Test
    void rejectsInvalidAndOversizedMp4() throws Exception {
        write("fake.mp4", "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
        assertEquals(403, get("/api/files/uploads/fake.mp4").statusCode());
        Path large = uploads.resolve("large.mp4");
        try (var file = java.nio.channels.FileChannel.open(large,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            file.write(java.nio.ByteBuffer.wrap(sample("sample.mp4")));
            file.position(com.zl.ai.gladosclaw.tools.GeneratedVideoStore.MAX_BYTES);
            file.write(java.nio.ByteBuffer.wrap(new byte[]{0}));
        }
        assertEquals(413, getRange("/api/files/uploads/large.mp4", "bytes=0-3").statusCode());
    }

    @Test
    void servesRealMediaWithCorrectTypeDispositionAndHead() throws Exception {
        String[][] formats = {
                {"sample.mp4", "video/mp4", "inline"}, {"sample.m4v", "video/x-m4v", "inline"},
                {"video.webm", "video/webm", "inline"}, {"audio.webm", "audio/webm", "inline"},
                {"sample.mov", "video/quicktime", "attachment"}, {"sample.avi", "video/x-msvideo", "attachment"},
                {"sample.mkv", "video/x-matroska", "attachment"}, {"sample.mpeg", "video/mpeg", "attachment"},
                {"sample.3gp", "video/3gpp", "attachment"}, {"sample.mp3", "audio/mpeg", "inline"},
                {"sample.m4a", "audio/mp4", "inline"}, {"sample.aac", "audio/aac", "inline"},
                {"sample.wav", "audio/wav", "inline"}, {"sample.opus", "audio/opus", "inline"},
                {"sample.flac", "audio/flac", "attachment"}
        };
        for (String[] format : formats) {
            byte[] content = sample(format[0]);
            write(format[0], content);
            String path = "/api/files/uploads/" + format[0];
            HttpResponse<byte[]> response = get(path);
            assertEquals(200, response.statusCode(), format[0]);
            assertEquals(format[1], response.headers().firstValue("Content-Type").orElse(""), format[0]);
            assertTrue(response.headers().firstValue("Content-Disposition").orElse("").startsWith(format[2]), format[0]);
            assertArrayEquals(content, response.body(), format[0]);
            HttpResponse<byte[]> head = client.send(HttpRequest.newBuilder(URI.create(base + path))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, head.statusCode(), format[0]);
            assertEquals(Long.toString(content.length), head.headers().firstValue("Content-Length").orElse(""), format[0]);
            assertEquals(0, head.body().length);
        }
        write("sample.ogg", sample("sample.ogg"));
        write("sample.oga", sample("sample.ogg"));
        write("sample.mpg", sample("sample.mpeg"));
        assertEquals("audio/ogg", get("/api/files/uploads/sample.ogg").headers().firstValue("Content-Type").orElse(""));
        assertEquals("audio/ogg", get("/api/files/uploads/sample.oga").headers().firstValue("Content-Type").orElse(""));
        assertEquals("video/mpeg", get("/api/files/uploads/sample.mpg").headers().firstValue("Content-Type").orElse(""));
    }

    @Test
    void generatedVideoRejectsTruncatedContainerAndUnsupportedCodec() throws Exception {
        byte[] sample = sample("sample.mp4");
        write("generated-videos/truncated.mp4", java.util.Arrays.copyOf(sample, 32));
        assertEquals(403, get("/api/files/uploads/generated-videos/truncated.mp4").statusCode());
        byte[] forged = sample.clone();
        byte[] codec = "avc1".getBytes(StandardCharsets.US_ASCII);
        boolean replaced = false;
        for (int i = 32; i + codec.length <= forged.length; i++) {
            if (forged[i] == codec[0] && forged[i + 1] == codec[1]
                    && forged[i + 2] == codec[2] && forged[i + 3] == codec[3]) {
                forged[i] = 'x';
                replaced = true;
                break;
            }
        }
        assertTrue(replaced);
        write("generated-videos/unsupported.mp4", forged);
        assertEquals(403, get("/api/files/uploads/generated-videos/unsupported.mp4").statusCode());
        write("wrong.wav", sample);
        assertEquals(403, get("/api/files/uploads/wrong.wav").statusCode());
    }

    // ---------- 允许的读取：图片内联 + 私有缓存 ----------

    @Test
    void servesImageInlineWithPrivateCache() throws Exception {
        write("shot.png", PNG);

        HttpResponse<byte[]> response = get("/api/files/uploads/shot.png");

        assertEquals(200, response.statusCode());
        assertArrayEquals(PNG, response.body());
        assertEquals("inline", response.headers().firstValue("Content-Disposition").orElse(""));
        String cache = response.headers().firstValue("Cache-Control").orElse("");
        // 必须是 private：共享缓存不得回放用户上传内容
        assertTrue(cache.startsWith("private"), cache);
        assertFalse(cache.contains("public"), cache);
    }

    // ---------- 允许的读取：文档强制下载 + 不缓存 ----------

    @Test
    void servesDocumentAsAttachmentWithoutCaching() throws Exception {
        write("report.pdf", "%PDF-1.4 test".getBytes(StandardCharsets.UTF_8));

        HttpResponse<byte[]> response = get("/api/files/uploads/report.pdf");

        assertEquals(200, response.statusCode());
        String disposition = response.headers().firstValue("Content-Disposition").orElse("");
        assertTrue(disposition.startsWith("attachment"), disposition);
        assertEquals("private, no-store",
                response.headers().firstValue("Cache-Control").orElse(""));
    }

    // ---------- 路径边界 ----------

    @Test
    void rejectsPathsOutsideUploads() throws Exception {
        Files.writeString(workspace.resolve("secret.txt"), "top secret");

        assertEquals(403, get("/api/files/secret.txt").statusCode());
    }

    @Test
    void rejectsPathTraversal() throws Exception {
        // 目标真实存在于 uploads 之外
        Files.writeString(workspace.resolve("outside.png"), "x");

        assertEquals(403, get("/api/files/uploads/../outside.png").statusCode());
    }

    @Test
    void rejectsSymlinkEscapingUploads() throws Exception {
        Path outside = workspace.resolve("outside.png");
        Files.write(outside, PNG);
        Path link = uploads.resolve("link.png");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            return; // 平台不支持符号链接则跳过
        }

        assertEquals(403, get("/api/files/uploads/link.png").statusCode());
    }

    @Test
    void rejectsNonWhitelistedExtensions() throws Exception {
        write("payload.html", "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
        write("payload.js", "alert(1)".getBytes(StandardCharsets.UTF_8));
        write("payload.svg", "<svg/>".getBytes(StandardCharsets.UTF_8));

        assertEquals(403, get("/api/files/uploads/payload.html").statusCode());
        assertEquals(403, get("/api/files/uploads/payload.js").statusCode());
        assertEquals(403, get("/api/files/uploads/payload.svg").statusCode());
    }

    @Test
    void returnsNotFoundForMissingFile() throws Exception {
        assertEquals(404, get("/api/files/uploads/nope.png").statusCode());
    }

    @Test
    void rejectsNonGetMethods() throws Exception {
        write("shot.png", PNG);

        HttpResponse<byte[]> response = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/files/uploads/shot.png"))
                        .method("DELETE", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(404, response.statusCode());
    }

    // ---------- 安全响应头 ----------

    @Test
    void appliesHardeningHeaders() throws Exception {
        write("shot.png", PNG);

        HttpResponse<byte[]> response = get("/api/files/uploads/shot.png");

        assertEquals("nosniff",
                response.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertFalse(response.headers().firstValue("Content-Security-Policy").orElse("").isEmpty());
    }

    /** 匿名读取被扩展名白名单挡住的内容类型（可执行/敏感）不得返回 200。 */
    @Test
    void anonymousReadNeverReturnsExecutableTypes() throws Exception {
        write("shell.sh", "#!/bin/sh\nrm -rf /".getBytes(StandardCharsets.UTF_8));
        write("data.json", "{\"apiKey\":\"secret\"}".getBytes(StandardCharsets.UTF_8));

        // .json 属于文档白名单，必须以 attachment 下载而不是内联渲染
        HttpResponse<byte[]> json = get("/api/files/uploads/data.json");
        assertEquals(200, json.statusCode());
        assertTrue(json.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment"));

        // .sh 不在白名单内
        assertEquals(403, get("/api/files/uploads/shell.sh").statusCode());
    }
}
