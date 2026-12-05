package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.UUID;

@Getter
/**
 * 记忆整理运行历史（DR-05）：所有入口（DreamingScheduler 定时、普通进化周期、
 * 手动晋升）汇入同一 runId 历史，便于跨入口核对日志、状态与页面展示。
 *
 * <p>JSONL 文件 {@code memory/dreaming/run-history.jsonl}，每条一行；写入失败只记
 * 日志，不阻塞记忆整理本身。</p>
 */
public final class RunHistoryStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.run-history");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;

    public RunHistoryStore(String workspace) {
        this.file = Paths.get(workspace, "memory", "dreaming", "run-history.jsonl");
    }

    /** 追加一条运行记录；返回 runId（失败时也返回生成的 id 供日志关联）。 */
    public String record(String source, String status, long startedAtMs, long finishedAtMs,
                         String message, Map<String, Long> counts) {
        String runId = UUID.randomUUID().toString();
        try {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("runId", runId);
            node.put("source", source);
            node.put("status", status);
            node.put("startedAtMs", startedAtMs);
            node.put("finishedAtMs", finishedAtMs);
            node.put("durationMs", Math.max(0, finishedAtMs - startedAtMs));
            node.put("message", message == null ? "" : message);
            if (counts != null) {
                ObjectNode countsNode = node.putObject("counts");
                counts.forEach(countsNode::put);
            }
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAPPER.writeValueAsString(node) + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            logger.warn("Failed to append run history", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return runId;
    }
}
