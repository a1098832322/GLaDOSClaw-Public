package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.GladosClawException;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.session.SessionManager;

import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 子代理管理器
 * 用于生成和跟踪子代理任务
 */
public class SubagentManager {
    private static final int MAX_SUBAGENT_EVENT_RESULT_CHARS = 48000;

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("subagent");

    // 任务保留时间（默认1小时）
    private static final long TASK_RETENTION_MS = 60 * 60 * 1000;
    // 清理间隔（10分钟）
    private static final long CLEANUP_INTERVAL_MS = 10 * 60 * 1000;

    private static final int DEFAULT_MAX_ITERATIONS = 10;
    private static final int MAX_FAILURE_DETAIL_LENGTH = 500;
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)(authorization|api[_-]?key|token|secret|password)\\s*[:=]\\s*[^\\s,;]+"
    );
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)bearer\\s+[^\\s,;]+");
    private static final Pattern COMMON_API_KEY = Pattern.compile("(?:sk-[A-Za-z0-9_-]{10,}|AIza[A-Za-z0-9_-]{12,})");

    private final Map<String, SubagentTask> tasks = new ConcurrentHashMap<>();
    private final Supplier<AgentExecutionContext> contextSupplier;
    private final MessageBus bus;
    private final String workspace;
    private final ToolRegistry tools;
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final ExecutorService executor;
    private volatile long lastCleanup = System.currentTimeMillis();

    /**
     * 表示一个子代理任务
     */
    public static class SubagentTask {
        private String id;
        private String task;
        private String label;
        private String originChannel;
        private String originChatId;
        private String status;
        private String result;
        private long created;
        private transient AgentExecutionContext executionContext;
        private String provider;
        private String actualModel;
        private long modelContextRevision;
        private String failureCode;
        private String failureDetail;
        private String parentExecutionId;
        private SubagentOutcome outcome;
        private long startedAt;
        private long endedAt;

        public SubagentTask() {
        }

        // Getter 和 Setter 方法
        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getTask() {
            return task;
        }

        public void setTask(String task) {
            this.task = task;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(String label) {
            this.label = label;
        }

        public String getOriginChannel() {
            return originChannel;
        }

        public void setOriginChannel(String originChannel) {
            this.originChannel = originChannel;
        }

        public String getOriginChatId() {
            return originChatId;
        }

        public void setOriginChatId(String originChatId) {
            this.originChatId = originChatId;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getResult() {
            return result;
        }

        public void setResult(String result) {
            this.result = result;
        }

        public long getCreated() {
            return created;
        }

        public void setCreated(long created) {
            this.created = created;
        }

        public String getProvider() { return provider; }
        public String getActualModel() { return actualModel; }
        public long getModelContextRevision() { return modelContextRevision; }
        public String getFailureCode() { return failureCode; }
        public String getFailureDetail() { return failureDetail; }
        public String getParentExecutionId() { return parentExecutionId; }
        public SubagentOutcome getOutcome() { return outcome; }
        public long getStartedAt() { return startedAt; }
        public long getEndedAt() { return endedAt; }

        private void setExecutionContext(AgentExecutionContext context) {
            this.executionContext = context;
            this.provider = context.providerName();
            this.actualModel = context.actualModel();
            this.modelContextRevision = context.revision();
            this.parentExecutionId = context.executionId();
            this.startedAt = System.currentTimeMillis();
        }

        private void setFailure(String failureCode, String failureDetail) {
            this.failureCode = failureCode;
            this.failureDetail = failureDetail;
        }
    }

    /** Uses the supplied context at invocation time; it is then fixed on the task. */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools) {
        this.contextSupplier = contextSupplier;
        this.workspace = workspace;
        this.bus = bus;
        this.tools = tools;
        this.executor = new ThreadPoolExecutor(2, 16, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64), r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("subagent-pool-" + t.getId());
            return t;
        }, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** @deprecated Use the context-supplier constructor so model reloads are inherited. */
    @Deprecated
    public SubagentManager(LLMProvider provider, String workspace, MessageBus bus,
                           ToolRegistry tools, String model, int maxIterations) {
        this(() -> new AgentExecutionContext(provider, provider.getName(), model,
                maxIterations > 0 ? maxIterations : DEFAULT_MAX_ITERATIONS, 16384, 0), workspace, bus, tools);
    }

    /**
     * 便捷构造器，使用默认配置
     */
    public SubagentManager(LLMProvider provider, String workspace, MessageBus bus, ToolRegistry tools) {
        this(provider, workspace, bus, tools, provider.getDefaultModel(), DEFAULT_MAX_ITERATIONS);
    }

    /**
     * 同步生成子代理并等待执行完成，返回子代理的实际执行结果。
     * 这是 "subagent as tool" 的核心方法：主 Agent 阻塞等待子 Agent 完成，
     * 结果作为 tool_result 直接返回给主 Agent 的推理循环。
     */
    public String spawnAndWait(String task, String label) {
        return spawnAndWaitStream(task, label, null, contextSupplier.get());
    }

    /**
     * 同步生成子代理并等待执行完成（流式版本）。
     * 支持通过回调输出子代理的执行过程信息。
     *
     * @param task     子代理任务描述
     * @param label    任务标签（可选）
     * @param callback 流式回调，用于输出子代理的执行过程（可为 null）
     * @return 子代理的执行结果
     */
    public String spawnAndWaitStream(String task, String label, LLMProvider.EnhancedStreamCallback callback) {
        return spawnAndWaitStream(task, label, callback, contextSupplier.get());
    }

    public String spawnAndWaitStream(String task, String label, LLMProvider.EnhancedStreamCallback callback,
                                     AgentExecutionContext executionContext) {
        maybeCleanupOldTasks();

        String taskId = "subagent-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + nextId.getAndIncrement();

        SubagentTask subagentTask = new SubagentTask();
        subagentTask.setId(taskId);
        subagentTask.setTask(task);
        subagentTask.setLabel(label != null ? label : "");
        subagentTask.setOriginChannel("internal");
        subagentTask.setOriginChatId("sync");
        subagentTask.setStatus("running");
        subagentTask.setCreated(System.currentTimeMillis());
        subagentTask.setExecutionContext(executionContext);

        tasks.put(taskId, subagentTask);

        logger.info("Spawned sync subagent", Map.of(
                "task_id", taskId,
                "label", label != null ? label : "",
                "task_preview", task.length() > 50 ? task.substring(0, 50) + "..." : task
        ));

        // 通过回调输出子代理开始事件
        if (callback != null) {
            callback.onEvent(StreamEvent.subagentStart(taskId, task, label));
        }

        // 同步执行，阻塞当前线程直到子 Agent 完成
        runTaskSyncWithStream(subagentTask, callback);

        // 通过回调输出子代理结束事件
        if (callback != null) {
            boolean success = "completed".equals(subagentTask.getStatus());
            callback.onEvent(StreamEvent.subagentEnd(taskId,
                    compactSubagentEventResult(subagentTask.getResult()), success));
        }

        return subagentTask.getResult();
    }

    /**
     * 同步执行子代理任务（不通过 MessageBus 回传，直接将结果写入 task 对象）。
     */
    private String compactSubagentEventResult(String result) {
        if (result == null || result.length() <= MAX_SUBAGENT_EVENT_RESULT_CHARS) {
            return result;
        }
        return result.substring(0, MAX_SUBAGENT_EVENT_RESULT_CHARS)
                + "\n...[subagent result truncated for live display]";
    }

    private void runTaskSync(SubagentTask task) {
        runTaskSyncWithStream(task, null);
    }

    /**
     * 同步执行子代理任务（流式版本）。
     * 支持通过回调输出子代理的流式响应。
     *
     * @param task     子代理任务
     * @param callback 流式回调（可为 null）
     */
    private void runTaskSyncWithStream(SubagentTask task, LLMProvider.EnhancedStreamCallback callback) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system",
                "你是一个子代理。独立完成给定的任务并报告结果。" +
                        "你可以使用提供的工具来完成任务。" +
                        "完成后，用简洁明了的方式汇报结果。"));
        messages.add(new Message("user", task.getTask()));

        String subagentSessionPath = Paths.get(workspace, "sessions", "subagent").toString();
        SessionManager subagentSessions = new SessionManager(subagentSessionPath);
        String sessionKey = "subagent:" + task.getId();

        try {
            // 使用默认的 maxTokens（子代理场景下不使用模型特定的上下文窗口）
            AgentExecutionContext context = task.executionContext;
            ReActExecutor reActExecutor = createExecutor(context, subagentSessions);

            String result;

            if (callback != null) {
                // 使用流式执行，将子代理的输出通过回调传递
                LLMProvider.EnhancedStreamCallback childCallback = event -> {
                    if (event != null && event.getType() == StreamEvent.EventType.CONTENT) {
                        callback.onEvent(StreamEvent.subagentContent(task.getId(), event.getContent()));
                    }
                };
                    result = reActExecutor.executeStream(messages, sessionKey, childCallback,
                            context.cancellationToken());
                    // 将子代理的内容包装为 subagentContent 事件
            } else {
                result = reActExecutor.execute(messages, sessionKey, context.cancellationToken());
            }

            task.setStatus("completed");
            task.outcome = SubagentOutcome.SUCCESS;
            task.endedAt = System.currentTimeMillis();
            task.setResult(result != null ? result : "任务已完成但无返回内容");

            logger.info("Sync subagent task completed", Map.of(
                    "task_id", task.getId(),
                    "result_length", task.getResult().length()
            ));
        } catch (Exception e) {
            recordFailure(task, e, "Sync subagent task failed");
        }
    }

    /**
     * 异步生成一个新的子代理任务（fire-and-forget 模式）。
     * 子代理在后台线程中运行，完成后通过 MessageBus 通知主 Agent。
     */
    public String spawn(String task, String label, String originChannel, String originChatId) {
        return spawn(task, label, originChannel, originChatId, contextSupplier.get());
    }

    public String spawn(String task, String label, String originChannel, String originChatId,
                        AgentExecutionContext executionContext) {
        // 定期清理过期任务
        maybeCleanupOldTasks();

        String taskId = "subagent-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + nextId.getAndIncrement();

        SubagentTask subagentTask = new SubagentTask();
        subagentTask.setId(taskId);
        subagentTask.setTask(task);
        subagentTask.setLabel(label != null ? label : "");
        subagentTask.setOriginChannel(originChannel != null ? originChannel : "cli");
        subagentTask.setOriginChatId(originChatId != null ? originChatId : "direct");
        subagentTask.setStatus("running");
        subagentTask.setCreated(System.currentTimeMillis());
        subagentTask.setExecutionContext(executionContext);

        tasks.put(taskId, subagentTask);

        // 在线程池中运行任务
        executor.submit(() -> runTask(subagentTask));

        logger.info("Spawned subagent", Map.of(
                "task_id", taskId,
                "label", label,
                "task_preview", task.length() > 50 ? task.substring(0, 50) + "..." : task
        ));

        if (label != null && !label.isEmpty()) {
            return "已生成子代理 '" + label + "' 处理任务: " + task;
        }
        return "已生成子代理处理任务: " + task;
    }

    private void runTask(SubagentTask task) {
        task.setStatus("running");
        task.setCreated(System.currentTimeMillis());

        // 为子代理构建消息
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system",
                "你是一个子代理。独立完成给定的任务并报告结果。" +
                        "你可以使用提供的工具来完成任务。" +
                        "完成后，用简洁明了的方式汇报结果。"));
        messages.add(new Message("user", task.getTask()));

        // 为子代理创建独立的会话管理器
        String subagentSessionPath = Paths.get(workspace, "sessions", "subagent").toString();
        SessionManager subagentSessions = new SessionManager(subagentSessionPath);
        String sessionKey = "subagent:" + task.getId();

        try {
            // 使用默认的 maxTokens（子代理场景下不使用模型特定的上下文窗口）
            AgentExecutionContext context = task.executionContext;
            ReActExecutor executor = createExecutor(context, subagentSessions);
            String result = executor.execute(messages, sessionKey, context.cancellationToken());

            task.setStatus("completed");
            task.outcome = SubagentOutcome.SUCCESS;
            task.endedAt = System.currentTimeMillis();
            task.setResult(result != null ? result : "任务已完成但无返回内容");

            logger.info("Subagent task completed", Map.of(
                    "task_id", task.getId(),
                    "result_length", task.getResult().length()
            ));
        } catch (Exception e) {
            recordFailure(task, e, "Subagent task failed");
        } finally {
            // 发送通知消息回主 Agent
            sendTaskCompletion(task);
        }
    }

    /**
     * 发送任务完成通知
     */
    private void sendTaskCompletion(SubagentTask task) {
        if (bus == null) {
            return;
        }

        boolean success = "completed".equals(task.getStatus()) && task.getOutcome() == SubagentOutcome.SUCCESS;
        String announceContent;
        if (task.getLabel() != null && !task.getLabel().isEmpty()) {
            announceContent = "任务 '" + task.getLabel() + (success ? "' 已完成。" : "' 未成功完成（" + task.getOutcome() + "）。")
                    + "\n\n结果:\n" + task.getResult();
        } else {
            announceContent = (success ? "任务已完成。" : "任务未成功完成（" + task.getOutcome() + "）。")
                    + "\n\n结果:\n" + task.getResult();
        }

        bus.publishInbound(new InboundMessage(
                "system",
                "subagent:" + task.getId(),
                task.getOriginChannel() + ":" + task.getOriginChatId(),
                announceContent
        ));
    }

    /** Restores the immutable execution snapshot for every subagent invocation path. */
    private ReActExecutor createExecutor(AgentExecutionContext context, SessionManager sessions) {
        ReActExecutor executor = new ReActExecutor(context.provider(), tools, sessions,
                context.actualModel(), context.providerName(), context.maxIterations(), context.maxTokens());
        executor.setModelContextWindow(context.modelContextWindow());
        executor.setThinkingEnabled(context.thinkingEnabled());
        executor.setTemperature(context.temperature());
        executor.setMaxParallelToolCalls(context.maxParallelToolCalls());
        executor.setTokenUsageStore(context.tokenUsageStore());
        executor.setHookDispatcher(context.hookDispatcher());
        executor.setExecutionContext(context);
        return executor;
    }

    private void recordFailure(SubagentTask task, Exception failure, String logMessage) {
        String failureCode = resolveFailureCode(failure);
        String failureDetail = sanitizeFailureDetail(failure);
        task.setStatus("failed");
        task.outcome = task.executionContext != null && task.executionContext.cancellationToken().isCancelled()
                ? SubagentOutcome.CANCELLED : SubagentOutcome.FAILED;
        task.endedAt = System.currentTimeMillis();
        task.setFailure(failureCode, failureDetail);
        task.setResult("子代理执行失败（" + failureCode + "）。请稍后重试或查看系统诊断。");
        logger.error(logMessage, Map.of(
                "task_id", task.getId(),
                "provider", task.getProvider(),
                "actual_model", task.getActualModel(),
                "model_context_revision", task.getModelContextRevision(),
                "failure_code", failureCode,
                "failure_detail", failureDetail
        ));
    }

    private static String resolveFailureCode(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof GladosClawException exception
                    && exception.getErrorCode() != null && !exception.getErrorCode().isBlank()) {
                return exception.getErrorCode();
            }
            current = current.getCause();
        }
        return "SUBAGENT_EXECUTION_FAILED";
    }

    private static String sanitizeFailureDetail(Throwable failure) {
        String detail = failure.getMessage();
        if (detail == null || detail.isBlank()) detail = failure.getClass().getSimpleName();
        detail = BEARER_TOKEN.matcher(detail).replaceAll("Bearer [REDACTED]");
        detail = SENSITIVE_ASSIGNMENT.matcher(detail).replaceAll("$1=[REDACTED]");
        detail = COMMON_API_KEY.matcher(detail).replaceAll("[REDACTED]");
        return detail.length() <= MAX_FAILURE_DETAIL_LENGTH
                ? detail : detail.substring(0, MAX_FAILURE_DETAIL_LENGTH) + "...";
    }

    /**
     * 根据 ID 获取任务
     */
    public SubagentTask getTask(String taskId) {
        return tasks.get(taskId);
    }

    /**
     * 列出所有任务
     */
    public List<SubagentTask> listTasks() {
        return new ArrayList<>(tasks.values());
    }

    /**
     * 获取任务数量
     */
    public int getTaskCount() {
        return tasks.size();
    }

    /**
     * 定期清理过期任务
     */
    private void maybeCleanupOldTasks() {
        long now = System.currentTimeMillis();
        if (now - lastCleanup < CLEANUP_INTERVAL_MS) {
            return;
        }

        lastCleanup = now;
        int removed = 0;

        for (Map.Entry<String, SubagentTask> entry : tasks.entrySet()) {
            SubagentTask task = entry.getValue();
            // 清理已完成或失败且超过保留时间的任务
            boolean isFinished = "completed".equals(task.getStatus()) || "failed".equals(task.getStatus())
                    || "cancelled".equals(task.getStatus());
            boolean isExpired = now - task.getCreated() > TASK_RETENTION_MS;

            if (isFinished && isExpired) {
                tasks.remove(entry.getKey());
                removed++;
            }
        }

        if (removed > 0) {
            logger.info("清理过期子代理任务", Map.of("removed", removed, "remaining", tasks.size()));
        }
    }

    /**
     * 关闭线程池
     */
    public void shutdown() {
        logger.info("关闭 SubagentManager");
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
