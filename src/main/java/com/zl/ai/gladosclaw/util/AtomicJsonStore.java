package com.zl.ai.gladosclaw.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/**
 * 原子 JSON 文件存储（P1-PERSIST-02 整改）。
 *
 * <p>解决直接覆盖 JSON 文件在崩溃/断电/并发写入时产生半截文件的问题。
 * 写入流程：同目录临时文件写入 → fsync 落盘 → 保留上一版本 .bak → 原子替换主文件。</p>
 *
 * <p>读取流程：优先读主文件；主文件缺失或损坏且存在 .bak 时回退到备份。</p>
 */
public final class AtomicJsonStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("persist");

    private AtomicJsonStore() {}

    /**
     * 原子写入字符串内容到 JSON 文件。
     *
     * @param target 目标文件路径
     * @param json   内容（UTF-8）
     * @throws IOException 写入失败时抛出（与旧调用方错误语义一致）
     */
    public static void write(Path target, String json) throws IOException {
        write(target, json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 原子写入字节内容到文件。
     *
     * <ol>
     *   <li>写入同目录临时文件；</li>
     *   <li>fsync（FileChannel.force）确保持久化；</li>
     *   <li>若主文件已存在，复制一份 .bak 备份；</li>
     *   <li>原子替换（ATOMIC_MOVE，不支持时回退 REPLACE_EXISTING）。</li>
     * </ol>
     */
    public static void write(Path target, byte[] content) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path absoluteTarget = target.toAbsolutePath().normalize();
        Path tmp = Files.createTempFile(dir, "." + absoluteTarget.getFileName() + "-", ".tmp");
        try {
            // 1) 写入临时文件
            try (FileChannel channel = FileChannel.open(tmp,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                channel.write(java.nio.ByteBuffer.wrap(content));
                channel.force(true); // fsync
            }

            // 2) 保留上一版本备份
            Path bak = backupPath(target);
            if (Files.exists(target)) {
                try {
                    Files.copy(target, bak, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    logger.warn("Failed to create backup file", Map.of("target", target.toString(),
                            "error", e.getMessage()));
                }
            }

            // 3) 原子替换
            try {
                Files.move(tmp, absoluteTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, absoluteTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 读取文件内容；主文件缺失或损坏且存在 .bak 时回退备份。
     *
     * @return 文件内容，完全不可读时返回 null
     */
    public static String readOrNull(Path target) {
        String primary = readFileOrNull(target);
        if (primary != null) {
            return primary;
        }
        Path bak = backupPath(target);
        if (Files.exists(bak)) {
            String backup = readFileOrNull(bak);
            if (backup != null) {
                logger.warn("Primary file unreadable, restored from backup", Map.of(
                        "target", target.toString()));
                return backup;
            }
        }
        return null;
    }

    /**
     * Reads JSON and falls back to {@code .bak} when the primary file is
     * readable but cannot be deserialized. This closes the gap where a
     * truncated or semantically corrupt primary file bypassed backup recovery.
     */
    public static <T> T readJsonOrNull(Path target, ObjectMapper mapper, Class<T> type) {
        return readJsonOrNull(target, json -> mapper.readValue(json, type));
    }

    /** Same as {@link #readJsonOrNull(Path, ObjectMapper, Class)} for generic JSON types. */
    public static <T> T readJsonOrNull(Path target, ObjectMapper mapper, TypeReference<T> type) {
        return readJsonOrNull(target, json -> mapper.readValue(json, type));
    }

    private static <T> T readJsonOrNull(Path target, JsonReader<T> reader) {
        T primary = readJsonFileOrNull(target, reader);
        if (primary != null) {
            return primary;
        }
        Path bak = backupPath(target);
        T backup = readJsonFileOrNull(bak, reader);
        if (backup != null) {
            logger.warn("Primary JSON file is unreadable or invalid; recovered from backup", Map.of(
                    "target", target.toString()));
        }
        return backup;
    }

    /**
     * 读取主文件；不可读时抛 IOException。
     */
    public static String read(Path target) throws IOException {
        String content = readOrNull(target);
        if (content == null) {
            throw new IOException("File unreadable: " + target);
        }
        return content;
    }

    private static String readFileOrNull(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static <T> T readJsonFileOrNull(Path path, JsonReader<T> reader) {
        String content = readFileOrNull(path);
        if (content == null) {
            return null;
        }
        try {
            return reader.read(content);
        } catch (Exception e) {
            logger.warn("Invalid JSON persistence file", Map.of(
                    "path", path.toString(), "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    @FunctionalInterface
    private interface JsonReader<T> {
        T read(String json) throws IOException;
    }

    /** 备份文件路径（同目录下 &lt;name&gt;.bak） */
    private static Path backupPath(Path target) {
        return target.resolveSibling(target.getFileName() + ".bak");
    }

    // ------------------------------------------------------------------
    // 版本化持久文档（FR-X-R02）：持久状态文件携带 schemaVersion 字段，
    // 旧版本数据可迁移或给出明确的迁移错误，避免静默误读。
    // ------------------------------------------------------------------

    /** 版本化 JSON 文件中的 schema 版本字段名。 */
    public static final String SCHEMA_VERSION_FIELD = "schemaVersion";

    /** 版本化读取结果：文件中的 schema 版本与还原后的数据对象。 */
    public record VersionedRead<T>(int schemaVersion, T data) {}

    /**
     * 写入带 schemaVersion 字段的 JSON 文件（扁平字段，非信封包装）。
     *
     * <p>字段写入在文档顶层：{@code { "schemaVersion": N, ...原有字段... }}。
     * 未识别该字段的老版本代码通常忽略未知字段，因此向后兼容。</p>
     *
     * @param target        目标文件
     * @param mapper        Jackson mapper
     * @param schemaVersion 当前 schema 版本
     * @param value         数据对象（序列化为文档其余字段）
     */
    public static void writeVersioned(Path target, ObjectMapper mapper,
                                      int schemaVersion, Object value) throws IOException {
        ObjectNode node = mapper.valueToTree(value);
        if (!node.isObject()) {
            throw new IOException("版本化持久文档顶层必须是 JSON 对象: " + target);
        }
        node.put(SCHEMA_VERSION_FIELD, schemaVersion);
        write(target, mapper.writeValueAsString(node));
    }

    /**
     * 读取带 schemaVersion 的 JSON 文件并还原为数据对象。
     *
     * <ul>
     *   <li>缺失 schemaVersion 的旧文件按版本 1 处理（兼容历史数据）；</li>
     *   <li>文件版本高于 {@code maxSupportedVersion} 时抛出带明确指引的
     *       IOException，绝不静默按错误 schema 解读。</li>
     * </ul>
     */
    public static <T> VersionedRead<T> readVersioned(Path target, ObjectMapper mapper,
                                                     int maxSupportedVersion, Class<T> type) throws IOException {
        String json = read(target);
        JsonNode root = mapper.readTree(json);
        if (!root.isObject()) {
            throw new IOException("持久文档顶层不是 JSON 对象: " + target);
        }
        int version = root.path(SCHEMA_VERSION_FIELD).asInt(1);
        if (version > maxSupportedVersion) {
            throw new IOException("持久文档 schema 版本过新（文件 v" + version
                    + " > 支持上限 v" + maxSupportedVersion + "）: " + target
                    + "。请升级程序或按迁移指引处理该文件，拒绝静默降级读取。");
        }
        ObjectNode copy = (ObjectNode) root;
        copy.remove(SCHEMA_VERSION_FIELD);
        T data = mapper.treeToValue(copy, type);
        return new VersionedRead<>(version, data);
    }
}
