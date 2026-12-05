package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageRequestBuilder;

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
 * 生成图落盘存储（需求 §4.1）。
 *
 * <p>新生成图片写入 {@code workspace/uploads/generated-images/}，工具产物、SSE 事件与
 * 会话历史只携带工作空间相对引用（{@code uploads/generated-images/<随机名>.<扩展名>}），
 * 不再把 base64 写进会话 JSON 或流事件。</p>
 *
 * <p>安全约束：</p>
 * <ul>
 *   <li>只接受白名单内的图片 MIME，且解码后的字节必须与声明的格式一致（魔数校验）；</li>
 *   <li>base64 解码失败、空内容、超限一律拒绝，失败时不留下可访问的半成品；</li>
 *   <li>文件名使用不可预测的随机名 + 白名单扩展名；写入目录的真实路径必须落在
 *       {@code uploads/} 内（防符号链接逃逸）；</li>
 *   <li>临时文件 + 原子替换，异常中断不会留下半截文件；</li>
 *   <li>归属登记失败即删除刚写入的文件并抛错——绝不把没有归属记录的引用交给上层，
 *       否则认证开启的部署会出现"无归属记录即放行"的读取路径。</li>
 * </ul>
 */
public final class GeneratedImageStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.generated-image");

    /** 生成图目录名（位于 uploads 下）。 */
    public static final String GENERATED_DIR = "generated-images";

    /** 用户参考图目录名（位于 uploads 下，MCH-02）：生图提交的参考图落盘副本。 */
    public static final String REFERENCE_DIR = "reference-images";

    /** 工作空间相对引用前缀。 */
    public static final String RELATIVE_PREFIX = "uploads/" + GENERATED_DIR + "/";

    /** 用户参考图的工作空间相对引用前缀。 */
    public static final String RELATIVE_REFERENCE_PREFIX = "uploads/" + REFERENCE_DIR + "/";

    /** 允许的图片 MIME → 落盘扩展名。 */
    private static final Map<String, String> EXTENSION_BY_MIME = Map.of(
            "image/png", "png",
            "image/jpeg", "jpg",
            "image/webp", "webp",
            "image/gif", "gif");

    /** 单张生成图大小上限，与上游图片处理保持一致。 */
    public static final long MAX_BYTES = ImageRequestBuilder.MAX_IMAGE_BYTES;

    private final Path workspace;
    private final GeneratedImageOwnership ownership;

    public GeneratedImageStore(String workspace, GeneratedImageOwnership ownership) {
        this.workspace = Paths.get(workspace == null || workspace.isBlank() ? "." : workspace)
                .toAbsolutePath().normalize();
        this.ownership = ownership;
    }

    /** 落盘结果：相对引用 + 实际 MIME + 字节数。 */
    public record StoredImage(String reference, String mimeType, long sizeBytes) {}

    /**
     * 保存一张生成图并登记归属。
     *
     * @param mimeType   上游声明的 MIME
     * @param base64Data 不含 {@code data:} 前缀的 base64
     * @param owner      可信归属身份（actorId）
     * @throws IllegalArgumentException 格式/大小/归属不合法
     * @throws IllegalStateException    写入或登记失败
     */
    public StoredImage store(String mimeType, String base64Data, String owner) {
        return store(mimeType, base64Data, owner, GENERATED_DIR, RELATIVE_PREFIX);
    }

    /**
     * 保存一张用户参考图并登记归属（MCH-02）：生图提交的参考图从请求体内联 base64
     * 落到 {@code uploads/reference-images/}，历史记录只携带受控相对引用。
     * 校验、原子写入、归属登记与 {@link #store} 完全同一套。
     */
    public StoredImage storeReference(String mimeType, String base64Data, String owner) {
        return store(mimeType, base64Data, owner, REFERENCE_DIR, RELATIVE_REFERENCE_PREFIX);
    }

    private StoredImage store(String mimeType, String base64Data, String owner,
                              String directoryName, String relativePrefix) {
        String normalizedMime = normalizeMime(mimeType);
        String extension = EXTENSION_BY_MIME.get(normalizedMime);
        if (extension == null) {
            throw new IllegalArgumentException("不支持的图片格式: " + mimeType);
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("缺少图片归属身份");
        }
        byte[] bytes = decode(base64Data);
        if (bytes.length == 0) {
            throw new IllegalArgumentException("图片内容为空");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("图片超过单张上限 "
                    + (MAX_BYTES / 1024 / 1024) + "MB");
        }
        if (!matchesFormat(bytes, normalizedMime)) {
            throw new IllegalArgumentException("图片内容与声明的格式不一致: " + normalizedMime);
        }

        Path directory = imageDirectory(directoryName);
        String fileName = UUID.randomUUID().toString().replace("-", "") + "." + extension;
        Path target = directory.resolve(fileName);
        writeAtomically(target, bytes);

        String reference = relativePrefix + fileName;
        try {
            if (ownership != null) {
                ownership.record(reference, owner, fileName);
            }
        } catch (RuntimeException e) {
            // 登记失败必须回滚文件：否则磁盘上会留下一个没有归属记录、
            // 在认证开启时行为不确定的孤儿文件。
            deleteQuietly(reference);
            throw new IllegalStateException("图片归属登记失败，已放弃保存该图片", e);
        }
        logger.debug("Generated image stored", Map.of(
                "reference", reference, "bytes", bytes.length, "owner", owner));
        return new StoredImage(reference, normalizedMime, bytes.length);
    }

    /**
     * 删除一张已落盘的生成图（批量保存中途失败时回滚已成功的部分）。
     *
     * <p>只接受本目录下的相对引用；删除失败只记日志，不抛出——回滚路径不该再抛错。</p>
     */
    public void deleteQuietly(String reference) {
        String prefix = referencePrefixOf(reference);
        if (prefix == null) return;
        try {
            Path root = imageDirectory(prefix == RELATIVE_PREFIX ? GENERATED_DIR : REFERENCE_DIR);
            Path target = root.resolve(reference.substring(prefix.length())).normalize();
            if (!target.startsWith(root)) return;
            Files.deleteIfExists(target);
        } catch (IOException | RuntimeException e) {
            logger.warn("Failed to clean up stored image", Map.of(
                    "reference", reference,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * 把一张已落盘的受控引用读回为 I2I 参考图输入（IGF-07）。
     *
     * <p>仅接受 {@code uploads/generated-images/} 与 {@code uploads/reference-images/}
     * 两个受管目录下的引用，读取后 base64 化并携带 MIME，供 {@code ImageGenerationRequest}
     * 直接作为参考图使用。外部路径、越界路径、已删除的引用一律拒绝。</p>
     *
     * @throws IllegalArgumentException 引用非法或文件不存在
     * @throws IllegalStateException    读取失败
     */
    public com.zl.ai.gladosclaw.providers.ImageGenerationRequest.ImageInput readReference(String reference) {
        String prefix = referencePrefixOf(reference);
        if (prefix == null) {
            throw new IllegalArgumentException("无效的图片引用：" + displayRef(reference));
        }
        Path root = imageDirectory(RELATIVE_PREFIX.equals(prefix) ? GENERATED_DIR : REFERENCE_DIR);
        Path target = root.resolve(reference.substring(prefix.length())).normalize();
        if (!target.startsWith(root) || !Files.exists(target)) {
            throw new IllegalArgumentException("图片引用不存在或已被删除，请重新指定：" + displayRef(reference));
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            if (bytes.length == 0) {
                throw new IllegalArgumentException("图片内容为空：" + displayRef(reference));
            }
            if (bytes.length > MAX_BYTES) {
                throw new IllegalArgumentException("图片超过单张上限 "
                        + (MAX_BYTES / 1024 / 1024) + "MB");
            }
            String mime = mimeTypeOf(target.getFileName().toString());
            return com.zl.ai.gladosclaw.providers.ImageGenerationRequest.ImageInput
                    .fromBase64(mime, java.util.Base64.getEncoder().encodeToString(bytes));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("无法读取参考图：" + displayRef(reference), e);
        }
    }

    /** 从落盘扩展名反推 MIME；未知扩展名保守按 png 处理。 */
    private static String mimeTypeOf(String fileName) {
        int dot = fileName == null ? -1 : fileName.lastIndexOf('.');
        if (dot < 0) return "image/png";
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : EXTENSION_BY_MIME.entrySet()) {
            if (entry.getValue().equals(ext)) return entry.getKey();
        }
        return "image/png";
    }

    private static String displayRef(String reference) {
        return reference == null || reference.isBlank() ? "(空)" : reference;
    }

    /** 识别引用属于哪个受管目录；不属于则返回 null（外部路径一律不动）。 */
    private static String referencePrefixOf(String reference) {
        if (reference == null) return null;
        if (reference.startsWith(RELATIVE_PREFIX)) return RELATIVE_PREFIX;
        if (reference.startsWith(RELATIVE_REFERENCE_PREFIX)) return RELATIVE_REFERENCE_PREFIX;
        return null;
    }

    // ==================== 内部工具 ====================

    /** 受管图片目录；必要时创建，并校验真实路径仍在 uploads 内。 */
    private Path imageDirectory(String directoryName) {
        Path uploadsRoot = workspace.resolve("uploads");
        Path directory = uploadsRoot.resolve(directoryName);
        try {
            Files.createDirectories(directory);
            Path realRoot = uploadsRoot.toRealPath();
            Path realDirectory = directory.toRealPath();
            if (!realDirectory.startsWith(realRoot)) {
                throw new IllegalStateException("生成图目录不在 uploads 内，已拒绝写入");
            }
            return realDirectory;
        } catch (IOException e) {
            throw new IllegalStateException("无法创建生成图目录", e);
        }
    }

    private static String normalizeMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) return "image/png";
        String normalized = mimeType.trim().toLowerCase(Locale.ROOT);
        int semicolon = normalized.indexOf(';');
        return semicolon > 0 ? normalized.substring(0, semicolon).trim() : normalized;
    }

    private static byte[] decode(String base64Data) {
        if (base64Data == null || base64Data.isBlank()) {
            throw new IllegalArgumentException("图片内容为空");
        }
        try {
            return java.util.Base64.getDecoder().decode(base64Data.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("图片 base64 解码失败");
        }
    }

    /**
     * 魔数校验：解码结果必须与声明的格式一致。
     *
     * <p>只信任字节本身，不信任上游声明的 MIME——否则一次错误的声明就能让
     * 任意内容以图片扩展名落进可访问目录。</p>
     */
    public static boolean matchesFormat(byte[] bytes, String mimeType) {
        if (bytes.length < 12) return false;
        return switch (mimeType) {
            case "image/png" -> (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
            case "image/jpeg" -> (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8;
            case "image/gif" -> bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F';
            case "image/webp" -> bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
            default -> false;
        };
    }

    /** 临时文件 + 原子替换：异常中断不会留下半截可访问的图片。 */
    private static void writeAtomically(Path target, byte[] bytes) {
        Path temp = null;
        try {
            temp = Files.createTempFile(target.getParent(), ".generated-image-", ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法写入生成图文件", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 清理失败不影响主流程；临时文件带 .tmp 后缀，不会被文件服务当作图片提供
                }
            }
        }
    }

    /** 支持格式集合（供工具层生成可读错误信息）。 */
    public static Set<String> supportedMimeTypes() {
        return EXTENSION_BY_MIME.keySet();
    }
}
