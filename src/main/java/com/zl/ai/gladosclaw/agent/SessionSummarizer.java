package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ProviderLogSanitizer;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.TurnDigest;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.zl.ai.gladosclaw.agent.AgentConstants.*;

/**
 * 会话摘要器，负责管理会话摘要和历史记录压缩。
 * 
 * 核心功能：
 * - 监控会话历史长度，自动触发摘要
 * - 生成会话摘要以压缩上下文
 * - 支持批量摘要和分批处理
 * - 保留最近消息，删除已摘要的历史
 * 
 * 触发条件：
 * - Token 数量超过上下文窗口的一定比例（SUMMARIZE_TOKEN_PERCENTAGE）
 * 
 * 摘要策略：
 * 1. 保留最近的 N 条消息（RECENT_MESSAGES_TO_KEEP）
 * 2. 对较早的消息生成摘要
 * 3. 如果消息量大，采用分批摘要策略
 * 4. 合并多个批次的摘要为最终摘要
 * 5. 删除已摘要的历史，只保留摘要和最近消息
 * 
 * 并发处理：
 * - 摘要操作在后台线程异步执行
 * - 使用 ConcurrentHashMap.newKeySet() 防止同一会话重复摘要
 * - 守护线程模式，不阻塞主程序退出
 * 
 * 性能优化：
 * - 过滤无效消息（非 user/assistant 角色）
 * - 跳过超长消息（超过上下文窗口一半）
 * - 分批处理大量消息，避免单次摘要过长
 */
public class SessionSummarizer {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.summarizer");
    
    private static final String ROLE_USER = "user";                // 用户角色
    private static final String ROLE_ASSISTANT = "assistant";      // 助手角色
    
    private static final String SUMMARY_INSTRUCTION =
        "Preserve the core context and key points of this conversation segment.\n"
        + "Provenance rule: any sentence that merely restates knowledge the assistant already recalled "
        + "from long-term memory (rather than a NEW fact provided in this conversation) MUST be prefixed "
        + "with the marker \"[recalled]\". Facts newly provided by the user stay unmarked.\n";
    private static final String EXISTING_CONTEXT_PREFIX = "Existing context: ";
    private static final String CONVERSATION_HEADER = "\nCONVERSATION:\n";
    private static final String ROLE_SEPARATOR = ": ";
    private static final String MESSAGE_SEPARATOR = "\n";
    
    private static final String MERGE_SUMMARY_TEMPLATE = 
        "Merge these two conversation summaries into one cohesive summary:\n\n1: %s\n\n2: %s";
    
    private static final String OPTION_MAX_TOKENS = "max_tokens";      // 最大 Token 数配置项
    private static final String OPTION_TEMPERATURE = "temperature";    // 温度参数配置项
    
    private static final int MAX_MESSAGE_TOKEN_DIVISOR = 2;  // 单条消息最大 Token 数为上下文窗口的 1/2
    /** 摘要完成后至少新增若干条消息，再允许普通阈值再次触发，避免短间隔重复摘要。 */
    private static final int MIN_MESSAGES_AFTER_SUMMARY = 8;
    /** 接近上下文上限时提高触发优先级；摘要水位仍会限制无进展的重复调用。 */
    private static final int URGENT_TOKEN_PERCENTAGE = 85;
    private static final int SUMMARY_WORKER_COUNT = 2;
    private static final int SUMMARY_QUEUE_CAPACITY = 64;
    private static final AtomicInteger SUMMARY_THREAD_SEQUENCE = new AtomicInteger();
    /** 同步压缩默认超时：摘要模型实测单次 37–45s，留出重试与慢响应余量。 */
    private static final int DEFAULT_COMPACTION_TIMEOUT_SECONDS = 120;
    /** 压缩失败后 revision / 锁冲突的重试次数（不含首次）。 */
    private static final int COMPACTION_RETRIES = 1;
    /**
     * 摘要请求本身超窗时「删最旧再试」的次数上限（对齐 Codex compact.rs §3.5）。
     * 每次删掉待摘要消息里最旧的一条，直到请求塞得进窗口或只剩一条。
     */
    private static final int SUMMARY_OVERFLOW_RETRIES = 8;
    /** 摘要请求输入预算留给输出的余量：窗口的 10% 不用于 prompt，避免输出阶段被截断。 */
    private static final int SUMMARY_HEADROOM_PERCENT = 10;
    /** 已有摘要最多允许占输入预算的比例，防止旧摘要把新批次挤出窗口。 */
    private static final int EXISTING_SUMMARY_BUDGET_DIVISOR = 4;

    private final SessionManager sessions;      // 会话管理器
    private final LLMProvider provider;         // LLM 提供商
    private final String model;                 // 使用的模型
    private final int contextWindow;            // 上下文窗口大小
    private volatile int tokenPercentage;
    private volatile int retainCount;
    private volatile int compactionTimeoutSeconds = DEFAULT_COMPACTION_TIMEOUT_SECONDS;
    /**
     * sync 模式下才启用「真实 usage 优先」的阈值；默认 false 保持旧字符估算口径，
     * 由 ProviderManager 按 {@code compressionMode} 显式开启（团队/子代理自己的
     * summarizer 因此不会被意外改变行为）。
     */
    private volatile boolean syncCompression = false;
    private volatile String compressionIntensity;
    private final Set<String> summarizing;      // 正在摘要的会话集合（防重复）
    /**
     * 同步压缩的 in-flight 任务。与 {@link #summarizing} 的 "skip" 语义不同：
     * 同一会话的第二个调用者必须 join 同一份结果，否则会用压缩前的历史继续采样。
     */
    private final Map<String, CompletableFuture<CompactionResult>> inFlight = new ConcurrentHashMap<>();
    /**
     * 同步压缩正在使用的摘要请求 runId（sessionKey → runId）。用户中断或整体超时时用它
     * 定向取消在途的 HTTP 摘要请求，而不是让摘要线程一直占着线程池到 Provider 自己超时。
     */
    private final Map<String, String> compactionRunIds = new ConcurrentHashMap<>();
    /** 摘要线程绑定的 runId：{@link #createSummaryOptions()} 读它注入 options。 */
    private final ThreadLocal<String> currentCompactionRunId = new ThreadLocal<>();
    /** 上次成功摘要后的历史水位，避免同一会话在 Token 持续超阈值时逐轮重复摘要。 */
    private final Map<String, SummaryWatermark> summaryWatermarks;
    private final ExecutorService summaryExecutor;
    private final MemoryStore memoryStore;      // 记忆存储，用于写入结构化记忆
    private final MemoryEvolver memoryEvolver;  // 记忆进化引擎，用于从摘要中提炼记忆
    
    /**
     * 构造会话摘要器。
     * 
     * @param sessions 会话管理器
     * @param provider LLM 提供商
     * @param model 使用的模型
     * @param contextWindow 上下文窗口大小
     * @param memoryStore 记忆存储（用于摘要完成后写入结构化记忆）
     * @param memoryEvolver 记忆进化引擎（用于从摘要中提炼结构化记忆）
     */
    public SessionSummarizer(SessionManager sessions, LLMProvider provider, 
                            String model, int contextWindow, MemoryStore memoryStore,
                            MemoryEvolver memoryEvolver) {
        this(sessions, provider, model, contextWindow, memoryStore, memoryEvolver,
                AgentConfig.DEFAULT_COMPRESS_RETAIN_COUNT, DEFAULT_COMPRESSION_INTENSITY,
                SUMMARIZE_TOKEN_PERCENTAGE);
    }

    public SessionSummarizer(SessionManager sessions, LLMProvider provider,
                             String model, int contextWindow, MemoryStore memoryStore,
                             MemoryEvolver memoryEvolver, int retainCount,
                             String compressionIntensity, int tokenPercentage) {
        this.sessions = sessions;
        this.provider = provider;
        this.model = model;
        this.contextWindow = contextWindow;
        configureCompressionPolicy(retainCount, compressionIntensity);
        configureThresholds(tokenPercentage);
        this.memoryStore = memoryStore;
        this.memoryEvolver = memoryEvolver;
        this.summarizing = ConcurrentHashMap.newKeySet();
        this.summaryWatermarks = new ConcurrentHashMap<>();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable,
                    "session-summarizer-" + SUMMARY_THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.summaryExecutor = new ThreadPoolExecutor(
                SUMMARY_WORKER_COUNT, SUMMARY_WORKER_COUNT, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(SUMMARY_QUEUE_CAPACITY), threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 触发同步压缩的来源。 */
    public enum Trigger {
        /** 本轮采样之前，由阈值触发（对齐 Codex 的 PreTurn）。 */
        PRE_TURN,
        /** 用户在界面上手动点击「压缩对话上下文」，跳过阈值检查。 */
        MANUAL
    }

    /**
     * 一次同步压缩的结果。
     *
     * @param applied       是否真的写入了摘要并截断了历史
     * @param reason        NOT_NEEDED / APPLIED / EMPTY_HISTORY / EMPTY_SUMMARY /
     *                      SUMMARY_OVERFLOW / CANCELLED / TIMEOUT / REVISION_CONFLICT /
     *                      PERSIST_* / FAILED / JOINED
     * @param beforeTokens  压缩前的上下文 Token（真实 usage 优先）
     * @param afterTokens   压缩后的上下文 Token 估算
     * @param beforeMessages 压缩前历史条数
     * @param afterMessages  压缩后历史条数
     * @param durationMs    耗时
     * @param errorMessage  失败原因（成功时为 null）
     */
    public record CompactionResult(boolean applied, String reason,
                                   int beforeTokens, int afterTokens,
                                   int beforeMessages, int afterMessages,
                                   long durationMs, String errorMessage) {
        public static CompactionResult skipped(String reason, int tokens, int messages, long startedAt) {
            return new CompactionResult(false, reason, tokens, tokens, messages, messages,
                    System.currentTimeMillis() - startedAt, null);
        }

        public static CompactionResult failed(String reason, String message, int tokens, int messages,
                                              long startedAt) {
            return new CompactionResult(false, reason, tokens, tokens, messages, messages,
                    System.currentTimeMillis() - startedAt, message);
        }
    }

    /** 同步压缩整体超时（秒）热更新入口。 */
    public void configureTimeoutSeconds(int seconds) {
        this.compactionTimeoutSeconds = seconds > 0 ? seconds : DEFAULT_COMPACTION_TIMEOUT_SECONDS;
    }

    /** 压缩调度模式热更新入口：{@code false} 时完全回到改造前的异步字符估算行为。 */
    public void configureMode(boolean syncCompression) {
        this.syncCompression = syncCompression;
    }

    /**
     * 压缩前的轻量探测：只遍历历史，不调用模型。
     *
     * <p>调用方据此决定是否发 {@code COMPACTION/STARTED}——未达阈值时不应打扰用户。</p>
     *
     * @param threshold 当前配置的 Token 阈值（contextWindow × compressTokenPercentage）
     */
    public record CompactionProbe(boolean shouldCompact, String reason, int tokens,
                                  int contextWindow, int threshold, int messages) {}

    public CompactionProbe probe(String sessionKey, Trigger trigger) {
        List<Message> history = sessions.getHistory(sessionKey);
        int tokens = contextTokens(history, sessionKey);
        int threshold = (int) ((long) Math.max(0, contextWindow)
                * Math.max(1, Math.min(100, tokenPercentage)) / 100);
        boolean should = trigger == Trigger.MANUAL
                ? history.size() >= 4
                : shouldSummarize(history, sessionKey);
        String reason = !should
                ? (trigger == Trigger.MANUAL ? "TOO_SHORT" : "NOT_NEEDED")
                : (trigger == Trigger.MANUAL ? "MANUAL" : "THRESHOLD");
        return new CompactionProbe(should, reason, tokens, contextWindow, threshold, history.size());
    }

    /**
     * 同步压缩：调用线程会阻塞到摘要生成并写回（或失败降级）为止。
     *
     * <p>与 Codex 的 {@code run_inline_auto_compact_task} 一样，压缩是 turn 内的一个
     * step 而不是后台任务。同一会话的并发调用 join 同一个 in-flight future——不能像
     * 异步路径那样 "已在摘要中就直接跳过"，否则第二个调用者会拿着旧历史去采样。</p>
     *
     * <p>失败一律降级：不抛异常、不改动历史，由调用方继续本轮。</p>
     */
    public CompactionResult compactBlocking(String sessionKey, Trigger trigger) {
        return compactBlocking(sessionKey, trigger, null);
    }

    public CompactionResult compactBlocking(String sessionKey, Trigger trigger,
                                            CancellationToken cancellationToken) {
        long startedAt = System.currentTimeMillis();
        CompletableFuture<CompactionResult> created = new CompletableFuture<>();
        CompletableFuture<CompactionResult> existing = inFlight.putIfAbsent(sessionKey, created);
        if (existing != null) {
            logger.info("Joining in-flight compaction", Map.of(
                    "session_key", sessionKey, "trigger", String.valueOf(trigger)));
            try {
                return existing.get(compactionTimeoutSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                cancelInFlightSummary(sessionKey, "join_timeout");
                return CompactionResult.failed("TIMEOUT", "等待正在进行的压缩超时", 0, 0, startedAt);
            } catch (CancellationException e) {
                return CompactionResult.failed("CANCELLED", "压缩已取消", 0, 0, startedAt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return CompactionResult.failed("INTERRUPTED", "压缩等待被中断", 0, 0, startedAt);
            } catch (ExecutionException e) {
                return CompactionResult.failed("FAILED", String.valueOf(e.getCause()), 0, 0, startedAt);
            }
        }

        CompactionResult result = null;
        try {
            AtomicBoolean aborted = new AtomicBoolean(false);
            Supplier<CompactionResult> work = () -> {
                try {
                    return doCompact(sessionKey, trigger, cancellationToken, aborted, startedAt);
                } catch (Exception e) {
                    logger.error("Sync compaction failed", Map.of(
                            "session_key", sessionKey,
                            "trigger", String.valueOf(trigger),
                            "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    return CompactionResult.failed("FAILED",
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                            0, 0, startedAt);
                }
            };
            CompletableFuture<CompactionResult> future;
            try {
                future = CompletableFuture.supplyAsync(work, summaryExecutor);
            } catch (RejectedExecutionException e) {
                // 队列满时不丢掉本次压缩：调用线程自己跑（反正它本来就在等）。
                logger.warn("Compaction queue full, running inline", Map.of("session_key", sessionKey));
                future = CompletableFuture.completedFuture(work.get());
            }
            try {
                result = future.get(compactionTimeoutSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                aborted.set(true); // 迟到的结果不得再写回历史
                cancelInFlightSummary(sessionKey, "timeout");
                result = CompactionResult.failed("TIMEOUT",
                        "压缩超过 " + compactionTimeoutSeconds + " 秒，本轮继续使用原历史", 0, 0, startedAt);
                logger.warn("Sync compaction timed out", Map.of(
                        "session_key", sessionKey, "timeout_seconds", compactionTimeoutSeconds));
            } catch (CancellationException e) {
                aborted.set(true);
                cancelInFlightSummary(sessionKey, "cancelled");
                result = CompactionResult.failed("CANCELLED", "压缩已取消", 0, 0, startedAt);
            } catch (InterruptedException e) {
                aborted.set(true);
                cancelInFlightSummary(sessionKey, "interrupted");
                Thread.currentThread().interrupt();
                result = CompactionResult.failed("INTERRUPTED", "压缩等待被中断", 0, 0, startedAt);
            } catch (ExecutionException e) {
                result = CompactionResult.failed("FAILED", String.valueOf(e.getCause()), 0, 0, startedAt);
            }
        } finally {
            // 先 complete 再 remove：期间到达的 joiner 拿到已完成的结果，不会另起一次压缩。
            created.complete(result == null
                    ? CompactionResult.failed("FAILED", "压缩结果缺失", 0, 0, startedAt) : result);
            inFlight.remove(sessionKey, created);
        }
        return result;
    }

    /**
     * 真正的压缩流程，运行在摘要线程池里（或队列满时的调用线程）。
     *
     * <p>每次压缩绑定一个独立 runId：摘要请求带上它之后，用户中断 / 整体超时就能通过
     * {@link LLMProvider.Cancellable#cancel(String)} 定向中止在途 HTTP 请求。</p>
     */
    private CompactionResult doCompact(String sessionKey, Trigger trigger,
                                       CancellationToken cancellationToken, AtomicBoolean aborted,
                                       long startedAt) {
        String runId = "compaction-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        compactionRunIds.put(sessionKey, runId);
        currentCompactionRunId.set(runId);
        CancellationToken.Registration registration = cancellationToken == null
                ? () -> { }
                : cancellationToken.onCancel(() -> cancelSummaryRequest(runId, "user_abort"));
        try {
            return doCompactInner(sessionKey, trigger, cancellationToken, aborted, startedAt);
        } finally {
            registration.close();
            currentCompactionRunId.remove();
            compactionRunIds.remove(sessionKey, runId);
        }
    }

    private void cancelInFlightSummary(String sessionKey, String origin) {
        String runId = compactionRunIds.get(sessionKey);
        if (runId != null) cancelSummaryRequest(runId, origin);
    }

    private void cancelSummaryRequest(String runId, String origin) {
        if (runId == null) return;
        if (provider instanceof LLMProvider.Cancellable cancellable) {
            boolean cancelled = cancellable.cancel(runId);
            logger.info("Compaction summary request cancellation requested", Map.of(
                    "run_id", runId, "origin", origin, "cancelled", cancelled));
        }
    }

    private CompactionResult doCompactInner(String sessionKey, Trigger trigger,
                                            CancellationToken cancellationToken, AtomicBoolean aborted,
                                            long startedAt) {
        List<Message> history = sessions.getHistory(sessionKey);
        int beforeMessages = history.size();
        int beforeTokens = contextTokens(history, sessionKey);
        if (isCancelled(cancellationToken, aborted)) {
            return CompactionResult.failed("CANCELLED", "本轮已取消", beforeTokens, beforeMessages, startedAt);
        }
        if (trigger != Trigger.MANUAL && !shouldSummarize(history, sessionKey)) {
            return CompactionResult.skipped("NOT_NEEDED", beforeTokens, beforeMessages, startedAt);
        }
        if (history.size() < 4) {
            return CompactionResult.skipped("EMPTY_HISTORY", beforeTokens, beforeMessages, startedAt);
        }

        for (int attempt = 0; attempt <= COMPACTION_RETRIES; attempt++) {
            if (isCancelled(cancellationToken, aborted)) {
                return CompactionResult.failed("CANCELLED", "本轮已取消", beforeTokens, beforeMessages, startedAt);
            }
            history = sessions.getHistory(sessionKey);
            long revision = sessions.getRevision(sessionKey);
            List<Message> toSummarize = history.size() > retainCount
                    ? new ArrayList<>(history.subList(0, history.size() - retainCount))
                    : new ArrayList<>(history);
            List<Message> validMessages = filterValidMessages(toSummarize);
            if (validMessages.isEmpty()) {
                return CompactionResult.skipped("EMPTY_HISTORY", beforeTokens, beforeMessages, startedAt);
            }

            SummaryAttempt summaryAttempt = generateSummaryShrinking(validMessages,
                    sessions.getSummary(sessionKey), sessionKey);
            if (summaryAttempt.overflowExhausted()) {
                return CompactionResult.failed("SUMMARY_OVERFLOW",
                        String.format("摘要请求自身超出模型窗口（已丢弃 %d 条最旧历史仍无法生成），本轮继续使用原历史",
                                summaryAttempt.droppedMessages()),
                        beforeTokens, beforeMessages, startedAt);
            }
            String summary = summaryAttempt.summary();
            if (StringUtils.isBlank(summary)) {
                return CompactionResult.failed("EMPTY_SUMMARY", "摘要模型未返回内容，本轮继续使用原历史",
                        beforeTokens, beforeMessages, startedAt);
            }
            if (isCancelled(cancellationToken, aborted)) {
                return CompactionResult.failed("CANCELLED", "本轮已取消", beforeTokens, beforeMessages, startedAt);
            }

            SessionManager.SaveOutcome outcome = sessions.applySummaryIfUnchangedOutcome(
                    sessionKey, revision, summary, retainCount);
            if (outcome.isSaved()) {
                List<Message> after = sessions.getHistory(sessionKey);
                int afterTokens = contextTokens(after, sessionKey);
                summaryWatermarks.put(sessionKey, new SummaryWatermark(
                        after.size(), estimateTokens(after), System.currentTimeMillis()));
                writeSummaryMemoryCandidate(sessionKey, summary);
                logger.info("Sync session compaction applied", Map.of(
                        "session_key", sessionKey,
                        "trigger", String.valueOf(trigger),
                        "before_messages", beforeMessages,
                        "after_messages", after.size(),
                        "before_tokens", beforeTokens,
                        "after_tokens", afterTokens,
                        "revision", revision,
                        "dropped_overflow_messages", summaryAttempt.droppedMessages(),
                        "attempt", attempt));
                return new CompactionResult(true, "APPLIED", beforeTokens, afterTokens,
                        beforeMessages, after.size(), System.currentTimeMillis() - startedAt, null);
            }
            if (outcome.isRetryable() && attempt < COMPACTION_RETRIES) {
                logger.info("Compaction retrying after concurrent session write", Map.of(
                        "session_key", sessionKey, "outcome", outcome.name(), "attempt", attempt));
                continue;
            }
            if (outcome == SessionManager.SaveOutcome.REVISION_MISMATCH) {
                return CompactionResult.failed("REVISION_CONFLICT", "会话在压缩期间被其他操作修改，本轮继续使用原历史",
                        beforeTokens, beforeMessages, startedAt);
            }
            logger.error("Sync compaction could not persist summary", Map.of(
                    "session_key", sessionKey, "outcome", outcome.name()));
            return CompactionResult.failed("PERSIST_" + outcome.name(), "摘要写入失败，本轮继续使用原历史",
                    beforeTokens, beforeMessages, startedAt);
        }
        return CompactionResult.failed("REVISION_CONFLICT", "会话在压缩期间被反复修改",
                beforeTokens, beforeMessages, startedAt);
    }

    private static boolean isCancelled(CancellationToken cancellationToken, AtomicBoolean aborted) {
        return aborted.get() || (cancellationToken != null && cancellationToken.isCancelled());
    }

    /**
     * 估计当前上下文 Token：优先使用最近一次 Provider 真实 usage。
     *
     * <p>最后一次 assistant 消息的 {@code promptTokens} 就是「生成它时送进模型的上下文」，
     * 因此当前上下文 ≈ 该值 + 此后新增消息（含这条 assistant 自身）的估算。</p>
     *
     * <p><b>压缩边界</b>：压缩后历史里被保留的消息仍带着压缩前的大 promptTokens，
     * 若直接复用会把 15k 的上下文误判成 80k 并立刻再次压缩。所以只扫描最后一次压缩
     * 之后产生的消息；进程重启且已有摘要时无法判断边界，退化为纯字符估算。</p>
     */
    int contextTokens(List<Message> history, String sessionKey) {
        String existingSummary = sessionKey == null ? "" : sessions.getSummary(sessionKey);
        int summaryTokens = StringUtils.isBlank(existingSummary) ? 0 : StringUtils.estimateTokens(existingSummary);
        if (history == null || history.isEmpty()) return summaryTokens;
        SummaryWatermark watermark = summaryWatermarks.get(sessionKey);
        boolean boundaryUnknown = watermark == null
                && StringUtils.isNotBlank(existingSummary);
        if (boundaryUnknown) return estimateTokens(history) + summaryTokens;
        long boundary = watermark == null ? 0L : watermark.compactedAtMillis();
        for (int i = history.size() - 1; i >= 0; i--) {
            Message message = history.get(i);
            if (message.getCreatedAt() <= boundary) break;
            Message.TokenUsage usage = message.getTokenUsage();
            if (usage != null && usage.getPromptTokens() > 0) {
                return usage.getPromptTokens() + estimateTokens(history.subList(i, history.size()));
            }
        }
        return estimateTokens(history) + summaryTokens;
    }

    /**
     * 根据需要触发会话摘要。
     * 
     * 检查会话历史长度和 Token 数，如果超过阈值则启动异步摘要。
     * 
     * @param sessionKey 会话键
     */
    public void maybeSummarize(String sessionKey) {
        List<Message> history = sessions.getHistory(sessionKey);

        if (!shouldSummarize(history, sessionKey)) {
            return;
        }

        startAsyncSummarize(sessionKey);
    }

    /**
     * 使用已有的结构化轮次摘要完成上下文压缩，避免再发起一次摘要模型调用。
     * 未达到原有压缩阈值时只保留当前历史，等后续轮次继续累积。
     */
    public void applyTurnDigest(String sessionKey, TurnDigest digest) {
        if (digest == null || digest.contextSummary() == null || digest.contextSummary().isBlank()) return;
        List<Message> history = sessions.getHistory(sessionKey);
        long revision = sessions.getRevision(sessionKey);
        if (!shouldSummarize(history, sessionKey)) return;
        var outcome = sessions.applySummaryIfUnchangedOutcome(sessionKey, revision,
                digest.contextSummary(), retainCount);
        if (outcome.isSaved()) {
            List<Message> afterSummary = sessions.getHistory(sessionKey);
            summaryWatermarks.put(sessionKey, new SummaryWatermark(
                    afterSummary.size(), estimateTokens(afterSummary), System.currentTimeMillis()));
            writeSummaryMemoryCandidate(sessionKey, digest.contextSummary());
            logger.info("Applied structured turn digest as session summary", Map.of(
                    "session_key", sessionKey,
                    "history_messages", history.size(),
                    "retained_messages", afterSummary.size()));
        } else if (outcome != SessionManager.SaveOutcome.REVISION_MISMATCH) {
            logger.warn("Failed to apply structured turn digest", Map.of(
                    "session_key", sessionKey,
                    "outcome", outcome.name()));
        }
    }

    /** 判断是否需要自动压缩。 */
    private boolean shouldSummarize(List<Message> history, String sessionKey) {
        // sync 模式下阈值用真实 usage 优先的上下文估算；async 回退模式保持旧字符估算口径。
        // 进度水位始终用字符估算，保持与水印同一口径。
        int tokenEstimate = estimateTokens(history);
        int contextTokenEstimate = syncCompression ? contextTokens(history, sessionKey) : tokenEstimate;
        boolean hasExistingSummary = StringUtils.isNotBlank(sessions.getSummary(sessionKey));
        boolean thresholdReached = shouldSummarizeHistory(history.size(), contextTokenEstimate, contextWindow,
                tokenPercentage, retainCount,
                hasExistingSummary);
        if (!thresholdReached || !hasExistingSummary) return thresholdReached;

        SummaryWatermark watermark = summaryWatermarks.get(sessionKey);
        if (watermark == null) {
            // 进程重启后没有内存水位：允许首次检查，但仍保留普通增量门槛。
            return history.size() > retainCount + MIN_MESSAGES_AFTER_SUMMARY
                    || contextTokenEstimate > (long) contextWindow * URGENT_TOKEN_PERCENTAGE / 100;
        }
        return hasSummaryProgress(history.size(), tokenEstimate, contextWindow,
                watermark.historySize(), watermark.tokenEstimate());
    }

    /**
     * 计算自动摘要是否应在当前历史上触发。
     *
     * <p>摘要完成后，普通阈值需要等待至少 {@value #MIN_MESSAGES_AFTER_SUMMARY} 条新消息，
     * 这样长消息导致 Token 阈值持续超标时不会每轮重复调用摘要模型；达到上下文 85% 时
     * 允许更早进入候选判断，具体是否再次执行还要看摘要后的历史水位是否有足够增长。</p>
     */
    static boolean shouldSummarizeHistory(int historySize, int tokenEstimate, int contextWindow,
                                          int tokenPercentage, int retainCount,
                                          boolean hasExistingSummary) {
        if (historySize <= 0 || contextWindow <= 0) return false;
        long configuredTokenThreshold = (long) contextWindow * Math.max(1, Math.min(100, tokenPercentage)) / 100;
        boolean tokenTrigger = tokenEstimate > configuredTokenThreshold;
        if (!tokenTrigger) return false;
        if (!hasExistingSummary) return true;

        long urgentTokenThreshold = (long) contextWindow * URGENT_TOKEN_PERCENTAGE / 100;
        if (tokenEstimate > urgentTokenThreshold) return true;
        return historySize > Math.max(1, retainCount) + MIN_MESSAGES_AFTER_SUMMARY;
    }

    static boolean hasSummaryProgress(int historySize, int tokenEstimate, int contextWindow,
                                      int watermarkHistorySize, int watermarkTokenEstimate) {
        int newMessages = historySize - watermarkHistorySize;
        int newTokens = tokenEstimate - watermarkTokenEstimate;
        long tokenGrowthThreshold = Math.max(1024L, (long) contextWindow * 10 / 100);
        long urgentGrowthThreshold = Math.max(1024L, (long) contextWindow * 5 / 100);
        return newMessages >= MIN_MESSAGES_AFTER_SUMMARY
                || newTokens >= tokenGrowthThreshold
                || (tokenEstimate > (long) contextWindow * URGENT_TOKEN_PERCENTAGE / 100
                    && newTokens >= urgentGrowthThreshold);
    }

    /** Updates the automatic Token threshold without affecting manual compression. */
    public void configureThresholds(int tokenPercentage) {
        this.tokenPercentage = Math.min(100, Math.max(1, tokenPercentage));
    }

    public void configureCompressionPolicy(int retainCount, String compressionIntensity) {
        this.retainCount = Math.max(1, retainCount);
        this.compressionIntensity = normalizeCompressionIntensity(compressionIntensity);
    }

    public void configureCompressionPolicy(int retainCount, String compressionIntensity,
                                           int tokenPercentage) {
        configureCompressionPolicy(retainCount, compressionIntensity);
        configureThresholds(tokenPercentage);
    }

    public int getRetainCount() {
        return retainCount;
    }

    public String getCompressionIntensity() {
        return compressionIntensity;
    }
    
    /**
     * 判断是否应该执行摘要。
     * 
     * @param history 会话历史
     * @return 需要摘要返回 true，否则返回 false
     */
    /**
     * 启动异步摘要任务。
     * 
     * @param sessionKey 会话键
     */
    public void startAsyncSummarize(String sessionKey) {
        if (!summarizing.add(sessionKey)) {
            return;  // 已经在摘要中，跳过
        }
        
        try {
            summaryExecutor.execute(() -> {
            try {
                summarize(sessionKey);
            } catch (Exception e) {
                String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                logger.error("Async summarize failed", Map.of(
                        "session_key", sessionKey,
                        "error", errorMsg));
            } finally {
                summarizing.remove(sessionKey);
            }
            });
        } catch (RejectedExecutionException e) {
            summarizing.remove(sessionKey);
            logger.warn("Async summarize queue is full", Map.of("session_key", sessionKey));
        }
    }

    /**
     * Stops accepting new work and invokes {@code onTerminated} after queued summaries finish.
     * A provider hot reload must not interrupt a summary that has already started.
     */
    public void shutdownGracefully(Runnable onTerminated) {
        summaryExecutor.shutdown();
        Thread waiter = new Thread(() -> {
            try {
                while (!summaryExecutor.awaitTermination(1, TimeUnit.DAYS)) {
                    // Keep waiting; this executor is bounded and provider calls have timeouts.
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                summarizing.clear();
                summaryWatermarks.clear();
                inFlight.values().forEach(f -> f.complete(
                        CompactionResult.failed("SHUTDOWN", "压缩组件已停止", 0, 0, System.currentTimeMillis())));
                inFlight.clear();
                if (onTerminated != null) onTerminated.run();
            }
        }, "session-summarizer-retirement");
        waiter.setDaemon(true);
        waiter.start();
    }

    /** Stops pending summary work during process shutdown. */
    public void shutdown() {
        summaryExecutor.shutdownNow();
        summarizing.clear();
        summaryWatermarks.clear();
        compactionRunIds.values().forEach(runId -> cancelSummaryRequest(runId, "shutdown"));
        compactionRunIds.clear();
        inFlight.values().forEach(f -> f.complete(
                CompactionResult.failed("SHUTDOWN", "压缩组件已停止", 0, 0, System.currentTimeMillis())));
        inFlight.clear();
    }
    
    /**
     * 摘要一个会话。
     * 
     * @param sessionKey 会话键
     */
    private void summarize(String sessionKey) {
        List<Message> history = sessions.getHistory(sessionKey);
        long historyRevision = sessions.getRevision(sessionKey);

        // 手动压缩最低 4 条消息即可触发（比自动压缩阈值宽松很多）
        if (history.size() < 4) {
            return;
        }

        // 如果消息数 <= 保留数，不做截断，但仍然生成摘要
        if (history.size() <= retainCount) {
            // 跳过截断，仅做摘要
            List<Message> validMessages = filterValidMessages(new ArrayList<>(history));
            if (validMessages.isEmpty()) return;
            String summary = generateSummaryShrinking(validMessages, null, sessionKey).summary();
            if (summary != null && !summary.isBlank()) {
                saveSummary(sessionKey, summary, history.size(), validMessages.size(), historyRevision);
            }
            return;
        }

        List<Message> toSummarize = extractMessagesToSummarize(history);
        List<Message> validMessages = filterValidMessages(toSummarize);
        
        if (validMessages.isEmpty()) {
            return;
        }
        
        String existingSummary = sessions.getSummary(sessionKey);
        String finalSummary = generateSummaryShrinking(validMessages, existingSummary, sessionKey).summary();

        if (StringUtils.isNotBlank(finalSummary)) {
            saveSummary(sessionKey, finalSummary, toSummarize.size(), validMessages.size(), historyRevision);
        }
    }
    
    /**
     * 提取需要摘要的消息。
     * 
     * @param history 完整会话历史
     * @return 需要摘要的消息列表
     */
    private List<Message> extractMessagesToSummarize(List<Message> history) {
        return new ArrayList<>(
            history.subList(0, history.size() - retainCount)
        );
    }
    
    /**
     * 过滤有效的消息。
     * 
     * 只保留 user 和 assistant 角色的消息，且 Token 数不超过上下文窗口的一半。
     * 
     * @param messages 原始消息列表
     * @return 过滤后的有效消息列表
     */
    private List<Message> filterValidMessages(List<Message> messages) {
        List<Message> validMessages = new ArrayList<>();
        int maxMessageTokens = contextWindow / MAX_MESSAGE_TOKEN_DIVISOR;
        
        for (Message message : messages) {
            if (isValidRole(message) && isWithinTokenLimit(message, maxMessageTokens)) {
                validMessages.add(message);
            }
        }
        
        return validMessages;
    }
    
    /**
     * 检查消息角色是否有效。
     * 
     * @param message 消息对象
     * @return 角色为 user 或 assistant 返回 true，否则返回 false
     */
    private boolean isValidRole(Message message) {
        String role = message.getRole();
        return ROLE_USER.equals(role) || ROLE_ASSISTANT.equals(role);
    }
    
    /**
     * 检查消息是否在 Token 限制内。
     * 
     * @param message 消息对象
     * @param maxTokens 最大 Token 数
     * @return 在限制内返回 true，否则返回 false
     */
    private boolean isWithinTokenLimit(Message message, int maxTokens) {
        int msgTokens = StringUtils.estimateTokens(message.getContent());
        return msgTokens <= maxTokens;
    }
    
    /**
     * 生成摘要。
     * 
     * 根据消息数量选择策略：
     * - 消息较少时：直接摘要
     * - 消息较多时：分批摘要后合并
     * 
     * @param validMessages 有效消息列表
     * @param existingSummary 现有摘要
     * @return 生成的摘要
     */
    private String generateSummary(List<Message> validMessages, String existingSummary) {
        if (validMessages.size() > BATCH_SUMMARIZE_THRESHOLD) {
            return generateBatchSummary(validMessages, existingSummary);
        } else {
            return summarizeBatch(validMessages, existingSummary);
        }
    }

    /** 摘要生成结果：{@code overflowExhausted} 表示「删到只剩一条仍塞不进窗口」。 */
    private record SummaryAttempt(String summary, boolean overflowExhausted, int droppedMessages) {
        static SummaryAttempt ok(String summary, int dropped) {
            return new SummaryAttempt(summary, false, dropped);
        }
        static SummaryAttempt exhausted(int dropped) {
            return new SummaryAttempt(null, true, dropped);
        }
    }

    /** 摘要请求被上游/前置预算判定为超窗，供「删最旧再试」循环识别。 */
    private static final class SummaryContextOverflow extends RuntimeException {
        SummaryContextOverflow(String message) {
            super(message);
        }
    }

    /**
     * 生成摘要，并在摘要请求自身超窗时按 Codex {@code compact.rs} 的做法重试：
     * 从待摘要消息的最旧端逐条删除，直到请求塞得进窗口或只剩一条。
     *
     * <p>压缩请求本身也要占用模型窗口；若一次失败就放弃，长会话会卡在「永远压不动」。
     * 被删掉的都是本来就要被摘要掉的历史，不写回、不影响保留段。旧摘要过大时先裁旧摘要，
     * 尽量少丢本轮新增的历史内容。</p>
     */
    SummaryAttempt generateSummaryShrinking(List<Message> validMessages, String existingSummary,
                                            String sessionKey) {
        List<Message> batch = new ArrayList<>(validMessages);
        String context = existingSummary;
        int dropped = 0;
        int retries = 0;
        boolean trimmedContext = false;
        while (!batch.isEmpty()) {
            try {
                return SummaryAttempt.ok(generateSummary(batch, context), dropped);
            } catch (SummaryContextOverflow overflow) {
                if (batch.size() <= 1 || retries >= SUMMARY_OVERFLOW_RETRIES) {
                    logger.warn("Compaction summary still exceeds context window after trimming", Map.of(
                            "session_key", sessionKey == null ? "" : sessionKey,
                            "remaining_messages", batch.size(),
                            "dropped_messages", dropped,
                            "input_budget", summaryInputBudget(),
                            "reason", String.valueOf(overflow.getMessage())));
                    return SummaryAttempt.exhausted(dropped);
                }
                if (!trimmedContext && StringUtils.isNotBlank(context)
                        && StringUtils.estimateTokens(context)
                                > summaryInputBudget() / EXISTING_SUMMARY_BUDGET_DIVISOR) {
                    context = truncateToTokens(context,
                            summaryInputBudget() / EXISTING_SUMMARY_BUDGET_DIVISOR);
                    trimmedContext = true;
                    logger.info("Compaction trimmed oversized existing summary before retry", Map.of(
                            "session_key", sessionKey == null ? "" : sessionKey,
                            "remaining_chars", context.length()));
                    continue;
                }
                batch.remove(0);
                dropped++;
                retries++;
                logger.info("Compaction summary prompt exceeded context window; removing oldest history item",
                        Map.of("session_key", sessionKey == null ? "" : sessionKey,
                                "remaining_messages", batch.size(),
                                "reason", String.valueOf(overflow.getMessage())));
            }
        }
        return SummaryAttempt.exhausted(dropped);
    }

    /** MidTurn 专用摘要结果：不读写 session 历史，只返回文本与参与摘要的消息条数。 */
    public record MidTurnSummary(String text, int sourceMessages) {}

    /**
     * MidTurn 压缩专用：对一段「本轮被预算裁剪掉的消息」生成摘要。
     *
     * <p>与 {@link #compactBlocking} 不同，这里不触碰 session 历史——本轮未持久化的
     * tool_calls / tool 结果还在 {@code ReActExecutor.messages} 里，写回历史会破坏配对。
     * 复用「删最旧再试」的摘要链路，并绑定独立 runId 以便用户中断时定向取消。</p>
     */
    public MidTurnSummary summarizeForMidTurn(List<Message> messages, String existingSummary,
                                              CancellationToken cancellationToken) {
        List<Message> valid = filterValidMessages(new ArrayList<>(messages));
        if (valid.isEmpty()) return new MidTurnSummary(null, 0);
        if (cancellationToken != null && cancellationToken.isCancelled()) {
            return new MidTurnSummary(null, 0);
        }
        String runId = "compaction-mid-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        currentCompactionRunId.set(runId);
        CancellationToken.Registration registration = cancellationToken == null
                ? () -> { }
                : cancellationToken.onCancel(() -> cancelSummaryRequest(runId, "midturn_abort"));
        try {
            SummaryAttempt attempt = generateSummaryShrinking(valid, existingSummary, null);
            String text = attempt.overflowExhausted() ? null : attempt.summary();
            return new MidTurnSummary(StringUtils.isBlank(text) ? null : text, valid.size());
        } finally {
            registration.close();
            currentCompactionRunId.remove();
        }
    }

    /** 摘要请求留给 prompt 的预算：窗口减去输出预留与固定余量。 */
    private int summaryInputBudget() {
        long headroom = (long) Math.max(0, contextWindow) * SUMMARY_HEADROOM_PERCENT / 100;
        long budget = (long) Math.max(0, contextWindow) - summaryMaxTokens() - headroom;
        return (int) Math.max(256, Math.min(Integer.MAX_VALUE, budget));
    }

    /**
     * 按估算 token 上限截断文本。{@code StringUtils.estimateTokens} 对 CJK 是 1 字符 1 token、
     * 对 ASCII 是 4 字符 1 token，因此按「1 字符 = 1 token」截断是任何文本都不会超预算的保守上界。
     */
    private static String truncateToTokens(String text, int maxTokens) {
        if (text == null || maxTokens <= 0) return "";
        return text.length() <= maxTokens ? text : text.substring(0, maxTokens);
    }

    /** 上游错误是否属于上下文超限（复用 Provider 侧统一的错误分类口径）。 */
    private static boolean isContextOverflow(Throwable failure) {
        Throwable cursor = failure;
        for (int depth = 0; cursor != null && depth < 6; depth++, cursor = cursor.getCause()) {
            String message = cursor.getMessage();
            if (message != null && ProviderLogSanitizer.CATEGORY_CONTEXT_LENGTH.equals(
                    ProviderLogSanitizer.errorCategory(message))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生成批量摘要。
     * 
     * 将消息分成两部分，分别摘要后合并。
     * 
     * @param validMessages 有效消息列表
     * @param existingSummary 现有摘要
     * @return 合并后的摘要
     */
    private String generateBatchSummary(List<Message> validMessages, String existingSummary) {
        int mid = validMessages.size() / 2;
        List<Message> part1 = validMessages.subList(0, mid);
        List<Message> part2 = validMessages.subList(mid, validMessages.size());
        
        String summary1 = summarizeBatch(part1, existingSummary);
        String summary2 = summarizeBatch(part2, null);
        
        return mergeSummaries(summary1, summary2);
    }
    
    /**
     * 合并两个摘要。
     * 
     * @param summary1 第一个摘要
     * @param summary2 第二个摘要
     * @return 合并后的摘要
     */
    private String mergeSummaries(String summary1, String summary2) {
        if (summary1 == null) {
            return summary2;
        }
        if (summary2 == null) {
            return summary1;
        }
        
        String mergePrompt = String.format(MERGE_SUMMARY_TEMPLATE, summary1, summary2);
        // 合并请求同样受窗口限制；超预算时直接拼接，不再发起注定失败的请求。
        if (StringUtils.estimateTokens(mergePrompt) > summaryInputBudget()) {
            return summary1 + " " + summary2;
        }
        try {
            List<Message> mergeMessages = List.of(Message.user(mergePrompt));
            LLMResponse response = provider.chat(mergeMessages, null, model, createSummaryOptions());
            return response.getContent();
        } catch (Exception e) {
            return summary1 + " " + summary2;
        }
    }
    
    /**
     * 摘要一批消息。
     * 
     * @param batch 消息批次
     * @param existingSummary 现有摘要
     * @return 批次摘要
     */
    private String summarizeBatch(List<Message> batch, String existingSummary) {
        String prompt = buildSummaryPrompt(batch, existingSummary);
        // 前置预算：prompt + 预留输出必须塞得进窗口。超预算时不要发请求，交给外层删最旧重试。
        int promptTokens = StringUtils.estimateTokens(prompt);
        int budget = summaryInputBudget();
        if (promptTokens > budget) {
            throw new SummaryContextOverflow("摘要输入估算 " + promptTokens + " tokens，超过预算 " + budget);
        }

        try {
            List<Message> summaryMessages = List.of(Message.user(prompt));
            LLMResponse response = provider.chat(summaryMessages, null, model, createSummaryOptions());
            return response.getContent();
        } catch (Exception e) {
            // 上游明确报超窗时抛给外层重试；其余失败仍按旧行为降级为空摘要。
            if (isContextOverflow(e)) {
                throw new SummaryContextOverflow(
                        e.getMessage() == null ? "上游报告上下文超限" : e.getMessage());
            }
            logger.error("Failed to summarize batch", Map.of("error", e.getMessage()));
            return null;
        }
    }
    
    /**
     * 构建摘要提示词。
     * 
     * @param batch 消息批次
     * @param existingSummary 现有摘要
     * @return 提示词
     */
    private String buildSummaryPrompt(List<Message> batch, String existingSummary) {
        StringBuilder prompt = new StringBuilder();
        prompt.append(summaryInstruction());
        
        if (StringUtils.isNotBlank(existingSummary)) {
            prompt.append(EXISTING_CONTEXT_PREFIX)
                  .append(existingSummary)
                  .append(MESSAGE_SEPARATOR);
        }
        
        prompt.append(CONVERSATION_HEADER);
        for (Message message : batch) {
            prompt.append(message.getRole())
                  .append(ROLE_SEPARATOR)
                  .append(message.getContent())
                  .append(MESSAGE_SEPARATOR);
        }
        
        return prompt.toString();
    }
    
    /**
     * 创建摘要生成的选项。
     * 
     * @return 选项 Map
     */
    private Map<String, Object> createSummaryOptions() {
        Map<String, Object> options = new HashMap<>();
        options.put(OPTION_MAX_TOKENS, summaryMaxTokens());
        options.put(OPTION_TEMPERATURE, SUMMARY_TEMPERATURE);
        options.put("_usage_source", "summary");
        options.put("_usage_origin", "SessionSummarizer.summarizeBatch");
        // 仅同步压缩路径带 runId；异步摘要保持原有 options，避免与执行的取消命名空间冲突。
        String runId = currentCompactionRunId.get();
        if (runId != null) options.put("execution_run_id", runId);
        return options;
    }

    private String summaryInstruction() {
        return switch (compressionIntensity) {
            case "CONCISE" -> SUMMARY_INSTRUCTION
                    + "Keep the result compact: capture only decisions, user requirements, unresolved tasks, and critical facts.\n";
            case "DETAILED" -> SUMMARY_INSTRUCTION
                    + "Be detailed: preserve decisions, requirements, constraints, important examples, tool results, unresolved tasks, and references needed to continue the conversation.\n";
            default -> SUMMARY_INSTRUCTION
                    + "Use a balanced level of detail: preserve decisions, requirements, constraints, important facts, and unresolved tasks without repeating prose.\n";
        };
    }

    private int summaryMaxTokens() {
        return switch (compressionIntensity) {
            case "CONCISE" -> Math.max(1024, SUMMARY_MAX_TOKENS / 2);
            case "DETAILED" -> SUMMARY_MAX_TOKENS * 2;
            default -> SUMMARY_MAX_TOKENS;
        };
    }

    private static String normalizeCompressionIntensity(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "CONCISE", "DETAILED" -> normalized;
            default -> DEFAULT_COMPRESSION_INTENSITY;
        };
    }

    /**
     * 保存摘要并清理历史。
     * 
     * @param sessionKey 会话键
     * @param summary 摘要内容
     * @param originalSize 原始消息数
     * @param validSize 有效消息数
     */
    private void saveSummary(String sessionKey, String summary,
                            int originalSize, int validSize, long expectedRevision) {
        try {
            // ARCH-P1-07：区分"会话已变化"与"持久化失败"，两者此前都被压成同一个 false
            var outcome = sessions.applySummaryIfUnchangedOutcome(sessionKey, expectedRevision,
                    summary, retainCount);
            if (outcome == SessionManager.SaveOutcome.REVISION_MISMATCH) {
                logger.info("Summary discarded because session changed during generation",
                        Map.of("session_key", sessionKey, "revision", expectedRevision));
                return;
            }
            if (!outcome.isSaved()) {
                // 锁占用或 IO 失败：这是真实故障，需要告警而不是当成正常的"已过期"
                logger.error("Failed to persist summary", Map.of(
                        "session_key", sessionKey,
                        "outcome", outcome.name(),
                        "retryable", outcome.isRetryable()));
                return; // 持久化失败时不继续写入记忆，避免数据不一致
            }
            List<Message> afterSummary = sessions.getHistory(sessionKey);
            summaryWatermarks.put(sessionKey, new SummaryWatermark(
                    afterSummary.size(), estimateTokens(afterSummary), System.currentTimeMillis()));
        } catch (Exception e) {
            logger.error("Failed to persist summary", Map.of(
                    "session_key", sessionKey,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return; // 持久化失败时不继续写入记忆，避免数据不一致
        }

        writeSummaryMemoryCandidate(sessionKey, summary);

        logger.info("Session summarized", Map.of(
                "session_key", sessionKey,
                "original_messages", originalSize,
                "valid_messages", validSize
        ));
    }

    /** 将成功压缩产生的机器上下文写入记忆候选，保持旧摘要路径的副作用一致。 */
    private void writeSummaryMemoryCandidate(String sessionKey, String summary) {
        if (memoryStore == null || summary == null || summary.isBlank()) return;
        try {
            String channel = "unknown";
            if (sessionKey != null && sessionKey.contains(":")) {
                channel = sessionKey.substring(0, sessionKey.indexOf(":"));
            }
            // FR-DR-R01：纯回响候选结构性标记 recallDerived，PromotionGate 拒绝晋升；
            // 含新事实的混合摘要正常入库（仅新事实可形成候选）。
            boolean pureEcho = isPureRecalledEcho(summary);
            MemoryEntry candidate = new MemoryEntry(summary, 0.4,
                    List.of("session", channel, "session_key:" + sessionKey), "session_summary",
                    MemoryOrigin.AGENT, MemorySessionKind.fromSessionKey(sessionKey));
            if (pureEcho) candidate.setRecallDerived(true);
            memoryStore.appendEntries(List.of(candidate));
            logger.info("Session summary memory candidate written", Map.of(
                    "session_key", sessionKey,
                    "pure_recalled_echo", pureEcho));
        } catch (Exception e) {
            logger.warn("Failed to write session summary to memory", Map.of(
                    "session_key", sessionKey,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }
    
    /**
     * 估算消息列表的总 Token 数。
     *
     * @param messages 消息列表
     * @return 估算的 Token 总数
     */
    private int estimateTokens(List<Message> messages) {
        int total = 0;
        for (Message message : messages) {
            total += StringUtils.estimateTokens(message.getContent());
        }
        return total;
    }

    /**
     * @param compactedAtMillis 本次压缩完成时间，用作「真实 usage 是否属于压缩前」的分界；
     *                          0 表示本进程尚未压缩过。
     */
    private record SummaryWatermark(int historySize, int tokenEstimate, long compactedAtMillis) {}

    /**
     * FR-DR-R01：判断摘要是否为纯回响——实质性内容全部带 [recalled] 标记，
     * 即内容只是复述已注入的记忆而非本会话新事实。
     * 纯回响候选将被结构性标记 recallDerived，由 PromotionGate 拒绝晋升。
     */
    static boolean isPureRecalledEcho(String summary) {
        if (summary == null || summary.isBlank()) return false;
        boolean hasRecalledMarker = false;
        for (String rawLine : summary.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("---")) continue;
            if (line.startsWith("[recalled]")) {
                hasRecalledMarker = true;
                continue;
            }
            return false; // 存在无标记的实质性内容 → 含新事实
        }
        return hasRecalledMarker;
    }
}
