package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LocalFileUrlTool} 的链接生成与拷贝行为。
 *
 * <p>这个工具存在的意义是：模型直接写 {@code file:///} 会得到裂图，必须换成服务端能提供的地址。
 * 因此除了正常路径，还要守住「不存在 / 非图片 / 超大」这三类不该生成链接的情况。</p>
 */
class LocalFileUrlToolTest {

    @TempDir Path workspace;
    @TempDir Path outside;

    private Path png(Path dir, String name) throws Exception {
        Path file = Files.createDirectories(dir).resolve(name);
        Files.write(file, new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});
        return file;
    }

    @Test
    @DisplayName("工作空间内的图片返回 local-file 链接且不拷贝")
    void workspaceImageUsesLocalFile() throws Exception {
        Path img = png(workspace.resolve("shots"), "a.png");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        String url = tool.execute(Map.of("path", img.toString()));

        assertTrue(url.startsWith("/api/local-file?path="), url);
        assertFalse(Files.exists(workspace.resolve("uploads/local-ref")), "范围内的图不该被拷贝");
    }

    @Test
    @DisplayName("uploads 下的图片直接返回 /api/files 链接")
    void uploadsImageUsesApiFiles() throws Exception {
        Path img = png(workspace.resolve("uploads"), "b.png");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        String url = tool.execute(Map.of("path", img.toString()));

        assertEquals("/api/files/uploads/b.png", url);
    }

    @Test
    @DisplayName("工作空间外的图片被拷贝到 uploads/local-ref 并返回可访问链接")
    void outsideImageCopiedIntoUploads() throws Exception {
        Path img = png(outside, "c.png");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        String url = tool.execute(Map.of("path", img.toString()));

        assertTrue(url.startsWith("/api/files/uploads/local-ref/"), url);
        assertTrue(url.endsWith(".png"), url);
        Path copied = workspace.resolve("uploads/local-ref").resolve(url.substring(url.lastIndexOf('/') + 1));
        assertTrue(Files.exists(copied), "拷贝后的文件应存在");
        assertArrayEquals(Files.readAllBytes(img), Files.readAllBytes(copied));
    }

    @Test
    @DisplayName("同一张图重复调用命中同一份拷贝（内容哈希去重）")
    void repeatedCallsReuseCopy() throws Exception {
        Path img = png(outside, "d.png");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        String first = tool.execute(Map.of("path", img.toString()));
        String second = tool.execute(Map.of("path", img.toString()));

        assertEquals(first, second);
        try (var files = Files.list(workspace.resolve("uploads/local-ref"))) {
            assertEquals(1, files.count(), "同一内容只应产生一个文件");
        }
    }

    @Test
    @DisplayName("不存在的文件抛出异常，不生成链接")
    void missingFileFails() {
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("path", workspace.resolve("nope.png").toString())));
        assertTrue(error.getMessage().contains("文件不存在"));
    }

    @Test
    @DisplayName("非图片类型抛出异常")
    void nonImageFails() throws Exception {
        Path txt = Files.writeString(workspace.resolve("a.txt"), "x");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("path", txt.toString())));
        assertTrue(error.getMessage().contains("只支持图片类型"));
    }

    @Test
    @DisplayName("缺少 path 参数抛出异常")
    void missingPathFails() {
        LocalFileUrlTool tool = new LocalFileUrlTool();
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of()));
    }

    @Test
    @DisplayName("路径含空格时做 URL 编码")
    void encodesSpaces() throws Exception {
        Path img = png(workspace.resolve("my shots"), "a b.png");
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());

        String url = tool.execute(Map.of("path", img.toString()));

        assertFalse(url.contains(" "), "链接不应包含未编码空格：" + url);
    }

    @Test
    void externalCopiesUseDefaultUploadRootAndRegisterOwnership() throws Exception {
        Path source = png(outside, "copy.png");
        Path custom = Files.createDirectories(workspace.resolve("custom"));
        java.util.List<String> records = new java.util.ArrayList<>();
        LocalFileUrlTool tool = new LocalFileUrlTool(null, workspace.toString(), (path, owner, name) -> records.add(path));
        tool.setExecutionWorkspace(custom.toString());
        String url = tool.execute(Map.of("path", source.toString()));
        assertTrue(Files.exists(workspace.resolve(url.substring("/api/files/".length()))));
        assertEquals(java.util.List.of(url.substring("/api/files/".length())), records);
        assertFalse(Files.exists(custom.resolve("uploads/local-ref")));
    }

    @Test
    void copyRejectsSymlinkedUploadDirectoryAndOversizedSvg() throws Exception {
        Path source = png(outside, "copy.png");
        Files.createSymbolicLink(workspace.resolve("uploads"), outside);
        LocalFileUrlTool tool = new LocalFileUrlTool();
        tool.setExecutionWorkspace(workspace.toString());
        assertThrows(ToolException.class, () -> tool.execute(Map.of("path", source.toString())));
        Path svg = outside.resolve("huge.svg");
        Files.write(svg, new byte[2 * 1024 * 1024 + 1]);
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("path", svg.toString())));
    }
}
