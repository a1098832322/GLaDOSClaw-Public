package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 生成视频落盘存储（需求 VGI-04）。
 *
 * <p>新生成视频写入 {@code workspace/uploads/generated-videos/}，工具产物、SSE 事件与
 * 会话历史只携带工作空间相对引用（{@code uploads/generated-videos/<随机名>.mp4}），
 * 绝不把视频 base64 写进会话 JSON 或流事件（视频体积远大于图片）。</p>
 *
 * <p>安全约束（与 {@link GeneratedImageStore} 同一套）：只接受白名单内的视频 MIME 且
 * 魔数校验一致、大小上限、随机文件名、目录真实路径必须落在 {@code uploads/} 内、
 * 临时文件 + 原子替换、归属登记失败即删除并抛错。</p>
 */
public final class GeneratedVideoStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.generated-video");

    /** 生成视频目录名（位于 uploads 下）。 */
    public static final String GENERATED_DIR = "generated-videos";

    /** 工作空间相对引用前缀。 */
    public static final String RELATIVE_PREFIX = "uploads/" + GENERATED_DIR + "/";

    /** 允许的视频 MIME → 落盘扩展名。 */
    private static final Map<String, String> EXTENSION_BY_MIME = Map.of(
            "video/mp4", "mp4");

    /** 单段生成视频大小上限（几十 MB 级别，需求 VGI-04 风险「磁盘占用」）。 */
    public static final long MAX_BYTES = 200L * 1024 * 1024;

    private final Path workspace;
    private final GeneratedImageOwnership ownership;

    public GeneratedVideoStore(String workspace, GeneratedImageOwnership ownership) {
        this.workspace = Paths.get(workspace == null || workspace.isBlank() ? "." : workspace)
                .toAbsolutePath().normalize();
        this.ownership = ownership;
    }

    /** 落盘结果：相对引用 + 实际 MIME + 字节数。 */
    public record StoredVideo(String reference, String mimeType, long sizeBytes) {}

    /**
     * 保存一段生成视频并登记归属。
     *
     * @param mimeType   上游声明的 MIME（{@code video/mp4}）
     * @param base64Data 不含 {@code data:} 前缀的 base64
     * @param owner      可信归属身份（actorId）
     * @throws IllegalArgumentException 格式/大小/归属不合法
     * @throws IllegalStateException    写入或登记失败
     */
    public StoredVideo store(String mimeType, String base64Data, String owner) {
        String normalizedMime = normalizeMime(mimeType);
        String extension = EXTENSION_BY_MIME.get(normalizedMime);
        if (extension == null) {
            throw new IllegalArgumentException("不支持的视频格式: " + mimeType);
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("缺少视频归属身份");
        }
        byte[] bytes = decode(base64Data);
        if (bytes.length == 0) {
            throw new IllegalArgumentException("视频内容为空");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("视频超过单段上限 "
                    + (MAX_BYTES / 1024 / 1024) + "MB");
        }
        if (!matchesVideoFormat(bytes, normalizedMime)) {
            throw new IllegalArgumentException("视频内容与声明的格式不一致: " + normalizedMime);
        }

        Path directory = videoDirectory();
        String fileName = UUID.randomUUID().toString().replace("-", "") + "." + extension;
        Path target = directory.resolve(fileName);
        writeAtomically(target, bytes);

        String reference = RELATIVE_PREFIX + fileName;
        try {
            if (ownership != null) {
                ownership.record(reference, owner, fileName);
            }
        } catch (RuntimeException e) {
            deleteQuietly(reference);
            throw new IllegalStateException("视频归属登记失败，已放弃保存该视频", e);
        }
        logger.debug("Generated video stored", Map.of(
                "reference", reference, "bytes", bytes.length, "owner", owner));
        return new StoredVideo(reference, normalizedMime, bytes.length);
    }

    /** 删除一段已落盘的生成视频（批量保存中途失败时回滚已成功的部分）。 */
    public void deleteQuietly(String reference) {
        if (reference == null || !reference.startsWith(RELATIVE_PREFIX)) return;
        try {
            Path root = videoDirectory();
            Path target = root.resolve(reference.substring(RELATIVE_PREFIX.length())).normalize();
            if (!target.startsWith(root)) return;
            Files.deleteIfExists(target);
        } catch (IOException | RuntimeException e) {
            logger.warn("Failed to clean up stored video", Map.of(
                    "reference", reference,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * 把一段已落盘的受控视频引用读回为「待编辑源视频」媒体（需求 VGI-17 指代消解）。
     *
     * <p>仅接受 {@code uploads/generated-videos/} 目录下的引用，读取后 base64 化并
     * 携带 MIME，供 {@code VideoGenerationRequest} 直接作为视频编辑（VIDEO）媒体使用。
     * 外部路径、越界路径、已删除的引用一律拒绝。</p>
     *
     * @throws IllegalArgumentException 引用非法或文件不存在
     * @throws IllegalStateException    读取失败
     */
    public com.zl.ai.gladosclaw.providers.VideoGenerationRequest.VideoMedia readReference(String reference) {
        if (reference == null || !reference.startsWith(RELATIVE_PREFIX)) {
            throw new IllegalArgumentException("无效的视频引用：" + displayRef(reference));
        }
        Path root = videoDirectory();
        Path target = root.resolve(reference.substring(RELATIVE_PREFIX.length())).normalize();
        if (!target.startsWith(root) || !Files.exists(target)) {
            throw new IllegalArgumentException("视频引用不存在或已被删除，请重新指定：" + displayRef(reference));
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            if (bytes.length == 0) {
                throw new IllegalArgumentException("视频内容为空：" + displayRef(reference));
            }
            if (bytes.length > MAX_BYTES) {
                throw new IllegalArgumentException("视频超过单段上限 " + (MAX_BYTES / 1024 / 1024) + "MB");
            }
            return com.zl.ai.gladosclaw.providers.VideoGenerationRequest.VideoMedia.image(
                    com.zl.ai.gladosclaw.providers.VideoGenerationRequest.MediaKind.VIDEO,
                    "video/mp4", java.util.Base64.getEncoder().encodeToString(bytes));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("无法读取视频引用：" + displayRef(reference), e);
        }
    }

    private static String displayRef(String reference) {
        return reference == null || reference.isBlank() ? "(空)" : reference;
    }

    // ==================== 内部工具 ====================

    private Path videoDirectory() {
        Path uploadsRoot = workspace.resolve("uploads");
        Path directory = uploadsRoot.resolve(GENERATED_DIR);
        try {
            Files.createDirectories(directory);
            Path realRoot = uploadsRoot.toRealPath();
            Path realDirectory = directory.toRealPath();
            if (!realDirectory.startsWith(realRoot)) {
                throw new IllegalStateException("生成视频目录不在 uploads 内，已拒绝写入");
            }
            return realDirectory;
        } catch (IOException e) {
            throw new IllegalStateException("无法创建生成视频目录", e);
        }
    }

    private static String normalizeMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) return "video/mp4";
        String normalized = mimeType.trim().toLowerCase(Locale.ROOT);
        int semicolon = normalized.indexOf(';');
        return semicolon > 0 ? normalized.substring(0, semicolon).trim() : normalized;
    }

    private static byte[] decode(String base64Data) {
        if (base64Data == null || base64Data.isBlank()) {
            throw new IllegalArgumentException("视频内容为空");
        }
        try {
            return java.util.Base64.getDecoder().decode(base64Data.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("视频 base64 解码失败");
        }
    }

    /**
     * 视频魔数校验：只信任字节本身，不信任上游声明的 MIME。
     *
     * <p>MP4（ISO BMFF）首盒为 4 字节大端 size + 4 字节类型 {@code ftyp}；
     * 阿里云百炼视频合成输出为 MP4(H.264)，据此判定。</p>
     */
    public static boolean matchesVideoFormat(byte[] bytes, String mimeType) {
        if (!"video/mp4".equals(normalizeMime(mimeType))) return false;
        if (bytes.length < 12) return false;
        // ftyp 盒：offset 4..7 == "ftyp"
        return bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p';
    }

    /** 临时文件 + 原子替换：异常中断不会留下半截可访问的视频。 */
    private static void writeAtomically(Path target, byte[] bytes) {
        Path temp = null;
        try {
            temp = Files.createTempFile(target.getParent(), ".generated-video-", ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法写入生成视频文件", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 清理失败不影响主流程；临时文件带 .tmp 后缀
                }
            }
        }
    }

    /** 支持格式集合（供工具层生成可读错误信息）。 */
    public static Set<String> supportedMimeTypes() {
        return EXTENSION_BY_MIME.keySet();
    }
}
