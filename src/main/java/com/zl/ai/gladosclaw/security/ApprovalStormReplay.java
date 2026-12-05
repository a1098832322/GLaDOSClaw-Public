package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.security.ApprovalAuditLedger.ApprovalAuditEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * N-19：审批风暴效果量化与脱敏审计回放。
 *
 * <p>按 root 执行树重建历史操作序列并统计请求/弹卡/合并/复用/拒绝/暂停，
 * 只输出计数、事件类型、决策与原因码，<strong>不输出命令正文、结果摘要或任何
 * 秘密值</strong>；同时明确标注样本范围与策略版本，避免把全文件累计当成
 * 单个 root 的历史切片。</p>
 *
 * <p>不可恢复的样本（缺 operationId/时间戳、或策略版本不一致）会被显式排除
 * 并计入 {@code excludedSamples}，不静默丢弃也不冒充完整回放。</p>
 */
public final class ApprovalStormReplay {

    private ApprovalStormReplay() {
    }

    /** 回放结果：计数、时间线、样本范围与排除说明。 */
    public record ReplayResult(
            String rootExecutionId,
            String policyVersion,
            Map<String, Long> counts,
            Map<String, Long> decisions,
            List<TimelineEntry> timeline,
            int totalSamples,
            int includedSamples,
            Map<String, Integer> excludedSamples,
            List<String> notes) {
    }

    /** 单条脱敏时间线条目：只有身份、原因码与耗时，没有正文。 */
    public record TimelineEntry(
            long timestamp,
            String eventType,
            String decision,
            String operationId,
            String toolId,
            String reasonCode,
            String scope,
            long waitMs,
            Integer exitCode,
            long durationMs,
            boolean ruleHit) {
    }

    /**
     * 按 root 回放。
     *
     * @param events           审计事件（可为全量账本，本方法只取匹配 root 的部分）
     * @param rootExecutionId  目标 root 执行树
     * @param policyVersion    期望策略版本；null/空表示不按版本过滤
     */
    public static ReplayResult replay(List<ApprovalAuditEvent> events, String rootExecutionId,
                                      String policyVersion) {
        String root = rootExecutionId == null ? "" : rootExecutionId.trim();
        if (root.isEmpty()) {
            throw new IllegalArgumentException("rootExecutionId is required");
        }
        String version = policyVersion == null ? "" : policyVersion.trim();

        int total = 0;
        Map<String, Integer> excluded = new LinkedHashMap<>();
        List<ApprovalAuditEvent> matched = new ArrayList<>();
        for (ApprovalAuditEvent event : events == null ? List.<ApprovalAuditEvent>of() : events) {
            if (event == null || !root.equals(event.rootExecutionId())) continue;
            total++;
            // 不可恢复样本：缺关联标识或时间戳非法，无法定位到操作序列。
            if (event.operationId() == null || event.operationId().isBlank()) {
                excluded.merge("missing_operation_id", 1, Integer::sum);
                continue;
            }
            if (event.timestamp() <= 0L) {
                excluded.merge("missing_timestamp", 1, Integer::sum);
                continue;
            }
            // 策略版本不一致：不能把不同策略下的判定混为同一效果切片。
            if (!version.isEmpty() && !version.equals(event.policyVersion())) {
                excluded.merge("policy_version_mismatch", 1, Integer::sum);
                continue;
            }
            matched.add(event);
        }
        matched.sort(Comparator.comparingLong(ApprovalAuditEvent::timestamp));

        Map<String, Long> counts = new TreeMap<>();
        Map<String, Long> decisions = new TreeMap<>();
        List<TimelineEntry> timeline = new ArrayList<>();
        Set<String> operations = new LinkedHashSet<>();
        Set<String> versions = new LinkedHashSet<>();
        for (ApprovalAuditEvent event : matched) {
            counts.merge(event.eventType(), 1L, Long::sum);
            decisions.merge(event.decision(), 1L, Long::sum);
            operations.add(event.operationId());
            if (event.policyVersion() != null && !event.policyVersion().isBlank()) {
                versions.add(event.policyVersion());
            }
            timeline.add(new TimelineEntry(
                    event.timestamp(),
                    event.eventType(),
                    event.decision(),
                    event.operationId(),
                    event.toolId(),
                    // matchedRule 字段承载的是原因码/说明，不含命令正文。
                    event.matchedRule(),
                    event.scope(),
                    event.waitMs(),
                    event.exitCode(),
                    event.durationMs(),
                    event.matchedRule() != null && !event.matchedRule().isBlank()));
        }

        long requests = counts.getOrDefault("requested", 0L);
        long merged = counts.getOrDefault("merged", 0L);
        long approved = counts.getOrDefault("approved", 0L);
        long denied = counts.getOrDefault("denied", 0L);
        long paused = counts.getOrDefault("approval_paused", 0L);
        long autoAllowed = counts.getOrDefault("auto_allowed", 0L)
                + counts.getOrDefault("full_auto_allowed", 0L);
        long reuse = counts.getOrDefault("grant_reused", 0L);

        Map<String, Long> effect = new LinkedHashMap<>();
        effect.put("requests", requests);
        effect.put("cards", requests + merged);
        effect.put("mergedRequests", merged);
        effect.put("approvals", approved);
        effect.put("denials", denied);
        effect.put("autoAllowed", autoAllowed);
        effect.put("pausedRequests", paused);
        effect.put("grantReuse", reuse);
        effect.put("distinctOperations", (long) operations.size());

        List<String> notes = new ArrayList<>();
        notes.add("样本范围：root=" + root + "，共 " + total + " 条事件，纳入回放 " + matched.size() + " 条");
        notes.add("策略版本：" + (versions.isEmpty() ? "未知" : String.join(",", versions))
                + (version.isEmpty() ? "（未按版本过滤）" : "（已按 " + version + " 过滤）"));
        notes.add("效果仅代表上述样本与策略版本，不得外推为全量历史结论");
        notes.add("回放不包含命令正文、结果摘要或凭据；只保留原因码与计数");
        if (!excluded.isEmpty()) {
            notes.add("已排除不可恢复样本：" + excluded);
        }

        return new ReplayResult(root, version, Map.copyOf(effect), Map.copyOf(decisions),
                List.copyOf(timeline), total, matched.size(), Map.copyOf(excluded), List.copyOf(notes));
    }

    /**
     * 合成矩阵回放：用于先验证统计口径正确，再对可取得的历史样本回放。
     * 同一 root 下按给定序列生成事件并返回量化结果。
     */
    public static ReplayResult replaySynthetic(List<ApprovalAuditEvent> synthetic, String rootExecutionId) {
        return replay(synthetic, rootExecutionId, null);
    }
}
