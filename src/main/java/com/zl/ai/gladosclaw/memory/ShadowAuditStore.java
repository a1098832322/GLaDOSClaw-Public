package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 影子评估审计（需求 §5.7 可解释与恢复能力）。
 *
 * <p>JSONL 文件 {@code memory/dreaming/shadow-eval.jsonl}，每条一行，追加式写入——
 * 与 {@link RunHistoryStore} 同一写法与同一纪律：写入失败只记日志，不阻塞记忆整理。</p>
 *
 * <p>本类<b>只写这一个文件</b>，不触碰 {@code MEMORIES.json} / {@code MEMORY.md}，
 * 因此不影响 {@code MemoryStore.snapshotHash()} 的 CAS 基准——这是影子模式"结构上
 * 不可能写入长期记忆"的一部分保证。</p>
 *
 * <p>内容永不含记忆原文：只保留 {@code contentHash} 与脱敏限长后的预览。</p>
 */
public final class ShadowAuditStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.shadow");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 审计文件保留的最大行数，超出后裁剪到最新的一批。 */
    static final int MAX_RECORDS = 2000;

    /** 预览长度上限（字符）。 */
    static final int PREVIEW_CHARS = 200;

    private final Path file;

    public ShadowAuditStore(String workspace) {
        this.file = Paths.get(workspace, "memory", "dreaming", "shadow-eval.jsonl");
    }

    public Path file() {
        return file;
    }

    /** 追加一条影子评估记录。返回是否写入成功；失败不抛出。 */
    public boolean record(ObjectNode entry) {
        if (entry == null) return false;
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAPPER.writeValueAsString(entry) + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            trimIfNeeded();
            return true;
        } catch (Exception e) {
            logger.warn("Failed to append shadow evaluation record", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return false;
        }
    }

    /** 读取最近的记录（最新的在前）。文件不存在或损坏时返回空列表，不抛出。 */
    public List<ObjectNode> recent(int limit) {
        List<ObjectNode> records = readAll();
        int size = records.size();
        if (limit <= 0 || limit >= size) {
            List<ObjectNode> reversed = new ArrayList<>(records);
            java.util.Collections.reverse(reversed);
            return reversed;
        }
        List<ObjectNode> tail = new ArrayList<>(records.subList(size - limit, size));
        java.util.Collections.reverse(tail);
        return tail;
    }

    /** 最近 {@code sinceMs} 之后的记录条数，用于按日上限判断。 */
    public long countSince(long sinceMs) {
        long count = 0;
        for (ObjectNode record : readAll()) {
            if (record.path("recordedAtMs").asLong(0) >= sinceMs) count++;
        }
        return count;
    }

    private List<ObjectNode> readAll() {
        List<ObjectNode> records = new ArrayList<>();
        if (!Files.exists(file)) return records;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    records.add((ObjectNode) MAPPER.readTree(line));
                } catch (Exception ignored) {
                    // 单行损坏不影响其余审计记录的读取
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to read shadow evaluation records", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return records;
    }

    /** 追加后把文件裁剪到最新 {@link #MAX_RECORDS} 行，避免无界增长。 */
    private void trimIfNeeded() {
        try {
            List<String> lines = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) lines.add(line);
            }
            if (lines.size() <= MAX_RECORDS) return;
            List<String> kept = lines.subList(lines.size() - MAX_RECORDS, lines.size());
            Files.writeString(file, String.join("\n", kept) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            logger.warn("Failed to trim shadow evaluation records", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 把记录列表转成 JSON 数组，供 API 返回。 */
    public static ArrayNode toArray(List<ObjectNode> records) {
        ArrayNode array = MAPPER.createArrayNode();
        if (records != null) records.forEach(array::add);
        return array;
    }
}
