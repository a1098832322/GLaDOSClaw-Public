package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Lane 2 子代理召回（FR-DR-R04）。
 *
 * <p>触发条件（必须同时成立，缺一不跑）：</p>
 * <ol>
 *   <li>确定性意图检测认为用户在问过去/时间线/历史决策；</li>
 *   <li>Lane 1 没有强命中（无 trigger 命中、无相关晋升条目）。</li>
 * </ol>
 *
 * <p>约束：默认关闭；只读检索（仅读取记忆/主题/会话摘要快照，不写记忆、
 * 不调用控制面）；独立超时，失败/超时返回 null 绝不阻塞正常回复；
 * 结果附来源并按 recalled 语义注入（Message.provenance 标记）。</p>
 */
public class RecallEscalationService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.recall");

    /** 历史意图的确定性检测词表（零模型调用）。 */
    private static final Pattern RECALL_INTENT = Pattern.compile(
            "昨天|前天|上次|上回|之前|以前|当初|历史|记得|记录|讨论过|说过|决定过|约定|"
                    + "previously|last time|earlier|ago|remember|history|we (?:said|agreed|decided)|past",
            Pattern.CASE_INSENSITIVE);

    private final MemoryStore memoryStore;
    private final SessionManager sessions;
    private final LLMProvider provider;
    private final Supplier<String> modelSupplier;
    private final DreamingConfig.Lane2 config;
    private final ExecutorService executor;

    public RecallEscalationService(MemoryStore memoryStore, SessionManager sessions,
                                   LLMProvider provider, Supplier<String> modelSupplier,
                                   DreamingConfig.Lane2 config) {
        this.memoryStore = memoryStore;
        this.sessions = sessions;
        this.provider = provider;
        this.modelSupplier = modelSupplier;
        this.config = config == null ? new DreamingConfig.Lane2() : config;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "recall-lane2");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 判定是否触发并执行跨会话检索。
     *
     * @return 带来源的召回上下文文本；不触发/失败/超时返回 null（不阻塞）
     */
    public String maybeEscalate(String currentMessage) {
        return maybeEscalate(currentMessage, null);
    }

    /**
     * 判定是否触发并执行跨会话检索；团队隔离时按 {@code filter} 只注入当前 actor 可见的
     * 条目与会话摘要（验收报告 §4.1 P0：Lane 2 recall 同样不得跨用户召回）。
     */
    public String maybeEscalate(String currentMessage, MemoryRecallFilter filter) {
        if (config == null || !config.isEnabled()) return null;
        if (currentMessage == null || currentMessage.isBlank()) return null;
        if (filter != null && filter.failClosed()) return null;
        if (!hasRecallIntent(currentMessage)) {
            logger.debug("Lane 2 skipped: no recall intent");
            return null;
        }
        if (memoryStore.strongRecallHit(currentMessage, filter)) {
            logger.debug("Lane 2 skipped: Lane 1 strong hit");
            return null;
        }
        try {
            Future<String> future = executor.submit(() -> runSubagentRetrieval(currentMessage, filter));
            String result = future.get(config.getTimeoutMs(), TimeUnit.MILLISECONDS);
            if (StringUtils.isBlank(result)) {
                logger.info("Lane 2 returned empty result", Map.of());
                return null;
            }
            logger.info("Lane 2 recall completed", Map.of("chars", result.length()));
            return result;
        } catch (TimeoutException e) {
            logger.info("Lane 2 recall timed out; continuing without it", Map.of(
                    "timeout_ms", config.getTimeoutMs()));
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            logger.info("Lane 2 recall failed; continuing without it", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    /** 确定性意图检测：消息在问过去/时间线/历史决策。 */
    static boolean hasRecallIntent(String message) {
        return message != null && RECALL_INTENT.matcher(message).find();
    }

    /**
     * 只读子代理检索：构造跨会话只读快照（主题文件清单、晋升条目、会话摘要），
     * 单次有界 LLM 调用产出带来源的历史条目。不写记忆、不调用任何工具/控制面。
     */
    private String runSubagentRetrieval(String currentMessage, MemoryRecallFilter filter) {
        StringBuilder context = new StringBuilder();
        // 团队隔离下跳过跨用户全局聚合（主题文件）；只读快照只含当前 actor 可见内容
        if (filter == null) {
            context.append("## Topics（主题记忆，只读快照）\n");
            for (String topic : memoryStore.listTopics()) {
                context.append("- ").append(topic).append(": ")
                        .append(firstLine(memoryStore.readTopic(topic))).append('\n');
            }
        }
        context.append("\n## Promoted Memories（已晋升长期记忆，只读快照）\n");
        for (MemoryEntry entry : memoryStore.getEntries()) {
            if (!entry.isPromoted()) continue;
            if (filter != null && !filter.canSee(entry)) continue;
            context.append("- [").append(entry.getId()).append("] ")
                    .append(bounded(entry.getContent(), 200)).append('\n');
        }
        context.append("\n## Session Summaries（历史会话摘要，只读快照）\n");
        int added = 0;
        for (String key : sessions.getSessionKeys()) {
            if (added >= 20) break;
            if (filter != null && !filter.canSeeSession(key)) continue;
            String summary = sessions.getSummary(key);
            if (StringUtils.isBlank(summary)) continue;
            context.append("- [").append(key).append("] ")
                    .append(bounded(summary, 400)).append('\n');
            added++;
        }

        String prompt = "你是只读历史检索子代理。根据下面的只读快照，找出与用户问题相关的历史决策/事实，"
                + "每条一行，格式：- [来源sessionKey或条目ID] 内容（最多 " + config.getMaxResults()
                + " 条；没有相关内容时输出空）。只依据快照，不得编造，不得输出建议。\n\n"
                + "用户问题：" + bounded(currentMessage, 500) + "\n\n" + context;

        Map<String, Object> options = Map.of(
                "max_tokens", 800,
                "temperature", 0.1,
                "_usage_source", "memory",
                "_usage_origin", "RecallEscalationService.recall");
        LLMResponse response = provider.chat(
                List.of(Message.system("你是只读检索子代理，禁止写任何数据。"), Message.user(prompt)),
                null, resolveModel(), options);
        String content = response == null ? null : response.getContent();
        if (StringUtils.isBlank(content)) return null;
        return "## Recall Lane 2（跨会话历史检索；来源已标注；此内容按已召回语义处理）\n\n"
                + bounded(content.trim(), 2000);
    }

    private String resolveModel() {
        if (config.getModel() != null && !config.getModel().isBlank()) return config.getModel();
        String supplied = modelSupplier == null ? null : modelSupplier.get();
        return supplied == null ? "" : supplied;
    }

    private static String firstLine(String content) {
        if (StringUtils.isBlank(content)) return "";
        for (String line : content.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                return bounded(trimmed, 120);
            }
        }
        return "";
    }

    private static String bounded(String value, int maxChars) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ');
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "…";
    }
}
