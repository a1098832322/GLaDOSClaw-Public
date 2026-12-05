package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 集成密钥存储（需求 §11.1）。
 *
 * <p>文件：{@code <dataDir>/secrets.json}，结构为
 * {@code { "<integrationId>": { "apiKey": "..." } }}。与主配置分离，
 * 写入后尽力设置 POSIX 权限 600。</p>
 */
public class SecretStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webtools");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, LinkedHashMap<String, String>>> TYPE =
            new TypeReference<>() {
            };

    private final Path file;
    private LinkedHashMap<String, LinkedHashMap<String, String>> data = new LinkedHashMap<>();

    public SecretStore(Path dataDir) {
        this.file = dataDir.resolve("secrets.json");
        load();
    }

    /** 读取某集成下的全部密钥（副本）。 */
    public synchronized Map<String, String> get(String integrationId) {
        LinkedHashMap<String, String> values = data.get(integrationId);
        return values == null ? Map.of() : Map.copyOf(values);
    }

    /**
     * 合并写入：非空值覆盖旧值，空值（null/blank）保留旧值。
     */
    public synchronized void put(String integrationId, Map<String, String> values)
            throws IOException {
        if (integrationId == null || integrationId.isBlank() || values == null) {
            return;
        }
        LinkedHashMap<String, String> target =
                data.computeIfAbsent(integrationId, key -> new LinkedHashMap<>());
        boolean changed = false;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank() || value == null || value.isBlank()) {
                continue;
            }
            if (!value.equals(target.get(key))) {
                target.put(key, value);
                changed = true;
            }
        }
        if (changed) {
            persist();
        }
    }

    /** 删除某集成的全部密钥。 */
    public synchronized void delete(String integrationId) throws IOException {
        if (integrationId != null && data.remove(integrationId) != null) {
            persist();
        }
    }

    /** 密钥文件路径。 */
    public Path file() {
        return file;
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            LinkedHashMap<String, LinkedHashMap<String, String>> loaded =
                    MAPPER.readValue(json, TYPE);
            if (loaded != null) {
                data = loaded;
            }
        } catch (Exception e) {
            logger.warn("Failed to read secrets store",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage()));
        }
    }

    private void persist() throws IOException {
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data);
        AtomicJsonStore.write(file, json);
        applyOwnerOnlyPermissions();
    }

    private void applyOwnerOnlyPermissions() {
        try {
            Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(file, permissions);
        } catch (UnsupportedOperationException e) {
            // 非 POSIX 文件系统（如 Windows）：忽略
        } catch (IOException e) {
            logger.warn("Failed to set secrets.json permissions to 600",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage()));
        }
    }
}
