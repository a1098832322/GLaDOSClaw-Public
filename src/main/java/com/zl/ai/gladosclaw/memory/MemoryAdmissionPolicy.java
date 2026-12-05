package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记忆摄入排除策略（FR-DR-R07）。
 *
 * <p>被排除的会话不再产生持久候选；排除原因可审计（channel / chatType /
 * forgotten 等）。删除范围只依赖精确的 {@code session_key:<id>} 标签匹配，
 * 绝不使用模糊文本匹配。摄入前对明显凭据做保守脱敏。</p>
 */
public final class MemoryAdmissionPolicy {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.admission");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final String EXCLUDED_FILE = "excluded-sessions.json";

    /** 持久化的排除记录（版本化）。 */
    public static class ExcludedSession {
        public String sessionKey;
        public String reason = "forgotten";
        public String excludedAt = Instant.now().toString();

        public ExcludedSession() {}
        public ExcludedSession(String sessionKey, String reason) {
            this.sessionKey = sessionKey;
            this.reason = reason;
        }
    }

    public static class ExclusionFile {
        public List<ExcludedSession> excluded = new ArrayList<>();
    }

    private final String workspace;
    private final ConcurrentHashMap<String, String> excluded = new ConcurrentHashMap<>();

    public MemoryAdmissionPolicy(String workspace) {
        this.workspace = workspace;
        load();
    }

    private Path file() {
        return Paths.get(workspace, "memory", "dreaming", EXCLUDED_FILE);
    }

    private void load() {
        try {
            Path path = file();
            if (!java.nio.file.Files.exists(path)) return;
            var read = AtomicJsonStore.readVersioned(path, MAPPER, 1, ExclusionFile.class);
            if (read.data() != null && read.data().excluded != null) {
                read.data().excluded.forEach(item -> {
                    if (item.sessionKey != null && !item.sessionKey.isBlank()) {
                        excluded.put(item.sessionKey, item.reason == null ? "forgotten" : item.reason);
                    }
                });
            }
        } catch (Exception e) {
            logger.warn("Failed to load memory admission exclusions", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private synchronized void save() {
        try {
            ExclusionFile payload = new ExclusionFile();
            excluded.forEach((key, reason) -> payload.excluded.add(new ExcludedSession(key, reason)));
            AtomicJsonStore.writeVersioned(file(), MAPPER, 1, payload);
        } catch (Exception e) {
            logger.warn("Failed to persist memory admission exclusions", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 会话是否被排除（不再摄入）。 */
    public boolean isExcluded(String sessionKey) {
        return sessionKey != null && excluded.containsKey(sessionKey);
    }

    /** 排除原因（用于审计输出）。 */
    public Map<String, String> excludedReasons() {
        return new LinkedHashMap<>(excluded);
    }

    /** 记录排除并落盘（幂等）。 */
    public synchronized void exclude(String sessionKey, String reason) {
        if (sessionKey == null || sessionKey.isBlank()) return;
        if (excluded.putIfAbsent(sessionKey, reason == null ? "forgotten" : reason) == null) {
            save();
            logger.info("Session excluded from memory ingestion", Map.of(
                    "session_key", sessionKey, "reason", reason == null ? "forgotten" : reason));
        }
    }

    /** 恢复（撤销排除）。 */
    public synchronized boolean restore(String sessionKey) {
        if (excluded.remove(sessionKey) != null) {
            save();
            return true;
        }
        return false;
    }

    /**
     * 精确匹配某会话派生的条目：标签含 {@code session_key:<id>}。
     * 不使用模糊文本匹配，避免误删。
     */
    public static List<MemoryEntry> derivedEntries(String sessionKey, List<MemoryEntry> entries) {
        if (sessionKey == null || sessionKey.isBlank() || entries == null) return List.of();
        String expected = "session_key:" + sessionKey;
        return entries.stream()
                .filter(entry -> entry.getTags() != null && entry.getTags().contains(expected))
                .toList();
    }

    /**
     * 摄入前保守脱敏：屏蔽明显凭据形态（API key / Bearer token / 长十六进制密钥）。
     * 只处理高置信度模式，避免误伤正常内容。
     */
    public static String redact(String content) {
        if (content == null || content.isBlank()) return content;
        String redacted = content
                .replaceAll("(?i)\\b(sk|pk|api[_-]?key|token|secret|password)\\b\\s*[:=]\\s*\\S+", "$1=***")
                .replaceAll("(?i)bearer\\s+[A-Za-z0-9._\\-]{12,}", "Bearer ***")
                .replaceAll("\\b[A-Fa-f0-9]{32,}\\b", "***");
        return redacted;
    }
}
