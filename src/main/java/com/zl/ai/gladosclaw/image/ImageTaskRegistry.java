package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 生图任务注册表：进程内任务表 + 工作区日志（需求 §7.3）。
 *
 * <p>浏览器刷新后按 task ID 恢复状态、按会话列出活动任务；进程重启后通过
 * 工作区日志区分「已提交待恢复」与「提交前失败」——前者标记为可重试的
 * {@code PROVIDER_INCOMPLETE}（任务已在供应商侧创建，但轮询续接需要未持久化的
 * 快照，只能如实失败），后者标记为 {@code SUBMIT_FAILED}。日志不包含提示词、
 * 参考图字节与任何凭据。</p>
 */
public final class ImageTaskRegistry {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.task");
    /** 进程内保留的任务上限（含终态），超出时优先淘汰最早的终态任务。 */
    static final int MAX_RECORDS = 500;
    /** 终态任务在进程内保留时长：供迟到订阅者与刷新恢复回放。 */
    static final long TERMINAL_TTL_MS = 30 * 60_000L;

    private final Map<String, ImageTaskRecord> records = new ConcurrentHashMap<>();
    private final Path journalFile;
    private final Object journalLock = new Object();

    public ImageTaskRegistry(String workspacePath) {
        this.journalFile = Path.of(workspacePath, "image-tasks", "task-journal.jsonl");
        recoverFromJournal();
    }

    /** 注册新任务并写入日志（CREATE 一行）。 */
    public void register(ImageTaskRecord record) {
        records.put(record.taskId(), record);
        appendJournal(record, "CREATE");
        evictIfNeeded();
    }

    public ImageTaskRecord get(String taskId) {
        return taskId == null ? null : records.get(taskId);
    }

    /** 会话内的未终态任务（刷新恢复用），按创建时间升序。 */
    public List<ImageTaskRecord> activeBySession(String sessionKey) {
        List<ImageTaskRecord> result = new ArrayList<>();
        for (ImageTaskRecord record : records.values()) {
            if (record.sessionKey().equals(sessionKey) && (!record.isTerminal() || record.toApiJson().path("recoverable").asBoolean())) result.add(record);
        }
        result.sort(Comparator.comparingLong(ImageTaskRecord::createdAt));
        return result;
    }

    /** 清理过期终态记录（由任务服务在提交新任务时顺带触发）。 */
    public void evictExpired() {
        long cutoff = System.currentTimeMillis() - TERMINAL_TTL_MS;
        records.values().removeIf(record -> record.isTerminal() && record.updatedAt() < cutoff);
    }

    private void evictIfNeeded() {
        if (records.size() <= MAX_RECORDS) return;
        records.values().stream()
                .filter(ImageTaskRecord::isTerminal)
                .sorted(Comparator.comparingLong(ImageTaskRecord::updatedAt))
                .limit(records.size() - MAX_RECORDS)
                .forEach(record -> records.remove(record.taskId()));
    }

    /** 终态落日志（CREATE/TERMINAL 两类行，重启恢复只看每个 taskId 的最后一行）。 */
    void appendTerminal(ImageTaskRecord record) {
        appendJournal(record, "TERMINAL");
    }

    void appendAdapterSubmitted(ImageTaskRecord record) throws IOException {
        synchronized (journalLock) {
            Files.createDirectories(journalFile.getParent());
            byte[] bytes = (com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writeValueAsString(journalLine(record, "ADAPTER_SUBMITTED")) + "\n").getBytes(StandardCharsets.UTF_8);
            try (var channel = java.nio.channels.FileChannel.open(journalFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                var buffer = java.nio.ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
            }
        }
    }

    private void appendJournal(ImageTaskRecord record, String kind) {
        synchronized (journalLock) {
            try {
                Path parent = journalFile.getParent();
                if (parent != null) Files.createDirectories(parent);
                String line = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writeValueAsString(
                                journalLine(record, kind))
                        + "\n";
                Files.writeString(journalFile, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                // 日志失败不阻断任务本身：进程内状态仍可用，只损失重启后的恢复精度
                logger.warn("Image task journal write failed", Map.of(
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode journalLine(ImageTaskRecord record, String kind) {
        var json = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
        json.put("kind", kind);
        json.put("taskId", record.taskId());
        if (record.mediaTaskSnapshot() != null) json.set("mediaTaskSnapshot", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(record.mediaTaskSnapshot()));
        json.put("sessionKey", record.sessionKey());
        json.put("status", record.phase().status());
        json.put("phase", record.phase().name());
        if (record.errorCode() != null) json.put("errorCode", record.errorCode());
        json.put("updatedAt", record.updatedAt());
        if (record.mediaTaskSnapshot() != null) {
            json.put("actor", record.actor()); json.put("mode", record.mode()); json.put("prompt", record.finalPrompt()); json.put("model", record.model());
            json.set("referenceImages", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(record.referenceImages()));
        }
        return json;
    }

    /** 重启恢复：日志中仍处于非终态的任务按「是否已提交」标记为可重试失败。 */
    private void recoverFromJournal() {
        if (!Files.isRegularFile(journalFile)) return;
        Map<String, com.fasterxml.jackson.databind.JsonNode> last = new java.util.LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(journalFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    com.fasterxml.jackson.databind.JsonNode json =
                            com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(line);
                    String taskId = json.path("taskId").asText(null);
                    if (taskId != null && !taskId.isBlank()) last.put(taskId, json);
                } catch (IOException ignored) {
                    // 单行损坏只丢该行，不阻断恢复
                }
            }
        } catch (IOException e) {
            logger.warn("Image task journal read failed; skipping recovery", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        // 重写日志：只保留终态行，避免无限增长；同时为非终态任务建立
        // 「重启后失败」的只读记录，刷新恢复时前端能拿到明确失败而不是 404
        List<com.fasterxml.jackson.databind.JsonNode> terminalLines = new ArrayList<>();
        int recovered = 0;
        for (com.fasterxml.jackson.databind.JsonNode json : last.values()) {
            String status = json.path("status").asText("");
            boolean terminal = status.equals("SUCCEEDED") || status.equals("FAILED")
                    || status.equals("CANCELLED") || status.equals("UNKNOWN");
            if (terminal) {
                terminalLines.add(json);
                if (json.hasNonNull("mediaTaskSnapshot") && !status.equals("SUCCEEDED") && !status.equals("CANCELLED")) records.put(json.path("taskId").asText(), recoveredRecord(json));
                continue;
            }
            records.put(json.path("taskId").asText(), recoveredRecord(json));
            if (json.hasNonNull("mediaTaskSnapshot")) terminalLines.add(json);
            recovered++;
        }
        rewriteJournal(terminalLines);
        if (recovered > 0) {
            logger.warn("Recovered image task journal after restart; in-flight tasks marked failed", Map.of(
                    "count", recovered));
        }
    }

    /**
     * 重启后仍处于非终态的任务：按「是否已提交到供应商」区分结论（需求 §7.3/§4.2）。
     *
     * <ul>
     *   <li><b>提交前</b>（CREATED / SUBMITTING / AWAITING_AUTHORIZATION）→
     *       {@code SUBMIT_FAILED}，未产生费用，可自由重试；</li>
     *   <li><b>已提交</b> → {@link ImageTaskPhase#UNKNOWN} +
     *       {@code PROVIDER_RESULT_UNKNOWN}：供应商侧可能已出图并计费，但结果与
     *       续接所需的快照都丢了。{@code retryable=false}——重试必须先经用户确认，
     *       否则可能重复计费。</li>
     * </ul>
     *
     * <p>{@code legacyCode=PROVIDER_INCOMPLETE} 保留一版：旧前端/旧日志按这个码
     * 归档过此类任务，避免升级后同一现象出现两个无法互认的编码。</p>
     */
    private static ImageTaskRecord recoveredRecord(com.fasterxml.jackson.databind.JsonNode json) {
        String phaseName = json.path("phase").asText("CREATED");
        ImageTaskPhase phase;
        try {
            phase = ImageTaskPhase.valueOf(phaseName);
        } catch (IllegalArgumentException unknownPhase) {
            phase = ImageTaskPhase.CREATED;
        }
        ImageTaskRecord record = new ImageTaskRecord(
                json.path("taskId").asText(), json.path("sessionKey").asText(""), json.path("actor").asText(null), "T2I", "ASYNC",
                json.path("mode").asText("image"), json.path("prompt").asText("恢复原生成任务"), json.path("prompt").asText("恢复原生成任务"), false, false, 0, false, 0, json.path("model").asText(null),
                new DirectImageModeService.Request(json.path("sessionKey").asText(""), json.path("actor").asText(null),
                        json.path("mode").asText("image"), json.path("prompt").asText("恢复原生成任务"),
                        null, false, json.path("model").asText(null), null, null, List.of(), null, null));
        if (phase.submittedToProvider()) {
            record.setLegacyErrorCode("PROVIDER_INCOMPLETE");
            record.markUnknown("PROVIDER_RESULT_UNKNOWN",
                    "服务在任务进行中重启，无法确认供应商结果（可能已出图并计费）；"
                            + "为避免重复计费未自动重试，请确认后手动重试。");
        } else {
            record.markFailed("SUBMIT_FAILED", "服务在任务提交前重启，任务未执行；请重试。", true);
        }
        if (json.hasNonNull("mediaTaskSnapshot")) record.setMediaTaskSnapshot(com.zl.ai.gladosclaw.web.WebUtils.MAPPER.convertValue(json.get("mediaTaskSnapshot"), com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot.class));
        if (json.path("referenceImages").isArray()) record.attachReferenceImages(com.zl.ai.gladosclaw.web.WebUtils.MAPPER.convertValue(json.get("referenceImages"), new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {}));
        if (record.mediaTaskSnapshot() != null)
            record.markUnknown("PROVIDER_RESULT_UNKNOWN", "任务结果待确认，可查询原任务恢复产物");
        return record;
    }

    private void rewriteJournal(List<com.fasterxml.jackson.databind.JsonNode> lines) {
        synchronized (journalLock) {
            try {
                Path parent = journalFile.getParent();
                if (parent != null) Files.createDirectories(parent);
                StringBuilder body = new StringBuilder();
                for (com.fasterxml.jackson.databind.JsonNode json : lines) {
                    body.append(com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writeValueAsString(json)).append('\n');
                }
                Files.writeString(journalFile, body.toString(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                logger.warn("Image task journal rewrite failed", Map.of(
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }
}
