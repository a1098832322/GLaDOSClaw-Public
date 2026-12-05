package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型变更审计（通用生图架构 §7）：append-only、能 diff、且<b>绝不能成为泄密渠道</b>。
 */
@DisplayName("模型变更审计日志")
class ModelChangeLogTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private ModelChangeLog log() {
        return new ModelChangeLog(tempDir.toString());
    }

    private List<JsonNode> lines(Path file) throws Exception {
        return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .map(line -> {
                    try {
                        return MAPPER.readTree(line);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                })
                .toList();
    }

    @Test
    @DisplayName("默认位置：{workspace}/config/models-changelog.jsonl")
    void defaultLocation() {
        assertEquals(tempDir.resolve("config").resolve("models-changelog.jsonl").toAbsolutePath(),
                log().logFile().toAbsolutePath());
    }

    @Test
    @DisplayName("只记真正变化的字段（与变更前快照比对）")
    void recordsOnlyChangedFields() throws Exception {
        ModelChangeLog log = log();
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("description", "旧描述");
        before.put("cost_per_image", 0.02);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("description", "新描述");
        after.put("cost_per_image", 0.02);

        log.record("admin", "image-a", "update", after, before);

        JsonNode line = lines(log.logFile()).get(0);
        assertEquals("update", line.get("action").asText());
        assertEquals("admin", line.get("actor").asText());
        assertEquals("image-a", line.get("model").asText());
        assertFalse(line.get("at").asText().isBlank());
        assertEquals("新描述", line.get("changedFields").get("description").asText());
        assertFalse(line.get("changedFields").has("cost_per_image"),
                "没变的字段不该出现在 diff 里：" + line);
        assertEquals(List.of("description"),
                MAPPER.convertValue(line.get("fields"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}));
    }

    @Test
    @DisplayName("凭证类字段只记「是否设置」，绝不记值")
    void redactsSecrets() throws Exception {
        Map<String, Object> changed = new LinkedHashMap<>();
        changed.put("apiKey", "sk-super-secret");
        changed.put("api_key", "sk-other");
        changed.put("Authorization", "Bearer token-value");
        changed.put("authToken", "t-123");
        changed.put("clientSecret", "s-456");
        changed.put("password", "p-789");
        changed.put("apiKeyRemoved", "");
        changed.put("apiKeyCleared", null);
        changed.put("description", "普通字段照记");
        // 「清空」是一次真实变更：之前有值、现在为 null
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("apiKeyCleared", "sk-was-here");

        log().record("admin", "image-a", "update", changed, before);

        JsonNode fields = lines(log().logFile()).get(0).get("changedFields");
        assertEquals("<已设置>", fields.get("apiKey").asText());
        assertEquals("<已设置>", fields.get("api_key").asText());
        assertEquals("<已设置>", fields.get("Authorization").asText());
        assertEquals("<已设置>", fields.get("authToken").asText());
        assertEquals("<已设置>", fields.get("clientSecret").asText());
        assertEquals("<已设置>", fields.get("password").asText());
        assertEquals("<未设置>", fields.get("apiKeyRemoved").asText());
        assertEquals("<未设置>", fields.get("apiKeyCleared").asText());
        assertEquals("普通字段照记", fields.get("description").asText());

        String raw = Files.readString(log().logFile(), StandardCharsets.UTF_8);
        for (String secret : List.of("sk-super-secret", "sk-other", "token-value", "t-123", "s-456", "p-789",
                "sk-was-here")) {
            assertFalse(raw.contains(secret), "审计日志泄露了凭证：" + raw);
        }
    }

    @Test
    @DisplayName("append-only：多行累积，历史行不被改写")
    void appendsWithoutRewritingHistory() throws Exception {
        ModelChangeLog log = log();
        log.record("admin", "image-a", "create", Map.of("provider", "img"), Map.of());
        log.record("admin", "image-a", "disable", Map.of("status", "disabled"), Map.of());
        log.record("bob", "image-a", "delete", Map.of(), Map.of());

        List<JsonNode> lines = lines(log.logFile());
        assertEquals(3, lines.size());
        assertEquals("create", lines.get(0).get("action").asText());
        assertEquals("disable", lines.get(1).get("action").asText());
        assertEquals("bob", lines.get(2).get("actor").asText());
    }

    @Test
    @DisplayName("actor 缺失时给可读占位；action 缺失时按 update")
    void normalizesMissingActorAndAction() throws Exception {
        log().record("  ", "image-a", null, Map.of("description", "x"), Map.of());

        JsonNode line = lines(log().logFile()).get(0);
        assertEquals("unknown", line.get("actor").asText());
        assertEquals("update", line.get("action").asText());
    }

    @Test
    @DisplayName("写盘失败不得抛异常（审计是伴随动作，不能阻断保存）")
    void appendFailureDoesNotThrow() throws Exception {
        // 让日志路径的父目录是个普通文件：createDirectories 必然失败
        Path blocker = tempDir.resolve("blocker");
        Files.writeString(blocker, "not a directory", StandardCharsets.UTF_8);
        ModelChangeLog log = new ModelChangeLog(blocker.resolve("models-changelog.jsonl"));

        assertDoesNotThrow(() -> log.record("admin", "image-a", "update",
                Map.of("description", "x"), Map.of()));
        assertFalse(Files.exists(blocker.resolve("models-changelog.jsonl")));
    }
}
