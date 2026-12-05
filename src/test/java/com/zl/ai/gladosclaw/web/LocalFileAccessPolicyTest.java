package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LocalFileAccessPolicy} 的读取范围与类型校验。
 *
 * <p>这条路由把服务端字节回给浏览器，安全边界必须自己守住：范围之外的文件、
 * 非图片类型、目录、符号链接逃逸都要在读取前被拒绝。</p>
 */
class LocalFileAccessPolicyTest {

    @TempDir Path workspace;
    @TempDir Path outside;
    @TempDir Path conversation;

    private Config config;
    private String originalHome;

    @BeforeEach
    void setUp() {
        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        originalHome = System.getProperty("user.home");
    }

    @AfterEach
    void tearDown() {
        if (originalHome != null) System.setProperty("user.home", originalHome);
    }

    private Path imageIn(Path dir, String name) throws Exception {
        Path file = Files.createDirectories(dir).resolve(name);
        Files.write(file, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        return file;
    }

    @Test
    @DisplayName("默认工作空间内的图片可读")
    void readsWithinDefaultWorkspace() throws Exception {
        Path img = imageIn(workspace, "a.png");

        Path real = LocalFileAccessPolicy.resolveReadable(config, null, img.toString());

        assertEquals(img.toRealPath(), real);
    }

    @Test
    @DisplayName("会话工作空间内的图片可读")
    void readsWithinConversationWorkspace() throws Exception {
        Path img = imageIn(conversation, "b.png");
        Session session = new Session("web:test");
        session.metadata().setWorkspacePath(conversation.toString());

        Path real = LocalFileAccessPolicy.resolveReadable(config, session, img.toString());

        assertEquals(img.toRealPath(), real);
    }

    @Test
    @DisplayName("允许根之外的文件被拒绝")
    void rejectsOutsideAllowedRoots() throws Exception {
        Path img = imageIn(outside, "secret.png");

        SecurityException error = assertThrows(SecurityException.class,
                () -> LocalFileAccessPolicy.resolveReadable(config, null, img.toString()));

        assertTrue(error.getMessage().contains("不在可读取范围内"));
    }

    @Test
    @DisplayName("下载目录属于允许根")
    void acceptsDownloadsRoot() throws Exception {
        Path home = Files.createDirectories(outside.resolve("home"));
        System.setProperty("user.home", home.toString());
        Path img = imageIn(home.resolve("Downloads"), "shot.png");

        Path real = LocalFileAccessPolicy.resolveReadable(config, null, img.toString());

        assertEquals(img.toRealPath(), real);
    }

    @Test
    @DisplayName("非图片类型被拒绝")
    void rejectsNonImage() throws Exception {
        Path txt = Files.writeString(workspace.resolve("notes.txt"), "hello");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> LocalFileAccessPolicy.resolveReadable(config, null, txt.toString()));

        assertTrue(error.getMessage().contains("只支持图片、视频和音频"));
    }

    @Test
    void mediaUsesSameAllowedRoots() throws Exception {
        Path video = imageIn(workspace, "clip.mp4");
        Path audio = imageIn(outside, "private.mp3");
        assertEquals(video.toRealPath(), LocalFileAccessPolicy.resolveReadable(config, null, video.toString()));
        assertThrows(SecurityException.class, () -> LocalFileAccessPolicy.resolveReadable(config, null, audio.toString()));
        assertEquals("audio/mpeg", LocalFileAccessPolicy.contentTypeOf("mp3"));
    }

    @Test
    @DisplayName("目录被拒绝")
    void rejectsDirectory() throws Exception {
        Path dir = Files.createDirectories(workspace.resolve("folder.png"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> LocalFileAccessPolicy.resolveReadable(config, null, dir.toString()));

        assertTrue(error.getMessage().contains("不是普通文件"));
    }

    @Test
    @DisplayName("不存在的路径被拒绝")
    void rejectsMissing() {
        assertThrows(IllegalArgumentException.class,
                () -> LocalFileAccessPolicy.resolveReadable(config, null, workspace.resolve("nope.png").toString()));
    }

    @Test
    @DisplayName("符号链接指向允许根之外时被拒绝")
    void rejectsSymlinkEscape() throws Exception {
        Path target = imageIn(outside, "outside.png");
        Path link = workspace.resolve("link.png");
        Files.createSymbolicLink(link, target);

        // 解析真实路径后落在 outside，因此超出允许根。
        assertThrows(SecurityException.class,
                () -> LocalFileAccessPolicy.resolveReadable(config, null, link.toString()));
    }

    @Test
    @DisplayName("SVG 使用更严的大小上限")
    void svgHasStricterLimit() {
        assertEquals(2L * 1024 * 1024, LocalFileAccessPolicy.maxBytesOf("svg"));
        assertEquals(20L * 1024 * 1024, LocalFileAccessPolicy.maxBytesOf("png"));
    }

    @Test
    @DisplayName("Content-Type 按扩展名固定映射")
    void contentTypeMapping() {
        assertEquals("image/png", LocalFileAccessPolicy.contentTypeOf("png"));
        // 扩展名在进入映射前已被 extensionOf 统一小写，映射表只认小写。
        assertEquals("image/jpeg", LocalFileAccessPolicy.contentTypeOf(LocalFileAccessPolicy.extensionOf("a.JPG")));
        assertEquals("image/svg+xml", LocalFileAccessPolicy.contentTypeOf("svg"));
        assertEquals("application/octet-stream", LocalFileAccessPolicy.contentTypeOf("exe"));
    }

    @Test
    @DisplayName("允许根去重且跳过不存在的目录")
    void allowedRootsSkipMissing() {
        List<Path> roots = LocalFileAccessPolicy.allowedRoots(config, null);

        assertTrue(roots.stream().anyMatch(p -> p.endsWith(workspace.getFileName())));
        assertEquals(roots.size(), roots.stream().distinct().count());
    }
}
