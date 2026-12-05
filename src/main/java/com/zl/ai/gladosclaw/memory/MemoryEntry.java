package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 结构化记忆条目，是自进化记忆系统的基本单元。
 *
 * 每条记忆包含内容本身及其元数据，用于支持：
 * - 重要性评分：决定记忆在上下文中的优先级
 * - 时间衰减：越久远的记忆重要性越低（除非被频繁访问）
 * - 相关性检索：通过标签进行粗粒度匹配
 * - 访问追踪：记录记忆被使用的频率，高频访问的记忆抵抗衰减
 *
 * 评分公式（综合得分）：
 *   score = importance * decayFactor(age) * (1 + log(accessCount + 1))
 */
public class MemoryEntry {

    /** 记忆的唯一标识（基于创建时间戳 + 哈希） */
    @Getter
    @Setter
    private String id;

    /** 记忆内容 */
    @Getter
    @Setter
    private String content;

    /** 重要性评分，范围 0.0 ~ 1.0 */
    @Getter
    private double importance;

    /** 创建时间 */
    @Getter
    @Setter
    private Instant createdAt;

    /** 最后访问时间 */
    @Getter
    @Setter
    private Instant lastAccessedAt;

    /** 访问次数 */
    @Getter
    @Setter
    private int accessCount;

    /** 标签列表，用于粗粒度的相关性匹配 */
    @Getter
    private List<String> tags;

    /** 记忆来源（如 session_summary, heartbeat, user_explicit, evolution） */
    @Getter
    @Setter
    private String source;

    /** Structural trust label assigned by the write path. */
    private MemoryOrigin origin;

    /** Session class that produced this entry. */
    private MemorySessionKind sessionKind;

    /** Whether this entry has already been injected into an agent context. */
    @Getter
    @Setter
    private boolean recalled;

    /** Whether the entry itself was extracted from recalled context. */
    @Getter
    @Setter
    private boolean recallDerived;

    /** Number of deterministic recall hits used by the promotion gate. */
    @Getter
    private int recallCount;

    /** Distinct query fingerprints used to compute query diversity. */
    private Set<String> recallQueryKeys;

    /** Last time this entry was injected into an agent context. */
    @Getter
    @Setter
    private Instant lastRecalledAt;

    /** Relevance signal accumulated by the deterministic recall path. */
    @Getter
    private double relevanceScore;

    /** Number of accepted consolidation passes containing this entry. */
    @Getter
    private int consolidationCount;

    /** Whether this entry has been explicitly promoted into MEMORY.md. */
    @Getter
    @Setter
    private boolean promoted;

    /**
     * 用户已明确确认保留（需求 §8.3 / §13.3）。
     *
     * <p>用户确认可以替代"召回次数/评分"这类排序证据，但绝不替代结构门槛：
     * 来源不可信、非交互会话、由召回内容派生的条目即使被确认也不得晋升。</p>
     */
    @Getter
    @Setter
    private boolean userConfirmed;

    /** 用户确认时间。 */
    @Getter
    @Setter
    private Instant confirmedAt;

    /**
     * 用户已忽略该候选（需求 §8.3）。
     *
     * <p>被忽略的条目不再出现在候选与短期记忆里，但保留在库中可审计；
     * 拒绝原因可留空。</p>
     */
    @Getter
    @Setter
    private boolean rejected;

    /** 忽略原因（可空）。 */
    @Getter
    @Setter
    private String rejectionReason;

    /** 忽略时间。 */
    @Getter
    @Setter
    private Instant rejectedAt;

    /**
     * 条目归属用户（需求 §6.4 / §13.6：记忆 API 按 actor 隔离）。
     *
     * <p>只在能解析出身份的写入路径上显式标记（如 Web 确认动作）。为空表示无归属
     * （历史条目或 agent 级共享记忆），可见性由读取侧的 {@code MemoryActorScope}
     * 按会话归属标签与角色判定，不在这里猜测。</p>
     */
    @Getter
    @Setter
    private String actor;

    public MemoryEntry() {
        this.createdAt = Instant.now();
        this.lastAccessedAt = this.createdAt;
        this.accessCount = 0;
        this.importance = 0.5;
        this.tags = new ArrayList<>();
        this.source = "unknown";
        this.origin = MemoryOrigin.UNTRUSTED;
        this.sessionKind = MemorySessionKind.UNKNOWN;
        this.recallQueryKeys = new LinkedHashSet<>();
    }

    public MemoryEntry(String content, double importance, List<String> tags, String source) {
        this();
        this.content = content;
        this.importance = Math.max(0.0, Math.min(1.0, importance));
        if (tags != null) {
            this.tags = new ArrayList<>(tags);
        }
        this.source = source;
        this.id = generateId();
    }

    public MemoryEntry(String content, double importance, List<String> tags, String source,
                       MemoryOrigin origin, MemorySessionKind sessionKind) {
        this(content, importance, tags, source);
        this.origin = origin == null ? MemoryOrigin.UNTRUSTED : origin;
        this.sessionKind = sessionKind == null ? MemorySessionKind.UNKNOWN : sessionKind;
    }

    /**
     * 计算记忆的综合得分，综合考虑重要性、时间衰减和访问频率。
     *
     * 公式：score = importance * decayFactor * accessBoost
     * - decayFactor = 1 / (1 + ageDays / halfLifeDays)，半衰期默认 30 天
     * - accessBoost = 1 + ln(accessCount + 1)
     *
     * @return 综合得分，值越高越应该被优先选入上下文
     */
    public double computeScore() {
        double halfLifeDays = 30.0;
        double ageDays = (Instant.now().toEpochMilli() - createdAt.toEpochMilli()) / (1000.0 * 60 * 60 * 24);
        double decayFactor = 1.0 / (1.0 + ageDays / halfLifeDays);
        double accessBoost = 1.0 + Math.log(accessCount + 1);
        return importance * decayFactor * accessBoost;
    }

    /**
     * 记录一次访问，更新访问计数和最后访问时间。
     */
    public void recordAccess() {
        this.accessCount++;
        this.lastAccessedAt = Instant.now();
    }

    /** Mark this entry as context-derived so it cannot be re-extracted as new memory. */
    public void recordRecall(String queryFingerprint, int relevance) {
        this.recalled = true;
        this.recallCount++;
        this.lastRecalledAt = Instant.now();
        if (queryFingerprint != null && !queryFingerprint.isBlank()) {
            if (recallQueryKeys == null) recallQueryKeys = new LinkedHashSet<>();
            recallQueryKeys.add(queryFingerprint);
        }
        this.relevanceScore = Math.max(this.relevanceScore, Math.min(1.0, Math.max(0, relevance) / 5.0));
    }

    /**
     * 检查记忆是否与给定关键词相关。
     * 通过标签匹配和内容包含两种方式判断。
     *
     * @param keywords 关键词列表
     * @return 匹配的关键词数量
     */
    public int computeRelevance(List<String> keywords) {
        if (keywords == null || keywords.isEmpty()) {
            return 0;
        }
        int matchCount = 0;
        String lowerContent = content != null ? content.toLowerCase() : "";
        for (String keyword : keywords) {
            String lowerKeyword = keyword.toLowerCase();
            // 标签精确匹配
            if (tags.stream().anyMatch(tag -> tag.toLowerCase().contains(lowerKeyword))) {
                matchCount += 2; // 标签匹配权重更高
            }
            // 内容包含匹配
            if (lowerContent.contains(lowerKeyword)) {
                matchCount += 1;
            }
        }
        return matchCount;
    }

    private String generateId() {
        return String.valueOf(Instant.now().toEpochMilli()) + "_" +
                Integer.toHexString(Objects.hash(content, createdAt));
    }

    // ==================== Getters & Setters ====================

    public void setImportance(double importance) {
        this.importance = Math.max(0.0, Math.min(1.0, importance));
    }

    public void setTags(List<String> tags) { this.tags = tags != null ? new ArrayList<>(tags) : new ArrayList<>(); }

    public MemoryOrigin getOrigin() { return origin == null ? MemoryOrigin.UNTRUSTED : origin; }
    public void setOrigin(MemoryOrigin origin) { this.origin = origin == null ? MemoryOrigin.UNTRUSTED : origin; }

    public MemorySessionKind getSessionKind() {
        return sessionKind == null ? MemorySessionKind.UNKNOWN : sessionKind;
    }
    public void setSessionKind(MemorySessionKind sessionKind) {
        this.sessionKind = sessionKind == null ? MemorySessionKind.UNKNOWN : sessionKind;
    }

    public void setRecallCount(int recallCount) { this.recallCount = Math.max(0, recallCount); }

    public Set<String> getRecallQueryKeys() {
        if (recallQueryKeys == null) recallQueryKeys = new LinkedHashSet<>();
        return recallQueryKeys;
    }
    public void setRecallQueryKeys(Set<String> recallQueryKeys) {
        this.recallQueryKeys = recallQueryKeys == null
                ? new LinkedHashSet<>() : new LinkedHashSet<>(recallQueryKeys);
    }

    /**
     * 派生值（来自 recallQueryKeys），不参与 JSON 序列化。
     * 若被序列化会产生只有 getter 没有 setter 的字段，导致反序列化失败、
     * 既有 MEMORIES.json 无法读取（记忆丢失）。
     */
    @JsonIgnore
    public int getUniqueQueryCount() { return getRecallQueryKeys().size(); }

    public void setRelevanceScore(double relevanceScore) {
        this.relevanceScore = Math.max(0.0, Math.min(1.0, relevanceScore));
    }

    public void setConsolidationCount(int consolidationCount) {
        this.consolidationCount = Math.max(0, consolidationCount);
    }

    @Override
    public String toString() {
        return String.format("MemoryEntry{id='%s', importance=%.2f, score=%.3f, tags=%s, source='%s'}",
                id, importance, computeScore(), tags, source);
    }
}
