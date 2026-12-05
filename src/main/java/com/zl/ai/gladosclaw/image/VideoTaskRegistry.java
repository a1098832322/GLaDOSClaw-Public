package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 视频任务注册表（需求 VGI-06）：进程内任务表 + 工作区日志，与
 * {@link ImageTaskRegistry} 同一套模式，仅日志文件与记录类型不同。
 *
 * <p>浏览器刷新后按 task ID 恢复状态、按会话列出活动任务；进程重启后通过
 * 工作区日志保留提交后的供应商任务身份；尚未实现续接时明确标记失败且禁止重提。
 * 日志不包含提示词
 * 之外的敏感内容、首帧/源视频字节与任何凭据。</p>
 */
public final class VideoTaskRegistry {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.video.task");
    /** 进程内保留的任务上限（含终态），超出时优先淘汰最早的终态任务。 */
    static final int MAX_RECORDS = 500;
    /** 终态任务在进程内保留时长：供迟到订阅者与刷新恢复回放。 */
    static final long TERMINAL_TTL_MS = 30 * 60_000L;

    private final Map<String, VideoTaskRecord> records = new ConcurrentHashMap<>();
    private final Path journalFile;
    private final Object journalLock = new Object();

    public VideoTaskRegistry(String workspacePath) {
        this.journalFile = Path.of(workspacePath, "video-tasks", "task-journal.jsonl");
        recoverFromJournal();
    }

    /** 注册新任务并写入日志（CREATE 一行）。 */
    public void register(VideoTaskRecord record) {
        records.put(record.taskId(), record);
        appendJournal(record, "CREATE");
        evictIfNeeded();
    }

    public VideoTaskRecord get(String taskId) {
        return taskId == null ? null : records.get(taskId);
    }

    /** 会话内的未终态任务（刷新恢复用），按创建时间升序。 */
    public List<VideoTaskRecord> activeBySession(String sessionKey) {
        List<VideoTaskRecord> result = new ArrayList<>();
        for (VideoTaskRecord record : records.values()) {
            if (record.sessionKey().equals(sessionKey) && !record.isTerminal()) result.add(record);
        }
        result.sort(Comparator.comparingLong(VideoTaskRecord::createdAt));
        return result;
    }

    /** Tasks that the console may restore, including provider-backed download failures. */
    public List<VideoTaskRecord> recoverableBySession(String sessionKey) {
        List<VideoTaskRecord> result = new ArrayList<>();
        for (VideoTaskRecord record : records.values()) {
            if (!record.sessionKey().equals(sessionKey)) continue;
            if (!record.isTerminal() || record.toApiJson().path("recoverable").asBoolean(false)) {
                result.add(record);
            }
        }
        result.sort(Comparator.comparingLong(VideoTaskRecord::createdAt));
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
                .filter(VideoTaskRecord::isTerminal)
                .sorted(Comparator.comparingLong(VideoTaskRecord::updatedAt))
                .limit(records.size() - MAX_RECORDS)
                .forEach(record -> records.remove(record.taskId()));
    }

    /** 终态落日志（CREATE/TERMINAL 两类行，重启恢复只看每个 taskId 的最后一行）。 */
    void appendTerminal(VideoTaskRecord record) {
        appendJournal(record, "TERMINAL");
    }

    /** The provider ID must reach durable storage before polling starts. */
    void appendSubmitted(VideoTaskRecord record) throws IOException {
        synchronized (journalLock) {
            Path parent = journalFile.getParent();
            if (parent != null) Files.createDirectories(parent);
            byte[] line = (com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writeValueAsString(
                    journalLine(record, "SUBMITTED")) + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(journalFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }
    }

    private void appendJournal(VideoTaskRecord record, String kind) {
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
                logger.warn("Video task journal write failed", Map.of(
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode journalLine(VideoTaskRecord record, String kind) {
        var json = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
        json.put("kind", kind);
        json.put("taskId", record.taskId());
        if (record.mediaTaskSnapshot() != null) json.set("mediaTaskSnapshot", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(record.mediaTaskSnapshot()));
        json.put("sessionKey", record.sessionKey());
        if (record.actor() != null) json.put("actor", record.actor());
        json.put("status", record.phase().status());
        json.put("phase", record.phase().name());
        json.put("operation", record.operation());
        if (record.model() != null) json.put("model", record.model());
        if (record.prompt() != null) json.put("prompt", record.prompt());
        if (record.duration() != null) json.put("duration", record.duration());
        if (record.resolution() != null) json.put("resolution", record.resolution());
        if (record.ratio() != null) json.put("ratio", record.ratio());
        json.put("hasReference", record.hasReference());
        if (record.errorCode() != null) json.put("errorCode", record.errorCode());
        if (record.providerTaskId() != null) json.put("providerTaskId", record.providerTaskId());
        if (record.providerRequestId() != null) json.put("providerRequestId", record.providerRequestId());
        if (record.providerModel() != null) json.put("providerModel", record.providerModel());
        if (record.providerSubmittedAt() > 0) json.put("providerSubmittedAt", record.providerSubmittedAt());
        if (record.providerTaskStatus() != null) json.put("providerTaskStatus", record.providerTaskStatus());
        if (record.providerResultHost() != null) json.put("providerResultHost", record.providerResultHost());
        if (record.providerResultFingerprint() != null) {
            json.put("providerResultFingerprint", record.providerResultFingerprint());
        }
        if (record.providerResultExpiresAt() != null) {
            json.put("providerResultExpiresAt", record.providerResultExpiresAt());
        }
        json.put("downloadStatus", record.downloadStatus());
        json.put("downloadAttempts", record.downloadAttempts());
        if (!record.referenceImages().isEmpty()) {
            json.set("referenceImages", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(record.referenceImages()));
        }
        if (record.errorMessage() != null) json.put("errorMessage", record.errorMessage());
        json.put("retryable", record.retryable());
        json.put("updatedAt", record.updatedAt());
        return json;
    }

    /** 重启后保留未完成任务身份，不将其误报为可重新生成。 */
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
            logger.warn("Video task journal read failed; skipping recovery", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        int recovered = 0;
        for (com.fasterxml.jackson.databind.JsonNode json : last.values()) {
            String status = json.path("status").asText("");
            boolean terminal = status.equals("SUCCEEDED") || status.equals("FAILED")
                    || status.equals("CANCELLED");
            if (terminal) {
                if (!status.equals("SUCCEEDED") && !status.equals("CANCELLED")
                        && (json.hasNonNull("providerTaskId") || json.hasNonNull("mediaTaskSnapshot"))) {
                    records.put(json.path("taskId").asText(), recoveredRecord(json));
                }
                continue;
            }
            records.put(json.path("taskId").asText(), recoveredRecord(json));
            recovered++;
        }
        if (recovered > 0) {
            logger.warn("Recovered video task journal after restart; in-flight tasks marked failed", Map.of(
                    "count", recovered));
        }
    }

    /**
     * 重启后区分已记录供应商 ID、旧版缺失 ID 与提交状态不明的任务。
     */
    private static VideoTaskRecord recoveredRecord(com.fasterxml.jackson.databind.JsonNode json) {
        String phase = json.path("phase").asText("CREATED");
        boolean hasProviderId = json.hasNonNull("providerTaskId");
        boolean ambiguousAdapterSubmission = !hasProviderId && json.hasNonNull("mediaTaskSnapshot");
        boolean submitted = hasProviderId || (!phase.equals("CREATED") && !phase.equals("SUBMITTING"));
        String persistedErrorCode = json.path("errorCode").asText(null);
        String code = persistedErrorCode != null && !persistedErrorCode.isBlank() ? persistedErrorCode
                : ambiguousAdapterSubmission ? "SUBMISSION_UNKNOWN"
                : hasProviderId ? "PROVIDER_INCOMPLETE"
                : submitted ? "UNRECOVERABLE_LEGACY_TASK" : "SUBMIT_FAILED";
        String message = persistedErrorCode != null && !persistedErrorCode.isBlank()
                ? (hasProviderId ? "视频任务已保留供应商任务 ID，可继续查询或补偿下载。" : "视频提交结果未知，请核对供应商任务记录，勿重复生成。")
                : ambiguousAdapterSubmission ? "服务在提交期间重启，供应商可能已受理；缺少任务 ID，请核对供应商任务记录，勿重复生成。"
                : hasProviderId
                ? "服务重启后已保留供应商任务 ID，当前版本尚不能自动续接，请勿直接重新生成。"
                : submitted ? "历史任务缺少供应商任务 ID，无法查询或恢复，请确认后再重新生成。"
                : "服务在视频任务提交期间重启，无法确认供应商是否已收到请求，请确认后再重新生成。";
        VideoTaskRecord record = new VideoTaskRecord(
                json.path("taskId").asText(), json.path("sessionKey").asText(""), json.path("actor").asText(null),
                json.path("operation").asText("t2v"),
                json.path("prompt").asText(null),
                json.path("duration").isInt() ? json.path("duration").asInt() : null,
                json.path("resolution").asText(null), json.path("ratio").asText(null),
                json.path("hasReference").asBoolean(false),
                json.path("model").asText(null), null);
        if (hasProviderId) record.setProviderSubmission(json.path("providerTaskId").asText(),
                json.path("providerRequestId").asText(null), json.path("providerModel").asText(null),
                json.path("providerSubmittedAt").asLong());
        if (json.has("referenceImages") && json.get("referenceImages").isArray()) {
            List<String> references = new ArrayList<>();
            json.get("referenceImages").forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) references.add(node.asText());
            });
            record.setReferenceImages(references);
        }
        record.setProviderTaskStatus(json.path("providerTaskStatus").asText(null));
        record.setDownloadStatus(json.path("downloadStatus").asText(null));
        record.setProviderResult(json.path("providerResultHost").asText(null),
                json.path("providerResultFingerprint").asText(null),
                json.hasNonNull("providerResultExpiresAt")
                        ? json.path("providerResultExpiresAt").asLong() : null);
        record.setDownloadAttempts(json.path("downloadAttempts").asInt(0));
        record.markFailed(code, message, false);
        if (json.hasNonNull("mediaTaskSnapshot")) record.setMediaTaskSnapshot(com.zl.ai.gladosclaw.web.WebUtils.MAPPER.convertValue(json.get("mediaTaskSnapshot"), com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot.class));
        return record;
    }
}
