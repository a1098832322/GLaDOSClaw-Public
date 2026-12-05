package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.GladosClawException;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.harness.ResourceConflictPolicy;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.runtime.TeamTokenBudgetLedger;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.runtime.WorkspaceContext;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * 子代理管理器
 * 用于生成和跟踪子代理任务
 */
public class SubagentManager {
    private static final int MAX_SUBAGENT_EVENT_RESULT_CHARS = 48000;
    private static final int INLINE_RESULT_CHARS = 16000;

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("subagent");

    // 任务保留时间（默认1小时）
    private static final long TASK_RETENTION_MS = 60 * 60 * 1000;
    // 清理间隔（10分钟）
    private static final long CLEANUP_INTERVAL_MS = 10 * 60 * 1000;
    private static final int DEFAULT_MAX_RETAINED_TASKS = 2_000;
    private static final long DEFAULT_TASK_TIMEOUT_MS = 20 * 60 * 1000;
    private static final long DEFAULT_QUEUE_TIMEOUT_MS = 5 * 60 * 1000;
    private static final long DEFAULT_HEARTBEAT_MS = 5 * 1000;
    private static final int PERSISTENCE_SCHEMA_VERSION = 1;
    private static final int DEFAULT_MAX_NESTED_DEPTH = 4;
    private static final int DEFAULT_MAX_CHILDREN_PER_TASK = 8;
    private static final int DEFAULT_MAX_TASKS_PER_ROOT = 64;
    /** Default active subagent concurrency; model/provider limits can still lower it. */
    private static final int DEFAULT_MAX_ACTIVE_GLOBAL = 32;
    private static final int DEFAULT_PROVIDER_CONCURRENCY = 32;

    private static final int DEFAULT_MAX_ITERATIONS = 10;
    private static final int MAX_FAILURE_DETAIL_LENGTH = 500;
    private static final int MAX_DIAGNOSTIC_LENGTH = 4096;
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)(authorization|api[_-]?key|token|secret|password)\\s*[:=]\\s*[^\\s,;]+"
    );
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)bearer\\s+[^\\s,;]+");
    private static final Pattern COMMON_API_KEY = Pattern.compile("(?:sk-[A-Za-z0-9_-]{10,}|AIza[A-Za-z0-9_-]{12,})");
    private static final Pattern ENVIRONMENT_ASSIGNMENT = Pattern.compile(
            "(?i)\\b[A-Z_][A-Z0-9_]{2,}\\s*=\\s*(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+)");
    private static final Pattern DIAGNOSTIC_PAYLOAD = Pattern.compile(
            "(?is)\\b(command|argv|stdout|stderr|file\\s+content|environment|env|request\\s+body|raw\\s+payload)\\s*[:=]\\s*[^\\n]{0,2000}");
    private static final Pattern DIAGNOSTIC_CONTEXT_WORD = Pattern.compile(
            "(?i)\\b(command|argv|stdout|stderr|file|content|environment|env|payload|request\\s+body|tool\\s+input)\\b");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String QUEUED = "queued";
    private static final String STARTING = "starting";
    private static final String RUNNING = "running";
    private static final String COMPLETED = "completed";
    private static final String FAILED = "failed";
    private static final String CANCELLED = "cancelled";
    private static final String CANCELLING = "cancelling";
    /** 执行超时但执行线程尚未真正停止的中间态（非终态），语义对齐 CANCELLING。 */
    private static final String TIMING_OUT = "timing_out";
    private static final String TIMED_OUT = "timed_out";
    private static final String REJECTED = "rejected";
    private static final String RECOVERY_REQUIRED = "recovery_required";

    private final Map<String, SubagentTask> tasks = new ConcurrentHashMap<>();
    private final Supplier<AgentExecutionContext> contextSupplier;
    private final MessageBus bus;
    private final String workspace;
    private final ToolRegistry tools;
    /** One manager-level session cache avoids a persistence executor per task. */
    private final SessionManager subagentSessions;
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;
    private final Path persistencePath;
    @Getter
    private volatile long taskTimeoutMs;
    private final long queueTimeoutMs;
    private final long heartbeatMs;
    /**
     * 超时停止宽限期：执行线程收到取消令牌后应在此时间内收尾（默认 5 分钟，
     * 覆盖一次未完成的模型请求 read 超时），逾期仍未停止才强制标记为终态超时。
     */
    private volatile long timeoutStopGraceMs = 300_000L;
    private final int maxNestedDepth;
    private final int maxChildrenPerTask;
    private final int maxTasksPerRoot;
    private final int maxActiveGlobal;
    private final int providerConcurrency;
    private final int maxRetainedTasks;
    private final FairTaskDispatcher fairDispatcher;
    private final WorkspaceIsolationService workspaceIsolation;
    private final Object persistenceLock = new Object();
    private final Object dispatchLock = new Object();
    private final Object resourceLeaseLock = new Object();
    private final Map<String, String> retryRequests = new ConcurrentHashMap<>();
    private final Map<String, String> executionToTask = new ConcurrentHashMap<>();
    private final Map<String, Semaphore> providerPermits = new ConcurrentHashMap<>();
    private final Map<String, String> resourceLeases = new ConcurrentHashMap<>();
    private final Map<String, List<String>> taskResourceLeases = new ConcurrentHashMap<>();
    private final Map<String, com.zl.ai.gladosclaw.runtime.CancellationToken> backgroundRootTokens = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> teamTokenUsage = new ConcurrentHashMap<>();
    private volatile TeamTokenBudgetLedger teamBudgetLedger = new TeamTokenBudgetLedger();
    private volatile ExecutionStageBudget.Limits stageBudgetLimits = ExecutionStageBudget.Limits.unlimited(0);
    @Getter
    private volatile ResourceConflictPolicy resourceConflictPolicy = ResourceConflictPolicy.REJECT;
    @Getter
    private volatile long teamTokenBudget;
    private volatile long lastCleanup = System.currentTimeMillis();

    /** 安全审批服务（由创建方注入），使子代理的越界工具调用可弹出用户审批窗口 */
    @Setter
    private volatile SecurityApprovalService securityApprovalService;
    private volatile UnaryOperator<AgentExecutionContext> subagentModelResolver = UnaryOperator.identity();
    private volatile java.util.function.Function<com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding,
            java.util.Optional<com.zl.ai.gladosclaw.capability.CapabilityPack.Loaded>> capabilityPackRestorer = binding -> java.util.Optional.empty();

    public void setCapabilityPackService(com.zl.ai.gladosclaw.capability.CapabilityPackService service) {
        capabilityPackRestorer = service == null ? binding -> java.util.Optional.empty() : service::restore;
    }

    /**
     * 表示一个子代理任务
     */
    public static class SubagentTask {
        @Getter
        @Setter
        private String id;
        @Getter
        @Setter
        private String task;
        @Getter
        @Setter
        private String label;
        @Getter
        @Setter
        private String originChannel;
        @Getter
        @Setter
        private String originChatId;
        @Getter
        @Setter
        private String status;
        @Getter
        @Setter
        private String result;
        @Getter
        @Setter
        private long created;
        private transient AgentExecutionContext executionContext;
        /** Pack content captured at dispatch; ThreadLocal values do not cross worker threads. */
        private transient com.zl.ai.gladosclaw.capability.CapabilityPackScope.Snapshot capabilityPacks;
        @Getter
        private String provider;
        @Getter
        private String actualModel;
        @Getter
        private long modelContextRevision;
        @Getter
        private String failureCode;
        @Getter
        private String failureDetail;
        /** Safe, bounded runtime diagnostic. Kept separate from the final result contract. */
        @Getter
        private String diagnostic;
        @Getter
        private String parentExecutionId;
        @Getter
        private SubagentOutcome outcome;
        @Getter
        private long startedAt;
        @Getter
        private long endedAt;
        private long executionTimeoutMs;
        @Getter
        private long queuedAt;
        @Getter
        private long lastProgressAt;
        @Getter
        private String phase;
        @Getter
        private String requestedMode;
        @Getter
        private String effectiveMode;
        @Getter
        private String modeReason;
        @Getter
        private String rootExecutionId;
        @Getter
        private String sessionId;
        @Getter
        private String parentSessionId;
        @Getter
        private String workspacePath;
        private transient ExecutionStageBudget stageBudget;
        @Getter
        private String ownerActor;
        @Getter
        private String teamId;
        @Getter
        private String teamTaskId;
        @Getter
        private String planId;
        @Getter
        private long planVersion;
        @Getter
        private long generation;
        private List<String> resources = List.of();
        @Getter
        private String parentTaskId;
        @Getter
        private int depth;
        @Getter
        private int attempt = 1;
        @Getter
        private String retryOf;
        @Getter
        private String retryKey;
        @Getter
        private String notificationState;
        @Getter
        private String notificationFailureCode;
        @Getter
        private int notificationAttempts;
        @Getter
        private long lastNotificationAt;
        @Getter
        private long lastHeartbeatAt;
        @Getter
        private long nextRetryAt;
        @Getter
        private long tokenUsage;
        @Getter
        private String resultArtifactId;
        private transient Future<?> future;
        private transient ScheduledFuture<?> queueTimeoutFuture;
        private transient ScheduledFuture<?> executionTimeoutFuture;
        private transient ScheduledFuture<?> heartbeatFuture;
        private final List<SubagentEvent> events = new CopyOnWriteArrayList<>();

        /**
         * 本任务实际使用的执行器，任务启动时绑定。
         *
         * <p>保留引用是为了让回归测试能断言子代理真实继承到的思考能力（档位集合、
         * 关闭值），而不是只检查上下文对象。{@code transient}：不参与持久化。</p>
         */
        @Getter
        private transient ReActExecutor executor;

        public SubagentTask() {
        }

        // Getter 和 Setter 方法

        public List<String> getResources() { return List.copyOf(resources == null ? List.of() : resources); }

        public String getState() { return stateFor(status); }

        public List<SubagentEvent> getEvents() { return List.copyOf(events); }

        private void setExecutionContext(AgentExecutionContext context) {
            this.executionContext = context;
            this.provider = context.providerName();
            this.actualModel = context.actualModel();
            this.modelContextRevision = context.revision();
            this.parentExecutionId = context.parentExecutionId();
            this.rootExecutionId = context.rootExecutionId();
        }

        private void setFailure(String failureCode, String failureDetail) {
            this.failureCode = failureCode;
            this.failureDetail = failureDetail;
            this.diagnostic = failureDetail;
        }

        private void restoreEvent(SubagentEvent event) {
            if (event != null) events.add(event);
        }
    }

    /** A compact, ordered progress record safe to expose through the Gateway. */
    public record SubagentEvent(String schemaVersion, String eventId, String taskId,
                                String rootExecutionId, String parentExecutionId, String sessionId,
                                long sequence, long timestamp, String state, String phase,
                                String summary) {}

    /** Uses the supplied context at invocation time; it is then fixed on the task. */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools) {
        this(contextSupplier, workspace, bus, tools, configuredDefaultConcurrency(),
                configuredDefaultConcurrency(), 0);
    }

    /**
     * Compatibility overload for callers that used to provide the runtime-wide dispatcher.
     * Subagent work now uses a dedicated dispatcher so it can run concurrently for one user
     * and be bounded independently from top-level ingress.
     */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools, FairTaskDispatcher ignoredRuntimeDispatcher) {
        this(contextSupplier, workspace, bus, tools, configuredDefaultConcurrency(),
                configuredDefaultConcurrency(), 0,
                DEFAULT_TASK_TIMEOUT_MS, DEFAULT_QUEUE_TIMEOUT_MS, DEFAULT_HEARTBEAT_MS);
    }

    /** Compatibility overload; the standalone flag no longer changes subagent scheduling. */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools, boolean standalone) {
        this(contextSupplier, workspace, bus, tools, configuredDefaultConcurrency(),
                configuredDefaultConcurrency(), 0,
                DEFAULT_TASK_TIMEOUT_MS, DEFAULT_QUEUE_TIMEOUT_MS, DEFAULT_HEARTBEAT_MS);
    }

    /** Constructor with explicit capacity, primarily for deterministic load tests. */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools, int corePoolSize, int maximumPoolSize, int queueCapacity) {
        this(contextSupplier, workspace, bus, tools, corePoolSize, maximumPoolSize, queueCapacity,
                DEFAULT_TASK_TIMEOUT_MS, DEFAULT_QUEUE_TIMEOUT_MS, DEFAULT_HEARTBEAT_MS);
    }

    /**
     * Fully configurable constructor used by production configuration and deterministic tests.
     * A queue capacity of {@code 0} selects an unbounded waiting queue. A
     * non-positive timeout disables that particular budget; heartbeat remains
     * disabled when non-positive.
     */
    public SubagentManager(Supplier<AgentExecutionContext> contextSupplier, String workspace, MessageBus bus,
                           ToolRegistry tools, int corePoolSize, int maximumPoolSize, int queueCapacity,
                           long taskTimeoutMs, long queueTimeoutMs, long heartbeatMs) {
        this.contextSupplier = contextSupplier;
        this.workspace = workspace;
        this.bus = bus;
        this.taskTimeoutMs = Math.max(0, taskTimeoutMs);
        this.queueTimeoutMs = Math.max(0, queueTimeoutMs);
        this.heartbeatMs = Math.max(0, heartbeatMs);
        this.maxNestedDepth = Math.max(0, Integer.getInteger("glados.subagent.max.depth", DEFAULT_MAX_NESTED_DEPTH));
        this.maxChildrenPerTask = Math.max(1, Integer.getInteger("glados.subagent.max.children", DEFAULT_MAX_CHILDREN_PER_TASK));
        this.maxTasksPerRoot = Math.max(1, Integer.getInteger("glados.subagent.max.root.tasks", DEFAULT_MAX_TASKS_PER_ROOT));
        this.maxActiveGlobal = Math.max(1, Integer.getInteger("glados.subagent.max.active.global", DEFAULT_MAX_ACTIVE_GLOBAL));
        this.providerConcurrency = Math.max(1, Integer.getInteger("glados.subagent.provider.concurrency", DEFAULT_PROVIDER_CONCURRENCY));
        this.maxRetainedTasks = Math.max(1, Integer.getInteger(
                "glados.subagent.max.retained.tasks", DEFAULT_MAX_RETAINED_TASKS));
        this.persistencePath = Paths.get(workspace, "state", "subagents.json");
        this.tools = tools;
        this.subagentSessions = new SessionManager(Paths.get(workspace, "sessions", "subagent").toString());
        if (corePoolSize < 1 || maximumPoolSize < corePoolSize || queueCapacity < 0) {
            throw new IllegalArgumentException("invalid subagent executor capacity");
        }
        BlockingQueue<Runnable> workQueue = queueCapacity == 0
                ? new LinkedBlockingQueue<>() : new ArrayBlockingQueue<>(queueCapacity);
        this.executor = new ThreadPoolExecutor(corePoolSize, maximumPoolSize, 60, TimeUnit.SECONDS,
                workQueue, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("subagent-pool-" + t.getId());
            return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        // Subagents have their own global budget. The runtime ingress dispatcher
        // serializes each actor, which would otherwise make one user's subagents
        // run one at a time because SpawnTool uses the authenticated user as actor.
        this.fairDispatcher = new FairTaskDispatcher(this.executor, this.maxActiveGlobal);
        this.workspaceIsolation = new WorkspaceIsolationService(workspace);
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("subagent-control-" + t.getId());
            return t;
        });
        loadPersistedTasks();
        scheduler.scheduleWithFixedDelay(this::retryPendingNotifications, 5, 5, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                int removed = workspaceIsolation.cleanupExpired();
                if (removed > 0) logger.info("清理过期子代理隔离现场", Map.of("removed", removed));
            } catch (Exception e) {
                logger.warn("清理子代理隔离现场失败", Map.of("error", String.valueOf(e.getMessage())));
            }
        }, 1, 1, TimeUnit.MINUTES);
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                maybeCleanupOldTasks();
            } catch (Exception e) {
                logger.warn("清理过期子代理任务失败", Map.of("error", String.valueOf(e.getMessage())));
            }
        }, 10, 10, TimeUnit.MINUTES);
    }

    private static int configuredDefaultConcurrency() {
        return Math.max(1, Integer.getInteger(
                "glados.subagent.max.active.global", DEFAULT_MAX_ACTIVE_GLOBAL));
    }

    /** Describes the subagent-only fair queue and its independent concurrency budget. */
    public Map<String, Object> schedulingDiagnostics() {
        return Map.of(
                "mode", "subagent-dedicated",
                "sharedDispatcher", false,
                "dispatcherIdentity", Integer.toHexString(System.identityHashCode(fairDispatcher)),
                "fairnessScope", "subagent-only",
                "maxActiveGlobal", maxActiveGlobal);
    }

    private void loadPersistedTasks() {
        String json = AtomicJsonStore.readOrNull(persistencePath);
        if (json == null || json.isBlank()) return;
        try {
            JsonNode root = JSON.readTree(json);
            if (!root.isObject() || root.path("schemaVersion").asInt(1) > PERSISTENCE_SCHEMA_VERSION) {
                logger.warn("Ignoring unsupported subagent persistence schema", Map.of("path", persistencePath.toString()));
                return;
            }
            JsonNode retryNode = root.path("retryRequests");
            if (retryNode.isObject()) retryNode.fields().forEachRemaining(entry -> retryRequests.put(entry.getKey(), entry.getValue().asText()));
            int maxId = 0;
            for (JsonNode node : root.path("tasks")) {
                SubagentTask task = restoreTask(node);
                if (task == null || task.getId() == null || task.getId().isBlank()) continue;
                String status = task.getStatus();
                if (status != null && !isTerminal(status)) {
                    task.setStatus(RECOVERY_REQUIRED);
                    task.phase = "recovery_required";
                    task.outcome = SubagentOutcome.RECOVERY_REQUIRED;
                    task.setFailure("RECOVERY_REQUIRED", "服务重启时任务未确认终态；请核查外部副作用后重试");
                    task.setResult("任务在服务重启时未确认终态，需要人工核查后再重试。");
                    task.endedAt = System.currentTimeMillis();
                    task.notificationState = "NOT_REQUIRED";
                }
                tasks.put(task.getId(), task);
                executionToTask.put("subagent-exec-" + task.getId(), task.getId());
                int dash = task.getId().lastIndexOf('-');
                if (dash >= 0) {
                    try { maxId = Math.max(maxId, Integer.parseInt(task.getId().substring(dash + 1))); }
                    catch (NumberFormatException ignored) { }
                }
            }
            nextId.set(maxId + 1);
            persistAll();
        } catch (Exception e) {
            logger.warn("Failed to load subagent persistence", Map.of("path", persistencePath.toString(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private SubagentTask restoreTask(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        SubagentTask task = new SubagentTask();
        task.setId(text(node, "taskId", null));
        task.setTask(text(node, "task", ""));
        task.setLabel(text(node, "label", ""));
        task.setOriginChannel(text(node, "originChannel", "internal"));
        task.setOriginChatId(text(node, "originChatId", "direct"));
        task.setStatus(text(node, "status", FAILED));
        task.setResult(text(node, "result", null));
        task.setCreated(node.path("createdAt").asLong());
        task.queuedAt = node.path("queuedAt").asLong(task.created);
        task.startedAt = node.path("startedAt").asLong();
        task.endedAt = node.path("endedAt").asLong();
        task.lastProgressAt = node.path("lastProgressAt").asLong();
        task.phase = text(node, "phase", "unknown");
        task.requestedMode = text(node, "requestedMode", "background");
        task.effectiveMode = text(node, "effectiveMode", "background");
        task.modeReason = text(node, "modeReason", "");
        task.parentExecutionId = text(node, "parentExecutionId", "");
        task.rootExecutionId = text(node, "rootExecutionId", "");
        task.sessionId = text(node, "sessionId", "");
        task.parentSessionId = text(node, "parentSessionId", task.getOriginChannel() + ":" + task.getOriginChatId());
        task.workspacePath = text(node, "workspacePath", null);
        task.provider = text(node, "provider", "");
        task.actualModel = text(node, "actualModel", "");
        task.ownerActor = text(node, "ownerActor", "owner");
        task.teamId = text(node, "teamId", null);
        task.teamTaskId = text(node, "teamTaskId", null);
        task.planId = text(node, "planId", null);
        task.planVersion = node.path("planVersion").asLong();
        task.generation = node.path("generation").asLong();
        task.resources = new ArrayList<>();
        for (JsonNode resource : node.path("resources")) if (resource.isTextual()) task.resources.add(resource.asText());
        task.parentTaskId = text(node, "parentTaskId", null);
        task.depth = Math.max(0, node.path("depth").asInt());
        task.failureCode = text(node, "failureCode", null);
        task.failureDetail = text(node, "failureDetail", null);
        task.diagnostic = text(node, "diagnostic", task.failureDetail);
        task.attempt = Math.max(1, node.path("attempt").asInt(1));
        task.retryOf = text(node, "retryOf", null);
        task.retryKey = text(node, "retryKey", null);
        List<com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding> restoredPacks = new ArrayList<>();
        for (JsonNode binding : node.path("capabilityPacks")) {
            if (binding.path("id").isTextual()) restoredPacks.add(
                    new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                            binding.path("id").asText(), binding.path("version").asText(""),
                            binding.path("contentHash").asText(""), binding.path("enabledBy").asText("user"), null));
        }
        task.capabilityPacks = new com.zl.ai.gladosclaw.capability.CapabilityPackScope.Snapshot(
                restoredPacks.stream().map(capabilityPackRestorer)
                        .flatMap(java.util.Optional::stream)
                        .map(pack -> new com.zl.ai.gladosclaw.capability.CapabilityPackScope.Entry(pack, null))
                        .toList(), false);
        task.notificationState = text(node, "notificationState", "NOT_REQUIRED");
        task.notificationFailureCode = text(node, "notificationFailureCode", null);
        task.notificationAttempts = node.path("notificationAttempts").asInt();
        task.lastNotificationAt = node.path("lastNotificationAt").asLong();
        task.lastHeartbeatAt = node.path("lastHeartbeatAt").asLong();
        task.nextRetryAt = node.path("nextRetryAt").asLong();
        task.tokenUsage = Math.max(0, node.path("tokenUsage").asLong());
        task.resultArtifactId = text(node, "resultArtifactId", null);
        String outcome = text(node, "outcome", null);
        if (outcome != null) {
            try { task.outcome = SubagentOutcome.valueOf(outcome); } catch (IllegalArgumentException ignored) { }
        }
        for (JsonNode eventNode : node.path("events")) {
            try { task.restoreEvent(JSON.treeToValue(eventNode, SubagentEvent.class)); }
            catch (Exception ignored) { }
        }
        return task;
    }

    private static String text(JsonNode node, String name, String fallback) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? fallback : value.asText(fallback);
    }

    private void persistAll() {
        synchronized (persistenceLock) {
            try {
                ObjectNode root = JSON.createObjectNode();
                root.put("schemaVersion", PERSISTENCE_SCHEMA_VERSION);
                root.put("updatedAt", System.currentTimeMillis());
                ObjectNode keys = root.putObject("retryRequests");
                retryRequests.forEach(keys::put);
                ArrayNode array = root.putArray("tasks");
                for (SubagentTask task : tasks.values()) array.add(persistedTaskNode(task));
                // A cancelled provider may leave its worker interrupted. Clear the
                // flag only for the short atomic write, then restore it for the
                // executor's cancellation semantics.
                boolean interrupted = Thread.interrupted();
                try {
                    AtomicJsonStore.write(persistencePath, JSON.writeValueAsString(root));
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            } catch (Exception e) {
                logger.error("Failed to persist subagent tasks", Map.of("path", persistencePath.toString(),
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
    }

    private ObjectNode persistedTaskNode(SubagentTask task) {
        // The caller may already hold one task lock. Do not acquire other task
        // locks here: concurrent completions must never deadlock persistence.
        ObjectNode node = taskNode(task, true);
        node.put("task", sanitizeForPersistence(task.getTask()));
        if (task.getResult() != null) node.put("result", sanitizeForPersistence(task.getResult()));
        if (task.getFailureDetail() != null) node.put("failureDetail", sanitizeForPersistence(task.getFailureDetail()));
        if (task.getDiagnostic() != null) node.put("diagnostic", sanitizeDiagnosticText(task.getDiagnostic()));
        node.put("originChannel", task.getOriginChannel());
        node.put("originChatId", task.getOriginChatId());
        node.put("provider", task.getProvider());
        node.put("actualModel", task.getActualModel());
        node.put("modeReason", task.getModeReason());
        node.put("ownerActor", task.getOwnerActor());
        if (task.getTeamId() != null) node.put("teamId", task.getTeamId());
        if (task.getTeamTaskId() != null) node.put("teamTaskId", task.getTeamTaskId());
        if (task.getPlanId() != null) node.put("planId", task.getPlanId());
        node.put("planVersion", task.getPlanVersion());
        node.put("generation", task.getGeneration());
        node.set("resources", JSON.valueToTree(task.getResources()));
        if (task.getParentTaskId() != null) node.put("parentTaskId", task.getParentTaskId());
        node.put("depth", task.getDepth());
        if (task.getRetryOf() != null) node.put("retryOf", task.getRetryOf());
        if (task.getRetryKey() != null) node.put("retryKey", task.getRetryKey());
        node.put("notificationState", task.getNotificationState());
        if (task.getNotificationFailureCode() != null) node.put("notificationFailureCode", task.getNotificationFailureCode());
        node.put("notificationAttempts", task.getNotificationAttempts());
        node.put("lastNotificationAt", task.getLastNotificationAt());
        node.put("lastHeartbeatAt", task.getLastHeartbeatAt());
        node.put("nextRetryAt", task.getNextRetryAt());
        node.put("tokenUsage", task.getTokenUsage());
        if (task.getResultArtifactId() != null) node.put("resultArtifactId", task.getResultArtifactId());
        node.put("executorBound", task.executor != null);
        return node;
    }

    private static String sanitizeForPersistence(String value) {
        if (value == null) return null;
        String result = BEARER_TOKEN.matcher(value).replaceAll("Bearer [REDACTED]");
        result = SENSITIVE_ASSIGNMENT.matcher(result).replaceAll("$1=[REDACTED]");
        return COMMON_API_KEY.matcher(result).replaceAll("[REDACTED]");
    }

    /** Applies the current Harness team resource policy to future dispatches. */
    public void setResourceConflictPolicy(ResourceConflictPolicy policy) {
        this.resourceConflictPolicy = policy == null ? ResourceConflictPolicy.REJECT : policy;
    }

    /** Applies the Harness team budget to newly started provider requests. */
    public void setTeamTokenBudget(long budgetTokens) {
        this.teamTokenBudget = Math.max(0, budgetTokens);
        teamBudgetLedger.setBudgetTokens(this.teamTokenBudget);
    }

    /** Shares the Harness ledger with regular team-agent execution. */
    public void setTeamTokenBudgetLedger(TeamTokenBudgetLedger ledger) {
        if (ledger == null) throw new IllegalArgumentException("shared team token ledger is required");
        this.teamBudgetLedger = ledger;
        this.teamBudgetLedger.setBudgetTokens(teamTokenBudget);
    }

    public void setStageBudgetLimits(ExecutionStageBudget.Limits limits) {
        this.stageBudgetLimits = limits == null ? ExecutionStageBudget.Limits.unlimited(0) : limits;
    }

    /** Changes the timeout for newly started tasks; running tasks retain their snapshot. */
    public void setTaskTimeoutMinutes(int minutes) {
        if (minutes < 1 || minutes > 120) throw new IllegalArgumentException("subagent timeout must be 1..120 minutes");
        this.taskTimeoutMs = TimeUnit.MINUTES.toMillis(minutes);
    }

    /** Injects the runtime-owned model resolver; blank configuration keeps identity semantics. */
    public void setSubagentModelResolver(UnaryOperator<AgentExecutionContext> resolver) {
        this.subagentModelResolver = resolver == null ? UnaryOperator.identity() : resolver;
    }

    /** Returns current usage for one team run without exposing task IDs as metrics labels. */
    public long getTeamTokenUsage(String teamId, long generation) {
        if (teamId == null || teamId.isBlank()) return 0;
        return teamBudgetLedger.getUsage(teamId, generation);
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

    /** Explicit parent context for isolated evaluation tasks; preserves authority and cancellation. */
    public String spawnAndWait(String task, String label, String channel, String chatId,
                               String ownerActor, AgentExecutionContext context) {
        return spawnAndWaitStream(task, label, null, context, ownerActor, channel, chatId);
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
        return spawnAndWaitStream(task, label, callback, executionContext, "owner");
    }

    public String spawnAndWaitStream(String task, String label, LLMProvider.EnhancedStreamCallback callback,
                                     AgentExecutionContext executionContext, String ownerActor) {
        return spawnAndWaitStream(task, label, callback, executionContext, ownerActor, "internal", "sync");
    }

    public String spawnAndWaitStream(String task, String label, LLMProvider.EnhancedStreamCallback callback,
                                     AgentExecutionContext executionContext, String ownerActor,
                                     String parentChannel, String parentChatId) {
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("task must not be blank");
        }
        if (executionContext == null) {
            throw new IllegalArgumentException("parent execution context must not be null");
        }
        maybeCleanupOldTasks();
        ParentLink parentLink = validateNestedDispatch(executionContext);

        String taskId = "subagent-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + nextId.getAndIncrement();

        SubagentTask subagentTask = new SubagentTask();
        subagentTask.capabilityPacks = com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().withoutChecklist();
        subagentTask.setId(taskId);
        subagentTask.setTask(task);
        subagentTask.setLabel(label != null ? label : "");
        subagentTask.setOriginChannel("internal");
        subagentTask.setOriginChatId("sync");
        subagentTask.setStatus(STARTING);
        subagentTask.phase = "starting";
        subagentTask.setCreated(System.currentTimeMillis());
        subagentTask.queuedAt = subagentTask.created;
        subagentTask.requestedMode = "sync";
        subagentTask.effectiveMode = "sync";
        subagentTask.modeReason = "结果需要返回当前推理轮次";
        subagentTask.parentSessionId = (parentChannel == null || parentChannel.isBlank() ? "internal" : parentChannel)
                + ":" + (parentChatId == null || parentChatId.isBlank() ? "sync" : parentChatId);
        subagentTask.sessionId = "subagent:" + taskId;
        subagentTask.ownerActor = ownerActor == null || ownerActor.isBlank() ? "owner" : ownerActor;
        subagentTask.parentTaskId = parentLink.taskId();
        subagentTask.depth = parentLink.depth();
        subagentTask.setExecutionContext(deriveChildContext(executionContext, taskId, false));
        subagentTask.notificationState = "NOT_REQUIRED";

        tasks.put(taskId, subagentTask);
        executionToTask.put("subagent-exec-" + taskId, taskId);
        persistAll();

        logger.info("Spawned sync subagent", Map.of(
                "task_id", taskId,
                "label", label != null ? label : "",
                "task_preview", task.length() > 50 ? task.substring(0, 50) + "..." : task
        ));

        // 通过回调输出子代理开始事件
        if (callback != null) {
            callback.onEvent(StreamEvent.subagentStart(taskId, task, label,
                    subagentTask.getRootExecutionId(), subagentTask.getParentExecutionId(),
                    subagentTask.getSessionId(), 1L, subagentTask.getProvider(),
                    subagentTask.getActualModel(), subagentTask.getAttempt(), subagentTask.getRetryOf()));
        }

        // 同步执行，阻塞当前线程直到子 Agent 完成
        runTaskSyncWithStream(subagentTask, callback);

        // 通过回调输出子代理结束事件
        if (callback != null) {
            boolean success = "completed".equals(subagentTask.getStatus());
            callback.onEvent(StreamEvent.subagentEnd(taskId,
                    compactSubagentEventResult(subagentTask.getResult()), success,
                    subagentTask.getRootExecutionId(), subagentTask.getParentExecutionId(),
                    subagentTask.getSessionId(), subagentTask.getEvents().size(), subagentTask.getProvider(),
                    subagentTask.getActualModel(), subagentTask.getAttempt(), subagentTask.getRetryOf()));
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
        synchronized (task) {
            task.startedAt = System.currentTimeMillis();
            task.setStatus(RUNNING);
            task.phase = "model_request";
            emit(task, RUNNING, "正在执行子代理任务");
            scheduleExecutionControls(task);
        }
        List<Message> messages = new ArrayList<>();
        String sessionKey = "subagent:" + task.getId();

        try {
            prepareIsolatedWorkspace(task);
            if (task.workspacePath != null) {
                WorkspaceContext.set(task.workspacePath);
                messages.add(new Message("system", "本次工程任务必须在隔离工作区执行：" + task.workspacePath
                        + "。禁止回写共享根目录。"));
            }
            messages.add(new Message("system",
                    "你是一个子代理。独立完成给定的任务并报告结果。" +
                            "你可以使用提供的工具来完成任务。" +
                            "完成后，用简洁明了的方式汇报结果。"));
            messages.add(new Message("user", task.getTask()));

            String packPrompt = com.zl.ai.gladosclaw.capability.CapabilityPackSection.render(task.capabilityPacks);
            if (!packPrompt.isBlank()) messages.add(0, new Message("system", packPrompt));
            bindSubagentOwner(sessionKey, task);
            // 使用默认的 maxTokens（子代理场景下不使用模型特定的上下文窗口）
            AgentExecutionContext context = task.executionContext;
            ReActExecutor reActExecutor;
            String result;
            try (com.zl.ai.gladosclaw.capability.CapabilityPackScope.Reclaim ignoredPacks =
                         com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(task.capabilityPacks)) {
            reActExecutor = createExecutor(context, subagentSessions, task);
            task.executor = reActExecutor;

            if (callback != null) {
                // 使用流式执行，将子代理的输出通过回调传递
                LLMProvider.EnhancedStreamCallback childCallback = event -> {
                    if (event != null && event.getType() == StreamEvent.EventType.CONTENT) {
                        callback.onEvent(StreamEvent.subagentContent(task.getId(), event.getContent(),
                                task.getRootExecutionId(), task.getParentExecutionId(), task.getSessionId(),
                                task.getEvents().size(), task.getProvider(), task.getActualModel(),
                                task.getAttempt(), task.getRetryOf()));
                    }
                };
                result = reActExecutor.executeStream(messages, sessionKey, childCallback,
                        context.cancellationToken());
            } else {
                result = reActExecutor.execute(messages, sessionKey, context.cancellationToken());
            }
            }

            if (reActExecutor.getStageBudgetFailure() != null) {
                markStageBudgetExceeded(task, reActExecutor.getStageBudgetFailure());
            } else if (reActExecutor.isTokenBudgetExceeded()) {
                markBudgetExceeded(task);
            } else if (!markSuccess(task, result)) {
                markStoppedByInterruption(task, "任务在完成前已被取消");
            }

            logger.info("Sync subagent task completed", Map.of(
                    "task_id", task.getId(),
                    "result_length", task.getResult().length()
            ));
        } catch (Exception e) {
            recordFailure(task, e, "Sync subagent task failed");
        } finally {
            WorkspaceContext.clear();
            unbindSubagentOwner(sessionKey);
            cancelScheduledControls(task);
            persistAll();
        }
    }

    /**
     * 异步生成一个新的子代理任务（fire-and-forget 模式）。
     * 子代理在后台线程中运行，完成后通过 MessageBus 通知主 Agent。
     */
    public String spawn(String task, String label, String originChannel, String originChatId) {
        return spawn(task, label, originChannel, originChatId, "owner", contextSupplier.get());
    }

    public String spawn(String task, String label, String originChannel, String originChatId,
                        AgentExecutionContext executionContext) {
        return spawn(task, label, originChannel, originChatId, "owner", executionContext);
    }

    /** Submits a background task without ever running it on the caller thread. */
    public String spawn(String task, String label, String originChannel, String originChatId,
                        String ownerActor, AgentExecutionContext executionContext) {
        return spawn(task, label, originChannel, originChatId, ownerActor, executionContext,
                1, null, null, null, null, null, 0, 0, List.of());
    }

    /** Unified team dispatch entry. Team metadata is persisted with the task. */
    public String spawnForTeam(String task, String label, String originChannel, String originChatId,
                               String ownerActor, String teamId, String teamTaskId, String planId,
                               long planVersion, long generation) {
        return spawnForTeam(task, label, originChannel, originChatId, ownerActor, teamId, teamTaskId,
                planId, planVersion, generation, List.of());
    }

    public String spawnForTeam(String task, String label, String originChannel, String originChatId,
                               String ownerActor, String teamId, String teamTaskId, String planId,
                               long planVersion, long generation, List<String> resources) {
        if (teamId == null || teamId.isBlank() || teamTaskId == null || teamTaskId.isBlank()) {
            throw new IllegalArgumentException("teamId and teamTaskId are required");
        }
        return spawn(task, label, originChannel, originChatId, ownerActor, contextSupplier.get(),
                1, null, null, teamId, teamTaskId, planId, planVersion, generation, resources);
    }

    /** Chooses background execution only when the caller explicitly removes the
     * dependency on this reasoning turn; otherwise the safe default is sync. */
    public String spawnAuto(String task, String label, String originChannel, String originChatId,
                            String ownerActor, AgentExecutionContext executionContext,
                            boolean requiresResult) {
        return spawnAuto(task, label, originChannel, originChatId, ownerActor, executionContext,
                requiresResult, null);
    }

    public String spawnAuto(String task, String label, String originChannel, String originChatId,
                            String ownerActor, AgentExecutionContext executionContext,
                            boolean requiresResult, LLMProvider.EnhancedStreamCallback callback) {
        if (requiresResult) {
            return spawnAndWaitStream(task, label, callback, executionContext, ownerActor,
                    originChannel, originChatId);
        }
        String raw = spawn(task, label, originChannel, originChatId, ownerActor, executionContext);
        try {
            String taskId = JSON.readTree(raw).path("taskId").asText();
            SubagentTask selected = tasks.get(taskId);
            if (selected != null) {
                selected.requestedMode = "auto";
                selected.modeReason = "调用方明确声明无需当前推理轮次结果，自动选择后台";
                persistAll();
                return taskSummaryJson(selected);
            }
        } catch (Exception ignored) {
            // Keep the original structured spawn response as the diagnostic result.
        }
        return raw;
    }

    private String spawn(String task, String label, String originChannel, String originChatId,
                         String ownerActor, AgentExecutionContext executionContext,
                         int attempt, String retryOf, String retryKey,
                         String teamId, String teamTaskId, String planId,
                         long planVersion, long generation, List<String> resources) {
        return spawn(task, label, originChannel, originChatId, ownerActor, executionContext,
                attempt, retryOf, retryKey, teamId, teamTaskId, planId, planVersion, generation,
                resources, null, null);
    }

    /**
     * Creates a background attempt. A non-null lineage override is used only by retry:
     * retrying from a control session must not recalculate ancestry from that session.
     */
    private String spawn(String task, String label, String originChannel, String originChatId,
                         String ownerActor, AgentExecutionContext executionContext,
                         int attempt, String retryOf, String retryKey,
                         String teamId, String teamTaskId, String planId,
                         long planVersion, long generation, List<String> resources,
                         ParentLink lineageOverride, SubagentTask retrySource) {
        // 定期清理过期任务
        maybeCleanupOldTasks();

        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("task must not be blank");
        }
        if (executionContext == null) {
            throw new IllegalArgumentException("parent execution context must not be null");
        }
        ParentLink parentLink = lineageOverride == null
                ? validateNestedDispatch(executionContext) : validateRetryLineage(lineageOverride, retrySource);

        String taskId = "subagent-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + nextId.getAndIncrement();

        SubagentTask subagentTask = new SubagentTask();
        subagentTask.capabilityPacks = retrySource == null
                ? com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().withoutChecklist()
                : retrySource.capabilityPacks;
        subagentTask.setId(taskId);
        subagentTask.setTask(task);
        subagentTask.setLabel(label != null ? label : "");
        subagentTask.setOriginChannel(originChannel != null ? originChannel : "cli");
        subagentTask.setOriginChatId(originChatId != null ? originChatId : "direct");
        subagentTask.setStatus(QUEUED);
        subagentTask.phase = "queued";
        subagentTask.setCreated(System.currentTimeMillis());
        subagentTask.queuedAt = subagentTask.created;
        subagentTask.requestedMode = "background";
        subagentTask.effectiveMode = "background";
        subagentTask.modeReason = "独立任务进入后台队列，不阻塞当前推理线程";
        subagentTask.sessionId = originChannel + ":" + (originChatId != null ? originChatId : "direct");
        subagentTask.parentSessionId = subagentTask.sessionId;
        subagentTask.ownerActor = ownerActor == null || ownerActor.isBlank() ? "owner" : ownerActor;
        subagentTask.teamId = teamId;
        subagentTask.teamTaskId = teamTaskId;
        subagentTask.planId = planId;
        subagentTask.planVersion = planVersion;
        subagentTask.generation = generation;
        subagentTask.resources = resources == null ? List.of() : resources.stream()
                .filter(resource -> resource != null && !resource.isBlank()).distinct().toList();
        subagentTask.parentTaskId = parentLink.taskId();
        subagentTask.depth = parentLink.depth();
        if (parentLink.taskId() != null) {
            SubagentTask parent = tasks.get(parentLink.taskId());
            if (parent != null) {
                if (parent.getTeamId() != null && subagentTask.teamId != null
                        && !parent.getTeamId().equals(subagentTask.teamId)) {
                    throw new IllegalArgumentException("嵌套子代理不能切换所属团队");
                }
                subagentTask.teamId = parent.getTeamId();
                subagentTask.teamTaskId = parent.getTeamTaskId();
                subagentTask.planId = parent.getPlanId();
                subagentTask.planVersion = parent.getPlanVersion();
                subagentTask.generation = parent.getGeneration();
                subagentTask.resources = mergeResources(parent.getResources(), subagentTask.resources);
            }
        }
        subagentTask.setExecutionContext(retrySource == null
                ? deriveChildContext(executionContext, taskId, true)
                : deriveRetryContext(executionContext, taskId, retrySource));
        subagentTask.attempt = Math.max(1, attempt);
        subagentTask.retryOf = retryOf;
        subagentTask.retryKey = retryKey;
        subagentTask.notificationState = "PENDING";

        String quotaFailure;
        synchronized (dispatchLock) {
            quotaFailure = quotaFailure(subagentTask);
            if (quotaFailure != null) {
                subagentTask.setStatus(REJECTED);
                subagentTask.phase = "quota_rejected";
                subagentTask.outcome = SubagentOutcome.REJECTED;
                subagentTask.endedAt = System.currentTimeMillis();
                subagentTask.setFailure("SUBAGENT_QUOTA_EXCEEDED", quotaFailure);
                subagentTask.setResult("子代理未启动：" + quotaFailure + "，请等待现有任务完成后重试。");
                scheduleRetryBackoff(subagentTask);
                tasks.put(taskId, subagentTask);
                emit(subagentTask, REJECTED, quotaFailure);
            } else {
                tasks.put(taskId, subagentTask);
                executionToTask.put("subagent-exec-" + taskId, taskId);
                emit(subagentTask, QUEUED, "任务已排队");
            }
        }
        if (quotaFailure != null) {
            persistAll();
            sendTaskCompletion(subagentTask);
            return taskSummaryJson(subagentTask);
        }
        persistAll();
        scheduleQueueTimeout(subagentTask);

        try {
            Future<?> future = fairDispatcher.enqueue(subagentTask.getId(), subagentTask.getOwnerActor(),
                    () -> runTask(subagentTask));
            subagentTask.future = future;
        } catch (RejectedExecutionException rejected) {
            subagentTask.setStatus(REJECTED);
            subagentTask.phase = "rejected";
            subagentTask.outcome = SubagentOutcome.REJECTED;
            subagentTask.endedAt = System.currentTimeMillis();
            subagentTask.setFailure("SUBAGENT_CAPACITY_EXCEEDED", "后台队列已满，请稍后重试");
            subagentTask.setResult("子代理未启动：后台容量已满，请稍后重试。");
            scheduleRetryBackoff(subagentTask);
            emit(subagentTask, REJECTED, "后台队列已满，请稍后重试");
            cancelScheduledControls(subagentTask);
            persistAll();
            sendTaskCompletion(subagentTask);
            logger.warn("Subagent task rejected because executor is saturated", Map.of("task_id", taskId));
        }

        logger.info("Spawned subagent", Map.of(
                "task_id", taskId,
                "label", label != null ? label : "",
                "task_preview", task.length() > 50 ? task.substring(0, 50) + "..." : task
        ));
        return taskSummaryJson(subagentTask);
    }

    private void runTask(SubagentTask task) {
        boolean resourceLeaseAcquired = false;
        boolean executionStarted = false;
        String sessionKey = "subagent:" + task.getId();
        synchronized (task) {
            if (isTerminal(task.getStatus())) return;
            if (task.executionContext.cancellationToken().isCancelled()) {
                markStoppedByInterruption(task, "任务在启动前已被取消");
                return;
            }
            task.setStatus(STARTING);
            task.phase = "starting";
            task.startedAt = System.currentTimeMillis();
            task.executionTimeoutMs = taskTimeoutMs;
            emit(task, STARTING, "工作线程已接手任务");
            executionStarted = true;
        }

        try {
            resourceLeaseAcquired = acquireResourceLease(task);
            if (!resourceLeaseAcquired) {
                if (task.executionContext.cancellationToken().isCancelled() || isTerminal(task.getStatus())) {
                    markStoppedByInterruption(task, "任务在获得团队资源前已被取消");
                } else {
                    recordFailure(task, new IllegalStateException("无法获得团队资源租约"),
                            "Subagent resource lease acquisition failed");
                }
                return;
            }
            synchronized (task) {
                if (isTerminal(task.getStatus())) {
                    return;
                }
                if (task.executionContext.cancellationToken().isCancelled()) {
                    markStoppedByInterruption(task, "任务在开始模型请求前已被取消");
                    return;
                }
                cancelFuture(task.queueTimeoutFuture);
                task.setStatus(RUNNING);
                task.phase = "model_request";
                emit(task, RUNNING, "正在执行子代理任务");
                scheduleExecutionControls(task);
            }

            // 为子代理构建消息
            List<Message> messages = new ArrayList<>();
            prepareIsolatedWorkspace(task);
            if (task.workspacePath != null) {
                WorkspaceContext.set(task.workspacePath);
                messages.add(new Message("system", "本次工程任务必须在隔离工作区执行：" + task.workspacePath
                        + "。禁止回写共享根目录。"));
            }
            messages.add(new Message("system",
                    "你是一个子代理。独立完成给定的任务并报告结果。" +
                            "你可以使用提供的工具来完成任务。" +
                            "完成后，用简洁明了的方式汇报结果。"));
            messages.add(new Message("user", task.getTask()));

            String packPrompt = com.zl.ai.gladosclaw.capability.CapabilityPackSection.render(task.capabilityPacks);
            if (!packPrompt.isBlank()) messages.add(0, new Message("system", packPrompt));
            // 为子代理创建独立的会话管理器
            bindSubagentOwner(sessionKey, task);

            // 使用默认的 maxTokens（子代理场景下不使用模型特定的上下文窗口）
            AgentExecutionContext context = task.executionContext;
            ReActExecutor childExecutor;
            String result;
            try (com.zl.ai.gladosclaw.capability.CapabilityPackScope.Reclaim ignoredPacks =
                         com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(task.capabilityPacks)) {
            childExecutor = createExecutor(context, subagentSessions, task);
            task.executor = childExecutor;
            result = childExecutor.execute(messages, sessionKey, context.cancellationToken());
            }

            if (childExecutor.getStageBudgetFailure() != null) {
                markStageBudgetExceeded(task, childExecutor.getStageBudgetFailure());
            } else if (childExecutor.isTokenBudgetExceeded()) {
                markBudgetExceeded(task);
            } else if (!markSuccess(task, result)) {
                markStoppedByInterruption(task, "任务执行期间收到取消请求");
            }

            logger.info("Subagent task completed", Map.of(
                    "task_id", task.getId(),
                    "result_length", task.getResult().length()
            ));
        } catch (Exception e) {
            if (executionStarted) recordFailure(task, e, "Subagent task failed");
        } finally {
            WorkspaceContext.clear();
            unbindSubagentOwner(sessionKey);
            if (executionStarted) {
                cancelScheduledControls(task);
                persistAll();
                // 发送通知消息回主 Agent
                sendTaskCompletion(task);
            }
            if (resourceLeaseAcquired) releaseResourceLease(task);
        }
    }

    /**
     * 发送任务完成通知
     */
    private void sendTaskCompletion(SubagentTask task) {
        if (CANCELLED.equals(task.getStatus())) {
            task.notificationState = "NOT_REQUIRED";
            persistAll();
            return;
        }
        if (bus == null) {
            task.notificationState = "NOT_REQUIRED";
            persistAll();
            return;
        }
        synchronized (task) {
            if ("DELIVERED".equals(task.notificationState)) return;
            task.notificationState = "DELIVERY_IN_PROGRESS";
            task.notificationFailureCode = null;
            task.notificationAttempts++;
            task.lastNotificationAt = System.currentTimeMillis();
            persistAll();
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

        try {
            InboundMessage message = new InboundMessage(
                    "system",
                    "subagent:" + task.getId(),
                    task.getOriginChannel() + ":" + task.getOriginChatId(),
                    announceContent
            );
            message.setMetadata(Map.of("subagentTaskId", task.getId(),
                    "deliveryId", "subagent-result-" + task.getId() + "-" + task.getAttempt(),
                    "continuation", String.valueOf("background".equals(task.getEffectiveMode())),
                    "sourceKind", "subagent-settled",
                    "sourceForm", "notice",
                    "parentExecutionId", task.getParentExecutionId(),
                    "rootExecutionId", task.getRootExecutionId()));
            MessageBus.PublishResult delivery = bus.tryPublishInbound(message);
            if (delivery == MessageBus.PublishResult.ACCEPTED) {
                task.notificationState = "DELIVERED";
                task.nextRetryAt = 0;
            } else {
                task.notificationState = "PENDING";
                task.notificationFailureCode = "INBOUND_QUEUE_FULL";
                scheduleRetryBackoff(task);
            }
        } catch (RuntimeException deliveryFailure) {
            task.notificationState = "PENDING";
            task.notificationFailureCode = deliveryFailure instanceof com.zl.ai.gladosclaw.bus.BusClosedException
                    ? "BUS_CLOSED" : "DELIVERY_FAILED";
            scheduleRetryBackoff(task);
            logger.warn("Subagent completion notification pending retry", Map.of(
                    "task_id", task.getId(), "error", deliveryFailure.getMessage() == null
                            ? deliveryFailure.getClass().getSimpleName() : deliveryFailure.getMessage()));
        }
        persistAll();
    }

    private void retryPendingNotifications() {
        if (bus == null) return;
        long now = System.currentTimeMillis();
        for (SubagentTask task : tasks.values()) {
            if (isTerminal(task.getStatus()) && "PENDING".equals(task.getNotificationState())
                    && task.getNextRetryAt() <= now) {
                sendTaskCompletion(task);
            }
        }
    }

    /** Restores the immutable execution snapshot for every subagent invocation path. */
    private ReActExecutor createExecutor(AgentExecutionContext context, SessionManager sessions) {
        return createExecutor(context, sessions, null);
    }

    private void prepareIsolatedWorkspace(SubagentTask task) {
        if (task == null || task.getTeamId() == null || task.getTeamId().isBlank()) return;
        if (task.workspacePath != null) {
            WorkspaceContext.set(task.workspacePath);
            return;
        }
        try {
            task.workspacePath = workspaceIsolation.prepare(task.getId(), task.getAttempt()).toString();
            persistAll();
        } catch (Exception e) {
            logger.error("Isolation workspace preparation failed", Map.of(
                    "taskId", String.valueOf(task.getId()),
                    "attempt", String.valueOf(task.getAttempt()),
                    "error", String.valueOf(e.getMessage()),
                    "cause", e.getCause() == null ? "none" : String.valueOf(e.getCause().getMessage())));
            throw new IllegalStateException("无法建立工程任务隔离工作区，已阻止回退到共享目录", e);
        }
    }

    private ReActExecutor createExecutor(AgentExecutionContext context, SessionManager sessions, SubagentTask task) {
        ReActExecutor executor = new ReActExecutor(context.provider(), tools, sessions,
                context.actualModel(), context.providerName(), context.maxIterations(), context.maxTokens());
        executor.setModelContextWindow(context.modelContextWindow());
        executor.setThinkingEnabled(context.thinkingEnabled());
        executor.setReasoningProtocol(context.reasoningProtocol());
        executor.setReasoningLevel(context.reasoningLevel());
        // 档位能力必须随上下文一起继承：只拷协议/档位会让子代理永远发不出显式关闭
        // （一律回报 cannot_disable），也无法按声明集合校验档位。
        executor.setReasoningLevels(context.reasoningLevels());
        executor.setReasoningDisableValue(context.reasoningDisableValue());
        executor.setTemperature(context.temperature());
        executor.setMaxParallelToolCalls(context.maxParallelToolCalls());
        executor.setTokenUsageStore(context.tokenUsageStore());
        executor.setHookDispatcher(context.hookDispatcher());
        executor.setSecurityApprovalService(securityApprovalService);
        executor.setExecutionContext(context);
        executor.setExecutionWorkspace(task == null ? null : task.getWorkspacePath());
        boolean configured = stageBudgetLimits.maxModelRequests() > 0 || stageBudgetLimits.modelTokenBudget() > 0
                || stageBudgetLimits.maxToolCalls() > 0 || stageBudgetLimits.toolExecutionBudgetMs() > 0
                || stageBudgetLimits.maxRetries() != 5 || stageBudgetLimits.modelRequestTimeoutMs() > 0
                || stageBudgetLimits.approvalTimeoutMs() > 0 || stageBudgetLimits.approvalTotalBudgetMs() > 0;
        ExecutionStageBudget.Limits effectiveLimits = configured
                ? stageBudgetLimits
                : ExecutionStageBudget.Limits.unlimited(context.maxIterations());
        ExecutionStageBudget budget = new ExecutionStageBudget(effectiveLimits);
        executor.setStageBudget(budget);
        if (task != null) task.stageBudget = budget;
        if (task != null) executor.setProviderCallLimiter(providerPermit(task));
        if (task != null && task.getTeamId() != null && !task.getTeamId().isBlank()) {
            executor.setTokenBudgetController(new ReActExecutor.TokenBudgetController() {
                @Override public boolean tryConsume(long tokens) { return consumeTeamBudget(task, tokens); }
                @Override public TokenReservation reserve(long estimate) {
                    TeamTokenBudgetLedger.Reservation reservation = teamBudgetLedger.tryReserve(
                            task.getTeamId(), task.getGeneration(), estimate);
                    return new TokenReservation(reservation, reservation.accepted(), estimate);
                }
                @Override public boolean settle(TokenReservation reservation, long actual) {
                    boolean within = teamBudgetLedger.settle(
                            (TeamTokenBudgetLedger.Reservation) reservation.handle(), actual);
                    synchronized (task) { task.tokenUsage += Math.max(0, actual); }
                    return within;
                }
                @Override public boolean settle(TokenReservation reservation, long actual, boolean usageKnown) {
                    boolean within = teamBudgetLedger.settle(
                            (TeamTokenBudgetLedger.Reservation) reservation.handle(), actual, usageKnown);
                    synchronized (task) { task.tokenUsage += Math.max(0, actual); }
                    return within;
                }
                @Override public void release(TokenReservation reservation) {
                    teamBudgetLedger.release((TeamTokenBudgetLedger.Reservation) reservation.handle());
                }
            });
        }
        if (task != null) executor.setExecutionEventSink(event -> recordExecutionEvent(task, event));
        return executor;
    }

    private boolean consumeTeamBudget(SubagentTask task, long tokens) {
        if (tokens <= 0) return true;
        if (!teamBudgetLedger.tryConsume(task.getTeamId(), task.getGeneration(), tokens)) return false;
        synchronized (task) {
            task.tokenUsage += tokens;
        }
        return true;
    }

    private void markStageBudgetExceeded(SubagentTask task, String reason) {
        synchronized (task) {
            if (isTerminal(task.getStatus())) return;
            task.setStatus(FAILED);
            task.phase = "budget_exceeded";
            task.outcome = SubagentOutcome.FAILED;
            task.endedAt = System.currentTimeMillis();
            task.setFailure(reason, "子代理阶段预算已用尽，已停止后续派发");
            task.setResult("子代理执行已停止（" + reason + "）。已发生的外部副作用不会被伪造回滚。");
            emit(task, FAILED, task.getFailureDetail());
            persistAll();
        }
    }

    private static String teamBudgetKey(String teamId, long generation) {
        return teamId + ":" + Math.max(1, generation);
    }

    private void recordExecutionEvent(SubagentTask task, com.zl.ai.gladosclaw.runtime.ExecutionEvent event) {
        if (event == null) return;
        String phase = switch (event.type()) {
            case MODEL_REQUESTED -> "model_request";
            case MODEL_RESPONDED -> "model_response";
            case TOOL_STARTED -> "tool_start";
            case TOOL_FINISHED -> "tool_end";
            case EXECUTION_CANCEL_REQUESTED -> "cancelling";
            case EXECUTION_TIMED_OUT -> "execution_timeout";
            case EXECUTION_FAILED -> "failed";
            case EXECUTION_COMPLETED -> "completed";
            default -> task.getPhase();
        };
        String summary = event.type().name();
        Object tool = event.payload().get("tool");
        if (tool != null) summary += ": " + tool;
        synchronized (task) {
            if (isTerminal(task.getStatus())) return;
            // A late model/tool event must not overwrite the visible stopping
            // phase after the execution timeout has already been requested.
            if (!TIMING_OUT.equals(task.getStatus())) {
                task.phase = phase;
            }
            task.lastProgressAt = event.timestamp();
            String visiblePhase = TIMING_OUT.equals(task.getStatus()) ? task.phase : phase;
            task.events.add(new SubagentEvent("1", event.eventId(), task.getId(),
                    task.getRootExecutionId(), task.getParentExecutionId(), task.getSessionId(),
                    task.events.size() + 1L, event.timestamp(), task.getState(), visiblePhase,
                    sanitizeForPersistence(summary)));
            persistAll();
        }
    }

    private AgentExecutionContext deriveChildContext(AgentExecutionContext parent, String taskId, boolean background) {
        if (parent == null) throw new IllegalArgumentException("parent execution context must not be null");
        String childId = "subagent-exec-" + taskId;
        com.zl.ai.gladosclaw.runtime.CancellationToken token = parent.cancellationToken().child();
        if (background) {
            String root = parent.rootExecutionId();
            if (root == null || root.isBlank()) root = parent.executionId();
            com.zl.ai.gladosclaw.runtime.CancellationToken rootToken = backgroundRootTokens.computeIfAbsent(
                    root == null ? "" : root, ignored -> new com.zl.ai.gladosclaw.runtime.CancellationToken());
            String parentTaskId = executionToTask.get(parent.executionId());
            SubagentTask parentTask = parentTaskId == null ? null : tasks.get(parentTaskId);
            token = (parentTask != null && "background".equals(parentTask.getEffectiveMode()))
                    ? parent.cancellationToken().child() : rootToken.child();
        }
        AgentExecutionContext child = new AgentExecutionContext(parent.provider(), parent.providerName(), parent.actualModel(),
                parent.maxIterations(), parent.maxTokens(), parent.modelContextWindow(), parent.thinkingEnabled(),
                parent.temperature(), parent.maxParallelToolCalls(), parent.tokenUsageStore(), parent.hookDispatcher(),
                parent.revision(), token, parent.toolInvocationPolicy(), childId,
                parent.executionId(), parent.rootExecutionId(), parent.actorId(), parent.tenantId(),
                parent.projectId(), parent.sessionId(), parent.reasoningProtocol(), parent.reasoningLevel(),
                parent.reasoningLevels(), parent.reasoningDisableValue(), parent.teamId(),
                parent.definitionName(), parent.supportsVision(), parent.sessionWorkspace());
        return subagentModelResolver.apply(child);
    }

    private AgentExecutionContext deriveRetryContext(AgentExecutionContext current, String taskId,
                                                     SubagentTask source) {
        String root = source.getRootExecutionId();
        if (root == null || root.isBlank()) root = current.rootExecutionId();
        if (root == null || root.isBlank()) root = current.executionId();
        com.zl.ai.gladosclaw.runtime.CancellationToken rootToken = backgroundRootTokens.computeIfAbsent(
                root, ignored -> new com.zl.ai.gladosclaw.runtime.CancellationToken());
        String parentExecutionId = source.getParentExecutionId();
        if (parentExecutionId == null) parentExecutionId = "";
        AgentExecutionContext retry = new AgentExecutionContext(current.provider(), current.providerName(),
                current.actualModel(), current.maxIterations(), current.maxTokens(), current.modelContextWindow(),
                current.thinkingEnabled(), current.temperature(), current.maxParallelToolCalls(),
                current.tokenUsageStore(), current.hookDispatcher(), current.revision(), rootToken.child(),
                current.toolInvocationPolicy(), "subagent-exec-" + taskId, parentExecutionId, root,
                source.getOwnerActor(), current.tenantId(), current.projectId(), source.getParentSessionId(),
                current.reasoningProtocol(), current.reasoningLevel(), current.reasoningLevels(),
                current.reasoningDisableValue(), source.getTeamId(), current.definitionName(),
                current.supportsVision(), source.getParentSessionId());
        return subagentModelResolver.apply(retry);
    }

    private void bindSubagentOwner(String sessionKey, SubagentTask task) {
        if (tools == null) return;
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof SpawnTool spawnTool) {
                spawnTool.setOwnerForSession(sessionKey, task.getOwnerActor());
            }
        });
    }

    private void unbindSubagentOwner(String sessionKey) {
        if (tools == null) return;
        tools.get("spawn").ifPresent(tool -> {
            if (tool instanceof SpawnTool spawnTool) spawnTool.clearOwnerForSession(sessionKey);
        });
    }

    private record ParentLink(String taskId, int depth) {
        static ParentLink root() { return new ParentLink(null, 0); }
    }

    private ParentLink validateNestedDispatch(AgentExecutionContext context) {
        String parentTaskId = executionToTask.get(context.executionId());
        if (parentTaskId == null) return ParentLink.root();
        SubagentTask parent = tasks.get(parentTaskId);
        if (parent == null) return ParentLink.root();
        if (parent.getDepth() >= maxNestedDepth) {
            throw new IllegalArgumentException("子代理嵌套深度已达上限（" + maxNestedDepth + "）");
        }
        long children = tasks.values().stream()
                .filter(task -> parentTaskId.equals(task.getParentTaskId()))
                .count();
        if (children >= maxChildrenPerTask) {
            throw new IllegalArgumentException("该子代理的派生数量已达上限（" + maxChildrenPerTask + "）");
        }
        String rootExecutionId = parent.getRootExecutionId();
        if (rootExecutionId != null && !rootExecutionId.isBlank()) {
            long total = tasks.values().stream()
                    .filter(task -> rootExecutionId.equals(task.getRootExecutionId()))
                    .count();
            if (total >= maxTasksPerRoot) {
                throw new IllegalArgumentException("根任务的子代理总数已达上限（" + maxTasksPerRoot + "）");
            }
        }
        return new ParentLink(parentTaskId, parent.getDepth() + 1);
    }

    private ParentLink validateRetryLineage(ParentLink lineage, SubagentTask source) {
        if (source == null) throw new IllegalArgumentException("retry source is required");
        if (lineage.depth() != source.getDepth()) {
            throw new IllegalArgumentException("重试任务不能降低原有子代理深度");
        }
        if (!java.util.Objects.equals(lineage.taskId(), source.getParentTaskId())) {
            throw new IllegalArgumentException("重试任务的父子血缘不一致");
        }
        if (lineage.taskId() != null) {
            SubagentTask parent = tasks.get(lineage.taskId());
            if (parent == null || parent.getDepth() + 1 != lineage.depth()) {
                throw new IllegalArgumentException("重试任务的父任务血缘不可验证");
            }
        } else if (lineage.depth() != 0) {
            throw new IllegalArgumentException("无父任务的重试深度必须为0");
        }
        return lineage;
    }

    private String quotaFailure(SubagentTask candidate) {
        // Active limits belong to dispatch, not admission: rejecting here lets
        // one noisy actor consume the whole fairness budget before its tasks can
        // enter the per-actor FIFO. FairTaskDispatcher applies the global bound.
        if (candidate.getTeamId() != null) {
            if (resourceConflictPolicy == ResourceConflictPolicy.REJECT && !candidate.getResources().isEmpty()) {
                for (SubagentTask active : tasks.values()) {
                    if (!candidate.getTeamId().equals(active.getTeamId()) || !isActive(active.getStatus())) continue;
                    if (!Collections.disjoint(candidate.getResources(), active.getResources())) {
                        return "团队资源正在被其他活动任务占用，请等待资源释放后重试";
                    }
                }
            }
        }
        return null;
    }

    /** Waits for the configured team resource lease without occupying a model permit. */
    private boolean acquireResourceLease(SubagentTask task) {
        if (task.getTeamId() == null || task.getTeamId().isBlank() || task.getResources().isEmpty()
                || resourceConflictPolicy == ResourceConflictPolicy.REJECT) return true;
        List<String> keys = resourceLeaseKeys(task);
        synchronized (resourceLeaseLock) {
            while (true) {
                if (isTerminal(task.getStatus()) || task.executionContext.cancellationToken().isCancelled()) return false;
                boolean available = keys.stream().noneMatch(resourceLeases::containsKey);
                if (available) {
                    keys.forEach(key -> resourceLeases.put(key, task.getId()));
                    taskResourceLeases.put(task.getId(), keys);
                    return true;
                }
                try {
                    resourceLeaseLock.wait(100L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private List<String> resourceLeaseKeys(SubagentTask task) {
        if (resourceConflictPolicy == ResourceConflictPolicy.SERIAL) {
            return List.of("team:" + task.getTeamId() + ":serial");
        }
        return task.getResources().stream()
                .map(resource -> "team:" + task.getTeamId() + ":resource:" + resource)
                .distinct().toList();
    }

    private void releaseResourceLease(SubagentTask task) {
        synchronized (resourceLeaseLock) {
            List<String> keys = taskResourceLeases.remove(task.getId());
            if (keys == null) return;
            keys.forEach(key -> resourceLeases.remove(key, task.getId()));
            resourceLeaseLock.notifyAll();
        }
    }

    /**
     * N-18：当前被占用的资源租约键（只读投影），用于验证取消/终态后确实释放，
     * 而不是仅凭任务状态推断。不暴露任何任务内容。
     */
    public java.util.Set<String> heldResourceLeaseKeys() {
        synchronized (resourceLeaseLock) {
            return java.util.Set.copyOf(resourceLeases.keySet());
        }
    }

    private static boolean isActive(String status) {
        return QUEUED.equals(status) || STARTING.equals(status) || RUNNING.equals(status)
                || CANCELLING.equals(status) || TIMING_OUT.equals(status);
    }

    private Semaphore providerPermit(SubagentTask task) {
        String key = String.valueOf(task.getProvider()) + ":" + String.valueOf(task.getActualModel());
        return providerPermits.computeIfAbsent(key, ignored -> new Semaphore(providerConcurrency, true));
    }

    private static List<String> mergeResources(List<String> inherited, List<String> requested) {
        List<String> merged = new ArrayList<>();
        if (inherited != null) merged.addAll(inherited);
        if (requested != null) merged.addAll(requested);
        return merged.stream().filter(resource -> resource != null && !resource.isBlank()).distinct().toList();
    }

    private void recordFailure(SubagentTask task, Exception failure, String logMessage) {
        if (TIMED_OUT.equals(task.getStatus())) {
            persistAll();
            return;
        }
        if (failure instanceof java.util.concurrent.CancellationException
                || (task.executionContext != null && task.executionContext.cancellationToken().isCancelled())
                || CANCELLING.equals(task.getStatus()) || CANCELLED.equals(task.getStatus())
                || TIMING_OUT.equals(task.getStatus())) {
            markStoppedByInterruption(task, "任务执行期间收到取消请求");
            return;
        }
        String failureCode = resolveFailureCode(failure);
        String failureDetail = sanitizeFailureDetail(failure);
        task.setStatus("failed");
        task.phase = "failed";
        task.outcome = SubagentOutcome.FAILED;
        task.endedAt = System.currentTimeMillis();
        task.setFailure(failureCode, failureDetail);
        task.setResult("子代理执行失败（" + failureCode + "）。请稍后重试或查看系统诊断。");
        scheduleRetryBackoff(task);
        emit(task, FAILED, "子代理执行失败（" + failureCode + "）");
        persistAll();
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
        detail = sanitizeDiagnosticText(detail);
        return detail.length() <= MAX_FAILURE_DETAIL_LENGTH
                ? detail : detail.substring(0, MAX_FAILURE_DETAIL_LENGTH) + "...";
    }

    /**
     * Builds a bounded diagnostic rather than exposing an exception payload as a result.
     * The conservative payload patterns intentionally trade detail for preventing command,
     * file, environment and protocol content from crossing the task boundary.
     */
    private static String sanitizeDiagnosticText(String value) {
        if (value == null || value.isBlank()) return value;
        String detail = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        detail = BEARER_TOKEN.matcher(detail).replaceAll("Bearer [REDACTED]");
        detail = SENSITIVE_ASSIGNMENT.matcher(detail).replaceAll("$1=[REDACTED]");
        detail = COMMON_API_KEY.matcher(detail).replaceAll("[REDACTED]");
        detail = ENVIRONMENT_ASSIGNMENT.matcher(detail).replaceAll("[REDACTED_ENV]");
        detail = DIAGNOSTIC_PAYLOAD.matcher(detail).replaceAll("$1=[REDACTED]");
        if (DIAGNOSTIC_CONTEXT_WORD.matcher(detail).find()) {
            return "[REDACTED_DIAGNOSTIC_PAYLOAD]";
        }
        return detail.length() <= MAX_DIAGNOSTIC_LENGTH
                ? detail : detail.substring(0, MAX_DIAGNOSTIC_LENGTH) + "...";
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
        List<SubagentTask> result = new ArrayList<>(tasks.values());
        result.sort((a, b) -> Long.compare(b.getCreated(), a.getCreated()));
        return result;
    }

    /** Lists tasks visible to an AI control invocation by authenticated owner. */
    public List<SubagentTask> listControlTasks(String ownerActor, String sessionKey,
                                               String trustedRootExecutionId, String rootExecutionId,
                                               String state) {
        List<SubagentTask> result = new ArrayList<>();
        String normalizedState = state == null || state.isBlank()
                ? "" : state.trim().toUpperCase(Locale.ROOT);
        for (SubagentTask task : tasks.values()) {
            if (!controlVisible(task, ownerActor, sessionKey)) continue;
            if (rootExecutionId != null && !rootExecutionId.isBlank()
                    && !rootExecutionId.equals(task.getRootExecutionId())) continue;
            if (!normalizedState.isBlank() && !normalizedState.equals(task.getState())
                    && !normalizedState.equals(normalizeStatus(task.getStatus()))) continue;
            result.add(task);
        }
        result.sort((a, b) -> Long.compare(b.getCreated(), a.getCreated()));
        return result;
    }

    /** Finds one task without exposing whether an inaccessible id exists. */
    public SubagentTask findControlTask(String taskId, String ownerActor, String sessionKey,
                                        String trustedRootExecutionId) {
        if (taskId == null || taskId.isBlank()) return null;
        SubagentTask task = tasks.get(taskId);
        return task != null && controlVisible(task, ownerActor, sessionKey)
                ? task : null;
    }

    /** Returns the task represented by an active execution context, if it is a subagent. */
    public String taskIdForExecution(String executionId) {
        return executionId == null || executionId.isBlank() ? null : executionToTask.get(executionId);
    }

    /**
     * Ancestor authority is narrower than owner visibility: the caller must be a running
     * subagent and the target must occur below it in the persisted parentTaskId chain.
     */
    public boolean isDescendantTask(String targetTaskId, String ancestorTaskId) {
        if (targetTaskId == null || ancestorTaskId == null || targetTaskId.equals(ancestorTaskId)) return false;
        String current = targetTaskId;
        Set<String> visited = new LinkedHashSet<>();
        while (current != null && visited.add(current)) {
            SubagentTask task = tasks.get(current);
            if (task == null) return false;
            current = task.getParentTaskId();
            if (ancestorTaskId.equals(current)) return true;
        }
        return false;
    }

    /** Returns visible descendants by persisted parentTaskId, including all generations. */
    public List<SubagentTask> controlDescendants(String taskId, String ownerActor, String sessionKey,
                                                 String trustedRootExecutionId) {
        if (taskId == null || taskId.isBlank()) return List.of();
        Set<String> parentIds = new LinkedHashSet<>();
        parentIds.add(taskId);
        List<SubagentTask> result = new ArrayList<>();
        boolean changed;
        do {
            changed = false;
            for (SubagentTask task : tasks.values()) {
                String parent = task.getParentTaskId();
                if (parent == null || !parentIds.contains(parent)
                        || parentIds.contains(task.getId())
                        || !controlVisible(task, ownerActor, sessionKey)) continue;
                parentIds.add(task.getId());
                result.add(task);
                changed = true;
            }
        } while (changed);
        result.sort((a, b) -> Long.compare(a.getCreated(), b.getCreated()));
        return result;
    }

    /**
     * Cancels a visible root execution tree after checking every currently
     * retained task in that tree belongs to the same authenticated scope.
     * The root token is cancelled before individual tasks so later descendants
     * cannot continue through the background branch.
     */
    public List<SubagentTask> cancelControlRoot(String rootExecutionId, String ownerActor,
                                                String sessionKey, String trustedRootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return List.of();
        synchronized (dispatchLock) {
            List<SubagentTask> candidates = new ArrayList<>();
            for (SubagentTask task : tasks.values()) {
                if (rootExecutionId.equals(task.getRootExecutionId())) {
                    if (!controlVisible(task, ownerActor, sessionKey)) return List.of();
                    candidates.add(task);
                }
            }
            if (candidates.isEmpty()) return List.of();
            com.zl.ai.gladosclaw.runtime.CancellationToken rootToken = backgroundRootTokens.get(rootExecutionId);
            if (rootToken != null) rootToken.cancel();
            if (securityApprovalService != null) {
                // Cancelling a whole execution tree also closes its shared
                // approval waiters and revokes tree-scoped grants. A single
                // task cancellation intentionally does not revoke siblings.
                securityApprovalService.revokeExecutionTree(rootExecutionId);
            }
            candidates.sort((a, b) -> Long.compare(a.getCreated(), b.getCreated()));
            List<SubagentTask> accepted = new ArrayList<>();
            for (SubagentTask task : candidates) {
                if (cancel(task.getId())) accepted.add(task);
            }
            return accepted;
        }
    }

    private static String normalizeStatus(String status) {
        return status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * Controls visibility by ownership with a same-parent-session fallback, matching
     * the Web background-task panel.
     *
     * <p>Execution-tree membership is intentionally not part of this check, so an owner
     * can query and control tasks created in an earlier turn or another execution tree.</p>
     *
     * <p>Primary boundary: {@code ownerActor} exact match, preserving isolation between
     * users. Fallback: the querying session equals the task's {@code parentSessionId}.
     * This covers tool pipelines whose injected actor differs from the spawn-time owner
     * (e.g. {@code local:default} vs {@code admin}) — cross-turn queries from the same
     * conversation stay visible. Session authentication already guarantees that one
     * session maps to one user, so the fallback does not widen the user boundary.</p>
     */
    private static boolean controlVisible(SubagentTask task, String ownerActor, String sessionKey) {
        if (task == null) return false;
        if (ownerActor != null && !ownerActor.isBlank()
                && ownerActor.equals(task.getOwnerActor())) return true;
        return sessionKey != null && !sessionKey.isBlank()
                && sessionKey.equals(task.getParentSessionId());
    }

    /** Aggregated diagnostics intentionally avoid task IDs as metric labels. */
    public ObjectNode metrics(String ownerActor) {
        ObjectNode result = JSON.createObjectNode();
        int queued = 0, running = 0, succeeded = 0, failed = 0, cancelled = 0, timedOut = 0, rejected = 0, recovery = 0;
        int notificationPending = 0, retryBackoff = 0;
        long queueMs = 0, executionMs = 0, progressGapMs = 0;
        int finished = 0;
        int progressGapSamples = 0;
        long now = System.currentTimeMillis();
        for (SubagentTask task : tasks.values()) {
            if (ownerActor != null && !ownerActor.equals(task.getOwnerActor())) continue;
            switch (task.getState()) {
                case "QUEUED" -> queued++;
                case "STARTING", "RUNNING", "CANCELLING", "TIMING_OUT" -> running++;
                case "SUCCEEDED" -> succeeded++;
                case "FAILED" -> failed++;
                case "CANCELLED" -> cancelled++;
                case "TIMED_OUT" -> timedOut++;
                case "REJECTED" -> rejected++;
                case "RECOVERY_REQUIRED" -> recovery++;
                default -> { }
            }
            if ("PENDING".equals(task.getNotificationState())
                    || "DELIVERY_IN_PROGRESS".equals(task.getNotificationState())) notificationPending++;
            if (task.getNextRetryAt() > now) retryBackoff++;
            queueMs += Math.max(0, (task.getStartedAt() > 0 ? task.getStartedAt() : now) - task.getQueuedAt());
            if (task.getStartedAt() > 0) {
                executionMs += Math.max(0, (task.getEndedAt() > 0 ? task.getEndedAt() : now) - task.getStartedAt());
                finished++;
            }
            if (task.getStartedAt() > 0 && task.getLastProgressAt() > task.getStartedAt()) {
                progressGapMs += task.getLastProgressAt() - task.getStartedAt();
                progressGapSamples++;
            }
        }
        result.put("taskCount", queued + running + succeeded + failed + cancelled + timedOut + rejected + recovery);
        result.put("queued", queued);
        result.put("running", running);
        result.put("succeeded", succeeded);
        result.put("failed", failed);
        result.put("cancelled", cancelled);
        result.put("timedOut", timedOut);
        result.put("rejected", rejected);
        result.put("recoveryRequired", recovery);
        result.put("notificationPending", notificationPending);
        result.put("retryBackoff", retryBackoff);
        result.put("averageQueueDurationMs", tasks.isEmpty() ? 0 : queueMs / Math.max(1, tasks.size()));
        result.put("averageExecutionDurationMs", finished == 0 ? 0 : executionMs / finished);
        result.put("averageProgressIntervalMs", progressGapSamples == 0 ? 0 : progressGapMs / progressGapSamples);
        result.put("teamTokenBudget", teamBudgetLedger.getBudgetTokens());
        result.setAll((ObjectNode) JSON.valueToTree(fairDispatcher.metrics()));
        result.setAll((ObjectNode) JSON.valueToTree(schedulingDiagnostics()));
        return result;
    }

    /** Cancels exactly one task and its branch token; sibling tasks are unaffected. */
    public boolean cancel(String taskId) {
        SubagentTask task = tasks.get(taskId);
        if (task == null) return false;
        synchronized (task) {
            if (isTerminal(task.getStatus())) return false;
            if (QUEUED.equals(task.getStatus()) || STARTING.equals(task.getStatus())) {
                task.setStatus(CANCELLED);
                task.phase = "cancelled";
                task.outcome = SubagentOutcome.CANCELLED;
                task.endedAt = System.currentTimeMillis();
                if (task.executionContext != null) task.executionContext.cancellationToken().cancel();
                fairDispatcher.cancel(task.getId());
                if (task.future != null) task.future.cancel(false);
                task.setResult("子代理任务已取消。");
                scheduleRetryBackoff(task);
                emit(task, CANCELLED, "任务已取消");
                cancelScheduledControls(task);
                persistAll();
                return true;
            }
            task.setStatus(CANCELLING);
            task.phase = "cancelling";
            if (task.executionContext != null) task.executionContext.cancellationToken().cancel();
            if (task.future != null) task.future.cancel(true);
            emit(task, CANCELLING, "正在取消任务");
            persistAll();
            return true;
        }
    }

    /** Cancels every child created during one top-level conversation turn. */
    public int cancelRootExecution(String rootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return 0;
        com.zl.ai.gladosclaw.runtime.CancellationToken rootToken = backgroundRootTokens.get(rootExecutionId);
        if (rootToken != null) rootToken.cancel();
        int cancelled = 0;
        for (SubagentTask task : tasks.values()) {
            if (rootExecutionId.equals(task.getRootExecutionId()) && cancel(task.getId())) cancelled++;
        }
        backgroundRootTokens.remove(rootExecutionId, rootToken);
        return cancelled;
    }

    /** Creates a new attempt after rechecking the caller's ownership and authorization. */
    public String retry(String taskId, String ownerActor, String idempotencyKey) {
        return retry(taskId, ownerActor, idempotencyKey, false);
    }

    /** Returns an isolated attempt diff after rechecking task ownership. */
    public String workspaceDiff(String taskId, String ownerActor) throws IOException {
        requireOwnedTask(taskId, ownerActor);
        return workspaceIsolation.diff(taskId);
    }

    /** Runs verification inside the isolated attempt after rechecking task ownership. */
    public boolean verifyWorkspace(String taskId, String ownerActor, List<String> command, long timeoutMs)
            throws IOException {
        SubagentTask task = requireOwnedTask(taskId, ownerActor);
        return workspaceIsolation.verify(taskId, command, timeoutMs,
                task.executionContext == null ? null : task.executionContext.cancellationToken());
    }

    /** Applies an authorized, CAS-checked attempt merge after rechecking task ownership. */
    public void mergeWorkspace(String taskId, String ownerActor, boolean authorized) throws IOException {
        requireOwnedTask(taskId, ownerActor);
        workspaceIsolation.merge(taskId, authorized);
    }

    /** Cleans an attempt only after rechecking task ownership; failed attempts remain retained. */
    public void cleanupWorkspace(String taskId, String ownerActor, boolean merged) throws IOException {
        requireOwnedTask(taskId, ownerActor);
        workspaceIsolation.cleanup(taskId, merged);
    }

    private SubagentTask requireOwnedTask(String taskId, String ownerActor) {
        SubagentTask task = tasks.get(taskId);
        if (task == null || ownerActor == null || !ownerActor.equals(task.getOwnerActor())) {
            throw new IllegalArgumentException("Subagent task not found");
        }
        if (task.workspacePath == null || task.workspacePath.isBlank()) {
            throw new IllegalArgumentException("Subagent task has no isolated workspace");
        }
        return task;
    }

    /**
     * Creates a new attempt after rechecking the caller's ownership and authorization.
     * Recovery tasks additionally require an explicit human confirmation from the control UI.
     */
    public String retry(String taskId, String ownerActor, String idempotencyKey, boolean recoveryConfirmed) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey is required");
        }
        SubagentTask previous = tasks.get(taskId);
        if (previous == null || (ownerActor != null && !ownerActor.equals(previous.getOwnerActor()))) {
            throw new IllegalArgumentException("Subagent task not found");
        }
        if (!(FAILED.equals(previous.getStatus()) || CANCELLED.equals(previous.getStatus())
                || TIMED_OUT.equals(previous.getStatus()) || REJECTED.equals(previous.getStatus())
                || RECOVERY_REQUIRED.equals(previous.getStatus()))) {
            throw new IllegalArgumentException("Only failed, cancelled, timed out, rejected or recovery-required tasks can be retried");
        }
        if (RECOVERY_REQUIRED.equals(previous.getStatus()) && !recoveryConfirmed) {
            throw new IllegalArgumentException("服务重启后的任务必须先完成人工核查并确认后才能重试");
        }
        long retryAt = previous.getNextRetryAt();
        if (retryAt > System.currentTimeMillis()) {
            throw new IllegalArgumentException("该任务正在退避，请约 "
                    + Math.max(1, (retryAt - System.currentTimeMillis() + 999) / 1000) + " 秒后重试");
        }
        String requestKey = previous.getOwnerActor() + ":" + taskId + ":" + idempotencyKey;
        synchronized (retryRequests) {
            String existingId = retryRequests.get(requestKey);
            if (existingId != null && tasks.containsKey(existingId)) return taskSummaryJson(tasks.get(existingId));

            String result = spawn(previous.getTask(), previous.getLabel(), previous.getOriginChannel(),
                    previous.getOriginChatId(), previous.getOwnerActor(), contextSupplier.get(),
                    previous.getAttempt() + 1, taskId, idempotencyKey,
                    previous.getTeamId(), previous.getTeamTaskId(), previous.getPlanId(),
                    previous.getPlanVersion(), previous.getGeneration(), previous.getResources(),
                    new ParentLink(previous.getParentTaskId(), previous.getDepth()), previous);
            try {
                String newId = JSON.readTree(result).path("taskId").asText();
                SubagentTask attempt = tasks.get(newId);
                if (attempt != null) {
                    retryRequests.put(requestKey, newId);
                    persistAll();
                    return taskSummaryJson(attempt);
                }
            } catch (Exception ignored) {
                // The original spawn result remains the diagnostic response.
            }
            return result;
        }
    }

    /** Returns a stable task payload for tool callers without exposing execution internals. */
    public String taskSummaryJson(SubagentTask task) {
        ObjectNode node = taskNode(task, false);
        node.put("queryPath", "/api/subagents/" + task.getId());
        node.put("message", "后台任务已提交，可通过任务查询接口查看进度和结果");
        try { return JSON.writeValueAsString(node); }
        catch (Exception e) { return "{\"taskId\":\"" + task.getId() + "\",\"state\":\"" + task.getState() + "\"}"; }
    }

    public ObjectNode taskNode(SubagentTask task, boolean includeResult) {
        ObjectNode node = JSON.createObjectNode();
        node.put("schemaVersion", "1");
        node.put("taskId", task.getId());
        node.put("label", task.getLabel() == null ? "" : task.getLabel());
        node.put("requestedMode", task.getRequestedMode());
        node.put("effectiveMode", task.getEffectiveMode());
        node.put("modeReason", task.getModeReason());
        node.put("state", task.getState());
        node.put("status", task.getStatus());
        node.put("phase", task.getPhase());
        node.put("cancelRequested", CANCELLING.equals(task.getStatus()) || CANCELLED.equals(task.getStatus())
                || TIMING_OUT.equals(task.getStatus()));
        node.put("terminal", isTerminal(task.getStatus()));
        node.put("createdAt", task.getCreated());
        node.put("queuedAt", task.getQueuedAt());
        node.put("startedAt", task.getStartedAt());
        node.put("lastProgressAt", task.getLastProgressAt());
        node.put("lastHeartbeatAt", task.getLastHeartbeatAt());
        node.put("endedAt", task.getEndedAt());
        long now = System.currentTimeMillis();
        node.put("queueDurationMs", Math.max(0, (task.getStartedAt() > 0 ? task.getStartedAt() : now) - task.getQueuedAt()));
        node.put("executionDurationMs", task.getStartedAt() > 0
                ? Math.max(0, (task.getEndedAt() > 0 ? task.getEndedAt() : now) - task.getStartedAt()) : 0);
        long timeout = task.executionTimeoutMs > 0 ? task.executionTimeoutMs : taskTimeoutMs;
        node.put("executionTimeoutMs", timeout);
        long deadline = task.getStartedAt() > 0 ? task.getStartedAt() + timeout : 0;
        node.put("executionDeadlineAt", deadline);
        node.put("executionRemainingMs", deadline > 0
                ? Math.max(0, (task.getEndedAt() > 0 ? task.getEndedAt() : now) - deadline) == 0
                    ? Math.max(0, deadline - now) : 0 : 0);
        node.put("parentExecutionId", task.getParentExecutionId());
        node.put("rootExecutionId", task.getRootExecutionId());
        // 轮次归属显式化：缺少 rootExecutionId 的历史任务标记为“归属未知”，
        // 前端据此刻意不把它算进当前轮次，而不是按创建时间猜归属。
        node.put("attribution", task.getRootExecutionId() == null || task.getRootExecutionId().isBlank()
                ? "unknown" : "known");
        node.put("parentTaskId", task.getParentTaskId());
        node.put("depth", task.getDepth());
        if (task.getTeamId() != null) node.put("teamId", task.getTeamId());
        if (task.getTeamTaskId() != null) node.put("teamTaskId", task.getTeamTaskId());
        if (task.getPlanId() != null) node.put("planId", task.getPlanId());
        node.put("planVersion", task.getPlanVersion());
        node.put("generation", task.getGeneration());
        node.set("resources", JSON.valueToTree(task.getResources()));
        node.put("sessionId", task.getSessionId());
        node.put("parentSessionId", task.getParentSessionId());
        if (task.getWorkspacePath() != null) node.put("workspacePath", task.getWorkspacePath());
        node.put("attempt", task.getAttempt());
        node.put("retryOf", task.getRetryOf());
        if (task.capabilityPacks != null && !task.capabilityPacks.packs().isEmpty()) {
            ArrayNode packs = node.putArray("capabilityPacks");
            for (var entry : task.capabilityPacks.packs()) {
                ObjectNode pack = packs.addObject();
                pack.put("id", entry.pack().manifest().getId());
                pack.put("version", entry.pack().manifest().getVersion());
                pack.put("contentHash", entry.pack().contentHash());
            }
        }
        node.put("notificationState", task.getNotificationState());
        node.put("notificationAttempts", task.getNotificationAttempts());
        if (task.getNotificationFailureCode() != null) node.put("notificationFailureCode", task.getNotificationFailureCode());
        node.put("lastNotificationAt", task.getLastNotificationAt());
        node.put("retryAfterMs", Math.max(0, task.getNextRetryAt() - System.currentTimeMillis()));
        node.put("tokenUsage", task.getTokenUsage());
        if (task.stageBudget != null) node.set("stageBudget", JSON.valueToTree(task.stageBudget.snapshot()));
        if (task.getFailureCode() != null) node.put("failureCode", task.getFailureCode());
        if (task.getDiagnostic() != null) {
            String diagnostic = sanitizeDiagnosticText(task.getDiagnostic());
            if (!includeResult && diagnostic != null && diagnostic.length() > MAX_FAILURE_DETAIL_LENGTH) {
                diagnostic = diagnostic.substring(0, MAX_FAILURE_DETAIL_LENGTH) + "...";
            }
            node.put("diagnostic", diagnostic);
            // Keep the legacy field for older Desktop clients; it has the same safe content.
            node.put("failureDetail", diagnostic);
        }
        if (task.getOutcome() != null) node.put("outcome", task.getOutcome().name());
        if (includeResult && task.getResult() != null) {
            String result = task.getResult();
            int inlineLength = Math.min(result.length(), INLINE_RESULT_CHARS);
            node.put("result", result.substring(0, inlineLength));
            node.put("resultOffset", 0);
            node.put("resultLimit", INLINE_RESULT_CHARS);
            node.put("resultTotalChars", result.length());
            node.put("resultTruncated", inlineLength < result.length());
            node.put("resultNextOffset", inlineLength < result.length() ? inlineLength : -1);
            addResultArtifact(node, task);
        }
        if (includeResult) {
            ArrayNode events = node.putArray("events");
            for (SubagentEvent event : task.getEvents()) events.add(JSON.valueToTree(event));
        }
        return node;
    }

    /** Returns a bounded result page without exposing the persisted storage path. */
    public ObjectNode resultPage(SubagentTask task, int offset, int limit) {
        ObjectNode page = JSON.createObjectNode();
        if (task == null || task.getResult() == null) return page;
        String result = task.getResult();
        int safeOffset = Math.max(0, Math.min(offset, result.length()));
        int safeLimit = Math.max(1, Math.min(limit, INLINE_RESULT_CHARS));
        int end = Math.min(result.length(), safeOffset + safeLimit);
        page.put("result", result.substring(safeOffset, end));
        page.put("resultOffset", safeOffset);
        page.put("resultLimit", safeLimit);
        page.put("resultTotalChars", result.length());
        page.put("resultTruncated", end < result.length());
        page.put("resultNextOffset", end < result.length() ? end : -1);
        addResultArtifact(page, task);
        return page;
    }

    /** Reads an opaque, owner-checked result artifact reference. */
    public ObjectNode artifactPage(SubagentTask task, String artifactId, int offset, int limit) {
        if (task == null || task.getResult() == null) return null;
        addResultArtifact(JSON.createObjectNode(), task);
        if (task.getResultArtifactId() == null || !task.getResultArtifactId().equals(artifactId)) return null;
        return resultPage(task, offset, limit);
    }

    private void addResultArtifact(ObjectNode node, SubagentTask task) {
        if (task.getResult() == null || task.getResult().length() <= INLINE_RESULT_CHARS) return;
        if (task.resultArtifactId == null || task.resultArtifactId.isBlank()) {
            synchronized (task) {
                if (task.resultArtifactId == null || task.resultArtifactId.isBlank()) {
                    task.resultArtifactId = "artifact-" + UUID.randomUUID();
                }
            }
        }
        ObjectNode artifact = node.putObject("resultArtifact");
        artifact.put("artifactId", task.resultArtifactId);
        artifact.put("mediaType", "text/plain");
        artifact.put("protected", true);
        artifact.put("readPath", "/api/subagents/" + task.getId() + "/artifacts/" + task.resultArtifactId);
    }

    /** Returns the team-scoped subagent projection used by the task board. */
    public ObjectNode teamProjection(String teamId) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode items = result.putArray("tasks");
        ObjectNode byTask = result.putObject("byTeamTask");
        int active = 0, failed = 0, blocked = 0;
        long executionMs = 0;
        long now = System.currentTimeMillis();
        for (SubagentTask task : listTasks()) {
            if (teamId == null || !teamId.equals(task.getTeamId())) continue;
            ObjectNode item = taskNode(task, false);
            items.add(item);
            String taskKey = task.getTeamTaskId() == null ? "" : task.getTeamTaskId();
            ArrayNode group = byTask.withArray(taskKey);
            group.add(item.deepCopy());
            if (isActive(task.getStatus())) active++;
            if ("FAILED".equals(task.getState()) || "TIMED_OUT".equals(task.getState())) failed++;
            if ("RECOVERY_REQUIRED".equals(task.getState())) blocked++;
            if (task.getStartedAt() > 0) {
                executionMs += Math.max(0, (task.getEndedAt() > 0 ? task.getEndedAt() : now) - task.getStartedAt());
            }
        }
        result.put("subagentCount", items.size());
        result.put("activeCount", active);
        result.put("failedCount", failed);
        result.put("blockedCount", blocked);
        result.put("executionDurationMs", executionMs);
        long generation = items.isEmpty() ? 1 : items.get(0).path("generation").asLong(1);
        result.put("teamTokenBudget", teamTokenBudget);
        result.put("teamTokenUsage", getTeamTokenUsage(teamId, generation));
        return result;
    }

    /** Cancels all subagents belonging to a team task, including nested tasks. */
    public int cancelTeamTask(String teamId, String teamTaskId) {
        int cancelled = 0;
        for (SubagentTask task : listTasks()) {
            if (teamId != null && teamId.equals(task.getTeamId())
                    && teamTaskId != null && teamTaskId.equals(task.getTeamTaskId())
                    && cancel(task.getId())) cancelled++;
        }
        return cancelled;
    }

    /** Cancels every task associated with a team run. */
    public int cancelTeam(String teamId) {
        int cancelled = 0;
        for (SubagentTask task : listTasks()) {
            if (teamId != null && teamId.equals(task.getTeamId()) && cancel(task.getId())) cancelled++;
        }
        return cancelled;
    }

    public List<SubagentEvent> eventsSince(String taskId, long sequence) {
        SubagentTask task = tasks.get(taskId);
        if (task == null) return null;
        return task.getEvents().stream().filter(event -> event.sequence() > sequence).toList();
    }

    private void emit(SubagentTask task, String state, String summary) {
        long now = System.currentTimeMillis();
        task.lastProgressAt = now;
        SubagentEvent event = new SubagentEvent("1", UUID.randomUUID().toString(), task.getId(),
                task.getRootExecutionId(), task.getParentExecutionId(), task.getSessionId(),
                task.events.size() + 1L, now, stateFor(state), task.getPhase(), summary);
        task.events.add(event);
    }

    private void scheduleQueueTimeout(SubagentTask task) {
        if (queueTimeoutMs <= 0) return;
        task.queueTimeoutFuture = scheduler.schedule(() -> timeoutTask(task, true), queueTimeoutMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleExecutionControls(SubagentTask task) {
        long timeout = task.executionTimeoutMs > 0 ? task.executionTimeoutMs : taskTimeoutMs;
        if (timeout > 0) {
            task.executionTimeoutFuture = scheduler.schedule(() -> timeoutTask(task, false), timeout, TimeUnit.MILLISECONDS);
        }
        if (heartbeatMs > 0) {
            task.heartbeatFuture = scheduler.scheduleWithFixedDelay(() -> heartbeat(task), heartbeatMs, heartbeatMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void timeoutTask(SubagentTask task, boolean queueTimeout) {
        synchronized (task) {
            if (isTerminal(task.getStatus())) return;
            if (!queueTimeout) {
                // 已启动的任务无法瞬时打断（模型请求/工具调用不可中断）：先落非终态
                // TIMING_OUT 并取消令牌，等执行线程真正停止后再由收尾路径落 TIMED_OUT，
                // 避免“已超时”与“后台还在跑”同时出现。排队超时任务尚未启动，可直接终态。
                task.setStatus(TIMING_OUT);
                task.phase = "execution_timeout_stopping";
                task.executionContext.cancellationToken().cancel();
                if (task.future != null) task.future.cancel(true);
                emit(task, TIMING_OUT, "任务执行超过允许时长，正在停止");
                scheduleTimeoutStopBackstop(task);
                persistAll();
                return;
            }
            task.setStatus(TIMED_OUT);
            task.phase = "queue_timeout";
            task.outcome = SubagentOutcome.TIMED_OUT;
            task.endedAt = System.currentTimeMillis();
            task.setFailure("SUBAGENT_QUEUE_TIMEOUT", "任务排队超过允许时长");
            task.setResult("子代理任务排队超时，请稍后重试。");
            scheduleRetryBackoff(task);
            fairDispatcher.cancel(task.getId());
            if (task.future != null) task.future.cancel(true);
            emit(task, TIMED_OUT, task.getFailureDetail());
            cancelScheduledControls(task);
            persistAll();
        }
    }

    private void scheduleTimeoutStopBackstop(SubagentTask task) {
        long grace = timeoutStopGraceMs;
        if (grace <= 0) return;
        scheduler.schedule(() -> {
            // 执行线程迟迟没有响应取消（如卡死在不可中断调用）：强制落终态，别让任务永远停在“停止中”。
            if (TIMING_OUT.equals(task.getStatus())) markTimedOut(task, "停止宽限期已过，强制标记执行超时");
        }, grace, TimeUnit.MILLISECONDS);
    }

    private void heartbeat(SubagentTask task) {
        synchronized (task) {
            if (!RUNNING.equals(task.getStatus())) return;
            long now = System.currentTimeMillis();
            task.lastHeartbeatAt = now;
            SubagentEvent event = new SubagentEvent("1", UUID.randomUUID().toString(), task.getId(),
                    task.getRootExecutionId(), task.getParentExecutionId(), task.getSessionId(),
                    task.events.size() + 1L, now, "RUNNING", "heartbeat", "连接正常，任务仍在执行");
            task.events.add(event);
            persistAll();
        }
    }

    private void cancelScheduledControls(SubagentTask task) {
        cancelFuture(task.queueTimeoutFuture);
        cancelFuture(task.executionTimeoutFuture);
        cancelFuture(task.heartbeatFuture);
    }

    private static void cancelFuture(ScheduledFuture<?> future) {
        if (future != null) future.cancel(false);
    }

    private static boolean isTerminal(String status) {
        return COMPLETED.equals(status) || FAILED.equals(status) || CANCELLED.equals(status)
                || TIMED_OUT.equals(status) || REJECTED.equals(status) || RECOVERY_REQUIRED.equals(status);
    }

    private static String stateFor(String status) {
        if (status == null) return "UNKNOWN";
        return switch (status) {
            case QUEUED -> "QUEUED";
            case STARTING -> "STARTING";
            case RUNNING -> "RUNNING";
            case COMPLETED -> "SUCCEEDED";
            case FAILED -> "FAILED";
            case CANCELLED -> "CANCELLED";
            case CANCELLING -> "CANCELLING";
            case TIMING_OUT -> "TIMING_OUT";
            case TIMED_OUT -> "TIMED_OUT";
            case REJECTED -> "REJECTED";
            case RECOVERY_REQUIRED -> "RECOVERY_REQUIRED";
            default -> status.toUpperCase();
        };
    }

    private void markCancelled(SubagentTask task, String message) {
        synchronized (task) {
            if (isTerminal(task.getStatus()) && !CANCELLING.equals(task.getStatus())) return;
            task.setStatus(CANCELLED);
            task.phase = "cancelled";
            task.outcome = SubagentOutcome.CANCELLED;
            task.endedAt = System.currentTimeMillis();
            task.setResult("子代理任务已取消。");
            scheduleRetryBackoff(task);
            emit(task, CANCELLED, message);
            cancelScheduledControls(task);
            persistAll();
        }
    }

    /** 执行超时后的收尾：只在任务真正停止时落终态，与排队超时的立即终态区分。 */
    private void markTimedOut(SubagentTask task, String message) {
        synchronized (task) {
            if (isTerminal(task.getStatus())) return;
            task.setStatus(TIMED_OUT);
            task.phase = "execution_timeout";
            task.outcome = SubagentOutcome.TIMED_OUT;
            task.endedAt = System.currentTimeMillis();
            task.setFailure("SUBAGENT_EXECUTION_TIMEOUT", "任务执行超过允许时长");
            task.setResult("子代理任务执行超时，请核查外部副作用后重试。");
            scheduleRetryBackoff(task);
            emit(task, TIMED_OUT, message != null ? message : task.getFailureDetail());
            cancelScheduledControls(task);
            persistAll();
        }
    }

    /**
     * 执行线程停止后的统一收尾：超时引发的停止落 TIMED_OUT，人工取消落 CANCELLED。
     * 二者都由取消令牌触发执行线程退出，这里按进入停止流程的原因选择终态。
     */
    private void markStoppedByInterruption(SubagentTask task, String cancelMessage) {
        if (TIMING_OUT.equals(task.getStatus())) {
            markTimedOut(task, "任务已停止（执行超时）");
            return;
        }
        markCancelled(task, cancelMessage);
    }

    private boolean markSuccess(SubagentTask task, String result) {
        synchronized (task) {
            if (task.executionContext.cancellationToken().isCancelled()
                    || CANCELLING.equals(task.getStatus()) || CANCELLED.equals(task.getStatus())
                    || TIMING_OUT.equals(task.getStatus())) {
                return false;
            }
            task.setStatus(COMPLETED);
            task.phase = "completed";
            task.outcome = SubagentOutcome.SUCCESS;
            task.endedAt = System.currentTimeMillis();
            task.setResult(result != null ? result : "任务已完成但无返回内容");
            emit(task, COMPLETED, "任务已完成");
            cancelScheduledControls(task);
            persistAll();
            return true;
        }
    }

    private void markBudgetExceeded(SubagentTask task) {
        synchronized (task) {
            if (isTerminal(task.getStatus()) && !CANCELLING.equals(task.getStatus())) return;
            task.setStatus(FAILED);
            task.phase = "budget_exceeded";
            task.outcome = SubagentOutcome.FAILED;
            task.endedAt = System.currentTimeMillis();
            task.setFailure("TEAM_TOKEN_BUDGET_EXCEEDED", "团队 Harness Token 预算已用尽");
            task.setResult("子代理任务因团队 Token 预算用尽而停止，请调整 Harness 配置后重试。");
            scheduleRetryBackoff(task);
            emit(task, FAILED, task.getFailureDetail());
            cancelScheduledControls(task);
            persistAll();
        }
    }

    private static void scheduleRetryBackoff(SubagentTask task) {
        long delay = Math.min(30_000L, 1_000L << Math.min(5, Math.max(0, task.getAttempt() - 1)));
        task.nextRetryAt = System.currentTimeMillis() + delay;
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
            boolean isFinished = isTerminal(task.getStatus());
            boolean isExpired = now - task.getCreated() > TASK_RETENTION_MS;

            if (isFinished && isExpired) {
                tasks.remove(entry.getKey());
                removed++;
            }
        }

        // TTL handles stale results; the capacity bound protects long-lived
        // gateways from retaining an unbounded number of recent terminal tasks.
        List<SubagentTask> terminalTasks = tasks.values().stream()
                .filter(task -> isTerminal(task.getStatus()))
                .sorted(Comparator.comparingLong(task -> task.getEndedAt() > 0
                        ? task.getEndedAt() : task.getCreated()))
                .toList();
        int capacityOverflow = terminalTasks.size() - maxRetainedTasks;
        for (int i = 0; i < capacityOverflow; i++) {
            SubagentTask task = terminalTasks.get(i);
            if (tasks.remove(task.getId(), task)) removed++;
        }

        if (removed > 0) {
            persistAll();
            logger.info("清理过期子代理任务", Map.of("removed", removed, "remaining", tasks.size()));
        }
    }

    /**
     * 关闭线程池
     */
    public void shutdown() {
        logger.info("关闭 SubagentManager");
        fairDispatcher.shutdown();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) scheduler.shutdownNow();
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        subagentSessions.close();
    }
}
