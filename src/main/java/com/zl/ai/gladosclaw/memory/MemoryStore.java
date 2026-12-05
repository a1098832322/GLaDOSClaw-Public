package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 两层记忆存储系统，持久化的 Agent 记忆管理。
 *
 * 架构：
 * - Layer 1 索引层：memory/MEMORY.md，始终注入上下文，Agent 知道"自己记得什么"
 * - Layer 2 内容层：
 *   - memory/topics/*.md，按主题组织的知识文件，按需加载
 *   - memory/MEMORIES.json，带元数据的结构化记忆条目，按评分排序选取
 *
 * 核心能力：
 * - Token 预算控制：索引层始终注入（~200 token），内容层受预算控制
 * - 相关性检索：根据当前对话关键词匹配相关主题文件和结构化记忆
 * - 重要性排序：综合考虑重要性评分、时间衰减、访问频率
 * - 主题文件管理：autoDream 进化引擎自动整合，Agent 也可直接编辑
 */
public class MemoryStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory");

    private static final String MEMORIES_FILE = "MEMORIES.json";
    private static final String ARCHIVE_FILE = "MEMORIES_ARCHIVE.json";
    private static final String INDEX_FILE = "MEMORY.md";
    private static final String TOPICS_DIR = "topics";

    /** 默认记忆 token 预算 */
    private static final int DEFAULT_MEMORY_TOKEN_BUDGET = 2048;

    /** 主题文件在记忆上下文中的 token 占比 */
    private static final double TOPICS_TOKEN_RATIO = 0.50;

    /** 结构化记忆在记忆上下文中的 token 占比 */
    private static final double STRUCTURED_MEMORY_TOKEN_RATIO = 0.50;

    /** 每条记忆的最大 token 数 */
    private static final int MAX_SINGLE_ENTRY_TOKENS = 256;

    /** Bound the hot in-memory index; lower-value entries are retained in the archive. */
    private static final int MAX_STRUCTURED_ENTRIES = 2_000;
    /** Collapse read-path access writes into at most one persistence per window. */
    private static final long ACCESS_PERSIST_INTERVAL_MS = 30_000L;

    /** 相关性匹配的权重倍数 */
    private static final double RELEVANCE_BOOST_MULTIPLIER = 2.0;

    // ---- FR-DR-R03：Lane 1 确定性召回参数 ----
    /** 单次自动注入的结构化记忆上限（maxResults） */
    private static final int MAX_AUTO_INJECT_RESULTS = 6;
    /** 注入的最低综合得分（minScore） */
    private static final double MIN_INJECTION_SCORE = 0.35;
    /** trigger 预过滤的命中阈值（词法匹配占比） */
    private static final double TRIGGER_MATCH_THRESHOLD = 0.72;
    /** trigger 注入的隐藏上下文条数上限 */
    private static final int MAX_TRIGGER_INJECTIONS = 3;

    private static final PromotionGate PROMOTION_GATE = new PromotionGate();

    @Getter
    private final String workspace;
    private final String memoryDir;
    private final String indexFile;
    private final String topicsDir;
    private final String memoriesJsonFile;
    private final String archiveJsonFile;
    private final ObjectMapper objectMapper;

    /** 写入锁，保护所有写操作的原子性 */
    private final ReentrantLock writeLock = new ReentrantLock();

    /** FR-DR-R07：摄入排除与脱敏策略 */
    @Getter
    private final MemoryAdmissionPolicy admissionPolicy;

    /** 内存中的结构化记忆缓存，线程安全 */
    private final List<MemoryEntry> entries;
    private final ExecutorService persistenceExecutor;
    private final AtomicBoolean asyncSaveQueued = new AtomicBoolean();
    private final AtomicBoolean indexDirty = new AtomicBoolean(true);
    private final AtomicBoolean accessDirty = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong lastAccessPersistAt =
            new java.util.concurrent.atomic.AtomicLong();

    public MemoryStore(String workspace) {
        this.workspace = workspace;
        this.memoryDir = Paths.get(workspace, "memory").toString();
        this.indexFile = Paths.get(memoryDir, INDEX_FILE).toString();
        this.topicsDir = Paths.get(memoryDir, TOPICS_DIR).toString();
        this.memoriesJsonFile = Paths.get(memoryDir, MEMORIES_FILE).toString();
        this.archiveJsonFile = Paths.get(memoryDir, ARCHIVE_FILE).toString();

        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
        this.objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // 前向兼容：新增字段（或旧版本写出的派生字段）不得导致既有记忆读取失败
        this.objectMapper.disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

        this.entries = Collections.synchronizedList(new ArrayList<>());
        ThreadFactory persistenceThreadFactory = runnable -> {
            Thread thread = new Thread(runnable, "memory-persistence");
            thread.setDaemon(true);
            return thread;
        };
        this.persistenceExecutor = Executors.newSingleThreadExecutor(persistenceThreadFactory);

        this.admissionPolicy = new MemoryAdmissionPolicy(workspace);

        ensureDirectoryExists(Paths.get(memoryDir));
        ensureDirectoryExists(Paths.get(topicsDir));
        loadEntries();
    }

    /** FR-DR-R07：摄入是否放行（被排除的会话不产生候选）；放行时对内容脱敏。 */
    private boolean admitForIngestion(MemoryEntry entry) {
        if (entry == null) return false;
        List<String> tags = entry.getTags();
        if (tags != null) {
            for (String tag : tags) {
                if (tag != null && tag.startsWith("session_key:")) {
                    String sessionKey = tag.substring("session_key:".length());
                    if (admissionPolicy.isExcluded(sessionKey)) {
                        logger.info("Memory ingestion skipped for excluded session", Map.of(
                                "session_key", sessionKey, "reason", String.valueOf(
                                        admissionPolicy.excludedReasons().get(sessionKey))));
                        return false;
                    }
                }
            }
        }
        entry.setContent(MemoryAdmissionPolicy.redact(entry.getContent()));
        return true;
    }

    /**
     * FR-DR-R07：删除某会话派生的条目（只按精确 session_key 标签匹配，不做模糊文本匹配）。
     *
     * @return 被删除的条目
     */
    public List<MemoryEntry> removeEntriesBySession(String sessionKey) {
        writeLock.lock();
        try {
            List<MemoryEntry> derived = MemoryAdmissionPolicy.derivedEntries(sessionKey, new ArrayList<>(entries));
            if (derived.isEmpty()) return List.of();
            entries.removeAll(derived);
            indexDirty.set(true);
            saveEntries();
            logger.info("Removed memory entries derived from session", Map.of(
                    "session_key", sessionKey, "removed", derived.size()));
            return derived;
        } finally {
            writeLock.unlock();
        }
    }

    // ==================== 结构化记忆操作 ====================

    /**
     * 添加一条结构化记忆。
     *
     * @param content    记忆内容
     * @param importance 重要性评分 (0.0 ~ 1.0)
     * @param tags       标签列表
     * @param source     来源标识（如 session_summary, per_turn, evolution, user_explicit）
     */
    public void addEntry(String content, double importance, List<String> tags, String source) {
        addEntry(content, importance, tags, source, MemoryOrigin.UNTRUSTED, MemorySessionKind.UNKNOWN);
    }

    /** Adds a memory with an explicit, code-owned provenance classification. */
    public void addEntry(String content, double importance, List<String> tags, String source,
                         MemoryOrigin origin, MemorySessionKind sessionKind) {
        writeLock.lock();
        try {
            MemoryEntry entry = new MemoryEntry(content, importance, tags, source, origin, sessionKind);
            if (!admitForIngestion(entry)) {
                return; // FR-DR-R07：被排除会话不产生持久候选
            }
            entries.add(entry);
            indexDirty.set(true);
            archiveOverflowLocked();
            indexDirty.set(true);
            saveEntries();
            logger.debug("Added memory entry", Map.of(
                    "source", source,
                    "importance", importance,
                    "tags", tags != null ? tags.toString() : "[]"));
        } finally {
            writeLock.unlock();
        }
    }

    /** Adds entries without replacing the existing memory set. */
    public void appendEntries(List<MemoryEntry> additions) {
        if (additions == null || additions.isEmpty()) return;
        writeLock.lock();
        try {
            // FR-DR-R07：逐条摄入校验（排除会话跳过 + 内容脱敏）
            List<MemoryEntry> admitted = additions.stream()
                    .filter(this::admitForIngestion)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            if (admitted.isEmpty()) return;
            entries.addAll(admitted);
            archiveOverflowLocked();
            indexDirty.set(true);
            saveEntries();
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 获取所有结构化记忆条目（只读副本）。
     */
    public List<MemoryEntry> getEntries() {
        return Collections.unmodifiableList(snapshotEntries());
    }

    /**
     * 替换所有结构化记忆条目（用于进化引擎整合后的批量更新）。
     */
    public void replaceEntries(List<MemoryEntry> newEntries) {
        writeLock.lock();
        try {
            entries.clear();
            if (newEntries != null) {
                entries.addAll(newEntries);
            }
            archiveOverflowLocked();
            saveEntries();
            logger.info("Replaced all memory entries", Map.of("count", snapshotEntries().size()));
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Replaces entries only if the memory files have not changed since the caller
     * captured the snapshot. This protects consolidation from overwriting edits
     * made by another process or an editor.
     */
    public boolean replaceEntriesIfUnchanged(List<MemoryEntry> newEntries, String expectedSnapshot) {
        writeLock.lock();
        try {
            if (expectedSnapshot == null || !expectedSnapshot.equals(snapshotHashLocked())) {
                return false;
            }
            entries.clear();
            if (newEntries != null) entries.addAll(newEntries);
            archiveOverflowLocked();
            indexDirty.set(true);
            saveEntries();
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    /** Marks selected candidates as durable and persists the promotion decision. */
    public void promoteEntries(List<MemoryEntry> promotedEntries) {
        if (promotedEntries == null || promotedEntries.isEmpty()) return;
        Set<String> ids = promotedEntries.stream().map(MemoryEntry::getId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        writeLock.lock();
        try {
            for (MemoryEntry entry : snapshotEntries()) {
                if (ids.contains(entry.getId())) entry.setPromoted(true);
            }
            indexDirty.set(true);
            saveEntries();
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 撤销晋升：把指定条目退回短期观察区（需求 §5.7 / §8.2.5）。
     *
     * <p>只改晋升状态，<b>绝不删除内容</b>，也只影响传入的 id——撤销一个条目不应当
     * 波及同来源的其他条目。幂等：已经不在晋升状态的 id 不计数。</p>
     *
     * <p>已知限制：晋升时 {@link #boundContentByIds} 可能按 token 上限截断过内容，
     * 且没有逐条 pre-image，因此本方法恢复的是<b>晋升状态与索引归属</b>，
     * 不是被截断的原文。</p>
     *
     * @return 实际被撤销的条目数
     */
    public int unpromoteEntries(Collection<String> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) return 0;
        Set<String> ids = new HashSet<>(entryIds);
        writeLock.lock();
        try {
            int reverted = 0;
            for (MemoryEntry entry : entries) {
                if (entry.getId() != null && ids.contains(entry.getId()) && entry.isPromoted()) {
                    entry.setPromoted(false);
                    reverted++;
                }
            }
            if (reverted > 0) {
                indexDirty.set(true);
                saveEntries();
            }
            return reverted;
        } finally {
            writeLock.unlock();
        }
    }

    /** 撤销单个条目的晋升；条目不存在或本就未晋升时返回 {@code false}。 */
    public boolean unpromoteEntry(String entryId) {
        return entryId != null && !entryId.isBlank() && unpromoteEntries(List.of(entryId)) > 0;
    }

    /**
     * N-07：按 id 对条目内容应用约束并持久化，返回内容被截断的条目数。
     * 由晋升路径在标记晋升之后调用（整合路径必须在 CAS 完成后调用，
     * 就地改内容会改变 snapshotHash、误判并发冲突）。
     */
    public int boundContentByIds(Set<String> ids, java.util.function.UnaryOperator<String> bounder) {
        if (ids == null || ids.isEmpty() || bounder == null) return 0;
        writeLock.lock();
        try {
            int changed = 0;
            for (MemoryEntry entry : entries) {
                if (entry.getId() != null && ids.contains(entry.getId())) {
                    String bounded = bounder.apply(entry.getContent());
                    if (bounded != null && !bounded.equals(entry.getContent())) {
                        entry.setContent(bounded);
                        changed++;
                    }
                }
            }
            if (changed > 0) saveEntries();
            return changed;
        } finally {
            writeLock.unlock();
        }
    }

    /** Stable hash of the files used by the memory consolidation path. */
    public String snapshotHash() {
        writeLock.lock();
        try {
            return snapshotHashLocked();
        } finally {
            writeLock.unlock();
        }
    }

    private String snapshotHashLocked() {
        String index = readFileQuietly(indexFile);
        String memories = readFileQuietly(memoriesJsonFile);
        return sha256(index + "\n--MEMORIES--\n" + memories);
    }

    /**
     * 仍需要用户作晋升决策的条目：未晋升、未拒绝、且通过结构门槛。
     *
     * <p>需求 §8.1.1：已晋升条目必须从这里排除。此前只过滤了 rejected 与门槛，
     * 于是已晋升条目会再次进入「待确认记忆」列表和待审批徽标——而同一文件里的
     * {@link #candidateStats()} 却先跳过 promoted，两个口径互相矛盾。这里与
     * {@link #getShortTermEntries()}、{@link #getLongTermEntries()} 保持同一套状态划分。</p>
     */
    public List<MemoryEntry> getPromotionCandidates() {
        return snapshotEntries().stream()
                .filter(entry -> !entry.isPromoted())
                .filter(entry -> !entry.isRejected())
                .filter(entry -> PROMOTION_GATE.evaluate(entry).accepted())
                .toList();
    }

    // ==================== 记忆库用户动作（需求 §8.3 / §12.2） ====================

    /**
     * 短期记忆：仍在观察、尚未晋升且未被忽略的条目（需求 §7.2）。
     */
    public List<MemoryEntry> getShortTermEntries() {
        return snapshotEntries().stream()
                .filter(entry -> !entry.isPromoted())
                .filter(entry -> !entry.isRejected())
                .sorted(Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                .toList();
    }

    /**
     * 长期记忆：已经晋升的条目（需求 §7.3）。
     */
    public List<MemoryEntry> getLongTermEntries() {
        return snapshotEntries().stream()
                .filter(MemoryEntry::isPromoted)
                .sorted(Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                .toList();
    }

    /**
     * 已归档条目（需求 §7.4）：默认不注入上下文，保留用于检索、恢复、迁移与回填预览。
     */
    public List<MemoryEntry> getArchivedEntries() {
        writeLock.lock();
        try {
            return loadEntriesFromFile(archiveJsonFile);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 用户主动把长期记忆移出（需求 §7.3 [移除]）。
     *
     * <p>走归档而不是硬删除：归档内容默认不注入上下文，但仍可用于历史检索、手动恢复
     * 与审计，用户后悔时能拿回来。</p>
     *
     * @return 是否找到并归档了该条目
     */
    public boolean archiveEntryById(String entryId) {
        MemoryEntry entry = findEntry(entryId);
        if (entry == null) return false;
        if (getArchivedEntries().stream().anyMatch(item -> entryId.equals(item.getId()))) {
            return true; // 已在归档中，幂等
        }
        archiveEntries(List.of(entry));
        return true;
    }

    /**
     * 从归档恢复到活动库（需求 §7.4 手动恢复）。
     *
     * <p>恢复不改变来源、可信度与晋升状态：它只是把条目放回可见范围，重新参与
     * 后续的召回与整理。</p>
     *
     * @return 是否找到并恢复了该条目
     */
    public boolean restoreArchivedEntry(String entryId) {
        writeLock.lock();
        try {
            List<MemoryEntry> archived = loadEntriesFromFile(archiveJsonFile);
            MemoryEntry found = archived.stream()
                    .filter(item -> entryId.equals(item.getId())).findFirst().orElse(null);
            if (found == null) return false;
            archived.remove(found);
            saveEntriesToFile(archiveJsonFile, archived);
            entries.add(found);
            indexDirty.set(true);
            saveEntries();
            logger.info("Restored archived memory entry", Map.of("id", entryId));
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    /** 按 id 查找条目（活动库 + 归档库）；不存在时返回 {@code null}。 */
    public MemoryEntry findEntry(String entryId) {
        if (entryId == null || entryId.isBlank()) return null;
        for (MemoryEntry entry : snapshotEntries()) {
            if (entryId.equals(entry.getId())) return entry;
        }
        for (MemoryEntry entry : getArchivedEntries()) {
            if (entryId.equals(entry.getId())) return entry;
        }
        return null;
    }

    /**
     * 用户确认保留（需求 §8.3）：标记为用户确认并进入晋升流程。
     *
     * <p>只设置确认标记，不改动来源与召回证据——确认是用户的判断，不是新证据。</p>
     *
     * @return 是否找到并更新了该条目
     */
    public boolean confirmEntry(String entryId) {
        return updateEntry(entryId, entry -> {
            entry.setUserConfirmed(true);
            entry.setConfirmedAt(Instant.now());
            entry.setRejected(false);
            entry.setRejectionReason(null);
            entry.setRejectedAt(null);
        });
    }

    /** 用户忽略候选（需求 §8.3）：不再出现在候选与短期记忆里，保留拒绝原因。 */
    public boolean rejectEntry(String entryId, String reason) {
        return updateEntry(entryId, entry -> {
            entry.setRejected(true);
            entry.setRejectionReason(reason == null ? "" : reason);
            entry.setRejectedAt(Instant.now());
        });
    }

    /**
     * 用户编辑后保留（需求 §8.3）：写入编辑后的内容并标记为用户确认。
     *
     * <p>用户编辑过的内容可信度按 {@link MemoryOrigin#OWNER} 记录，因为内容已经
     * 由人核对过；但会话类别与召回派生标记保持不变，结构门槛照旧生效。</p>
     */
    public boolean editEntry(String entryId, String content, Double importance, List<String> tags) {
        return updateEntry(entryId, entry -> {
            if (content != null && !content.isBlank()) entry.setContent(content.trim());
            if (importance != null) entry.setImportance(importance);
            if (tags != null) entry.setTags(tags);
            entry.setOrigin(MemoryOrigin.OWNER);
            entry.setUserConfirmed(true);
            entry.setConfirmedAt(Instant.now());
            entry.setRejected(false);
            entry.setRejectionReason(null);
            entry.setRejectedAt(null);
        });
    }

    /** 就地更新活动库中的条目并落盘。 */
    private boolean updateEntry(String entryId, java.util.function.Consumer<MemoryEntry> mutator) {
        if (entryId == null || entryId.isBlank()) return false;
        writeLock.lock();
        try {
            for (MemoryEntry entry : entries) {
                if (entryId.equals(entry.getId())) {
                    mutator.accept(entry);
                    indexDirty.set(true);
                    saveEntries();
                    return true;
                }
            }
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 某条记忆的来源信息（需求 §12.2 GET /api/memory/entries/{id}/sources）。
     *
     * <p>只回报条目自己携带的来源与会话标签，不臆造来源：没有记录就是没有记录。</p>
     */
    public Map<String, Object> entrySources(String entryId) {
        MemoryEntry entry = findEntry(entryId);
        Map<String, Object> result = new LinkedHashMap<>();
        if (entry == null) return result;
        result.put("id", entry.getId());
        result.put("source", entry.getSource());
        result.put("origin", entry.getOrigin() == null ? "UNKNOWN" : entry.getOrigin().name());
        result.put("sessionKind", entry.getSessionKind() == null
                ? "UNKNOWN" : entry.getSessionKind().name());
        result.put("createdAt", entry.getCreatedAt() == null ? null : entry.getCreatedAt().toString());
        result.put("lastRecalledAt", entry.getLastRecalledAt() == null
                ? null : entry.getLastRecalledAt().toString());
        result.put("recallCount", entry.getRecallCount());
        result.put("uniqueQueries", entry.getUniqueQueryCount());
        result.put("userConfirmed", entry.isUserConfirmed());
        result.put("rejected", entry.isRejected());
        result.put("promoted", entry.isPromoted());
        List<String> sessionKeys = new ArrayList<>();
        if (entry.getTags() != null) {
            for (String tag : entry.getTags()) {
                if (tag != null && tag.startsWith("session_key:")) {
                    sessionKeys.add(tag.substring("session_key:".length()));
                }
            }
        }
        result.put("sessionKeys", sessionKeys);
        result.put("tags", entry.getTags() == null ? List.of() : entry.getTags());
        return result;
    }

    public PromotionGate.Decision evaluatePromotion(MemoryEntry entry) {
        return PROMOTION_GATE.evaluate(entry);
    }

    /**
     * DR-03：按拒绝原因统计候选（用与预览/应用完全相同的 {@link #PROMOTION_GATE}），
     * 供页面在候选为空时展示"来源待确认/召回不足/评分不足/已处理"等原因计数。
     */
    public Map<String, Object> candidateStats() {
        return candidateStats(snapshotEntries());
    }

    /** 按给定条目范围统计候选（需求 §8.4：多用户环境下计数按 actor 过滤）。 */
    public Map<String, Object> candidateStats(List<MemoryEntry> scope) {
        List<MemoryEntry> entries = scope;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        int promoted = 0;
        int candidates = 0;
        for (MemoryEntry entry : entries) {
            if (entry.isPromoted()) {
                promoted++;
                continue;
            }
            if (entry.isRejected()) {
                // 用户已忽略：单独计数，不混进"未通过门槛"的原因统计里
                reasons.merge("user_rejected", 1, Integer::sum);
                continue;
            }
            PromotionGate.Decision decision = PROMOTION_GATE.evaluate(entry);
            if (decision.accepted()) {
                candidates++;
            } else {
                reasons.merge(decision.reason(), 1, Integer::sum);
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", entries.size());
        stats.put("candidates", candidates);
        stats.put("promoted", promoted);
        stats.put("reasons", reasons);
        return stats;
    }

    /**
     * 移除指定 ID 的记忆条目。
     */
    public MemoryEntry removeEntry(String entryId) {
        writeLock.lock();
        try {
            for (MemoryEntry entry : entries) {
                if (entryId.equals(entry.getId())) {
                    entries.remove(entry);
                    indexDirty.set(true);
                    saveEntries();
                    return entry;
                }
            }
            return null;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 归档低分记忆条目到归档文件。
     */
    public void archiveEntries(List<MemoryEntry> entriesToArchive) {
        if (entriesToArchive == null || entriesToArchive.isEmpty()) {
            return;
        }
        writeLock.lock();
        try {
            List<MemoryEntry> archived = loadEntriesFromFile(archiveJsonFile);
            archived.addAll(entriesToArchive);
            saveEntriesToFile(archiveJsonFile, archived);

            entries.removeAll(entriesToArchive);
            indexDirty.set(true);
            saveEntries();
            logger.info("Archived memory entries", Map.of("count", entriesToArchive.size()));
        } finally {
            writeLock.unlock();
        }
    }

    // ==================== 主题文件管理 ====================

    /**
     * 读取指定主题文件的内容。
     *
     * @param topicName 主题名称（不含 .md 后缀）
     * @return 主题内容，不存在或失败时返回空字符串
     */
    public String readTopic(String topicName) {
        Path topicFile = Paths.get(topicsDir, topicName + ".md");
        try {
            if (Files.exists(topicFile)) {
                return Files.readString(topicFile);
            }
        } catch (IOException e) {
            logger.warn("Failed to read topic: " + topicName, Map.of("error", e.getMessage()));
        }
        return "";
    }

    /**
     * 写入主题文件（创建或覆盖）。
     *
     * @param topicName 主题名称（不含 .md 后缀）
     * @param content   主题内容
     */
    public void writeTopic(String topicName, String content) {
        writeLock.lock();
        try {
            Path topicFile = Paths.get(topicsDir, topicName + ".md");
            Files.writeString(topicFile, content);
            indexDirty.set(true);
            logger.debug("Wrote topic file", Map.of("topic", topicName));
        } catch (IOException e) {
            logger.error("Failed to write topic: " + topicName, Map.of("error", e.getMessage()));
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 列出所有主题文件名（不含 .md 后缀）。
     */
    public List<String> listTopics() {
        Path topicsDirPath = Paths.get(topicsDir);
        if (!Files.exists(topicsDirPath)) {
            return Collections.emptyList();
        }
        try (Stream<Path> stream = Files.list(topicsDirPath)) {
            return stream
                    .filter(path -> path.toString().endsWith(".md"))
                    .map(path -> {
                        String fileName = path.getFileName().toString();
                        return fileName.substring(0, fileName.length() - 3);
                    })
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            logger.warn("Failed to list topics", Map.of("error", e.getMessage()));
            return Collections.emptyList();
        }
    }

    /**
     * 删除指定主题文件。
     */
    public boolean removeTopic(String topicName) {
        writeLock.lock();
        try {
            Path topicFile = Paths.get(topicsDir, topicName + ".md");
            if (Files.exists(topicFile)) {
                Files.delete(topicFile);
                indexDirty.set(true);
                logger.info("Removed topic", Map.of("topic", topicName));
                return true;
            }
            return false;
        } catch (IOException e) {
            logger.error("Failed to remove topic: " + topicName, Map.of("error", e.getMessage()));
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    // ==================== 索引管理 ====================

    /**
     * 读取索引文件 (MEMORY.md)。
     */
    public String readIndex() {
        try {
            if (Files.exists(Paths.get(indexFile))) {
                return Files.readString(Paths.get(indexFile));
            }
        } catch (IOException e) {
            logger.warn("Failed to read memory index: " + e.getMessage());
        }
        return "";
    }

    /**
     * 写入索引文件 (MEMORY.md)。
     */
    public void writeIndex(String content) {
        writeLock.lock();
        try {
            Files.writeString(Paths.get(indexFile), content);
            logger.debug("Wrote memory index");
        } catch (IOException e) {
            logger.error("Failed to write memory index", Map.of("error", e.getMessage()));
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 根据当前记忆状态重建索引文件。
     * 由 autoDream 的 Prune & Index 阶段调用。
     */
    public void rebuildIndex() {
        if (!indexDirty.compareAndSet(true, false)) return;
        StringBuilder index = new StringBuilder();
        index.append("# Agent Memory Index\n\n");

        // 主题摘要
        List<String> topics = listTopics();
        if (!topics.isEmpty()) {
            index.append("## Topics\n\n");
            for (String topic : topics) {
                String content = readTopic(topic);
                String firstLine = extractFirstMeaningfulLine(content);
                index.append("- **").append(topic).append("**: ").append(firstLine).append("\n");
            }
            index.append("\n");
        }

        // 结构化记忆统计
        List<MemoryEntry> currentEntries = snapshotEntries();
        int entryCount = currentEntries.size();
        if (entryCount > 0) {
            index.append("## Structured Memories\n\n");
            index.append("- Total: ").append(entryCount).append(" entries\n");

            Map<String, Long> sourceCounts = currentEntries.stream()
                    .collect(Collectors.groupingBy(MemoryEntry::getSource, Collectors.counting()));
            for (Map.Entry<String, Long> sourceEntry : sourceCounts.entrySet()) {
                index.append("- ").append(sourceEntry.getKey()).append(": ")
                        .append(sourceEntry.getValue()).append("\n");
            }

            index.append("\n### Top Memories\n\n");
            currentEntries.stream()
                    .sorted(Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                    .limit(5)
                    .forEach(entry -> {
                        String truncated = entry.getContent().length() > 80
                                ? entry.getContent().substring(0, 80) + "..."
                                : entry.getContent();
                        index.append("- ").append(truncated);
                        if (entry.isPromoted()) {
                            index.append(" ").append(promotionMetadata(entry));
                        }
                        index.append("\n");
                    });
            index.append("\n");

            List<MemoryEntry> promotedEntries = currentEntries.stream()
                    .filter(MemoryEntry::isPromoted)
                    .sorted(Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                    .toList();
            if (!promotedEntries.isEmpty()) {
                index.append("### Promoted Memories\n\n");
                for (MemoryEntry entry : promotedEntries) {
                    index.append("- ").append(entry.getContent()).append(" ")
                            .append(promotionMetadata(entry)).append("\n");
                }
                index.append("\n");
            }
        }

        writeIndex(index.toString());
        logger.info("Rebuilt memory index", Map.of("topics", topics.size(), "entries", entryCount));
    }

    /** Forces an index rebuild for an explicit operator action. */
    public void rebuildIndexNow() {
        indexDirty.set(true);
        rebuildIndex();
    }

    /** Returns the trailing metadata required for a promoted MEMORY.md line. */
    private String promotionMetadata(MemoryEntry entry) {
        String triggers = entry.getTags() == null ? "" : entry.getTags().stream()
                .filter(tag -> tag != null && !tag.isBlank())
                .limit(3)
                .map(String::trim)
                .collect(Collectors.joining(", "));
        if (triggers.isBlank()) triggers = "memory recall";
        int importance = Math.max(1, Math.min(10, (int) Math.round(entry.getImportance() * 10)));
        return "<!-- trigger: " + triggers + " --> <!-- importance: " + importance + " -->";
    }

    // ==================== 记忆上下文构建 ====================

    /**
     * 获取格式化的记忆上下文，带 token 预算控制和相关性检索。
     *
     * 构建策略：
     * - 索引层（MEMORY.md）：始终注入，不计入预算
     * - 主题文件：按关键词匹配相关主题，占 50% 预算
     * - 结构化记忆：按评分排序选取，占 50% 预算
     *
     * @param currentMessage 当前用户消息，用于相关性匹配
     * @param tokenBudget    记忆部分的 token 预算上限
     * @return 格式化的记忆上下文
     */
    public String getMemoryContext(String currentMessage, int tokenBudget) {
        return getMemoryContext(currentMessage, tokenBudget, "", "");
    }

    /** Builds memory visible to one channel/session. External sessions are strictly isolated. */
    public String getMemoryContext(String currentMessage, int tokenBudget,
                                   String channel, String chatId) {
        return getMemoryContext(currentMessage, tokenBudget, channel, chatId, null);
    }

    /**
     * Builds memory visible to one channel/session, additionally filtered by an
     * actor-visibility scope when team isolation applies (验收报告 §4.1 P0)。
     *
     * <p>{@code filter == null} 时与历史行为完全一致；非 {@code null} 时：</p>
     * <ul>
     *   <li>{@link MemoryRecallFilter#failClosed()} 为真 → 身份不可解析，注入空记忆；</li>
     *   <li>跳过跨用户全局聚合（MEMORY.md 索引 / 主题文件）；</li>
     *   <li>结构化记忆与 trigger 召回按 {@link MemoryRecallFilter#canSee(MemoryEntry)} 过滤。</li>
     * </ul>
     */
    public String getMemoryContext(String currentMessage, int tokenBudget,
                                   String channel, String chatId, MemoryRecallFilter filter) {
        if (filter != null && filter.failClosed()) {
            // 团队隔离生效但身份不可解析：fail closed，绝不退化成全量
            return "";
        }
        if (tokenBudget <= 0) {
            tokenBudget = DEFAULT_MEMORY_TOKEN_BUDGET;
        }

        boolean isolatedExternalSession = StringUtils.isNotBlank(chatId)
                && (isExternalChannel(channel) || isExternalSessionKey(chatId));
        // 团队隔离下同样跳过跨用户聚合：全局索引/主题文件可能包含其他用户内容摘要
        boolean skipSharedAggregate = isolatedExternalSession || filter != null;

        List<String> keywords = extractKeywords(currentMessage);
        List<String> parts = new ArrayList<>();

        // 外部会话不加载全局索引/主题文件，其中可能包含其他会话内容。
        if (!skipSharedAggregate) {
            String indexContent = readIndex();
            if (StringUtils.isNotBlank(indexContent)) {
                parts.add(indexContent);
            }
        }

        // 主题文件：按关键词匹配，占 50% 预算
        if (!skipSharedAggregate) {
            int topicsBudget = (int) (tokenBudget * TOPICS_TOKEN_RATIO);
            String topicsSection = buildTopicsSection(keywords, topicsBudget);
            if (StringUtils.isNotBlank(topicsSection)) {
                parts.add(topicsSection);
            }
        }

        // 结构化记忆：按评分排序，占 50% 预算
        int structuredBudget = (int) (tokenBudget * STRUCTURED_MEMORY_TOKEN_RATIO);
        String structuredSection = buildStructuredMemorySection(
                keywords, structuredBudget, isolatedExternalSession ? chatId : null, filter);
        if (StringUtils.isNotBlank(structuredSection)) {
            parts.add(structuredSection);
        }

        // FR-DR-R03：trigger 预过滤注入（零模型调用，仅精选层）
        String triggerSection = buildTriggerSection(currentMessage, filter);
        if (StringUtils.isNotBlank(triggerSection)) {
            parts.add(triggerSection);
        }

        if (parts.isEmpty()) {
            return "";
        }

        return String.join("\n\n---\n\n", parts);
    }

    /**
     * FR-DR-R04：Lane 1 是否有强命中（trigger 命中，或存在与消息相关的晋升条目）。
     * 供 Lane 2 子代理召回的双触发条件判定使用（零模型调用）。
     */
    public boolean strongRecallHit(String currentMessage) {
        return strongRecallHit(currentMessage, null);
    }

    /** Lane 1 强命中判定；{@code filter} 非 null 时只统计当前 actor 可见的条目。 */
    public boolean strongRecallHit(String currentMessage, MemoryRecallFilter filter) {
        List<MemoryEntry> currentEntries = snapshotEntries();
        if (StringUtils.isBlank(currentMessage) || currentEntries.isEmpty()) return false;
        List<String> keywords = extractKeywords(currentMessage);
        if (keywords.isEmpty()) return false;
        for (MemoryEntry entry : currentEntries) {
            if (!entry.isPromoted()) continue;
            if (filter != null && !filter.canSee(entry)) continue;
            if (entry.computeRelevance(keywords) > 0) return true;
        }
        return false;
    }

    private boolean isExternalChannel(String channel) {
        return StringUtils.isNotBlank(channel)
                && !"cli".equalsIgnoreCase(channel)
                && !"web".equalsIgnoreCase(channel)
                && !"system".equalsIgnoreCase(channel);
    }

    private boolean isExternalSessionKey(String sessionKey) {
        return sessionKey.contains(":")
                && !sessionKey.startsWith("web:")
                && !sessionKey.startsWith("cli:")
                && !sessionKey.startsWith("cron-")
                && !sessionKey.startsWith("heartbeat:")
                && !sessionKey.startsWith("system:");
    }

    /**
     * 无参版本，使用默认预算且不做相关性过滤。
     */
    public String getMemoryContext() {
        return getMemoryContext(null, DEFAULT_MEMORY_TOKEN_BUDGET);
    }

    /**
     * 构建主题文件部分。按关键词匹配相关主题，按 token 预算加载。
     */
    private String buildTopicsSection(List<String> keywords, int tokenBudget) {
        List<String> topics = listTopics();
        if (topics.isEmpty() || tokenBudget <= 0) {
            return "";
        }

        List<ScoredTopic> scoredTopics = topics.stream()
                .map(topicName -> {
                    int relevance = computeTopicRelevance(topicName, keywords);
                    return new ScoredTopic(topicName, relevance);
                })
                .filter(scored -> scored.relevance() > 0)
                .sorted(Comparator.comparingInt(ScoredTopic::relevance).reversed())
                .collect(Collectors.toList());

        if (scoredTopics.isEmpty()) {
            return "";
        }

        StringBuilder section = new StringBuilder("## Relevant Topics\n\n");
        int usedTokens = StringUtils.estimateTokens(section.toString());

        for (ScoredTopic scored : scoredTopics) {
            String content = readTopic(scored.topicName());
            if (StringUtils.isBlank(content)) {
                continue;
            }

            int contentTokens = StringUtils.estimateTokens(content);

            if (usedTokens + contentTokens > tokenBudget) {
                int remainingTokens = tokenBudget - usedTokens;
                if (remainingTokens > 50) {
                    int maxChars = remainingTokens * 4;
                    String truncated = content.substring(0, Math.min(content.length(), maxChars));
                    int lastNewline = truncated.lastIndexOf('\n');
                    if (lastNewline > truncated.length() / 2) {
                        truncated = truncated.substring(0, lastNewline);
                    }
                    section.append("### ").append(scored.topicName()).append("\n\n");
                    section.append(truncated).append("\n\n_(truncated)_\n\n");
                }
                break;
            }

            section.append("### ").append(scored.topicName()).append("\n\n");
            section.append(content).append("\n\n");
            usedTokens += contentTokens;
        }

        return section.toString();
    }

    /**
     * 计算主题与关键词的相关性。匹配主题名称和主题文件首行摘要。
     */
    private int computeTopicRelevance(String topicName, List<String> keywords) {
        if (keywords == null || keywords.isEmpty()) {
            return 0;
        }
        int matchCount = 0;
        String lowerTopicName = topicName.toLowerCase().replace("-", " ").replace("_", " ");

        String content = readTopic(topicName);
        String firstLine = extractFirstMeaningfulLine(content).toLowerCase();

        for (String keyword : keywords) {
            String lowerKeyword = keyword.toLowerCase();
            if (lowerTopicName.contains(lowerKeyword)) {
                matchCount += 3;
            }
            if (firstLine.contains(lowerKeyword)) {
                matchCount += 1;
            }
        }
        return matchCount;
    }

    /**
     * 构建结构化记忆部分。按综合得分排序选取。
     */
    private String buildStructuredMemorySection(List<String> keywords, int tokenBudget, String sessionKey,
                                                MemoryRecallFilter filter) {
        List<MemoryEntry> currentEntries = snapshotEntries();
        if (currentEntries.isEmpty() || tokenBudget <= 0) {
            return "";
        }

        List<ScoredEntry> scoredEntries = currentEntries.stream()
                .filter(entry -> (sessionKey == null || isForSession(entry, sessionKey))
                        && (filter == null || filter.canSee(entry)))
                .map(entry -> {
                    double baseScore = entry.computeScore();
                    int relevance = entry.computeRelevance(keywords);
                    double finalScore = relevance > 0
                            ? baseScore * (1.0 + relevance * RELEVANCE_BOOST_MULTIPLIER)
                            : baseScore;
                    return new ScoredEntry(entry, finalScore);
                })
                .sorted(Comparator
                        .comparingDouble(ScoredEntry::score).reversed())
                // FR-DR-R03：自动注入优先精选层（已晋升条目排前），确定性排序
                .sorted(Comparator.comparing((ScoredEntry scored) -> scored.entry().isPromoted() ? 0 : 1))
                .limit(MAX_AUTO_INJECT_RESULTS)
                .filter(scored -> scored.score() >= MIN_INJECTION_SCORE)
                .collect(Collectors.toList());

        StringBuilder section = new StringBuilder("## Key Memories\n\n");
        int usedTokens = StringUtils.estimateTokens(section.toString());
        int selectedCount = 0;

        for (ScoredEntry scored : scoredEntries) {
            String entryText = formatEntryForContext(scored.entry());
            int entryTokens = StringUtils.estimateTokens(entryText);

            if (entryTokens > MAX_SINGLE_ENTRY_TOKENS) {
                int maxChars = MAX_SINGLE_ENTRY_TOKENS * 4;
                entryText = entryText.substring(0, Math.min(entryText.length(), maxChars)) + "...";
                entryTokens = MAX_SINGLE_ENTRY_TOKENS;
            }

            if (usedTokens + entryTokens > tokenBudget) {
                break;
            }

            section.append(entryText).append("\n");
            usedTokens += entryTokens;
            selectedCount++;

            scored.entry().recordAccess();
            scored.entry().recordRecall(String.join("|", keywords), scored.entry().computeRelevance(keywords));
            accessDirty.set(true);
        }

        if (selectedCount == 0) {
            return "";
        }

        int totalEntries = (int) currentEntries.stream()
                .filter(entry -> (sessionKey == null || isForSession(entry, sessionKey))
                        && (filter == null || filter.canSee(entry)))
                .count();
        if (selectedCount < totalEntries) {
            section.append(String.format("\n_(%d of %d memories shown, filtered by relevance and importance)_\n",
                    selectedCount, totalEntries));
        }

        scheduleAccessPersistenceIfDue();
        return section.toString();
    }

    /**
     * FR-DR-R03：trigger 快速词法预过滤（零模型调用）。
     * 仅精选层（已晋升条目）参与；trigger 命中占比 ≥ 0.72 时以隐藏上下文注入，
     * 每轮最多 {@value MAX_TRIGGER_INJECTIONS} 条。
     */
    private String buildTriggerSection(String currentMessage, MemoryRecallFilter filter) {
        List<MemoryEntry> currentEntries = snapshotEntries();
        if (StringUtils.isBlank(currentMessage) || currentEntries.isEmpty()) {
            return "";
        }
        List<String> tokens = extractKeywords(currentMessage);
        if (tokens.isEmpty()) {
            return "";
        }
        Set<String> messageTokens = new HashSet<>(tokens);

        List<ScoredEntry> matches = currentEntries.stream()
                .filter(MemoryEntry::isPromoted)
                .filter(entry -> filter == null || filter.canSee(entry))
                .map(entry -> {
                    Set<String> triggers = entry.getTags() == null ? Set.of()
                            : entry.getTags().stream()
                                    .filter(tag -> tag != null && !tag.isBlank())
                                    .map(String::trim)
                                    .collect(Collectors.toSet());
                    if (triggers.isEmpty()) return new ScoredEntry(entry, 0.0);
                    long hits = triggers.stream().filter(trigger -> messageTokens.stream()
                            .anyMatch(token -> trigger.toLowerCase().contains(token.toLowerCase())
                                    || token.toLowerCase().contains(trigger.toLowerCase())))
                            .count();
                    double ratio = (double) hits / triggers.size();
                    return ratio >= TRIGGER_MATCH_THRESHOLD ? new ScoredEntry(entry, ratio) : new ScoredEntry(entry, 0.0);
                })
                .filter(scored -> scored.score() > 0)
                .sorted(Comparator.comparingDouble(ScoredEntry::score).reversed())
                .limit(MAX_TRIGGER_INJECTIONS)
                .collect(Collectors.toList());

        if (matches.isEmpty()) {
            return "";
        }

        StringBuilder section = new StringBuilder("## Hidden Context (trigger recall)\n\n");
        for (ScoredEntry scored : matches) {
            section.append("- ").append(formatEntryForContext(scored.entry())).append("\n");
            scored.entry().recordAccess();
            scored.entry().recordRecall("trigger:" + String.join("|", tokens), 5);
            accessDirty.set(true);
        }
        scheduleAccessPersistenceIfDue();
        return section.toString();
    }

    private boolean isForSession(MemoryEntry entry, String sessionKey) {
        if (entry == null || entry.getTags() == null || StringUtils.isBlank(sessionKey)) {
            return false;
        }
        String expected = "session_key:" + sessionKey;
        return entry.getTags().stream().anyMatch(expected::equals);
    }

    // ==================== 关键词提取 ====================

    private List<String> extractKeywords(String message) {
        if (StringUtils.isBlank(message)) {
            return Collections.emptyList();
        }

        String[] tokens = message.split("[\\s,，。！？!?;；:：、()（）\\[\\]{}\"']+");

        Set<String> stopWords = Set.of(
                "the", "a", "an", "is", "are", "was", "were", "be", "been", "being",
                "have", "has", "had", "do", "does", "did", "will", "would", "could",
                "should", "may", "might", "can", "shall", "to", "of", "in", "for",
                "on", "with", "at", "by", "from", "as", "into", "about", "it", "its",
                "this", "that", "these", "those", "i", "you", "he", "she", "we", "they",
                "me", "him", "her", "us", "them", "my", "your", "his", "our", "their",
                "what", "which", "who", "when", "where", "how", "not", "no", "but", "and",
                "or", "if", "then", "so", "just", "also", "very", "too", "here", "there",
                "的", "了", "在", "是", "我", "有", "和", "就", "不", "人", "都", "一",
                "一个", "上", "也", "很", "到", "说", "要", "去", "你", "会", "着",
                "没有", "看", "好", "自己", "这", "他", "她", "它", "吗", "吧", "呢",
                "啊", "哦", "嗯", "那", "还", "把", "被", "让", "给", "从", "对"
        );

        return Arrays.stream(tokens)
                .map(String::trim)
                .filter(token -> token.length() >= 2)
                .filter(token -> !stopWords.contains(token.toLowerCase()))
                .distinct()
                .limit(20)
                .collect(Collectors.toList());
    }

    // ==================== 格式化 ====================

    private String formatEntryForContext(MemoryEntry entry) {
        StringBuilder formatted = new StringBuilder();
        formatted.append("- ");
        if (entry.getTags() != null && !entry.getTags().isEmpty()) {
            String tagStr = entry.getTags().stream()
                    .map(tag -> "[" + tag + "]")
                    .collect(Collectors.joining(""));
            formatted.append(tagStr).append(" ");
        }
        formatted.append(entry.getContent());
        return formatted.toString();
    }

    private String extractFirstMeaningfulLine(String content) {
        if (StringUtils.isBlank(content)) {
            return "(empty)";
        }
        String[] lines = content.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            return trimmed.length() > 100 ? trimmed.substring(0, 100) + "..." : trimmed;
        }
        return "(empty)";
    }

    // ==================== 持久化 ====================

    private void loadEntries() {
        List<MemoryEntry> loaded = loadEntriesFromFile(memoriesJsonFile);
        entries.addAll(loaded);
        if (!loaded.isEmpty()) {
            logger.info("Loaded memory entries", Map.of("count", loaded.size()));
        }
    }

    private void saveEntries() {
        saveEntriesToFile(memoriesJsonFile, snapshotEntries());
    }

    private List<MemoryEntry> snapshotEntries() {
        synchronized (entries) {
            return new ArrayList<>(entries);
        }
    }

    /**
     * 关闭后台持久化执行器并等待在途保存完成（供测试与优雅停机使用）。
     *
     * <p>不关闭会留下非 daemon 的 memory-persistence 线程，既阻止 JVM 退出，
     * 也会在测试的临时目录清理时残留文件句柄。</p>
     */
    public void close() {
        persistenceExecutor.shutdown();
        try {
            if (!persistenceExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                persistenceExecutor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            persistenceExecutor.shutdownNow();
        }
    }

    private void scheduleAccessPersistenceIfDue() {
        if (!accessDirty.get()) return;
        long now = System.currentTimeMillis();
        long previous = lastAccessPersistAt.get();
        if (now - previous < ACCESS_PERSIST_INTERVAL_MS) return;
        if (lastAccessPersistAt.compareAndSet(previous, now)
                && accessDirty.compareAndSet(true, false)) {
            saveEntriesAsync();
        }
    }

    private void saveEntriesAsync() {
        if (!asyncSaveQueued.compareAndSet(false, true)) return;
        persistenceExecutor.execute(() -> {
            try {
                writeLock.lock();
                try {
                    saveEntries();
                } finally {
                    writeLock.unlock();
                }
            } catch (Exception e) {
                logger.warn("Async save failed: " + e.getMessage());
            } finally {
                asyncSaveQueued.set(false);
            }
        });
    }

    private void archiveOverflowLocked() {
        int overflow = snapshotEntries().size() - MAX_STRUCTURED_ENTRIES;
        if (overflow <= 0) return;

        List<MemoryEntry> toArchive = snapshotEntries().stream()
                .sorted(Comparator.comparingDouble(MemoryEntry::computeScore))
                .limit(overflow)
                .collect(Collectors.toList());
        List<MemoryEntry> archived = loadEntriesFromFile(archiveJsonFile);
        archived.addAll(toArchive);
        saveEntriesToFile(archiveJsonFile, archived);
        entries.removeAll(toArchive);
        logger.info("Archived memory entries to enforce capacity", Map.of(
                "archived", toArchive.size(), "maxEntries", MAX_STRUCTURED_ENTRIES));
    }

    private List<MemoryEntry> loadEntriesFromFile(String filePath) {
        try {
            Path path = Paths.get(filePath);
            if (Files.exists(path)) {
                List<MemoryEntry> loaded = AtomicJsonStore.readJsonOrNull(
                        path, objectMapper, new TypeReference<List<MemoryEntry>>() {});
                if (loaded != null) return loaded;
            }
        } catch (RuntimeException e) {
            logger.warn("Failed to load entries from " + filePath + ": " + e.getMessage());
        }
        return new ArrayList<>();
    }

    private void saveEntriesToFile(String filePath, List<MemoryEntry> entriesToSave) {
        try {
            String json = objectMapper.writeValueAsString(entriesToSave);
            AtomicJsonStore.write(Paths.get(filePath), json);
        } catch (IOException e) {
            logger.error("Failed to save entries to " + filePath, Map.of("error", e.getMessage()));
        }
    }

    private String readFileQuietly(String filePath) {
        try {
            Path path = Paths.get(filePath);
            return Files.exists(path) ? Files.readString(path) : "";
        } catch (IOException e) {
            return "<unreadable:" + filePath + ">";
        }
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    // ==================== 统计与诊断 ====================

    public Map<String, Object> getStats() {
        return getStats(snapshotEntries());
    }

    /**
     * 按给定条目范围统计（需求 §8.4：多用户环境下计数按 actor 过滤）。
     *
     * <p>不隔离时调用方传全量快照即可；范围由 Handler 层的可见性判定给出，
     * 本方法只负责对给定范围做同样的统计口径。</p>
     */
    public Map<String, Object> getStats(List<MemoryEntry> scope) {
        List<MemoryEntry> currentEntries = scope;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("structured_entries", currentEntries.size());
        stats.put("topics_count", listTopics().size());
        // 候选计数同样按给定范围算，不得从全量库取数（会把他人条目数泄露进统计）
        stats.put("promotion_candidates", scope.stream()
                .filter(entry -> !entry.isPromoted())
                .filter(entry -> !entry.isRejected())
                .filter(entry -> PROMOTION_GATE.evaluate(entry).accepted())
                .count());
        stats.put("index_tokens", StringUtils.estimateTokens(readIndex()));

        if (!currentEntries.isEmpty()) {
            DoubleSummaryStatistics importanceStats = currentEntries.stream()
                    .mapToDouble(MemoryEntry::getImportance)
                    .summaryStatistics();
            stats.put("avg_importance", String.format("%.2f", importanceStats.getAverage()));
            stats.put("max_importance", String.format("%.2f", importanceStats.getMax()));

            DoubleSummaryStatistics scoreStats = currentEntries.stream()
                    .mapToDouble(MemoryEntry::computeScore)
                    .summaryStatistics();
            stats.put("avg_score", String.format("%.3f", scoreStats.getAverage()));
        }

        return stats;
    }

    // ==================== 工具方法 ====================

    private void ensureDirectoryExists(Path path) {
        try {
            Files.createDirectories(path);
        } catch (IOException e) {
            logger.warn("Failed to create directory: " + path + " - " + e.getMessage());
        }
    }

    private record ScoredEntry(MemoryEntry entry, double score) {}

    private record ScoredTopic(String topicName, int relevance) {}
}
