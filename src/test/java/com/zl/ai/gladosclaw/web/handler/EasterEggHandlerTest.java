package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 彩蛋 API（{@code /api/easter-egg}）集成测试：用临时 {@link HttpServer} 直接挂载
 * {@link EasterEggHandler}，并注入<b>临时受控音频目录</b>，验证 data / audio / Range /
 * HEAD / 404 / 405 / 符号链接越界 / 安全响应头，不依赖用户 home 的当前文件。
 */
@DisplayName("easter-egg API 端点")
class EasterEggHandlerTest {

    private HttpServer server;
    private int port;
    private Path audioDir;
    private byte[] mp3Bytes;

    @BeforeEach
    void setUp() throws IOException {
        audioDir = Files.createTempDirectory("easter-egg-test");
        mp3Bytes = ("ID3-fake-mp3-" + "0123456789".repeat(20)).getBytes(StandardCharsets.US_ASCII);

        Config config = new Config();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/easter-egg", new EasterEggHandler(config, audioDir)::handle);
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        try (var stream = Files.walk(audioDir)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { /* best effort */ }
            });
        } catch (IOException ignored) { /* best effort */ }
    }

    private Response request(String path, String method, String range) throws IOException {
        URL url = new URL("http://127.0.0.1:" + port + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        if (range != null) {
            conn.setRequestProperty("Range", range);
        }
        int code = conn.getResponseCode();
        Map<String, String> headers = new HashMap<>();
        for (Map.Entry<String, java.util.List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() != null && !e.getValue().isEmpty()) {
                headers.put(e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue().get(0));
            }
        }
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        byte[] body = is == null ? new byte[0] : is.readAllBytes();
        conn.disconnect();
        return new Response(code, body, headers);
    }

    private record Response(int code, byte[] body, Map<String, String> headers) {
        String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("data 返回 200 且含时间轴、ASCII 与元数据")
    void dataReturnsTimelineAsciiAndMetadata() throws IOException {
        Response r = request("/api/easter-egg/data", "GET", null);
        assertEquals(200, r.code(), "data 应返回 200");
        String body = r.text();
        assertTrue(body.contains("\"timeline\""), "应包含 timeline 字段");
        assertTrue(body.contains("\"ascii\""), "应包含 ascii 字段");
        assertTrue(body.contains("\"frames\""), "应包含 frames 元数据字段");
        assertTrue(body.contains("\"cols\":40"), "cols 应为 40");
        assertTrue(body.contains("\"schemaVersion\""), "应包含 schemaVersion");
        assertTrue(body.contains("\"clockBasis\":\"audio-relative-ms\""), "应声明时间基准");
        assertTrue(body.contains("\"This was a triumph.\""), "应包含歌词首句");
        assertTrue(body.contains("\"type\":\"LYRIC_LINE\""), "应包含显式事件类型");
        assertTrue(body.contains("\"targetAspectRatio\""), "帧元数据应含目标比例");
    }

    @Test
    @DisplayName("受控目录无音频时返回 404")
    void audioReturns404WhenMissing() throws IOException {
        Response r = request("/api/easter-egg/audio", "GET", null);
        assertEquals(404, r.code(), "音频缺失时应返回 404");
    }

    @Test
    @DisplayName("音频存在时 GET 流式返回完整内容，HEAD 返回头不回体")
    void audioStreamsAndHead() throws IOException {
        Files.write(audioDir.resolve("still-alive.mp3"), mp3Bytes);

        Response get = request("/api/easter-egg/audio", "GET", null);
        assertEquals(200, get.code(), "音频存在时应返回 200");
        assertEquals("audio/mpeg", get.header("Content-Type"), "Content-Type 应为 audio/mpeg");
        assertTrue(Arrays.equals(mp3Bytes, get.body()), "GET 应流式返回完整音频字节");

        Response head = request("/api/easter-egg/audio", "HEAD", null);
        assertEquals(200, head.code(), "HEAD 应返回 200");
        assertEquals(String.valueOf(mp3Bytes.length), head.header("Content-Length"),
                "HEAD 的 Content-Length 应与文件一致");
        assertEquals(0, head.body().length, "HEAD 不应返回响应体");
    }

    @Test
    @DisplayName("单范围 Range 返回 206/416 与 Content-Range")
    void audioSupportsSingleRange() throws IOException {
        Files.write(audioDir.resolve("still-alive.mp3"), mp3Bytes);

        Response partial = request("/api/easter-egg/audio", "GET", "bytes=0-3");
        assertEquals(206, partial.code(), "合法 Range 应返回 206");
        assertEquals("bytes 0-3/" + mp3Bytes.length, partial.header("Content-Range"),
                "Content-Range 应精确描述范围");
        assertTrue(Arrays.equals(Arrays.copyOfRange(mp3Bytes, 0, 4), partial.body()),
                "206 应返回请求范围内的字节");

        Response unsatisfiable = request("/api/easter-egg/audio", "GET",
                "bytes=" + (mp3Bytes.length + 1000) + "-");
        assertEquals(416, unsatisfiable.code(), "越界 Range 应返回 416");
    }

    @Test
    @DisplayName("非法方法返回 405")
    void nonGetReturns405() throws IOException {
        Response data = request("/api/easter-egg/data", "POST", null);
        assertEquals(405, data.code(), "POST data 应返回 405");
        Response audio = request("/api/easter-egg/audio", "POST", null);
        assertEquals(405, audio.code(), "POST audio 应返回 405");
    }

    @Test
    @DisplayName("未知路径返回 404")
    void unknownPathReturns404() throws IOException {
        Response r = request("/api/easter-egg/nope", "GET", null);
        assertEquals(404, r.code(), "未知路径应返回 404");
    }

    @Test
    @DisplayName("符号链接越界被拒绝，返回 404 而非泄露外部文件")
    void symlinkEscapeIsRejected() throws IOException {
        Path outside = Files.createTempFile("outside-audio", ".mp3");
        try {
            Files.write(outside, mp3Bytes);
            Files.createSymbolicLink(audioDir.resolve("still-alive.mp3"), outside);
            Response r = request("/api/easter-egg/audio", "GET", null);
            assertEquals(404, r.code(), "越界符号链接应被拒绝并返回 404");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    @DisplayName("音频响应附带项目安全响应头")
    void audioCarriesSecurityHeaders() throws IOException {
        Files.write(audioDir.resolve("still-alive.mp3"), mp3Bytes);
        Response r = request("/api/easter-egg/audio", "GET", null);
        assertEquals(200, r.code());
        assertNotNull(r.header("X-Content-Type-Options"), "应包含 nosniff 头");
        assertEquals("nosniff", r.header("X-Content-Type-Options"));
        assertNotNull(r.header("Content-Security-Policy"), "应包含 CSP 头");
    }
}
