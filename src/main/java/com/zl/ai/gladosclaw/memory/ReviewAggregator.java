package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.evolution.VariantManager;
import com.zl.ai.gladosclaw.evolution.reflection.ReflectionEngine;
import com.zl.ai.gladosclaw.evolution.reflection.RepairProposal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「复盘与改进」的只读聚合（需求 §8 / §12.3）。
 *
 * <p>只聚合仍需人工判断的记忆候选。Prompt 改进和工具修复在达到安全阈值后
 * 自动应用，不再进入本页面的人工审批队列；底层历史 API 保留用于兼容与审计。</p>
 */
public final class ReviewAggregator {

    /** 类型：待确认记忆。 */
    public static final String TYPE_MEMORY = "memory";
    /** 类型：Prompt 改进建议。 */
    public static final String TYPE_PROMPT = "prompt";
    /** 类型：工具修复提案。 */
    public static final String TYPE_TOOL = "tool";
    /** 筛选：全部。 */
    public static final String TYPE_ALL = "all";

    private static final int MAX_TITLE_CHARS = 120;

    private final MemoryStore store;
    /** 条目可见性谓词；null 表示不过滤（单用户部署 / 未启用隔离）。 */
    private final java.util.function.Predicate<MemoryEntry> visibility;
    /** Prompt/工具提案是全局共享内容；隔离角色不可见时整体不聚合。 */
    private final boolean includeSharedSections;

    public ReviewAggregator(MemoryStore store) {
        this(store, null, true);
    }

    /** 多用户环境（需求 §8.4）：记忆类聚合只统计调用方判定的可见条目。 */
    public ReviewAggregator(MemoryStore store, java.util.function.Predicate<MemoryEntry> visibility,
                            boolean includeSharedSections) {
        this.store = store;
        this.visibility = visibility;
        this.includeSharedSections = includeSharedSections;
    }

    /** 当前页面的待决策数量汇总：只包含记忆候选。 */
    public Map<String, Object> summary(PromptOptimizer optimizer, ReflectionEngine engine) {
        return summaryOf(memoryItems(), List.of(), List.of());
    }

    /**
     * 历史三类聚合的兼容辅助：页面入口使用 {@link #summary(PromptOptimizer, ReflectionEngine)}。
     * 日记、梦境运行记录、短期候选、已自动晋升与已晋升条目一律不入。</p>
     */
    static Map<String, Object> summaryOf(List<Map<String, Object>> memory,
                                         List<Map<String, Object>> prompt,
                                         List<Map<String, Object>> tool) {
        int toolPending = countByStatus(tool, "pending");
        int toolApproved = countByStatus(tool, "approved");
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put(TYPE_MEMORY, memory.size());
        counts.put(TYPE_PROMPT, prompt.size());
        counts.put(TYPE_TOOL, toolPending);
        counts.put("toolApproved", toolApproved);
        counts.put("total", memory.size() + prompt.size() + toolPending);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("counts", counts);
        return result;
    }

    private static int countByStatus(List<Map<String, Object>> items, String status) {
        int count = 0;
        for (Map<String, Object> item : items) {
            if (status.equals(item.get("status"))) count++;
        }
        return count;
    }

    /**
     * 待处理项目列表。
     *
     * @param type {@code all} / {@code memory} / {@code prompt} / {@code tool}；
     *             未知值按 {@code all} 处理
     */
    public Map<String, Object> items(String type, PromptOptimizer optimizer, ReflectionEngine engine) {
        String normalized = normalizeType(type);
        List<Map<String, Object>> items = new ArrayList<>();
        if (TYPE_ALL.equals(normalized) || TYPE_MEMORY.equals(normalized)) {
            items.addAll(memoryItems());
        }
        // Prompt 改进与工具修复达到阈值后自动应用，不再进入人工决策列表。
        // 保留旧 type 参数的兼容性，但这些类型返回空列表。

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", normalized);
        result.put("items", items);
        result.put("counts", summary(optimizer, engine).get("counts"));
        return result;
    }

    static String normalizeType(String type) {
        if (type == null || type.isBlank()) return TYPE_ALL;
        String normalized = type.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case TYPE_MEMORY, TYPE_PROMPT, TYPE_TOOL -> normalized;
            default -> TYPE_ALL;
        };
    }

    // ==================== 三类来源 ====================

    List<Map<String, Object>> memoryItems() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (MemoryEntry entry : store.getPromotionCandidates()) {
            if (visibility != null && !visibility.test(entry)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", entry.getId());
            item.put("type", TYPE_MEMORY);
            item.put("title", bounded(entry.getContent()));
            item.put("status", "pending");
            item.put("source", entry.getSource());
            item.put("origin", entry.getOrigin() == null ? "UNKNOWN" : entry.getOrigin().name());
            item.put("importance", entry.getImportance());
            item.put("score", entry.computeScore());
            item.put("recallCount", entry.getRecallCount());
            item.put("uniqueQueries", entry.getUniqueQueryCount());
            item.put("userConfirmed", entry.isUserConfirmed());
            item.put("tags", entry.getTags() == null ? List.of() : entry.getTags());
            items.add(item);
        }
        return items;
    }

    private List<Map<String, Object>> promptItems(PromptOptimizer optimizer) {
        if (optimizer == null || !includeSharedSections) return List.of();
        return promptItemsFrom(optimizer.getPendingVariants());
    }

    static List<Map<String, Object>> promptItemsFrom(
            java.util.Collection<VariantManager.PromptVariantInfo> variants) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (variants == null) return items;
        for (VariantManager.PromptVariantInfo variant : variants) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", variant.id);
            item.put("type", TYPE_PROMPT);
            item.put("title", bounded(variant.prompt));
            item.put("status", "pending");
            item.put("source", "prompt_optimizer");
            item.put("score", variant.score);
            item.put("createdAt", variant.createdAt == null ? null : variant.createdAt.toString());
            item.put("strategy", variant.metadata == null
                    ? "unknown" : String.valueOf(variant.metadata.getOrDefault("strategy", "unknown")));
            // §8.4：不允许把 Prompt 优化自动显示成"记忆已更新"
            item.put("appliesTo", "prompt_version");
            items.add(item);
        }
        return items;
    }

    private List<Map<String, Object>> toolItems(ReflectionEngine engine) {
        if (engine == null || !includeSharedSections) return List.of();
        return toolItemsFrom(engine.getProposals());
    }

    static List<Map<String, Object>> toolItemsFrom(
            java.util.Collection<RepairProposal> proposals) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (proposals == null) return items;
        for (RepairProposal proposal : proposals) {
            if (proposal.getStatus() != RepairProposal.Status.PENDING
                    && proposal.getStatus() != RepairProposal.Status.APPROVED) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", proposal.getProposalId());
            item.put("type", TYPE_TOOL);
            item.put("title", bounded(proposal.getSummary()));
            item.put("status", proposal.getStatus().name().toLowerCase(Locale.ROOT));
            // §8.1.5：批准与应用是两个动作，只有 PENDING 才需要用户作决策；
            // APPROVED 是「已批准，待应用」，页面按信息展示，不进决策计数与徽标。
            item.put("decisionRequired", proposal.getStatus() == RepairProposal.Status.PENDING);
            item.put("source", "reflection");
            item.put("toolName", proposal.getToolName());
            item.put("impactScore", proposal.getImpactScore());
            item.put("evidenceCount", proposal.getEvidenceEventIds() == null
                    ? 0 : proposal.getEvidenceEventIds().size());
            // §8.5：这是工具行为修复提案，不是用户记忆
            item.put("appliesTo", "tool_behavior");
            items.add(item);
        }
        return items;
    }

    private static String bounded(String value) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ').trim();
        return normalized.length() <= MAX_TITLE_CHARS
                ? normalized : normalized.substring(0, MAX_TITLE_CHARS) + "…";
    }
}
