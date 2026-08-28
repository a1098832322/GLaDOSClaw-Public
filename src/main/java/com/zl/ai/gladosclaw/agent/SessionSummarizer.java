package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
 * - 消息数量超过阈值（SUMMARIZE_MESSAGE_THRESHOLD）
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
        "Provide a concise summary of this conversation segment, preserving core context and key points.\n";
    private static final String EXISTING_CONTEXT_PREFIX = "Existing context: ";
    private static final String CONVERSATION_HEADER = "\nCONVERSATION:\n";
    private static final String ROLE_SEPARATOR = ": ";
    private static final String MESSAGE_SEPARATOR = "\n";
    
    private static final String MERGE_SUMMARY_TEMPLATE = 
        "Merge these two conversation summaries into one cohesive summary:\n\n1: %s\n\n2: %s";
    
    private static final String OPTION_MAX_TOKENS = "max_tokens";      // 最大 Token 数配置项
    private static final String OPTION_TEMPERATURE = "temperature";    // 温度参数配置项
    
    private static final int MAX_MESSAGE_TOKEN_DIVISOR = 2;  // 单条消息最大 Token 数为上下文窗口的 1/2
    private static final int SUMMARY_WORKER_COUNT = 2;
    private static final int SUMMARY_QUEUE_CAPACITY = 64;
    private static final AtomicInteger SUMMARY_THREAD_SEQUENCE = new AtomicInteger();
    
    private final SessionManager sessions;      // 会话管理器
    private final LLMProvider provider;         // LLM 提供商
    private final String model;                 // 使用的模型
    private final int contextWindow;            // 上下文窗口大小
    private volatile int messageThreshold;
    private volatile int tokenPercentage;
    private final Set<String> summarizing;      // 正在摘要的会话集合（防重复）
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
                SUMMARIZE_MESSAGE_THRESHOLD, SUMMARIZE_TOKEN_PERCENTAGE);
    }

    public SessionSummarizer(SessionManager sessions, LLMProvider provider,
                             String model, int contextWindow, MemoryStore memoryStore,
                             MemoryEvolver memoryEvolver, int messageThreshold,
                             int tokenPercentage) {
        this.sessions = sessions;
        this.provider = provider;
        this.model = model;
        this.contextWindow = contextWindow;
        configureThresholds(messageThreshold, tokenPercentage);
        this.memoryStore = memoryStore;
        this.memoryEvolver = memoryEvolver;
        this.summarizing = ConcurrentHashMap.newKeySet();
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

    /** 判断是否需要自动压缩。 */
    private boolean shouldSummarize(List<Message> history, String sessionKey) {
        int tokenEstimate = estimateTokens(history);
        int threshold = contextWindow * tokenPercentage / 100;

        return history.size() > messageThreshold || tokenEstimate > threshold;
    }

    /** Updates automatic summary thresholds without affecting manual compression. */
    public void configureThresholds(int messageThreshold, int tokenPercentage) {
        this.messageThreshold = Math.max(1, messageThreshold);
        this.tokenPercentage = Math.min(100, Math.max(1, tokenPercentage));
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
        if (history.size() <= RECENT_MESSAGES_TO_KEEP) {
            // 跳过截断，仅做摘要
            List<Message> validMessages = filterValidMessages(new ArrayList<>(history));
            if (validMessages.isEmpty()) return;
            String summary = generateSummary(validMessages, null);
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
        String finalSummary = generateSummary(validMessages, existingSummary);
        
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
            history.subList(0, history.size() - RECENT_MESSAGES_TO_KEEP)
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
        
        try {
            List<Message> summaryMessages = List.of(Message.user(prompt));
            LLMResponse response = provider.chat(summaryMessages, null, model, createSummaryOptions());
            return response.getContent();
        } catch (Exception e) {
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
        prompt.append(SUMMARY_INSTRUCTION);
        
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
        options.put(OPTION_MAX_TOKENS, SUMMARY_MAX_TOKENS);
        options.put(OPTION_TEMPERATURE, SUMMARY_TEMPERATURE);
        return options;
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
            if (!sessions.applySummaryIfUnchanged(sessionKey, expectedRevision,
                    summary, RECENT_MESSAGES_TO_KEEP)) {
                logger.info("Summary discarded because session changed during generation",
                        Map.of("session_key", sessionKey, "revision", expectedRevision));
                return;
            }
        } catch (Exception e) {
            logger.error("Failed to persist summary", Map.of(
                    "session_key", sessionKey,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return; // 持久化失败时不继续写入记忆，避免数据不一致
        }

        // 将摘要写入结构化记忆（仅当 memoryStore 已注入时）
        if (memoryStore != null) {
            try {
                String channel = "unknown";
                if (sessionKey != null && sessionKey.contains(":")) {
                    channel = sessionKey.substring(0, sessionKey.indexOf(":"));
                }
                memoryStore.addEntry(summary, 0.4,
                        List.of("session", channel, "session_key:" + sessionKey), "session_summary");
            } catch (Exception e) {
                logger.warn("Failed to write session summary to memory", Map.of(
                        "session_key", sessionKey,
                        "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }

        logger.info("Session summarized", Map.of(
                "session_key", sessionKey,
                "original_messages", originalSize,
                "valid_messages", validSize
        ));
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
}
