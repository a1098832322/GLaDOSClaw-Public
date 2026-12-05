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
 * 生成视频落盘存储（需求 VGI-04）：格式与大小校验、路径安全、归属登记与失败清理。
 */
@DisplayName("GeneratedVideoStore 生成视频落盘测试")
class GeneratedVideoStoreTest {

    /** 最小 MP4 ftyp 盒（本类只做魔数校验，不需要完整可解码视频）。 */
    private static final byte[] MP4 = {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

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
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), ownership);

        GeneratedVideoStore.StoredVideo stored = store.store("video/mp4", b64(MP4), "user:alice");

        assertTrue(stored.reference().startsWith("uploads/generated-videos/"), stored.reference());
        assertFalse(stored.reference().contains(workspace.toString()), "引用不得含绝对路径");
        assertTrue(stored.reference().endsWith(".mp4"));
        assertEquals("video/mp4", stored.mimeType());
        assertArrayEquals(MP4, Files.readAllBytes(workspace.resolve(stored.reference())));
        assertEquals("user:alice", ownership.owners.get(stored.reference()));
        assertTrue(stored.reference().matches("uploads/generated-videos/[0-9a-f]{32}\\.mp4"),
                stored.reference());
    }

    @Test
    @DisplayName("未声明的 MIME 被拒绝")
    void rejectsUnsupportedMime(@TempDir Path workspace) {
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), new RecordingOwnership());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> store.store("text/html", b64(MP4), "user:alice"));
        assertTrue(error.getMessage().contains("不支持的视频格式"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("内容与声明的格式不一致时拒绝（非 MP4 字节冒充）")
    void rejectsMismatchedFormat(@TempDir Path workspace) {
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), new RecordingOwnership());
        assertThrows(IllegalArgumentException.class,
                () -> store.store("video/mp4", b64("not a video".getBytes()), "user:alice"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("损坏的 base64 与空内容被拒绝")
    void rejectsBrokenBase64(@TempDir Path workspace) {
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), new RecordingOwnership());
        assertThrows(IllegalArgumentException.class, () -> store.store("video/mp4", "!!!bad!!!", "u"));
        assertThrows(IllegalArgumentException.class, () -> store.store("video/mp4", "", "u"));
        assertThrows(IllegalArgumentException.class, () -> store.store("video/mp4", null, "u"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("缺少归属身份时拒绝落盘")
    void rejectsMissingOwner(@TempDir Path workspace) {
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), new RecordingOwnership());
        assertThrows(IllegalArgumentException.class, () -> store.store("video/mp4", b64(MP4), null));
        assertThrows(IllegalArgumentException.class, () -> store.store("video/mp4", b64(MP4), "  "));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("归属登记失败时删除已写入的文件")
    void deletesFileWhenOwnershipFails(@TempDir Path workspace) {
        RecordingOwnership ownership = new RecordingOwnership();
        ownership.failNext = true;
        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), ownership);
        assertThrows(IllegalStateException.class, () -> store.store("video/mp4", b64(MP4), "user:alice"));
        assertNoGeneratedFiles(workspace);
    }

    @Test
    @DisplayName("清理接口只删除生成视频目录下的引用，不越界")
    void deleteQuietlyOnlyTouchesGeneratedDirectory(@TempDir Path workspace) throws Exception {
        Path uploads = workspace.resolve("uploads");
        Files.createDirectories(uploads);
        Path userFile = uploads.resolve("user-upload.mp4");
        Files.write(userFile, MP4);

        GeneratedVideoStore store = new GeneratedVideoStore(workspace.toString(), new RecordingOwnership());
        store.deleteQuietly("uploads/user-upload.mp4");
        store.deleteQuietly("../../etc/passwd");
        store.deleteQuietly(null);
        assertTrue(Files.exists(userFile), "普通上传文件不得被清理接口删除");

        GeneratedVideoStore.StoredVideo stored = store.store("video/mp4", b64(MP4), "user:alice");
        store.deleteQuietly(stored.reference());
        assertFalse(Files.exists(workspace.resolve(stored.reference())));
    }

    @Test
    @DisplayName("魔数校验：ftyp 盒识别为 MP4，非 ftyp 内容不识别")
    void matchesVideoFormatChecksFtypBox() {
        assertTrue(GeneratedVideoStore.matchesVideoFormat(MP4, "video/mp4"));
        assertFalse(GeneratedVideoStore.matchesVideoFormat("hello".getBytes(), "video/mp4"));
        // 大小端/类型不一致不通过
        byte[] notFtyp = {0x00, 0x00, 0x00, 0x18, 'x', 'x', 'x', 'x', 'i', 's', 'o', 'm'};
        assertFalse(GeneratedVideoStore.matchesVideoFormat(notFtyp, "video/mp4"));
    }

    private static void assertNoGeneratedFiles(Path workspace) {
        Path directory = workspace.resolve("uploads").resolve(GeneratedVideoStore.GENERATED_DIR);
        if (!Files.exists(directory)) return;
        try (var stream = Files.list(directory)) {
            assertEquals(0, stream.count(), "失败路径不得留下文件");
        } catch (java.io.IOException e) {
            fail(e);
        }
    }
}
