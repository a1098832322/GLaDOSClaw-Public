package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 会话管理器 - 处理对话持久化
 * 
 * 负责管理用户与Agent之间的对话会话，包括：
 * 
 * 核心功能：
 * - 会话创建与获取：按需创建新会话或获取现有会话
 * - 消息历史管理：维护每一会话的完整对话历史
 * - 持久化存储：将会话数据保存到磁盘防止丢失
 * - 内存缓存：使用内存缓存提高访问性能
 * - 摘要管理：维护会话摘要以优化长对话处理
 * 
 * 设计特点：
 * - 线程安全：使用ConcurrentHashMap确保并发访问安全
 * - 懒加载：会话数据按需从磁盘加载到内存
 * - 自动保存：关键操作后自动持久化会话状态
 * - 错误恢复：具备从存储故障中恢复的能力
 * 
 * 数据结构：
 * - Session：单个会话的数据容器
 * - Message：单条消息记录
 * - 会话键格式：通常为"channel:chat_id"格式
 * 
 * 使用场景：
 * 1. Agent处理用户消息时获取对应的会话上下文
 * 2. 系统重启后恢复之前的对话状态
 * 3. 多用户并发访问时隔离各自的会话数据
 * 4. 长期运行的服务中管理大量活跃会话
 */
public class SessionManager implements AutoCloseable {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("session");
    private static final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule());
    
    private final Map<String, Session> sessions;
    private final String storagePath;
    private final ScheduledExecutorService deferredSaveExecutor;
    private final Map<String, AtomicBoolean> deferredSaves = new ConcurrentHashMap<>();

    public SessionManager(String storagePath) {
        this.sessions = new ConcurrentHashMap<>();
        this.storagePath = storagePath;
        this.deferredSaveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "session-persistence");
            thread.setDaemon(true);
            return thread;
        });

        if (storagePath != null && !storagePath.isEmpty()) {
            try {
                Files.createDirectories(Paths.get(storagePath));
                loadSessions();
            } catch (IOException e) {
                logger.warn("Failed to create session storage directory: " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        deferredSaveExecutor.shutdown();
        try {
            if (!deferredSaveExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                deferredSaveExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            deferredSaveExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 获取或创建会话（通过键）
     * 
     * 如果指定键的会话已存在则返回现有会话，
     * 否则创建新的会话实例并缓存。
     * 
     * @param key 会话键（通常是"channel:chat_id"格式）
     * @return 对应的会话实例
     */
    public Session getOrCreate(String key) {
        return sessions.computeIfAbsent(key, k -> {
            Session session = new Session(k);
            logger.debug("Created new session: " + key);
            return session;
        });
    }
    
    /**
     * 添加简单消息到会话
     */
    public void addMessage(String sessionKey, String role, String content) {
        Session session = getOrCreate(sessionKey);
        session.addMessage(role, content);
    }
    
    /**
     * 添加完整消息（包括工具调用）到会话
     */
    public void addFullMessage(String sessionKey, Message message) {
        Session session = getOrCreate(sessionKey);
        session.addFullMessage(message);
    }

    /**
     * 添加工具调用记录到会话。
     * afterAssistantIndex 由调用方传入，表示该工具调用发生在第几条 assistant 消息之后。
     */
    public void addToolCallRecord(String sessionKey, ToolCallRecord record) {
        Session session = getOrCreate(sessionKey);
        session.addToolCallRecord(record);
    }

    public void addExecutionEvent(String sessionKey, ExecutionEventRecord event) {
        Session session = getOrCreate(sessionKey);
        session.addExecutionEvent(event);
    }

    /** Returns the next monotonic event sequence for a session. */
    public long nextExecutionSequence(String sessionKey) {
        Session session = getOrCreate(sessionKey);
        return session.getExecutionEvents().stream()
                .mapToLong(ExecutionEventRecord::getSequence)
                .max().orElse(0L) + 1L;
    }

    public java.util.List<ExecutionEventRecord> getExecutionEvents(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session != null ? session.getExecutionEvents() : java.util.List.of();
    }

    /**
     * 获取当前 session 中 assistant 消息的数量，用于计算 afterAssistantIndex。
     */
    public int countAssistantMessages(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session != null ? session.countAssistantMessages() : 0;
    }

    /**
     * 获取会话的工具调用记录列表
     */
    public java.util.List<ToolCallRecord> getToolCallRecords(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session != null ? session.getToolCallRecords() : java.util.List.of();
    }
    
    /**
     * 获取会话的消息历史
     */
    public List<Message> getHistory(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session != null ? session.getHistory() : List.of();
    }

    /**
     * 会话摘要快照：只包含筛选与展示需要的字段，不含消息正文。
     *
     * <p>对话日记按日期筛选 Web 主对话时需要判断"这个会话当天有没有活动"，
     * 直接暴露可变的 {@link Session} 会让调用方有机会改到会话状态。</p>
     */
    public record SessionSummary(String key, Instant created, Instant updated, SessionMetadata metadata) {}

    /** 读取会话摘要；会话不存在时返回 {@code null}。 */
    public SessionSummary summarize(String sessionKey) {
        Session session = sessions.get(sessionKey);
        if (session == null) return null;
        return new SessionSummary(session.getKey(), session.getCreated(),
                session.getUpdated(), session.getMetadata());
    }

    public long getRevision(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session == null ? -1 : session.getRevision();
    }

    /**
     * 持久化结果（ARCH-P1-04 / ARCH-P1-07）。
     *
     * <p>此前 CAS 冲突、文件锁占用和真实 IO 失败都被压成同一个 {@code false}，
     * 调用方无法判断该重试、该重新读取还是该告警。现在分开表达。</p>
     */
    public enum SaveOutcome {
        /** 写入成功。 */
        SAVED,
        /** 内存或持久化 revision 与期望不符：应重新读取后再决定是否重试。 */
        REVISION_MISMATCH,
        /** 文件锁被占用（同进程或跨进程）：可稍后重试。 */
        LOCK_UNAVAILABLE,
        /** 真实 IO 失败：重试通常无意义，需要告警/人工介入。 */
        IO_ERROR;

        public boolean isSaved() {
            return this == SAVED;
        }

        /** 是否属于"稍后重试可能成功"的情形。 */
        public boolean isRetryable() {
            return this == REVISION_MISMATCH || this == LOCK_UNAVAILABLE;
        }
    }

    public boolean applySummaryIfUnchanged(String sessionKey, long expectedRevision,
                                           String summary, int keepLast) {
        return applySummaryIfUnchangedOutcome(sessionKey, expectedRevision, summary, keepLast).isSaved();
    }

    /**
     * 与 {@link #applySummaryIfUnchanged} 相同，但返回可区分的持久化结果。
     */
    public SaveOutcome applySummaryIfUnchangedOutcome(String sessionKey, long expectedRevision,
                                                      String summary, int keepLast) {
        Session session = sessions.get(sessionKey);
        if (session == null) return SaveOutcome.REVISION_MISMATCH;
        SaveOutcome result = applySummaryOutcome(session, sessionKey, expectedRevision, summary, keepLast);
        return result;
    }

    private SaveOutcome applySummaryOutcome(Session session, String sessionKey, long expectedRevision,
                                            String summary, int keepLast) {
        if (storagePath == null || storagePath.isEmpty()) {
            synchronized (session) {
                if (!isCurrentSession(session) || session.getRevision() != expectedRevision) {
                    return SaveOutcome.REVISION_MISMATCH;
                }
                session.setSummary(summary);
                session.truncateHistory(keepLast);
                return SaveOutcome.SAVED;
            }
        }

        Path sessionFile = sessionPath(session.getKey());
        try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            synchronized (session) {
                Session persisted = readPersistedSession(sessionFile);
                if (!isCurrentSession(session)
                        || session.getRevision() != expectedRevision
                        || (persisted != null && persisted.getRevision() != expectedRevision)) {
                    return SaveOutcome.REVISION_MISMATCH;
                }
                session.setSummary(summary);
                session.truncateHistory(keepLast);
                writeSessionLocked(sessionFile, session);
                return SaveOutcome.SAVED;
            }
        } catch (OverlappingFileLockException e) {
            logger.warn("Session lock unavailable while applying summary", Map.of(
                    "sessionKey", sessionKey, "outcome", SaveOutcome.LOCK_UNAVAILABLE.name()));
            return SaveOutcome.LOCK_UNAVAILABLE;
        } catch (IOException e) {
            logger.error("Failed to apply session summary due to IO error", Map.of(
                    "sessionKey", sessionKey,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return SaveOutcome.IO_ERROR;
        }
    }

    /**
     * 获取会话的摘要
     */
    public String getSummary(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session != null ? session.getSummary() : "";
    }
    
    /**
     * 设置会话的摘要
     */
    public void setSummary(String sessionKey, String summary) {
        Session session = sessions.get(sessionKey);
        if (session != null) {
            session.setSummary(summary);
            session.setUpdated(Instant.now());
            save(session);
        }
    }
    
    /**
     * 截断会话的历史记录
     */
    public void truncateHistory(String sessionKey, int keepLast) {
        Session session = sessions.get(sessionKey);
        if (session != null) {
            session.truncateHistory(keepLast);
            save(session);
        }
    }
    
    /**
     * 保存会话到磁盘。
     *
     * <p>兼容入口，忽略结果。需要区分"写入成功/CAS 冲突/锁占用/IO 失败"的调用方
     * 应使用 {@link #saveWithOutcome(Session)}。</p>
     */
    public void save(Session session) {
        saveWithOutcome(session);
    }

    /**
     * 保存会话到磁盘并返回可区分的结果（ARCH-P1-04 / ARCH-P1-07）。
     *
     * <p>此前本方法把 IO 失败与锁冲突都只记一条日志后静默丢弃写入，调用方无从
     * 得知持久化是否成功。</p>
     */
    public SaveOutcome saveWithOutcome(Session session) {
        if (session == null) {
            return SaveOutcome.REVISION_MISMATCH;
        }
        if (!isCurrentSession(session)) {
            return SaveOutcome.REVISION_MISMATCH;
        }
        if (storagePath == null || storagePath.isEmpty()) {
            return SaveOutcome.SAVED;
        }

        try {
            Path sessionFile = sessionPath(session.getKey());
            try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                synchronized (session) {
                    if (!isCurrentSession(session)) {
                        return SaveOutcome.REVISION_MISMATCH;
                    }
                    Session persisted = readPersistedSession(sessionFile);
                    // A stale process must not overwrite a newer snapshot. Callers that
                    // need an explicit result should use saveIfRevision/saveIfRevisionOutcome.
                    if (persisted != null && persisted.getRevision() > session.getRevision()) {
                        logger.warn("Skipped stale session save", Map.of(
                                "sessionKey", session.getKey(),
                                "localRevision", session.getRevision(),
                                "persistedRevision", persisted.getRevision()));
                        return SaveOutcome.REVISION_MISMATCH;
                    }
                    writeSessionLocked(sessionFile, session);
                }
            }
            logger.debug("Saved session: " + session.getKey());
            return SaveOutcome.SAVED;
        } catch (OverlappingFileLockException e) {
            logger.warn("Session lock unavailable while saving", Map.of(
                    "sessionKey", session.getKey(),
                    "outcome", SaveOutcome.LOCK_UNAVAILABLE.name()));
            return SaveOutcome.LOCK_UNAVAILABLE;
        } catch (IOException e) {
            logger.error("Failed to save session due to IO error", Map.of(
                    "sessionKey", session.getKey(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return SaveOutcome.IO_ERROR;
        }
    }

    /**
     * Coalesces routine progress snapshots for a session. User input, final replies, and
     * explicit mutations continue to use {@link #save(Session)} for immediate durability.
     */
    public void saveDeferred(Session session) {
        if (session == null || storagePath == null || storagePath.isEmpty()) return;
        if (!isCurrentSession(session)) return;
        AtomicBoolean scheduled = deferredSaves.computeIfAbsent(session.getKey(), ignored -> new AtomicBoolean());
        if (!scheduled.compareAndSet(false, true)) return;
        deferredSaveExecutor.schedule(() -> {
            long revisionAtSaveStart = session.getRevision();
            try {
                if (isCurrentSession(session)) save(session);
            } finally {
                scheduled.set(false);
                synchronized (session) {
                    // A mutation during the save window must get a follow-up save.
                    if (session.getRevision() != revisionAtSaveStart && isCurrentSession(session)) {
                        saveDeferred(session);
                    }
                }
            }
        }, 100, TimeUnit.MILLISECONDS);
    }

    /**
     * Cross-process optimistic save. The snapshot is written only when both the
     * in-memory and persisted revisions still equal {@code expectedRevision}.
     */
    public boolean saveIfRevision(Session session, long expectedRevision) {
        return saveIfRevisionOutcome(session, expectedRevision).isSaved();
    }

    /**
     * 与 {@link #saveIfRevision} 相同，但区分"revision 冲突"、"锁被占用"与"IO 失败"。
     */
    public SaveOutcome saveIfRevisionOutcome(Session session, long expectedRevision) {
        if (session == null) return SaveOutcome.REVISION_MISMATCH;
        if (!isCurrentSession(session)) return SaveOutcome.REVISION_MISMATCH;
        if (storagePath == null || storagePath.isEmpty()) {
            return session.getRevision() == expectedRevision
                    ? SaveOutcome.SAVED : SaveOutcome.REVISION_MISMATCH;
        }
        Path sessionFile = sessionPath(session.getKey());
        try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            synchronized (session) {
                if (!isCurrentSession(session)) return SaveOutcome.REVISION_MISMATCH;
                Session persisted = readPersistedSession(sessionFile);
                if (session.getRevision() != expectedRevision
                        || (persisted != null && persisted.getRevision() != expectedRevision)) {
                    return SaveOutcome.REVISION_MISMATCH;
                }
                writeSessionLocked(sessionFile, session);
                return SaveOutcome.SAVED;
            }
        } catch (OverlappingFileLockException e) {
            // 锁被占用（同进程另一线程或跨进程）：可重试，不应与 IO 失败混为一谈
            logger.warn("Session lock unavailable while saving with CAS", Map.of(
                    "sessionKey", session.getKey(),
                    "outcome", SaveOutcome.LOCK_UNAVAILABLE.name()));
            return SaveOutcome.LOCK_UNAVAILABLE;
        } catch (IOException e) {
            logger.error("Failed to save session with CAS due to IO error", Map.of(
                    "sessionKey", session.getKey(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return SaveOutcome.IO_ERROR;
        }
    }

    private Path sessionPath(String key) {
        return Paths.get(storagePath, toSafeFileName(key) + ".json");
    }

    private Path lockPath(Path sessionFile) {
        return sessionFile.resolveSibling(sessionFile.getFileName() + ".lock");
    }

    private Session readPersistedSession(Path sessionFile) {
        return com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                sessionFile, objectMapper, Session.class);
    }

    private void writeSessionLocked(Path sessionFile, Session session) throws IOException {
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(session);
        com.zl.ai.gladosclaw.util.AtomicJsonStore.write(sessionFile, json);
    }

    /**
     * 从磁盘加载所有会话
     */
    private void loadSessions() {
        if (storagePath == null) {
            return;
        }
        
        File storageDir = new File(storagePath);
        if (!storageDir.exists() || !storageDir.isDirectory()) {
            return;
        }
        
        // A crash can leave only the AtomicJsonStore backup. Load it as a
        // candidate when the primary is absent, but let the primary reader
        // handle its own backup when both files exist. Otherwise every normal
        // session is loaded twice and a stale .bak can win by timestamp.
        File[] files = storageDir.listFiles((dir, name) -> {
            if (name.endsWith(".json")) return true;
            if (!name.endsWith(".json.bak")) return false;
            String primaryName = name.substring(0, name.length() - ".bak".length());
            return !new File(dir, primaryName).exists();
        });
        if (files == null) {
            return;
        }
        
        Map<String, File> loadedSessionFiles = new HashMap<>();
        for (File file : files) {
            if (file.getName().contains(".tmp-")) {
                continue;
            }
            try {
                Session session = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                        file.toPath(), objectMapper, Session.class);
                if (session == null) {
                    continue;
                }
                if (session.getKey() == null || session.getKey().isEmpty()) {
                    logger.warn("Skipping session file with missing key: " + file.getName());
                    continue;
                }
                Session existing = sessions.get(session.getKey());
                if (existing == null) {
                    sessions.put(session.getKey(), session);
                    loadedSessionFiles.put(session.getKey(), file);
                } else {
                    File existingFile = loadedSessionFiles.get(session.getKey());
                    if (shouldPreferLoadedSession(session, file, existing, existingFile)) {
                        sessions.put(session.getKey(), session);
                        loadedSessionFiles.put(session.getKey(), file);
                        logDuplicateSessionFile(session.getKey(), file, existingFile);
                    } else {
                        logDuplicateSessionFile(session.getKey(), existingFile, file);
                    }
                }
                logger.debug("Loaded session: " + session.getKey());
            } catch (RuntimeException e) {
                logger.warn("Failed to load session from file: " + file.getName());
            }
        }
        
        logger.info("Loaded " + sessions.size() + " sessions from storage");
    }

    /**
     * Resolve duplicated persisted sessions independently of filesystem enumeration order.
     * The most recently updated session wins; the canonical SHA-256 filename wins ties.
     */
    private boolean shouldPreferLoadedSession(Session candidate, File candidateFile,
                                              Session existing, File existingFile) {
        Instant candidateUpdated = candidate.getUpdated();
        Instant existingUpdated = existing.getUpdated();
        if (candidateUpdated != null && existingUpdated != null) {
            int comparison = candidateUpdated.compareTo(existingUpdated);
            if (comparison != 0) {
                return comparison > 0;
            }
        } else if (candidateUpdated != null) {
            return true;
        } else if (existingUpdated != null) {
            return false;
        }

        return isCanonicalSessionFile(candidate, candidateFile)
                && !isCanonicalSessionFile(existing, existingFile);
    }

    private boolean isCanonicalSessionFile(Session session, File file) {
        return file != null
                && file.getName().equals(toSafeFileName(session.getKey()) + ".json");
    }

    private void logDuplicateSessionFile(String key, File retainedFile, File discardedFile) {
        logger.warn("Duplicate session files found; retained the preferred session", Map.of(
                "sessionKey", key,
                "retainedFile", retainedFile == null ? "unknown" : retainedFile.getName(),
                "discardedFile", discardedFile == null ? "unknown" : discardedFile.getName()));
    }

    /**
     * 获取所有会话键
     */
    public java.util.Set<String> getSessionKeys() {
        return java.util.Set.copyOf(sessions.keySet());
    }
    
    /**
     * 删除会话
     */
    public boolean deleteSession(String key) {
        if (key == null || key.isBlank()) return false;
        Session existing = sessions.get(key);
        if (existing != null) synchronized (existing) {
            sessions.remove(key, existing);
        }
        deferredSaves.remove(key);
        if (storagePath == null || storagePath.isEmpty()) return true;

        Path sessionFile = sessionPath(key);
        try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            deletePersistedSessionFiles(key, sessionFile);
            logger.debug("Deleted session: " + key);
            return true;
        } catch (OverlappingFileLockException e) {
            logger.warn("Session lock unavailable while deleting", Map.of(
                    "sessionKey", key, "outcome", SaveOutcome.LOCK_UNAVAILABLE.name()));
        } catch (IOException e) {
            logger.warn("Failed to delete session file: " + key, Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return false;
    }

    /** Delete the canonical file, its backup, and any legacy-named duplicate. */
    private void deletePersistedSessionFiles(String key, Path canonicalFile) throws IOException {
        Files.deleteIfExists(canonicalFile);
        Files.deleteIfExists(canonicalFile.resolveSibling(canonicalFile.getFileName() + ".bak"));

        Path directory = Paths.get(storagePath);
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.list(directory)) {
            for (Path candidate : files
                    .filter(path -> path.getFileName().toString().endsWith(".json")
                            || path.getFileName().toString().endsWith(".json.bak"))
                    .toList()) {
                if (candidate.equals(canonicalFile)
                        || candidate.equals(canonicalFile.resolveSibling(canonicalFile.getFileName() + ".bak"))) {
                    continue;
                }
                Session persisted = readPersistedSession(candidate);
                if (persisted != null && key.equals(persisted.getKey())) {
                    Files.deleteIfExists(candidate);
                }
            }
        }
    }

    private boolean isCurrentSession(Session session) {
        return session != null && sessions.get(session.getKey()) == session;
    }

    /**
     * 将 session key 转换为安全的文件名。
     *
     * <p>P1-PERSIST-03 整改：改用 SHA-256 十六进制作为文件名，彻底消除
     * "不同 key 映射到同一文件名" 的碰撞问题，且不含任何非法文件名字符。
     * 原始 key 已保存在 JSON 内容中，加载时以 JSON 中的 key 为准，无需还原文件名。</p>
     */
    private String toSafeFileName(String key) {
        if (key == null) {
            return "unknown";
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 一定存在；理论不可达，回退到转义式命名
            return key.replaceAll("[:/\\\\*?\"<>|]", "_");
        }
    }
}
