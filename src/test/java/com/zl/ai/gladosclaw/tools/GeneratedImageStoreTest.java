package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生成图落盘存储（需求 §4.1 / §6）：格式与大小校验、路径安全、归属登记与失败清理。
 */
@DisplayName("GeneratedImageStore 生成图落盘测试")
class GeneratedImageStoreTest {

    /** 最小 PNG 头（本类只做魔数校验，不需要完整可解码图片）。 */
    private static final byte[] PNG = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};

    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0, 0x10, 'J', 'F', 'I', 'F', 0, 1};

    /** 记录登记调用的假归属表。 */
    private static final class RecordingOwnership implements GeneratedImageOwnership {
        final Map<String, String> owners = new ConcurrentHashMap<>();
        final List<String> calls = new ArrayList<>();
        boolean failNext;

        @Override
        public void record(String relativePath, String owner, String originalName) {
            calls.add(relativePath);
            if (failNext) throw new IllegalStateException("ownership store unavailable");
            owners.put(relativePath, owner);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    @DisplayName("落盘为相对引用，文件内容与输入字节一致，并登记归属")
    void storesReferenceAndRegistersOwner(@TempDir Path workspace) throws Exception {
        RecordingOwnership ownership = new RecordingOwnership();
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), ownership);

        GeneratedImageStore.StoredImage stored = store.store("image/png", b64(PNG), "user:alice");

        assertTrue(stored.reference().startsWith("uploads/generated-images/"), stored.reference());
        assertFalse(stored.reference().contains(workspace.toString()), "引用不得含绝对路径");
        assertTrue(stored.reference().endsWith(".png"));
        assertEquals("image/png", stored.mimeType());
        assertArrayEquals(PNG, Files.readAllBytes(workspace.resolve(stored.reference())));
        assertEquals("user:alice", ownership.owners.get(stored.reference()));
        // 文件名不可预测：不能是递增序号或原始文件名
        assertTrue(stored.reference().matches("uploads/generated-images/[0-9a-f]{32}\\.png"),
                stored.reference());
    }

    @Test
    @DisplayName("jpeg 落盘为 .jpg 扩展名")
    void jpegExtension(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());
        assertTrue(store.store("image/jpeg", b64(JPEG), "user:alice").reference().endsWith(".jpg"));
    }

    @Test
    @DisplayName("未声明的 MIME 被拒绝（不让任意内容以图片扩展名落进可访问目录）")
    void rejectsUnsupportedMime(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> store.store("text/html", b64(PNG), "user:alice"));
        assertTrue(error.getMessage().contains("不支持的图片格式"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("内容与声明的格式不一致时拒绝")
    void rejectsMismatchedFormat(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

        // 声明 PNG 但内容是 JPEG
        assertThrows(IllegalArgumentException.class,
                () -> store.store("image/png", b64(JPEG), "user:alice"));
        // 声明 PNG 但内容是任意文本
        assertThrows(IllegalArgumentException.class,
                () -> store.store("image/png", b64("not an image at all".getBytes()), "user:alice"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("损坏的 base64 与空内容被拒绝")
    void rejectsBrokenBase64(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

        assertThrows(IllegalArgumentException.class, () -> store.store("image/png", "!!!not-base64!!!", "u"));
        assertThrows(IllegalArgumentException.class, () -> store.store("image/png", "", "u"));
        assertThrows(IllegalArgumentException.class, () -> store.store("image/png", null, "u"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("超过单张上限的图片被拒绝，且不留下半成品文件")
    void rejectsOversizedImage(@TempDir Path workspace) throws Exception {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());
        byte[] oversized = new byte[(int) GeneratedImageStore.MAX_BYTES + 1];
        System.arraycopy(PNG, 0, oversized, 0, PNG.length);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> store.store("image/png", b64(oversized), "user:alice"));
        assertTrue(error.getMessage().contains("超过单张上限"), error.getMessage());
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("缺少归属身份时拒绝落盘（认证开启时不能登记通用 owner）")
    void rejectsMissingOwner(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

        assertThrows(IllegalArgumentException.class, () -> store.store("image/png", b64(PNG), null));
        assertThrows(IllegalArgumentException.class, () -> store.store("image/png", b64(PNG), "  "));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("归属登记失败时删除已写入的文件（不留无归属的孤儿文件）")
    void deletesFileWhenOwnershipFails(@TempDir Path workspace) throws Exception {
        RecordingOwnership ownership = new RecordingOwnership();
        ownership.failNext = true;
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), ownership);

        assertThrows(IllegalStateException.class, () -> store.store("image/png", b64(PNG), "user:alice"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("生成图目录被替换成指向外部的符号链接时拒绝写入")
    void rejectsSymlinkedDirectoryOutsideUploads(@TempDir Path workspace) throws Exception {
        Path outside = Files.createTempDirectory("glados-outside-images");
        try {
            Path uploads = workspace.resolve("uploads");
            Files.createDirectories(uploads);
            try {
                Files.createSymbolicLink(uploads.resolve(GeneratedImageStore.GENERATED_DIR), outside);
            } catch (UnsupportedOperationException | java.io.IOException e) {
                return; // 平台不支持符号链接则跳过
            }
            GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

            assertThrows(IllegalStateException.class, () -> store.store("image/png", b64(PNG), "user:alice"));
            try (var stream = Files.list(outside)) {
                assertEquals(0, stream.count(), "外部目录不得被写入");
            }
        } finally {
            try (var stream = Files.walk(outside)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.delete(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    @Test
    @DisplayName("清理接口只删除生成图目录下的引用，不越界")
    void deleteQuietlyOnlyTouchesGeneratedDirectory(@TempDir Path workspace) throws Exception {
        Path uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);
        Path userFile = uploads.resolve("user-upload.png");
        Files.write(userFile, PNG);

        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());
        store.deleteQuietly("uploads/user-upload.png");
        store.deleteQuietly("../../etc/passwd");
        store.deleteQuietly(null);

        assertTrue(Files.exists(userFile), "普通上传文件不得被清理接口删除");

        GeneratedImageStore.StoredImage stored = store.store("image/png", b64(PNG), "user:alice");
        store.deleteQuietly(stored.reference());
        assertFalse(Files.exists(workspace.resolve(stored.reference())));
    }

    @Test
    @DisplayName("同一张图连续落盘得到两个不同文件（不覆盖、不共享路径）")
    void successiveStoresDoNotCollide(@TempDir Path workspace) {
        GeneratedImageStore store = new GeneratedImageStore(workspace.toString(), new RecordingOwnership());

        String first = store.store("image/png", b64(PNG), "user:alice").reference();
        String second = store.store("image/png", b64(PNG), "user:alice").reference();

        assertNotEquals(first, second);
        assertTrue(Files.exists(workspace.resolve(first)));
        assertTrue(Files.exists(workspace.resolve(second)));
    }

    private static void assertNoGeneratedFiles(Path workspace) {
        Path directory = workspace.resolve("uploads").resolve(GeneratedImageStore.GENERATED_DIR);
        if (!Files.exists(directory)) return;
        try (var stream = Files.list(directory)) {
            assertEquals(0, stream.count(), "失败路径不得留下文件");
        } catch (java.io.IOException e) {
            fail(e);
        }
    }
}
