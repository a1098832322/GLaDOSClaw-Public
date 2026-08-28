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
public class SessionManager {
    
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

    public long getRevision(String sessionKey) {
        Session session = sessions.get(sessionKey);
        return session == null ? -1 : session.getRevision();
    }

    public boolean applySummaryIfUnchanged(String sessionKey, long expectedRevision,
                                           String summary, int keepLast) {
        Session session = sessions.get(sessionKey);
        if (session == null) return false;
        if (storagePath == null || storagePath.isEmpty()) {
            synchronized (session) {
                if (session.getRevision() != expectedRevision) return false;
                session.setSummary(summary);
                session.truncateHistory(keepLast);
                return true;
            }
        }

        Path sessionFile = sessionPath(session.getKey());
        try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            synchronized (session) {
                Session persisted = readPersistedSession(sessionFile);
                if (session.getRevision() != expectedRevision
                        || (persisted != null && persisted.getRevision() != expectedRevision)) {
                    return false;
                }
                session.setSummary(summary);
                session.truncateHistory(keepLast);
                writeSessionLocked(sessionFile, session);
                return true;
            }
        } catch (IOException | OverlappingFileLockException e) {
            logger.warn("Failed to apply session summary with CAS", Map.of(
                    "sessionKey", sessionKey, "error", e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
            return false;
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
     * 保存会话到磁盘
     */
    public void save(Session session) {
        if (storagePath == null || storagePath.isEmpty()) {
            return;
        }
        
        try {
            Path sessionFile = sessionPath(session.getKey());
            try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                synchronized (session) {
                    Session persisted = readPersistedSession(sessionFile);
                    // A stale process must not overwrite a newer snapshot. Callers that
                    // need an explicit result should use saveIfRevision/applySummaryIfUnchanged.
                    if (persisted != null && persisted.getRevision() > session.getRevision()) {
                        logger.warn("Skipped stale session save", Map.of(
                                "sessionKey", session.getKey(),
                                "localRevision", session.getRevision(),
                                "persistedRevision", persisted.getRevision()));
                        return;
                    }
                    writeSessionLocked(sessionFile, session);
                }
            }
            logger.debug("Saved session: " + session.getKey());
        } catch (IOException | OverlappingFileLockException e) {
            logger.error("Failed to save session: " + session.getKey(), Map.of("error", e.getMessage()));
        }
    }

    /**
     * Coalesces routine progress snapshots for a session. User input, final replies, and
     * explicit mutations continue to use {@link #save(Session)} for immediate durability.
     */
    public void saveDeferred(Session session) {
        if (session == null || storagePath == null || storagePath.isEmpty()) return;
        AtomicBoolean scheduled = deferredSaves.computeIfAbsent(session.getKey(), ignored -> new AtomicBoolean());
        if (!scheduled.compareAndSet(false, true)) return;
        deferredSaveExecutor.schedule(() -> {
            try {
                save(session);
            } finally {
                scheduled.set(false);
            }
        }, 100, TimeUnit.MILLISECONDS);
    }

    /**
     * Cross-process optimistic save. The snapshot is written only when both the
     * in-memory and persisted revisions still equal {@code expectedRevision}.
     */
    public boolean saveIfRevision(Session session, long expectedRevision) {
        if (session == null) return false;
        if (storagePath == null || storagePath.isEmpty()) {
            return session.getRevision() == expectedRevision;
        }
        Path sessionFile = sessionPath(session.getKey());
        try (FileChannel channel = FileChannel.open(lockPath(sessionFile),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            synchronized (session) {
                Session persisted = readPersistedSession(sessionFile);
                if (session.getRevision() != expectedRevision
                        || (persisted != null && persisted.getRevision() != expectedRevision)) {
                    return false;
                }
                writeSessionLocked(sessionFile, session);
                return true;
            }
        } catch (IOException | OverlappingFileLockException e) {
            logger.warn("Failed to save session with CAS", Map.of(
                    "sessionKey", session.getKey(), "error", e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
            return false;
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
        // candidate as well, otherwise external sessions disappear after restart.
        File[] files = storageDir.listFiles((dir, name) ->
                name.endsWith(".json") || name.endsWith(".json.bak"));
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
    public void deleteSession(String key) {
        Session removed = sessions.remove(key);
        if (removed != null && storagePath != null) {
            try {
                String safeFileName = toSafeFileName(key);
                Files.deleteIfExists(Paths.get(storagePath, safeFileName + ".json"));
                logger.debug("Deleted session: " + key);
            } catch (IOException e) {
                logger.warn("Failed to delete session file: " + key);
            }
        }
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
