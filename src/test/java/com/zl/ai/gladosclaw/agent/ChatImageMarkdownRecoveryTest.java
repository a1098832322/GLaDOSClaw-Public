package com.zl.ai.gladosclaw.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 普通聊天图片 Markdown 的兜底恢复（需求 FR-08 / §7.1）。
 *
 * <p>只有受信主机（已配置 Provider 的 api_base 主机）的 https 外链才会被下载、
 * 魔数校验、落盘登记，并替换为工作空间相对引用；其余一律保持原文——外链绝不
 * 直接成为长期图片地址。</p>
 */
@DisplayName("普通聊天图片 Markdown 兜底恢复")
class ChatImageMarkdownRecoveryTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @TempDir
    Path workspace;

    private HttpServer stub;
    private GeneratedImageStore store;
    private AttachmentOwnershipStore ownership;

    @BeforeEach
    void setUp() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.start();
        ownership = AttachmentOwnershipStore.shared(workspace.toString());
        store = new GeneratedImageStore(workspace.toString(), ownership);
    }

    @AfterEach
    void tearDown() {
        if (stub != null) stub.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    private void servePng(String path) {
        stub.createContext(path, exchange -> {
            byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
    }

    private void serveBytes(String path, String contentType, byte[] body) {
        stub.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    /** 本地 stub 是 HTTP：测试里显式把它当作"受信主机 + 允许 HTTP"。 */
    private ChatImageMarkdownRecovery recoveryFor(String... hosts) {
        return new ChatImageMarkdownRecovery(store, new TaskHttpClient(), Set.of(hosts));
    }

    /** 测试 stub 是本地 HTTP：显式把该主机标为允许 HTTP（生产默认仅 HTTPS）。 */
    private ChatImageMarkdownRecovery insecureRecovery() {
        return new ChatImageMarkdownRecovery(store, new TaskHttpClient(),
                Set.of("127.0.0.1"), Set.of("127.0.0.1"));
    }

    @Test
    @DisplayName("受信主机外链：下载落盘、登记归属、替换为工作空间相对引用")
    void recoversTrustedHostLinkIntoWorkspaceAsset() throws Exception {
        servePng("/result.png");
        // 测试 stub 只有 HTTP：用允许 HTTP 的策略覆盖（生产默认仅 HTTPS）
        ChatImageMarkdownRecovery recovery = insecureRecovery();

        String content = "生成完成：\n![示例图](" + baseUrl() + "/result.png)\n请查收。";
        ChatImageMarkdownRecovery.Result result = recovery.recover(content, "alice");

        assertEquals(1, result.recovered());
        assertEquals(0, result.skipped());
        assertFalse(result.content().contains(baseUrl()),
                "外链不得留在内容里：" + result.content());
        assertTrue(result.content().contains("![示例图](uploads/generated-images/"), result.content());

        // 文件真实落盘且内容一致
        String reference = result.content().substring(result.content().indexOf("(uploads/") + 1);
        reference = reference.substring(0, reference.indexOf(')'));
        Path stored = workspace.resolve(reference);
        assertTrue(Files.exists(stored), "恢复的图片必须落盘：" + stored);
        assertArrayEquals(java.util.Base64.getDecoder().decode(TINY_PNG_B64), Files.readAllBytes(stored));
        // 归属登记到可信 actor
        assertEquals("alice", ownership.ownerOf(reference));
        assertTrue(ownership.canRead(chatConfigWithTeam(), "alice", reference));
        assertFalse(ownership.canRead(chatConfigWithTeam(), "bob", reference));
    }

    /** 归属校验需要一个启用认证的配置；这里只关心 owner 判定。 */
    private com.zl.ai.gladosclaw.config.Config chatConfigWithTeam() {
        com.zl.ai.gladosclaw.config.Config config = com.zl.ai.gladosclaw.config.Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        config.getTeam().setEnabled(true);
        var alice = new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        alice.setRole("owner");
        var bob = new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        bob.setRole("isolated");
        config.getTeam().getUsers().put("alice", alice);
        config.getTeam().getUsers().put("bob", bob);
        config.getTeam().getRoles().put("isolated", com.zl.ai.gladosclaw.config.TeamConfig.TeamRole
                .of("none", java.util.List.of("operator.read"), "inherit"));
        return config;
    }

    @Test
    @DisplayName("非受信主机：保持原文、不下载、不落盘")
    void keepsUntrustedHostLinkUntouched() throws Exception {
        servePng("/result.png");
        String content = "![图](" + baseUrl() + "/result.png)";
        ChatImageMarkdownRecovery.Result result = recoveryFor("other.example.com")
                .recover(content, "alice");

        assertEquals(0, result.recovered());
        assertEquals(1, result.skipped());
        assertEquals(content, result.content(), "非受信主机的外链必须原样保留");
        assertFalse(Files.exists(workspace.resolve("uploads/generated-images")),
                "不得为不受信链接落盘");
    }

    @Test
    @DisplayName("内容不是图片：保持原文，不落盘")
    void keepsNonImageContentUntouched() throws Exception {
        serveBytes("/result.png", "text/html", "<html>not an image</html>".getBytes(StandardCharsets.UTF_8));
        String content = "![图](" + baseUrl() + "/result.png)";
        ChatImageMarkdownRecovery.Result result = recoveryFor("127.0.0.1")
                .recover(content, "alice");

        assertEquals(0, result.recovered());
        assertEquals(1, result.skipped());
        assertEquals(content, result.content());
        assertFalse(Files.exists(workspace.resolve("uploads/generated-images")));
    }

    @Test
    @DisplayName("HTTP 外链默认不下载（仅 HTTPS），保持原文")
    void keepsInsecureLinkUntouched() throws Exception {
        servePng("/result.png");
        String content = "![图](" + baseUrl() + "/result.png)";
        // 默认策略 allowInsecureHttp=false：本地 HTTP 地址不会被下载
        ChatImageMarkdownRecovery.Result result = recoveryFor("127.0.0.1").recover(content, "alice");

        assertEquals(0, result.recovered());
        assertEquals(1, result.skipped());
        assertEquals(content, result.content());
        assertFalse(Files.exists(workspace.resolve("uploads/generated-images")));
    }

    @Test
    @DisplayName("无图片 Markdown / 空内容：原样返回且不做任何网络请求")
    void ignoresContentWithoutImageMarkdown() {
        String plain = "这是一段普通回复，没有任何图片链接。";
        ChatImageMarkdownRecovery.Result result = insecureRecovery().recover(plain, "alice");
        assertEquals(plain, result.content());
        assertEquals(0, result.recovered());
        assertEquals(0, result.skipped());

        assertNull(insecureRecovery().recover(null, "alice").content());
        assertEquals("", insecureRecovery().recover("", "alice").content());
    }

    @Test
    @DisplayName("多个链接混合：受信的恢复、其余保留，计数准确")
    void recoversOnlyTrustedLinks() throws Exception {
        servePng("/ok.png");
        servePng("/ok2.png");
        String content = "![a](" + baseUrl() + "/ok.png)\n"
                + "![b](https://untrusted.example.com/x.png)\n"
                + "![c](" + baseUrl() + "/ok2.png)";
        ChatImageMarkdownRecovery.Result result = insecureRecovery().recover(content, "alice");

        assertEquals(2, result.recovered());
        assertEquals(1, result.skipped());
        assertTrue(result.content().contains("![b](https://untrusted.example.com/x.png)"),
                "不受信链接保持原样：" + result.content());
        assertFalse(result.content().contains(baseUrl() + "/ok"), result.content());
    }
}
