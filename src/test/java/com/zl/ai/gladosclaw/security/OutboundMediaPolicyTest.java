package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-M02：媒体发送不等于允许任意文件读取。
 *
 * <p>覆盖 §5.1.1 数据来源约束与 §5.1.2 大小/数量/MIME 限制。</p>
 */
class OutboundMediaPolicyTest {

    @TempDir
    Path workspace;

    private Path write(String relative, byte[] content) throws IOException {
        Path file = workspace.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
        return file;
    }

    @Test
    void acceptsImageInsideWorkspaceAndNormalizesFileName() throws IOException {
        Path file = write("uploads/pic.png", new byte[1024]);
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE)
                .fileName("../../etc/pic.png")
                .mimeType("image/png")
                .workspacePath(file.toString())
                .build();

        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertFalse(decision.hasRejected(), () -> "unexpected rejections: " + decision.rejected());
        assertEquals(1, decision.accepted().size());
        // 展示文件名只保留 basename，绝不携带路径
        assertEquals("pic.png", decision.accepted().get(0).getFileName());
        assertEquals(1024L, decision.accepted().get(0).getSizeBytes());
    }

    @Test
    void rejectsPathOutsideWorkspace() throws IOException {
        Path outside = Files.createTempFile("glados-outside-", ".png");
        Files.write(outside, new byte[16]);
        try {
            OutboundAttachment attachment = OutboundAttachment.builder()
                    .kind(OutboundAttachment.Kind.IMAGE).fileName("outside.png")
                    .mimeType("image/png").workspacePath(outside.toString()).build();
            OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                    List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
            assertEquals(OutboundMediaPolicy.Rejection.PATH_OUTSIDE_WORKSPACE,
                    decision.rejected().get(0).reason());
            assertTrue(decision.isEmpty());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void rejectsRelativePathAndTraversalEvenWhenItResolves() throws IOException {
        write("uploads/ok.png", new byte[16]);
        OutboundAttachment relative = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("ok.png")
                .mimeType("image/png").workspacePath("uploads/ok.png").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(relative), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.PATH_OUTSIDE_WORKSPACE,
                decision.rejected().get(0).reason(), "只接受绝对路径，相对路径一律拒绝");
    }

    @Test
    void rejectsSensitivePathEvenInsideWorkspace() throws IOException {
        Path secret = write(".ssh/id_rsa", new byte[32]);
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE).fileName("id_rsa")
                .mimeType("text/plain").workspacePath(secret.toString()).build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_AND_FILES, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.SENSITIVE_PATH, decision.rejected().get(0).reason());
    }

    @Test
    void rejectsExecutableByExtensionEvenWhenMimeLooksHarmless() throws IOException {
        Path script = write("uploads/run.sh", new byte[16]);
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE).fileName("run.sh")
                .mimeType("text/plain").workspacePath(script.toString()).build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_AND_FILES, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.EXECUTABLE_NOT_ALLOWED,
                decision.rejected().get(0).reason());
    }

    @Test
    void rejectsExecutableMimeEvenWhenExtensionLooksHarmless() {
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE).fileName("payload.dat")
                .mimeType("application/x-msdownload")
                .dataUrl("data:application/x-msdownload;base64,AAAA").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_AND_FILES, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.EXECUTABLE_NOT_ALLOWED,
                decision.rejected().get(0).reason());
    }

    @Test
    void rejectsFileWhenScopeOnlyAllowsImages() {
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE).fileName("report.pdf")
                .mimeType("application/pdf")
                .dataUrl("data:application/pdf;base64,AAAA").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(attachment), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.SCOPE_DENIED, decision.rejected().get(0).reason());
    }

    @Test
    void deniesEverythingWhenScopeIsDeny() {
        OutboundAttachment image = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("a.png")
                .mimeType("image/png").dataUrl("data:image/png;base64,AAAA").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(image), OutboundMediaPolicy.MediaScope.DENY, workspace);
        assertTrue(decision.isEmpty());
        assertEquals(OutboundMediaPolicy.Rejection.SCOPE_DENIED, decision.rejected().get(0).reason());
    }

    @Test
    void enforcesPerAttachmentAndTurnSizeLimits() {
        OutboundAttachment tooLarge = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("huge.png")
                .mimeType("image/png").sizeBytes(OutboundMediaPolicy.MAX_IMAGE_BYTES + 1)
                .dataUrl("data:image/png;base64,AAAA").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(tooLarge), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.TOO_LARGE, decision.rejected().get(0).reason());

        // 单轮总量：每张 9MB，第 4 张会超过 30MB 上限
        List<OutboundAttachment> many = java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> OutboundAttachment.builder()
                        .kind(OutboundAttachment.Kind.IMAGE).fileName("p" + i + ".png")
                        .mimeType("image/png").sizeBytes(9L * 1024 * 1024)
                        .dataUrl("data:image/png;base64,AAAA").build())
                .toList();
        OutboundMediaPolicy.Decision turnDecision = OutboundMediaPolicy.evaluate(
                many, OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(3, turnDecision.accepted().size());
        assertEquals(OutboundMediaPolicy.Rejection.TURN_SIZE_EXCEEDED,
                turnDecision.rejected().get(0).reason());
    }

    @Test
    void enforcesAttachmentCountLimit() {
        List<OutboundAttachment> many = java.util.stream.IntStream
                .range(0, OutboundMediaPolicy.MAX_ATTACHMENTS + 3)
                .mapToObj(i -> OutboundAttachment.builder()
                        .kind(OutboundAttachment.Kind.IMAGE).fileName("p" + i + ".png")
                        .mimeType("image/png").sizeBytes(8)
                        .dataUrl("data:image/png;base64,AAAA").build())
                .toList();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                many, OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.MAX_ATTACHMENTS, decision.accepted().size());
        assertEquals(3, decision.rejected().size());
        assertEquals(OutboundMediaPolicy.Rejection.TOO_MANY_ATTACHMENTS,
                decision.rejected().get(0).reason());
    }

    @Test
    void rejectsAttachmentWithoutAnyContent() {
        OutboundAttachment empty = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("ghost.png").build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(empty), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.MISSING_CONTENT, decision.rejected().get(0).reason());
    }

    @Test
    void rejectsUnreadableOrMissingFile() {
        OutboundAttachment missing = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("gone.png")
                .mimeType("image/png")
                .workspacePath(workspace.resolve("uploads/gone.png").toString()).build();
        OutboundMediaPolicy.Decision decision = OutboundMediaPolicy.evaluate(
                List.of(missing), OutboundMediaPolicy.MediaScope.IMAGES_ONLY, workspace);
        assertEquals(OutboundMediaPolicy.Rejection.PATH_OUTSIDE_WORKSPACE,
                decision.rejected().get(0).reason(), "不存在的文件按不可用处理，不泄露是否存在");
    }

    @Test
    void fileNameIsBasenameOnlyTruncatedAndControlStripped() {
        String sanitized = OutboundMediaPolicy.sanitizeFileName(
                "C:\\Users\\me\\.env\u0000\u0007", OutboundAttachment.Kind.FILE);
        assertFalse(sanitized.contains("\\"));
        assertFalse(sanitized.contains("/"));
        assertFalse(sanitized.contains("\u0000"));
        assertEquals(".env", sanitized);

        String longName = "a".repeat(400) + ".png";
        String truncated = OutboundMediaPolicy.sanitizeFileName(longName, OutboundAttachment.Kind.IMAGE);
        assertTrue(truncated.length() <= OutboundMediaPolicy.MAX_FILENAME_LENGTH);
        assertTrue(truncated.endsWith(".png"), "截断必须保留扩展名，否则平台侧无法识别类型");

        assertEquals("file-attachment",
                OutboundMediaPolicy.sanitizeFileName(null, OutboundAttachment.Kind.FILE));
    }

    @Test
    void mimeWhitelistAndDataUrlHelpersBehaveConservatively() {
        assertTrue(OutboundMediaPolicy.isAllowedMime("image/png"));
        assertTrue(OutboundMediaPolicy.isAllowedMime("APPLICATION/PDF; charset=binary"));
        assertFalse(OutboundMediaPolicy.isAllowedMime("application/octet-stream"));
        assertFalse(OutboundMediaPolicy.isAllowedMime("image/svg+xml"));
        assertFalse(OutboundMediaPolicy.isAllowedMime(""));
        assertFalse(OutboundMediaPolicy.isAllowedMime(null));

        assertEquals("image/png", OutboundMediaPolicy.dataUrlMimeType("data:image/png;base64,AAAA"));
        assertEquals("", OutboundMediaPolicy.dataUrlMimeType("not-a-data-url"));
        // base64 的 3/4 折算
        assertEquals(3L, OutboundMediaPolicy.estimateDataUrlBytes("data:image/png;base64,AAAA"));
    }

    @Test
    void resolveContainedFileRejectsSymlinkEscape() throws IOException {
        Path outsideDir = Files.createTempDirectory("glados-outside-dir-");
        Path target = outsideDir.resolve("secret.png");
        Files.write(target, new byte[16]);
        Path link = workspace.resolve("uploads/link.png");
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            // 平台不支持符号链接（如未开启开发者模式的 Windows）：跳过该断言
            return;
        }
        try {
            assertNull(OutboundMediaPolicy.resolveContainedFile(link.toString(), workspace),
                    "符号链接指向工作空间外时必须拒绝");
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    void resolveContainedFileAcceptsRealFileInsideWorkspace() throws IOException {
        Path file = write("uploads/ok.png", new byte[8]);
        Path resolved = OutboundMediaPolicy.resolveContainedFile(file.toString(), workspace);
        assertNotNull(resolved);
        assertTrue(Files.isRegularFile(resolved));
    }
}
