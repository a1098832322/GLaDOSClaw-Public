package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 集成描述符存储（需求 §11.1）。
 *
 * <p>目录结构：{@code <dataDir>/integrations/<id>.json}，一文件一接口。
 * 加载时单个文件解析失败只跳过并记录可读告警，不阻断启动；id 冲突后者跳过并告警，
 * 不静默覆盖。写入走 {@link AtomicJsonStore}，避免半截文件。</p>
 */
public class IntegrationStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webtools");
    private static final Pattern SAFE_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{1,63}");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * 内置提供方别名：自定义描述符不得占用，避免与 brave/builtin/deepseek/none
     * 等内置路由混淆。比较不区分大小写。
     */
    private static final Set<String> RESERVED_IDS = Set.of(
            "brave", "builtin", "deepseek", "deepseek-search", "deepseek-fetch", "none");

    private final Path dir;
    private final List<String> warnings = new ArrayList<>();

    public IntegrationStore(Path dataDir) {
        this.dir = dataDir.resolve("integrations");
    }

    /**
     * 加载全部描述符（按文件名排序）；永远不抛异常。
     */
    public synchronized List<IntegrationDescriptor> loadAll() {
        warnings.clear();
        List<IntegrationDescriptor> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            addWarning("无法读取集成描述符目录 " + dir + "：" + message(e));
            return result;
        }

        Set<String> seenIds = new HashSet<>();
        for (Path file : files) {
            try {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                IntegrationDescriptor descriptor = MAPPER.readValue(json, IntegrationDescriptor.class);
                if (descriptor == null || descriptor.getId() == null) {
                    addWarning("跳过无 id 的集成描述符：" + file.getFileName());
                    continue;
                }
                if (isReservedId(descriptor.getId())) {
                    addWarning("集成描述符占用内置保留别名，已跳过 " + file.getFileName()
                            + "（id=" + descriptor.getId() + "）");
                    continue;
                }
                if (!seenIds.add(descriptor.getId())) {
                    addWarning("集成描述符 id 冲突，已跳过 " + file.getFileName()
                            + "（id=" + descriptor.getId() + "）");
                    continue;
                }
                result.add(descriptor);
            } catch (Exception e) {
                addWarning("跳过无法解析的集成描述符 " + file.getFileName() + "：" + message(e));
            }
        }
        return result;
    }

    /**
     * 按 id 查找；非法 id（含路径穿越）与缺失文件均返回 empty。
     */
    public synchronized Optional<IntegrationDescriptor> find(String id) {
        if (!isSafeId(id)) {
            return Optional.empty();
        }
        Path file = fileFor(id);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            return Optional.ofNullable(MAPPER.readValue(json, IntegrationDescriptor.class));
        } catch (Exception e) {
            addWarning("无法解析集成描述符 " + file.getFileName() + "：" + message(e));
            return Optional.empty();
        }
    }

    /**
     * 显式覆盖保存（调用方已知会覆盖）。
     */
    public synchronized void save(IntegrationDescriptor descriptor) throws IOException {
        if (descriptor == null) {
            throw new IllegalArgumentException("描述符不能为空");
        }
        if (!isSafeId(descriptor.getId())) {
            throw new IllegalArgumentException("非法的描述符 id（可能包含路径穿越）："
                    + descriptor.getId());
        }
        if (isReservedId(descriptor.getId())) {
            throw new IllegalArgumentException("集成 id 为内置保留别名，不能创建自定义集成："
                    + descriptor.getId());
        }
        String json = MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsString(descriptor);
        AtomicJsonStore.write(fileFor(descriptor.getId()), json);
    }

    /**
     * 删除描述符文件（含自动备份），不存在时无操作。
     */
    public synchronized boolean delete(String id) throws IOException {
        if (!isSafeId(id)) {
            return false;
        }
        Path file = fileFor(id);
        boolean deleted = Files.deleteIfExists(file);
        Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".bak"));
        return deleted;
    }

    /** 最近一次 {@link #loadAll()} 或 {@link #find(String)} 产生的可读告警。 */
    public synchronized List<String> warnings() {
        return List.copyOf(warnings);
    }

    /** 描述符目录。 */
    public Path directory() {
        return dir;
    }

    /** 是否为内置保留别名（不区分大小写）；自定义集成禁止占用。 */
    public static boolean isReservedId(String id) {
        return id != null && RESERVED_IDS.contains(id.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /** 是否是可安全落盘的 id。 */
    public static boolean isSafeId(String id) {
        if (id == null || id.isBlank() || id.contains("..")
                || id.contains("/") || id.contains("\\")) {
            return false;
        }
        return SAFE_ID.matcher(id).matches();
    }

    private Path fileFor(String id) {
        return dir.resolve(id + ".json");
    }

    private void addWarning(String warning) {
        warnings.add(warning);
        logger.warn("Integration descriptor warning", Map.of("message", warning));
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
