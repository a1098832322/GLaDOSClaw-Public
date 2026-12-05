package com.zl.ai.gladosclaw.memory.diary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话日记专用的会话排除列表（需求 §5.2）。
 *
 * <p>与记忆摄入排除（{@link com.zl.ai.gladosclaw.memory.MemoryAdmissionPolicy}）
 * <b>分开存储</b>：用户说"不纳入今日日记"只应影响日记复盘，不应连带停止该会话的
 * 记忆摄入。日记生成时会同时尊重两处排除，且排除优先级高于自动整理。</p>
 *
 * <p>用户隔离（需求 §13.6）：启用团队模式时排除列表按用户分文件存放
 * （{@code memory/diary/users/&lt;actor&gt;/exclusions.json}），一个用户的排除操作
 * 不会影响另一个用户看到的日记。未启用认证的单用户部署沿用原共享路径
 * {@code memory/diary/exclusions.json}。</p>
 */
public final class DiaryExclusionStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.diary.exclusion");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final int SCHEMA_VERSION = 1;

    /** 持久化的排除记录。 */
    public static class ExcludedSession {
        public String sessionKey;
        public String reason = "user_excluded";
        public String excludedAt = Instant.now().toString();

        public ExcludedSession() {
        }

        public ExcludedSession(String sessionKey, String reason) {
            this.sessionKey = sessionKey;
            this.reason = reason;
        }
    }

    /** 持久化文件外壳。 */
    public static class ExclusionFile {
        public List<ExcludedSession> excluded = new ArrayList<>();
    }

    private final Path file;
    /** 读取回退链：当前标识 + 历史小写标识（需求 §13.6）。 */
    private final java.util.List<Path> readCandidates;
    private final ConcurrentHashMap<String, String> excluded = new ConcurrentHashMap<>();

    public DiaryExclusionStore(String workspace) {
        this(workspace, null);
    }

    /**
     * @param actor 当前用户；为空时使用共享的单用户路径（未启用隔离）
     */
    public DiaryExclusionStore(String workspace, String actor) {
        Path root = Paths.get(workspace == null || workspace.isBlank() ? "." : workspace);
        Path base = root.resolve("memory").resolve("diary");
        this.readCandidates = com.zl.ai.gladosclaw.util.ActorScopes
                .scopedReadPaths(base, "exclusions.json", actor);
        this.file = com.zl.ai.gladosclaw.util.ActorScopes.scopedPath(base, "exclusions.json", actor);
        load();
    }

    /** 会话是否被排除出对话日记。 */
    public boolean isExcluded(String sessionKey) {
        return sessionKey != null && excluded.containsKey(sessionKey);
    }

    /** 排除原因（供审计与页面展示）。 */
    public Map<String, String> excludedReasons() {
        return new LinkedHashMap<>(excluded);
    }

    /** 记录排除（幂等）。 */
    public synchronized void exclude(String sessionKey, String reason) {
        if (sessionKey == null || sessionKey.isBlank()) return;
        if (excluded.putIfAbsent(sessionKey, reason == null ? "user_excluded" : reason) == null) {
            save();
            logger.info("Session excluded from daily diary", Map.of(
                    "session_key", sessionKey, "reason", reason == null ? "user_excluded" : reason));
        }
    }

    /** 撤销排除；返回是否确实发生了变化。 */
    public synchronized boolean restore(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return false;
        if (excluded.remove(sessionKey) != null) {
            save();
            return true;
        }
        return false;
    }

    private void load() {
        for (Path candidate : readCandidates) {
            if (!Files.exists(candidate)) continue;
            try {
                var read = AtomicJsonStore.readVersioned(candidate, MAPPER, SCHEMA_VERSION, ExclusionFile.class);
                if (read.data() != null && read.data().excluded != null) {
                    read.data().excluded.forEach(item -> {
                        if (item.sessionKey != null && !item.sessionKey.isBlank()) {
                            excluded.put(item.sessionKey,
                                    item.reason == null ? "user_excluded" : item.reason);
                        }
                    });
                    return;
                }
            } catch (Exception e) {
                logger.warn("Failed to load diary exclusions", Map.of(
                        "path", candidate.toString(),
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private void save() {
        try {
            ExclusionFile payload = new ExclusionFile();
            excluded.forEach((key, reason) -> payload.excluded.add(new ExcludedSession(key, reason)));
            Files.createDirectories(file.getParent());
            AtomicJsonStore.writeVersioned(file, MAPPER, SCHEMA_VERSION, payload);
        } catch (Exception e) {
            logger.warn("Failed to persist diary exclusions", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }
}
