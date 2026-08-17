package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.hooks.HookContext;
import com.zl.ai.gladosclaw.hooks.HookDecision;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.hooks.HookEvent;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.ToolCallRecord;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.ToolCallRecord;
import com.zl.ai.gladosclaw.tools.StreamAwareTool;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolContextAware;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_MAX_TOKENS;
import static com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_TEMPERATURE;

/**
 * LLM 执行器，负责与 LLM 交互和工具调用迭代。
 * 
 * 核心功能：
 * - 管理 LLM 的请求响应循环
 * - 处理工具调用的执行和结果反馈
 * - 支持流式和非流式两种模式
 * - 控制迭代次数避免无限循环
 */
public class ReActExecutor {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.llm");
    private static final int MAX_EMPTY_RESPONSE_RETRIES = 5;
    private static final int MAX_RECOVERY_ATTEMPTS = 30;
    private static final long REQUEST_INTERVAL_SECONDS = 2;  // 每次 LLM 请求之间的固定间隔（秒）
    private static final String EMPTY_RESPONSE_FALLBACK = "抱歉，我暂时无法处理这个请求。请稍后重试，或尝试换一种方式描述你的需求。";
    private static final String RECOVERY_PROMPT_LEVEL1 = "请确保提供完整且有意义的回复内容，不要返回空响应。";
    private static final String RECOVERY_PROMPT_LEVEL2 = "你之前的回复为空。请完整地回答用户的问题，如果无法帮助，请明确说明原因。";
    private static final String RECOVERY_PROMPT_LEVEL3 = "重要：你必须生成有意义的回复内容。禁止返回空响应或最小化内容。";
    
    /** 全局 LLM API 调用并发控制：provider:model → Semaphore(1) */
    private static final ConcurrentHashMap<String, Semaphore> API_SEMAPHORES = new ConcurrentHashMap<>();

    private final LLMProvider provider;       // LLM 服务提供者
    private final ToolRegistry tools;         // 工具注册表
    private final SessionManager sessions;    // 会话管理器
    private final String model;               // 使用的模型名称
    private final String providerName;        // 提供商名称（如 dashscope、openai）
    private final int maxIterations;          // 最大迭代次数
    private final int maxTokens;              // 最大 Token 数（来自 AgentConfig）

    /** 模型的上下文窗口大小（可选，注入后自动用于覆盖 maxTokens） */
    @Getter
    @Setter
    private volatile Integer modelContextWindow;

    /** 是否启用模型思考过程（DeepSeek R1、Qwen3-thinking 等） */
    @Setter
    private volatile boolean thinkingEnabled;

    /** 采样温度（来自 AgentConfig，可在配置保存后热更新；未注入时使用默认值） */
    @Setter
    private volatile double temperature = DEFAULT_TEMPERATURE;

    /** 当前 LLM 调用中累积的思考过程内容 */
    private final StringBuilder currentThinkingContent = new StringBuilder();

    /** Token 消耗存储（可选，注入后自动记录每次 LLM 调用的 token 数据）
     * -- SETTER --
     *  设置 Token 消耗存储（可选，注入后自动记录每次 LLM 调用的 token 数据）。
     *
     * @param tokenUsageStore Token 消耗存储实例
     */
    @Setter
    private volatile TokenUsageStore tokenUsageStore;

    /** 反馈管理器（可选，用于进化模块）
     * -- SETTER --
     *  设置反馈管理器（可选，用于进化模块）。
     *
     * @param feedbackManager 反馈管理器实例
     */
    @Setter
    private volatile FeedbackManager feedbackManager;

    /** Hook 调度器（可选，未注入时等价于无 hook 零开销） */
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();

    /** 当前会话标识（用于反馈记录） */
    private String currentSessionKey;
    
    /** 当前流式回调（用于传递给子代理和协同工具） */
    private volatile LLMProvider.EnhancedStreamCallback currentEnhancedCallback;
    
    /** 最近一次 LLM 调用的 Token 消耗统计 */
    @Getter
    private volatile LLMResponse.UsageInfo lastUsage;

    /** 获取最近一次 LLM 调用中累积的思考过程内容 */
    public String getLastThinkingContent() {
        return currentThinkingContent.length() > 0 ? currentThinkingContent.toString() : null;
    }

    /** 中断标志位，用于外部请求中断当前执行循环 */
    private volatile boolean aborted = false;
    
    /** 运行状态标志位，标记当前是否有执行循环正在运行
     * -- GETTER --
     *  检查当前是否有执行循环正在运行。
     *
     * @return 如果正在运行返回 true
     */
    @Getter
    private volatile boolean running = false;
    
    /**
     * LLM 调用器函数式接口，用于抽象不同执行模式的 LLM 调用行为。
     */
    @FunctionalInterface
    private interface LLMCaller {
        LLMResponse call(List<Message> messages) throws Exception;
    }

    /**
     * 工具执行器函数式接口，用于抽象不同执行模式的工具调用行为。
     */
    @FunctionalInterface
    private interface ToolExecutor {
        void execute(List<Message> messages, List<ToolCall> toolCalls, String sessionKey, int iteration) throws Exception;
    }
    
    public ReActExecutor(LLMProvider provider, ToolRegistry tools, SessionManager sessions,
                         String model, String providerName, int maxIterations, int maxTokens) {
        this.provider = provider;
        this.tools = tools;
        this.sessions = sessions;
        this.model = model;
        this.providerName = providerName != null ? providerName : "unknown";
        this.maxIterations = maxIterations;
        this.maxTokens = maxTokens;
    }

    /**
     * 设置 Hook 调度器，在工具执行前后触发 PreToolUse/PostToolUse 事件。
     *
     * @param hookDispatcher Hook 调度器实例，为 null 时退回 noop
     */
    public void setHookDispatcher(HookDispatcher hookDispatcher) {
        this.hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
    }
    
    /**
     * 请求中断当前执行循环。
     * 设置中断标志位后，executeLoop 会在下一次迭代开始时检测到并提前退出。
     */
    public void abort() {
        this.aborted = true;
    }

    /**
     * 执行 LLM 迭代循环。
     * 
     * 处理流程：
     * 1. 调用 LLM 获取响应
     * 2. 如果没有工具调用请求，返回文本响应
     * 3. 如果有工具调用，执行工具并将结果追加到消息历史
     * 4. 重复上述流程直到达到最大迭代次数或获得最终响应
     * 
     * @param messages 完整的对话历史
     * @param sessionKey 会话标识符
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    public String execute(List<Message> messages, String sessionKey) throws Exception {
        this.currentSessionKey = sessionKey;
        this.aborted = false;
        this.running = true;
        try {
            return executeLoop(messages, sessionKey, null, 
                msgs -> callLLM(msgs),
                (msgs, toolCalls, sk, iter) -> executeToolCalls(msgs, toolCalls, sk, iter)
            );
        } finally {
            this.running = false;
        }
    }
    
    /**
     * 执行 LLM 流式迭代循环。
     * 
     * 与普通迭代循环相同，但支持流式输出响应内容。
     * 适用于需要实时展示 LLM 响应的场景。
     * 
     * @param messages 完整的对话历史
     * @param sessionKey 会话标识符
     * @param callback 流式内容回调函数
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    public String executeStream(List<Message> messages, String sessionKey, 
                               LLMProvider.StreamCallback callback) throws Exception {
        this.currentSessionKey = sessionKey;
        this.aborted = false;
        this.running = true;
        this.currentEnhancedCallback = LLMProvider.EnhancedStreamCallback.wrap(callback);
        
        try {
            return executeLoop(messages, sessionKey, callback,
                msgs -> callLLMStream(msgs, callback),
                (msgs, toolCalls, sk, iter) -> executeToolCallsWithStream(msgs, toolCalls, sk, iter)
            );
        } finally {
            this.running = false;
            this.currentEnhancedCallback = null;
        }
    }
    
    /**
     * 统一的 LLM 迭代循环实现。
     * 
     * 通过函数式接口参数抽象不同执行模式的差异点，实现 execute() 和 executeStream() 的逻辑复用。
     * 
     * @param messages 完整的对话历史
     * @param sessionKey 会话标识符
     * @param streamCallback 流式回调（可选，仅流式模式需要）
     * @param llmCaller LLM 调用器
     * @param toolExecutor 工具执行器
     * @return LLM 的最终回答内容
     * @throws Exception 调用 LLM 或执行工具时的异常
     */
    private String executeLoop(List<Message> messages, String sessionKey, 
                              LLMProvider.StreamCallback streamCallback,
                              LLMCaller llmCaller, ToolExecutor toolExecutor) throws Exception {
        int iteration = 0;
        String finalContent = null;
        int emptyRetries = 0;
        int totalAttempts = 0;
        int maxTotalAttempts = maxIterations + MAX_EMPTY_RESPONSE_RETRIES;
        int recoveryAttempts = 0;
        boolean inRecoveryMode = false;
        
        while (iteration < maxIterations) {
            // 检查中断标志
            if (aborted) {
                logger.info("LLM execution aborted by user", Map.of(
                        "iteration", iteration,
                        "sessionKey", sessionKey != null ? sessionKey : "unknown"
                ));
                String abortMessage = "⚠️ 任务已被用户中断。";
                if (streamCallback != null) {
                    streamCallback.onChunk(abortMessage);
                }
                finalContent = abortMessage;
                break;
            }
            totalAttempts++;
            if (totalAttempts > maxTotalAttempts) {
                logger.error("LLM exceeded max total attempts (iterations + empty retries)", Map.of(
                        "totalAttempts", totalAttempts,
                        "maxTotalAttempts", maxTotalAttempts,
                        "iterations", iteration,
                        "emptyRetries", emptyRetries,
                        "recoveryAttempts", recoveryAttempts
                ));
                finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
                if (streamCallback != null) {
                    streamCallback.onChunk(finalContent);
                }
                break;
            }
            
            iteration++;
            logger.debug("LLM iteration", Map.of("iteration", iteration, "max", maxIterations));
            
            // 在每次 LLM 请求前添加固定间隔（第一次请求除外）
            if (iteration > 1) {
                waitForRequestInterval();
            }
            
            LLMResponse response = llmCaller.call(messages);
            
            // 没有工具调用，返回最终响应
            if (!response.hasToolCalls()) {
                finalContent = response.getContent();
                
                // 空响应保护与恢复机制
                if (isEmptyContent(finalContent)) {
                    if (emptyRetries < MAX_EMPTY_RESPONSE_RETRIES) {
                        // 层次 1：智能重试
                        emptyRetries++;
                        
                        // 计算梯次延长的延迟时间（第n次重试延迟n秒）
                        long delaySeconds = emptyRetries;
                        logger.warn("LLM returned empty response, will retry after delay",
                                Map.of(
                                        "iteration", iteration,
                                        "retry", emptyRetries,
                                        "max_retries", MAX_EMPTY_RESPONSE_RETRIES,
                                        "delay_seconds", delaySeconds
                                ));
                        
                        // 执行延迟等待（可被中断）
                        waitForRetryDelay(delaySeconds);
                        
                        // 注入恢复提示
                        injectRecoveryPrompt(messages, recoveryAttempts);
                        recoveryAttempts++;
                        
                        // 空响应重试不计入工具迭代次数，但受 totalAttempts 保护
                        iteration--;
                        continue;
                        
                    } else {
                        // 层次 3：优雅降级
                        logger.error("All recovery attempts failed, using graceful degradation", Map.of(
                                "sessionKey", sessionKey,
                                "total_retries", emptyRetries,
                                "recovery_attempts", recoveryAttempts
                        ));
                        
                        // 保存会话状态供后续恢复
                        saveSessionForRecovery(sessionKey);
                        
                        finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
                        if (streamCallback != null) {
                            streamCallback.onChunk(finalContent);
                        }
                    }
                } else {
                    // 成功响应，退出恢复模式
                    if (inRecoveryMode) {
                        logger.info("Recovery successful", Map.of(
                                "sessionKey", sessionKey,
                                "recovery_attempts_used", recoveryAttempts
                        ));
                        inRecoveryMode = false;
                    }
                }
                
                logger.info("LLM response without tool calls", Map.of(
                        "iteration", iteration,
                        "content_chars", finalContent != null ? finalContent.length() : 0
                ));

                break;
            }
            
            // 有工具调用，重置空响应重试计数和恢复状态
            emptyRetries = 0;
            inRecoveryMode = false;
            
            // 有工具调用，执行工具并继续迭代
            logToolCalls(response.getToolCalls(), iteration);
            addAssistantMessage(messages, response, sessionKey);
            toolExecutor.execute(messages, response.getToolCalls(), sessionKey, iteration);

            // 每轮工具调用后保存一次，防止多轮迭代中途崩溃丢失进度
            sessions.save(sessions.getOrCreate(sessionKey));
        }
        
        if (finalContent == null) {
            logger.warn("LLM iteration limit reached without final response", Map.of(
                    "maxIterations", maxIterations,
                    "totalAttempts", totalAttempts,
                    "recoveryAttempts", recoveryAttempts
            ));
            finalContent = buildRecoveryFallbackMessage(recoveryAttempts);
            if (streamCallback != null) {
                streamCallback.onChunk(finalContent);
            }
        }
        
        return finalContent;
    }
        
    /**
     * 获取当前的增强流式回调（用于子代理和协同工具）。
     * 
     * @return 当前的增强流式回调，如果不在流式模式则返回 null
     */
    public LLMProvider.EnhancedStreamCallback getEnhancedCallback() {
        return currentEnhancedCallback;
    }
    
    /**
     * 调用 LLM 进行对话。
     * 
     * @param messages 对话消息历史
     * @return LLM 响应
     * @throws Exception 调用失败时抛出异常
     */
    private LLMResponse callLLM(List<Message> messages) throws Exception {
        List<ToolDefinition> toolDefs = tools.getDefinitions();
        Map<String, Object> options = buildLLMOptions();
        Semaphore sem = acquireApiSlot();
        try {
            LLMResponse response = provider.chat(messages, toolDefs, model, options);
            recordTokenUsage(response);
            return response;
        } finally {
            if (sem != null) sem.release();
        }
    }
    
    /**
     * 调用 LLM 进行流式对话。
     * 
     * @param messages 对话消息历史
     * @param callback 流式内容回调函数
     * @return LLM 响应
     * @throws Exception 调用失败时抛出异常
     */
    private LLMResponse callLLMStream(List<Message> messages,
                                      LLMProvider.StreamCallback callback) throws Exception {
        List<ToolDefinition> toolDefs = tools.getDefinitions();
        Map<String, Object> options = buildLLMOptions();
        currentThinkingContent.setLength(0);
        LLMProvider.StreamCallback wrappedCallback = new LLMProvider.StreamCallback() {
            @Override
            public void onChunk(String content) { callback.onChunk(content); }
            @Override
            public void onThinking(String thinking) {
                currentThinkingContent.append(thinking);
                if (currentEnhancedCallback != null) {
                    currentEnhancedCallback.onEvent(StreamEvent.thinking(thinking));
                }
                callback.onThinking(thinking);
            }
        };
        Semaphore sem = acquireApiSlot();
        try {
            LLMResponse response = provider.chatStream(messages, toolDefs, model, options, wrappedCallback);
            recordTokenUsage(response);
            return response;
        } finally {
            if (sem != null) sem.release();
        }
    }

    /**
     * 获取当前 provider:model 组合的 API 调用槽位。
     * 同 provider+model 串行，不同组合可并行。
     * @return 获取到的信号量，调用完成后需 release()；null 表示跳过并发控制
     */
    private Semaphore acquireApiSlot() {
        if (providerName == null || model == null) return null;
        String key = providerName + ":" + model;
        Semaphore sem = API_SEMAPHORES.computeIfAbsent(key, k -> new Semaphore(1));
        try {
            if (sem.tryAcquire(120, TimeUnit.SECONDS)) {
                return sem;
            }
            logger.warn("API slot acquire timeout", Map.of("key", key));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("API slot acquire interrupted", Map.of("key", key));
        }
        return null; // 超时或中断，仍然调用 LLM（降级）
    }

    /**
     * 将本次 LLM 调用的 token 消耗记录到 TokenUsageStore。
     * 仅在 tokenUsageStore 已注入且响应包含 usage 信息时执行。
     *
     * @param response LLM 响应
     */
    private void recordTokenUsage(LLMResponse response) {
        if (response == null || response.getUsage() == null) {
            return;
        }
        LLMResponse.UsageInfo usage = response.getUsage();
        this.lastUsage = usage;

        // 持久化到 TokenUsageStore
        if (tokenUsageStore != null) {
            tokenUsageStore.record(providerName, model,
                    usage.getPromptTokens(), usage.getCompletionTokens());
        }

        // 通过增强回调发送 Token 消耗事件到前端
        if (currentEnhancedCallback != null) {
            int ctxWindow = modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
            currentEnhancedCallback.onEvent(StreamEvent.tokenUsage(
                    usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(), ctxWindow));
        }
    }
    
    /**
     * 构建 LLM 调用选项。
     * 
     * max_tokens 使用 AgentConfig 中的配置值。
     * modelContextWindow 仅用于上下文截断和记忆预算计算，不直接传递给 LLM API。
     * 
     * @return 包含 max_tokens 和 temperature 的选项映射
     */
    private Map<String, Object> buildLLMOptions() {
        Map<String, Object> options = new HashMap<>();

        // 使用 AgentConfig 配置的 maxTokens 作为 max_tokens 参数
        // 注意：maxContextWindow 是总上下文窗口（输入+输出），不应直接用作 max_tokens
        options.put("max_tokens", maxTokens);
        options.put("temperature", temperature);

        // 启用模型思考过程（同时发送两种参数格式，兼容不同服务提供商）
        if (thinkingEnabled) {
            options.put("enable_thinking", true);                       // DashScope 格式
            options.put("thinking", Map.of("type", "enabled"));         // DeepSeek 格式
        }

        return options;
    }
    
    /**
     * 记录工具调用信息。
     * 
     * @param toolCalls 工具调用列表
     * @param iteration 当前迭代次数
     */
    private void logToolCalls(List<ToolCall> toolCalls, int iteration) {
        List<String> toolNames = toolCalls.stream()
                .map(ToolCall::getName)
                .toList();
        
        logger.info("LLM requested tool calls", Map.of(
                "tools", toolNames,
                "count", toolNames.size(),
                "iteration", iteration
        ));
    }
    
    /**
     * 添加助手消息到对话历史。
     * 
     * 将 LLM 的响应（包括工具调用信息）添加到消息列表和会话存储中。
     * 
     * @param messages 对话消息列表
     * @param response LLM 响应
     * @param sessionKey 会话标识符
     */
    private void addAssistantMessage(List<Message> messages, LLMResponse response, String sessionKey) {
        Message assistantMsg = Message.assistant(response.getContent());

        // 复制工具调用信息（getToolCalls() 可能为 null）
        List<ToolCall> rawToolCalls = response.getToolCalls();
        List<ToolCall> processedToolCalls = (rawToolCalls != null ? rawToolCalls.stream() : java.util.stream.Stream.<ToolCall>empty())
                .map(tc -> {
                    ToolCall processed = new ToolCall(tc.getId(), tc.getName(), tc.getArguments());
                    processed.setType(tc.getType());
                    return processed;
                })
                .toList();

        assistantMsg.setToolCalls(processedToolCalls);

        // 存储 Token 消耗信息
        if (response.getUsage() != null) {
            LLMResponse.UsageInfo usage = response.getUsage();
            int ctxWindow = modelContextWindow != null ? modelContextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
            assistantMsg.setTokenUsage(new Message.TokenUsage(
                    usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(), ctxWindow));
        }

        // 存储思考过程内容
        if (currentThinkingContent.length() > 0) {
            assistantMsg.setThinkingContent(currentThinkingContent.toString());
            currentThinkingContent.setLength(0);
        }

        messages.add(assistantMsg);
        sessions.addFullMessage(sessionKey, assistantMsg);
    }
    
    /**
     * 执行所有工具调用。
     * 
     * 遍历工具调用列表，依次执行每个工具并将结果添加到对话历史中。
     * 
     * @param messages 对话消息列表
     * @param toolCalls 工具调用列表
     * @param sessionKey 会话标识符
     * @param iteration 当前迭代次数
     */
    private void executeToolCalls(List<Message> messages, List<ToolCall> toolCalls, 
                                  String sessionKey, int iteration) {
        for (ToolCall toolCall : toolCalls) {
            // 记录工具调用日志
            String argsPreview = StringUtils.truncate(
                    toolCall.getArguments() != null ? toolCall.getArguments().toString() : "", 
                    200
            );
            logger.info("Tool call", Map.of(
                    "tool", toolCall.getName(),
                    "iteration", iteration,
                    "args_preview", argsPreview
            ));
            
            // 执行工具并保存结果
            String result = executeToolCall(toolCall, sessionKey);
            Message toolResultMsg = Message.tool(toolCall.getId(), result);
            messages.add(toolResultMsg);
            sessions.addFullMessage(sessionKey, toolResultMsg);
        }
    }
    
    /**
     * 执行所有工具调用（流式版本）。
     * 
     * 与普通版本类似，但通过增强回调输出工具调用的过程信息。
     * 
     * @param messages 对话消息列表
     * @param toolCalls 工具调用列表
     * @param sessionKey 会话标识符
     * @param iteration 当前迭代次数
     */
    private void executeToolCallsWithStream(List<Message> messages, List<ToolCall> toolCalls, 
                                            String sessionKey, int iteration) {
        for (ToolCall toolCall : toolCalls) {
            String toolName = toolCall.getName();
            Map<String, Object> args = toolCall.getArguments();
            
            // 记录工具调用日志
            String argsPreview = StringUtils.truncate(
                    args != null ? args.toString() : "", 
                    200
            );
            logger.info("Tool call", Map.of(
                    "tool", toolName,
                    "iteration", iteration,
                    "args_preview", argsPreview
            ));
            
            // 通过增强回调输出工具调用开始事件
            if (currentEnhancedCallback != null) {
                currentEnhancedCallback.onEvent(StreamEvent.toolStart(toolName, args));
            }
            
            // 执行工具
            String result = executeToolCallWithStream(toolCall, sessionKey);
            boolean success = result != null && !result.startsWith("Error:");
            
            // 通过增强回调输出工具调用结束事件
            if (currentEnhancedCallback != null) {
                currentEnhancedCallback.onEvent(StreamEvent.toolEnd(toolName, result, success));
            }

            // 持久化工具调用记录（摘要信息），用于历史会话回放时重建工具调用卡片
            // 用 session 里实际存储的消息数量 - 1 作为触发本次工具调用的 assistant 消息的绝对位置索引。
            // 注意：不能用 messages.size()-1，因为 messages 是发给 LLM 的上下文（可能被截断），
            // 与 session 里存储的完整历史长度不同。
            String argsSummary = ToolCallRecord.truncate(args != null ? args.toString() : "", 500);
            String resultSummary = ToolCallRecord.truncate(result, 500);
            int messageIndex = sessions.getHistory(sessionKey).size() - 1;
            ToolCallRecord record = new ToolCallRecord(toolName, argsSummary, resultSummary, success, messageIndex);
            sessions.addToolCallRecord(sessionKey, record);

            // 保存结果
            Message toolResultMsg = Message.tool(toolCall.getId(), result);
            messages.add(toolResultMsg);
            sessions.addFullMessage(sessionKey, toolResultMsg);
        }
    }
    
    /**
     * 执行单个工具调用（非流式模式）。
     *
     * @param toolCall   工具调用信息
     * @param sessionKey 会话标识符
     * @return 工具执行结果，如果执行失败返回以 "Error:" 开头的错误信息
     */
    private String executeToolCall(ToolCall toolCall, String sessionKey) {
        return runToolWithHooks(toolCall, sessionKey, null);
    }

    /**
     * 执行单个工具调用（流式模式）。
     *
     * <p>与非流式版本的唯一差异在于会将当前的流式回调传递给支持流式输出的工具
     * （如 SpawnTool、CollaborateTool）。</p>
     *
     * @param toolCall   工具调用信息
     * @param sessionKey 会话标识符
     * @return 工具执行结果，如果执行失败返回以 "Error:" 开头的错误信息
     */
    private String executeToolCallWithStream(ToolCall toolCall, String sessionKey) {
        return runToolWithHooks(toolCall, sessionKey, currentEnhancedCallback);
    }

    /**
     * 工具执行的核心实现，统一处理 PreToolUse / PostToolUse 两个 Hook 切点，
     * 供流式/非流式两个入口复用。
     *
     * <p>Hook 语义：</p>
     * <ul>
     *   <li><b>PreToolUse</b>：工具执行前触发。若 Hook 返回 DENY，则不调用工具，直接返回
     *       {@code "Error: blocked by hook: <reason>"}；若返回 modifyInput，则用新参数调用工具。</li>
     *   <li><b>PostToolUse</b>：工具执行后触发。若 Hook 返回 modifyOutput，则用新结果替换原 result。
     *       PostToolUse 的 DENY 在本切点语义下等同于用 reason 覆盖 result，便于把"工具输出不合规"
     *       这一信息反馈给 LLM 继续迭代。</li>
     * </ul>
     *
     * <p>Hook 内部任何异常均由 {@link HookDispatcher} 吞掉并 fail-open，不会影响工具本身的执行。</p>
     */
    private String runToolWithHooks(ToolCall toolCall, String sessionKey,
                                    LLMProvider.EnhancedStreamCallback streamCallback) {
        String toolName = toolCall.getName();
        Map<String, Object> effectiveArgs = toolCall.getArguments();

        // ---------- PreToolUse ----------
        HookContext preCtx = HookContext.builder(HookEvent.PRE_TOOL_USE)
                .sessionKey(sessionKey)
                .toolName(toolName)
                .toolInput(effectiveArgs)
                .build();
        HookDecision preDecision = hookDispatcher.fire(HookEvent.PRE_TOOL_USE, preCtx);

        if (preDecision.isDeny()) {
            String reason = preDecision.getReason() == null ? "blocked by hook" : preDecision.getReason();
            String blocked = "Error: blocked by hook: " + reason;
            if (feedbackManager != null && currentSessionKey != null) {
                feedbackManager.recordToolResult(currentSessionKey, toolName, false);
            }
            return blocked;
        }
        if (preDecision.getModifiedInput() != null) {
            effectiveArgs = preDecision.getModifiedInput();
            logger.info("PreToolUse hook modified tool input", Map.of(
                    "tool", toolName, "session_key", sessionKey == null ? "" : sessionKey));
        }

        // ---------- 工具执行 ----------
        boolean success = false;
        String result;
        try {
            setToolContext(toolName, sessionKey, streamCallback);
            result = tools.execute(toolName, effectiveArgs);
            success = result != null && !result.startsWith("Error:");
        } catch (Exception e) {
            result = "Error: " + e.getMessage();
        }

        // ---------- PostToolUse ----------
        HookContext postCtx = HookContext.builder(HookEvent.POST_TOOL_USE)
                .sessionKey(sessionKey)
                .toolName(toolName)
                .toolInput(effectiveArgs)
                .toolOutput(result)
                .build();
        HookDecision postDecision = hookDispatcher.fire(HookEvent.POST_TOOL_USE, postCtx);

        if (postDecision.isDeny()) {
            String reason = postDecision.getReason() == null ? "blocked by hook" : postDecision.getReason();
            result = "Error: blocked by hook: " + reason;
            success = false;
            logger.info("PostToolUse hook denied result", Map.of(
                    "tool", toolName, "reason", reason));
        } else if (postDecision.getModifiedOutput() != null) {
            result = postDecision.getModifiedOutput();
            // 结果被 hook 改写后，重新判断 success
            success = result != null && !result.startsWith("Error:");
            logger.info("PostToolUse hook modified tool output", Map.of(
                    "tool", toolName));
        }

        // ---------- 反馈记录 ----------
        if (feedbackManager != null && currentSessionKey != null) {
            feedbackManager.recordToolResult(currentSessionKey, toolName, success);
        }

        return result;
    }
    
    /**
     * 设置工具的上下文信息（channel、chatId 和流式回调）。
     * 
     * 对于需要上下文感知的工具（如 SpawnTool、CollaborateTool、MessageTool、CronTool），
     * 在执行前设置当前的通道、聊天 ID 和流式回调。
     * 
     * @param toolName 工具名称
     * @param sessionKey 会话标识符（格式：channel:chatId）
     * @param streamCallback 流式回调（用于子代理和协同工具，可为 null）
     */
    private void setToolContext(String toolName, String sessionKey, 
                               LLMProvider.EnhancedStreamCallback streamCallback) {
        if (sessionKey == null || !sessionKey.contains(":")) {
            return;
        }
        
        String[] parts = sessionKey.split(":", 2);
        String channel = parts[0];
        String chatId = parts[1];
        
        // 获取工具实例并设置上下文
        tools.get(toolName).ifPresent(tool -> {
            if (tool instanceof ToolContextAware contextAware) {
                contextAware.setChannelContext(channel, chatId);
            }
            if (tool instanceof StreamAwareTool streamAware) {
                streamAware.setStreamCallback(streamCallback);
            }
        });
    }
    
    /**
     * 判断 LLM 响应内容是否为空。
     * 
     * @param content 响应内容
     * @return 内容为 null 或空白字符串时返回 true
     */
    private boolean isEmptyContent(String content) {
        return content == null || content.trim().isEmpty();
    }
    
    /**
     * 执行梯次延长的重试延迟等待。
     * 
     * 延迟时间 = retryCount 秒（第1次重试延迟1秒，第2次延迟2秒，以此类推）
     * 在等待期间会检查中断标志，如果检测到中断则立即退出。
     * 
     * @param delaySeconds 延迟秒数
     * @throws InterruptedException 如果等待被中断
     */
    private void waitForRetryDelay(long delaySeconds) throws InterruptedException {
        if (delaySeconds <= 0) {
            return;
        }
        
        logger.info("Waiting before retry", Map.of(
                "delay_seconds", delaySeconds,
                "reason", "LLM returned empty response"
        ));
        
        // 将总延迟时间分解为多个小片段，以便能够及时响应中断
        long totalMillis = delaySeconds * 1000;
        long intervalMillis = 100; // 每100毫秒检查一次中断
        long elapsedMillis = 0;
        
        while (elapsedMillis < totalMillis) {
            // 检查中断标志
            if (aborted) {
                logger.info("Retry delay interrupted by user abort", Map.of(
                        "elapsed_millis", elapsedMillis,
                        "total_millis", totalMillis
                ));
                throw new InterruptedException("Retry aborted by user");
            }
            
            // 计算本次睡眠时间（不超过剩余时间）
            long remainingMillis = totalMillis - elapsedMillis;
            long sleepMillis = Math.min(intervalMillis, remainingMillis);
            
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                logger.info("Retry delay thread interrupted", Map.of(
                        "elapsed_millis", elapsedMillis,
                        "total_millis", totalMillis
                ));
                Thread.currentThread().interrupt();
                throw e;
            }
            
            elapsedMillis += sleepMillis;
        }
        
        logger.debug("Retry delay completed", Map.of(
                "delay_seconds", delaySeconds
        ));
    }
    
    /**
     * 执行 LLM 请求之间的固定间隔等待。
     * 
     * 在每次 LLM 请求前调用（第一次请求除外），用于控制请求频率，避免过于频繁的 API 调用。
     * 在等待期间会检查中断标志，如果检测到中断则立即退出。
     * 
     * @throws InterruptedException 如果等待被中断
     */
    private void waitForRequestInterval() throws InterruptedException {
        if (REQUEST_INTERVAL_SECONDS <= 0) {
            return;
        }
        
        logger.debug("Waiting for request interval", Map.of(
                "interval_seconds", REQUEST_INTERVAL_SECONDS
        ));
        
        // 将总延迟时间分解为多个小片段，以便能够及时响应中断
        long totalMillis = REQUEST_INTERVAL_SECONDS * 1000;
        long intervalMillis = 100; // 每100毫秒检查一次中断
        long elapsedMillis = 0;
        
        while (elapsedMillis < totalMillis) {
            // 检查中断标志
            if (aborted) {
                logger.info("Request interval interrupted by user abort", Map.of(
                        "elapsed_millis", elapsedMillis,
                        "total_millis", totalMillis
                ));
                throw new InterruptedException("Request interval aborted by user");
            }
            
            // 计算本次睡眠时间（不超过剩余时间）
            long remainingMillis = totalMillis - elapsedMillis;
            long sleepMillis = Math.min(intervalMillis, remainingMillis);
            
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                logger.info("Request interval thread interrupted", Map.of(
                        "elapsed_millis", elapsedMillis,
                        "total_millis", totalMillis
                ));
                Thread.currentThread().interrupt();
                throw e;
            }
            
            elapsedMillis += sleepMillis;
        }
        
        logger.debug("Request interval completed", Map.of(
                "interval_seconds", REQUEST_INTERVAL_SECONDS
        ));
    }
    
    /**
     * 注入恢复提示到消息历史。
     * 
     * 根据恢复尝试次数选择不同级别的提示，逐步加强语气。
     * 
     * @param messages 消息历史列表
     * @param attempt 当前恢复尝试次数
     */
    private void injectRecoveryPrompt(List<Message> messages, int attempt) {
        String recoveryHint = switch (attempt) {
            case 0 -> RECOVERY_PROMPT_LEVEL1;
            case 1 -> RECOVERY_PROMPT_LEVEL2;
            default -> RECOVERY_PROMPT_LEVEL3;
        };
        
        // 添加系统提示到最后
        messages.add(Message.system(recoveryHint));
        
        logger.debug("Injected recovery prompt", Map.of(
                "attempt", attempt,
                "prompt_level", attempt + 1,
                "hint_length", recoveryHint.length()
        ));
    }
    
    /**
     * 构建恢复模式的兜底消息。
     * 
     * 根据恢复尝试次数生成更详细的错误提示和恢复建议。
     * 
     * @param recoveryAttempts 已使用的恢复尝试次数
     * @return 友好的错误提示消息
     */
    private String buildRecoveryFallbackMessage(int recoveryAttempts) {
        if (recoveryAttempts == 0) {
            // 未尝试恢复，使用简单提示
            return EMPTY_RESPONSE_FALLBACK;
        }
        
        return String.format(
            "⚠️ 很抱歉，经过 %d 次尝试后，我仍然无法生成合适的回复。\n\n" +
            "可能的原因：\n" +
            "• 问题过于复杂或模糊\n" +
            "• 网络连接不稳定\n" +
            "• LLM 服务暂时异常\n\n" +
            "建议操作：\n" +
            "1. 尝试重新表述您的问题\n" +
            "2. 将复杂问题分解为多个简单问题\n" +
            "3. 稍后再试\n\n" +
            "💡 提示：您的会话已保存，可以随时继续对话。",
            recoveryAttempts
        );
    }
    
    /**
     * 保存会话状态以供后续恢复。
     * 
     * 在降级发生时保存当前会话，确保用户不会丢失对话进度。
     * 
     * @param sessionKey 会话标识符
     */
    private void saveSessionForRecovery(String sessionKey) {
        try {
            if (sessionKey != null && sessions != null) {
                sessions.save(sessions.getOrCreate(sessionKey));
                
                logger.info("Session saved for potential recovery", Map.of(
                        "sessionKey", sessionKey
                ));
            }
        } catch (Exception e) {
            logger.error("Failed to save session for recovery", Map.of(
                    "sessionKey", sessionKey,
                    "error", e.getMessage()
            ));
        }
    }
}
