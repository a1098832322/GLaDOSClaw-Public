package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * MidTurn 压缩：在一个 turn 内部的工具循环把上下文撑到模型窗口上限时，
 * 把旧消息摘要化并就地重建「本轮请求上下文」。
 *
 * <p>与 PreTurn 的关键区别：这里<b>不改写 session 历史</b>。{@code ReActExecutor} 的
 * {@code messages} 里含有本轮尚未持久化的 assistant(tool_calls) 与 tool 结果，直接调用
 * {@code applySummaryIfUnchangedOutcome} 会截断 session 历史并破坏配对（网关会报
 * "No tool output found for function call ..."），也会和主链路的写锁产生 revision 冲突。
 * 因此这里只做三步：</p>
 *
 * <ol>
 *   <li>按预算从新到旧保留消息，system 与最新一条强制保留（与 {@link ContextBudgetPlanner} 同口径）；</li>
 *   <li>用 {@link ToolCallPairing#repair(List)} 修复裁剪后的 tool_calls / tool 结果配对；</li>
 *   <li>对被裁掉的旧消息生成一段摘要，追加到 system 提示词末尾（仅本次请求生效）。</li>
 * </ol>
 *
 * <p>摘要失败、被裁消息无可摘要内容、用户中断时一律降级为「只裁剪不摘要」——
 * 至少不会把必然 400 的请求发给 Provider。整个过程只替换调用方传入的可变列表内容，
 * 不产生任何持久化副作用。</p>
 */
public final class MidTurnCompactor {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.midturn");

    /** 少于这个条数不做 turn 内压缩，避免把短对话误裁。 */
    private static final int MIN_MESSAGES = 4;
    /** 摘要注入 system 后预留的余量：窗口的 5%，最低 256 tokens。 */
    private static final int SUMMARY_HEADROOM_DIVISOR = 20;
    private static final int MIN_SUMMARY_HEADROOM = 256;
    private static final String SUMMARY_HEADER =
            "\n\n---\n\n[本轮上下文压缩摘要：以下旧消息已从请求中裁剪，仅对当前回复生效]\n";

    /**
     * @param messages          压缩后的请求上下文；{@code applied=false} 时为 {@code null}，调用方应沿用原列表
     * @param applied           是否真的重建了上下文（含「只裁剪」降级）
     * @param reason            NOT_NEEDED / APPLIED / TRIMMED_ONLY / SUMMARY_FAILED / CANCELLED
     * @param beforeTokens      压缩前估算 token
     * @param afterTokens       压缩后估算 token
     * @param droppedMessages   被裁掉的消息条数
     * @param summarizedMessages 实际进入摘要的消息条数
     */
    public record Result(List<Message> messages, boolean applied, String reason,
                         int beforeTokens, int afterTokens, int droppedMessages,
                         int summarizedMessages) {
        static Result skipped(int tokens) {
            return new Result(null, false, "NOT_NEEDED", tokens, tokens, 0, 0);
        }
    }

    private final SessionSummarizer summarizer;
    private final int contextWindow;
    private final int maxOutputTokens;
    private final int triggerPercentage;
    private final BooleanSupplier enabled;

    public MidTurnCompactor(SessionSummarizer summarizer, int contextWindow, int maxOutputTokens,
                            int triggerPercentage, BooleanSupplier enabled) {
        this.summarizer = summarizer;
        this.contextWindow = Math.max(1, contextWindow);
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
        this.triggerPercentage = Math.max(1, Math.min(100, triggerPercentage));
        this.enabled = enabled == null ? () -> true : enabled;
    }

    /** 轻量预检：只遍历一次消息，不调用模型、不修改入参。 */
    public boolean needsCompaction(List<Message> messages) {
        if (!enabled.getAsBoolean()) return false;
        if (messages == null || messages.size() < MIN_MESSAGES) return false;
        return estimate(messages) > threshold();
    }

    /**
     * 必要时压缩并返回新的请求上下文。调用方负责把返回的列表原地写回 {@code messages}。
     *
     * @param token     本轮取消令牌；已取消时直接跳过，摘要请求也会随取消被定向中止
     * @param eventSink 可空的 SSE 事件出口（非流式路径传 {@code null}）
     */
    public Result compactIfNeeded(List<Message> messages, CancellationToken token,
                                  Consumer<StreamEvent> eventSink) {
        if (!needsCompaction(messages)) {
            return Result.skipped(messages == null ? 0 : estimate(messages));
        }
        if (token != null && token.isCancelled()) {
            return new Result(null, false, "CANCELLED", estimate(messages), estimate(messages), 0, 0);
        }

        int before = estimate(messages);
        long startedAt = System.currentTimeMillis();
        Map<String, Object> startMeta = new LinkedHashMap<>();
        startMeta.put("tokens", before);
        startMeta.put("contextWindow", contextWindow);
        startMeta.put("threshold", threshold());
        startMeta.put("beforeMessages", messages.size());
        startMeta.put("stage", "MID_TURN");
        emit(eventSink, "STARTED", String.format(
                "本轮上下文接近窗口上限（%s / %s tokens），正在压缩旧消息…",
                formatTokens(before), formatTokens(contextWindow)), startMeta);

        List<Message> dropped = new ArrayList<>();
        List<Message> repaired = ToolCallPairing.repair(trim(messages, dropped));

        String summary = null;
        int summarizedMessages = 0;
        String reason = "TRIMMED_ONLY";
        if (!dropped.isEmpty() && (token == null || !token.isCancelled())) {
            try {
                SessionSummarizer.MidTurnSummary attempt =
                        summarizer.summarizeForMidTurn(dropped, null, token);
                if (attempt != null && StringUtils.isNotBlank(attempt.text())) {
                    summary = attempt.text();
                    summarizedMessages = attempt.sourceMessages();
                    reason = "APPLIED";
                }
            } catch (RuntimeException failure) {
                logger.warn("MidTurn summary generation failed, falling back to trimming", Map.of(
                        "error", failure.getMessage() == null
                                ? failure.getClass().getSimpleName() : failure.getMessage()));
                reason = "SUMMARY_FAILED";
            }
        }

        List<Message> rebuilt = summary == null
                ? new ArrayList<>(repaired)
                : injectSummary(repaired, summary);
        int after = estimate(rebuilt);
        long durationMs = System.currentTimeMillis() - startedAt;

        Map<String, Object> endMeta = new LinkedHashMap<>();
        endMeta.put("beforeTokens", before);
        endMeta.put("afterTokens", after);
        endMeta.put("beforeMessages", messages.size());
        endMeta.put("afterMessages", rebuilt.size());
        endMeta.put("keptMessages", rebuilt.size());
        endMeta.put("durationMs", durationMs);
        endMeta.put("reason", reason);
        endMeta.put("message", "");
        endMeta.put("stage", "MID_TURN");
        emit(eventSink, "COMPLETED", String.format(
                "本轮上下文已压缩：%s → %s tokens（裁剪 %d 条%s，耗时 %.1fs）",
                formatTokens(before), formatTokens(after), dropped.size(),
                summary == null ? "，摘要未生成" : "，已生成摘要", durationMs / 1000.0), endMeta);

        logger.info("MidTurn compaction finished", Map.of(
                "reason", reason,
                "before_tokens", before,
                "after_tokens", after,
                "dropped_messages", dropped.size(),
                "summarized_messages", summarizedMessages,
                "duration_ms", durationMs));
        return new Result(rebuilt, true, reason, before, after,
                dropped.size(), summarizedMessages);
    }

    /**
     * 从新到旧按预算保留消息。system 与最新一条强制保留——前者承载身份与工具说明，
     * 后者是本轮最新的工具结果/用户输入，丢掉任何一个都会让模型失去当前任务。
     */
    private List<Message> trim(List<Message> source, List<Message> dropped) {
        int reservedOutput = Math.min(maxOutputTokens, Math.max(1, contextWindow / 2));
        int inputBudget = Math.max(1, contextWindow - reservedOutput);
        int headroom = Math.max(MIN_SUMMARY_HEADROOM, contextWindow / SUMMARY_HEADROOM_DIVISOR);
        int target = Math.max(1, inputBudget - headroom);

        List<Message> kept = new ArrayList<>();
        int used = 0;
        for (int i = source.size() - 1; i >= 0; i--) {
            Message message = source.get(i);
            int tokens = ContextBudgetPlanner.estimateTokens(message);
            boolean mandatory = "system".equals(message.getRole()) || i == source.size() - 1;
            if (mandatory || used + tokens <= target) {
                kept.add(message);
                used += tokens;
            } else {
                dropped.add(message);
            }
        }
        Collections.reverse(kept);
        Collections.reverse(dropped); // 摘要输入保持时间顺序
        return kept;
    }

    /** 摘要追加到 system 副本上，避免修改原消息对象（会话历史与快照仍引用它）。 */
    private static List<Message> injectSummary(List<Message> repaired, String summary) {
        List<Message> rebuilt = new ArrayList<>(repaired);
        String block = SUMMARY_HEADER + summary;
        for (int i = 0; i < rebuilt.size(); i++) {
            Message original = rebuilt.get(i);
            if ("system".equals(original.getRole())) {
                String content = original.getContent() == null ? "" : original.getContent();
                rebuilt.set(i, new Message("system", content + block));
                return rebuilt;
            }
        }
        rebuilt.add(0, Message.system(block.trim()));
        return rebuilt;
    }

    private int threshold() {
        return (int) ((long) contextWindow * triggerPercentage / 100);
    }

    private static int estimate(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            Message.TokenUsage usage = message == null ? null : message.getTokenUsage();
            if (usage != null && usage.getPromptTokens() > 0) {
                long total = (long) usage.getPromptTokens()
                        + messages.subList(i, messages.size()).stream()
                        .mapToLong(ContextBudgetPlanner::estimateTokens).sum();
                return (int) Math.min(Integer.MAX_VALUE, total);
            }
        }
        int total = 0;
        for (Message message : messages) total += ContextBudgetPlanner.estimateTokens(message);
        return total;
    }

    private static String formatTokens(int tokens) {
        return tokens >= 10_000 ? String.format(Locale.ROOT, "%.1fk", tokens / 1000.0)
                : Integer.toString(tokens);
    }

    private static void emit(Consumer<StreamEvent> sink, String phase, String label,
                             Map<String, Object> metadata) {
        if (sink == null) return;
        try {
            sink.accept(StreamEvent.compaction(phase, label, metadata));
        } catch (RuntimeException failure) {
            logger.warn("MidTurn compaction event failed to emit", Map.of(
                    "phase", phase,
                    "error", failure.getMessage() == null
                            ? failure.getClass().getSimpleName() : failure.getMessage()));
        }
    }
}
