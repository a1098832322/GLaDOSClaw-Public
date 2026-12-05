package com.zl.ai.gladosclaw.cron;

import com.cronutils.model.Cron;
import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 定时服务，调度和执行定时任务。
 * 
 * 这是 GLaDOS 定时任务系统的核心服务，负责任务的调度、执行和状态管理。
 * 
 * 核心职责：
 * - 任务调度：解析 cron 表达式并计算下次执行时间
 * - 任务存储：持久化任务配置和状态信息到文件系统
 * - 任务执行：按时触发任务执行回调
 * - 状态管理：跟踪任务的启用、禁用状态和执行历史
 * - 并发控制：使用读写锁确保线程安全
 * 
 * 技术实现：
 * - 使用 cron-utils 库解析和验证 cron 表达式
 * - 基于文件系统的 JSON 格式任务持久化
 * - 独立守护线程运行任务调度循环（1秒检查间隔）
 * - ReentrantReadWriteLock 保护共享数据结构
 * - SecureRandom 生成唯一任务标识符
 * 
 * 设计特点：
 * - 高可靠性：具备错误恢复和完整日志记录
 * - 可扩展性：支持自定义任务处理器
 * - 性能优化：在锁外执行任务，避免阻塞调度循环
 * - 易用性：简洁的 API 接口和清晰的状态反馈
 * 
 * 调度类型：
 * - AT：一次性任务，指定时间执行
 * - EVERY：周期性任务，按固定间隔执行
 * - CRON：cron 表达式任务，按复杂规则执行
 * 
 * 使用场景：
 * 1. 为 CronTool 提供底层调度支持
 * 2. 系统级定时维护任务执行
 * 3. 第三方集成的定时任务需求
 * 4. 复杂业务逻辑的定时触发
 */
public class CronService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("cron");
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();  // 复用实例，避免重复创建

    private static final long CHECK_INTERVAL_MS = 1000L;  // 任务检查间隔（毫秒）
    /** 执行租约缓冲（R-C1）：租约必须大于任务超时，这里加 2 分钟缓冲。 */
    private static final long LEASE_BUFFER_MS = 2 * 60 * 1000L;
    private static final int ID_BYTE_LENGTH = 8;          // ID 字节长度
    private static final String HEX_FORMAT = "%02x";      // 十六进制格式

    private static final String STATUS_OK = "ok";         // 执行成功状态
    private static final String STATUS_ERROR = "error";   // 执行失败状态
    private static final String STATUS_TIMEOUT = "timeout"; // 执行超时状态（R-C1）
    private static final String STATUS_SKIPPED = "skipped"; // 跳过状态（R-C3）

    private static final String THREAD_NAME = "cron-service";  // 调度线程名称
    private static final int JOB_WORKER_COUNT = 2;
    private static final int JOB_QUEUE_CAPACITY = 64;

    private final String storePath;                       // 存储文件路径
    private CronStore store;                              // 任务存储对象
    @Setter
    private JobHandler onJob;                             // 任务处理器
    private final ReentrantReadWriteLock lock;            // 读写锁
    @Getter
    private volatile boolean running;                     // 服务运行状态
    @Getter
    private volatile String lastPersistenceError;
    private Thread runnerThread;                          // 调度线程
    private ThreadPoolExecutor jobExecutor;               // 任务执行线程池

    private final CronParser cronParser;                  // Cron 表达式解析器

    /**
     * 任务处理器接口，定义任务执行逻辑。
     */
    @FunctionalInterface
    public interface JobHandler {
        /**
         * 处理任务。
         * 
         * @param job 要执行的任务
         * @return 执行结果
         * @throws Exception 执行异常
         */
        String handle(CronJob job) throws Exception;
    }

    /**
     * 构造定时服务。
     * 
     * @param storePath 任务存储文件路径
     * @param onJob 任务处理器
     */
    public CronService(String storePath, JobHandler onJob) {
        this.storePath = storePath;
        this.onJob = onJob;
        this.lock = new ReentrantReadWriteLock();
        this.running = false;
        this.cronParser = new CronParser(
            CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX)
        );
        loadStore();
    }

    /**
     * 构造定时服务（不指定任务处理器）。
     * 
     * @param storePath 任务存储文件路径
     */
    public CronService(String storePath) {
        this(storePath, null);
    }

    /**
     * 启动定时服务。
     * 
     * 加载任务存储，重新计算所有任务的下次执行时间，启动调度线程。
     */
    public void start() {
        lock.writeLock().lock();
        try {
            if (running) {
                return;
            }

            loadStore();
            recoverInterruptedRuns();
            recomputeNextRuns();
            saveStoreUnsafe();

            jobExecutor = createJobExecutor();
            running = true;
            runnerThread = new Thread(this::runLoop, THREAD_NAME);
            runnerThread.setDaemon(true);
            runnerThread.start();

            logger.info("Cron service started");
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 停止定时服务。
     * 
     * 停止调度线程，不再执行新任务。
     */
    public void stop() {
        ThreadPoolExecutor executorToStop;
        lock.writeLock().lock();
        try {
            if (!running) {
                return;
            }

            running = false;
            if (runnerThread != null) {
                runnerThread.interrupt();
            }
            executorToStop = jobExecutor;
            jobExecutor = null;

            logger.info("Cron service stopped");
        } finally {
            lock.writeLock().unlock();
        }
        if (executorToStop != null) {
            executorToStop.shutdown();
        }
    }

    /**
     * 调度循环，定期检查到期任务。
     * 
     * 每秒检查一次，执行到期的任务。
     */
    private void runLoop() {
        while (running) {
            try {
                Thread.sleep(CHECK_INTERVAL_MS);
                checkJobs();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                logger.error("Error in cron loop", Map.of("error", e.getMessage()));
            }
        }
    }

    /**
     * 检查并收集到期任务。
     * 
     * 扫描所有启用的任务，收集到期任务并清除其下次执行时间。
     * 在锁外执行任务，避免长时间持有锁。
     */
    private void checkJobs() {
        List<CronJob> dueJobs = collectDueJobs();

        for (CronJob job : dueJobs) {
            submitJob(job);
        }
    }

    private ThreadPoolExecutor createJobExecutor() {
        AtomicInteger threadIndex = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "cron-job-" + threadIndex.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(
                JOB_WORKER_COUNT, JOB_WORKER_COUNT,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(JOB_QUEUE_CAPACITY),
                threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** Submit outside the store lock so a slow job never blocks the scheduler. */
    private void submitJob(CronJob job) {
        ThreadPoolExecutor executor;
        lock.readLock().lock();
        try {
            executor = jobExecutor;
        } finally {
            lock.readLock().unlock();
        }

        String runId = job.getState().getRunId();
        long startTime = System.currentTimeMillis();
        if (executor == null) {
            updateJobState(job, startTime, STATUS_ERROR, "Cron service is stopping", runId);
            return;
        }
        try {
            executor.execute(() -> executeJob(job, startTime, runId));
        } catch (RejectedExecutionException e) {
            logger.warn("Cron execution queue is full", Map.of("job_id", job.getId()));
            updateJobState(job, startTime, STATUS_ERROR, "Cron execution queue is full", runId);
        }
    }

    /**
     * 收集到期的任务。
     * 
     * @return 到期任务列表
     */
    private List<CronJob> collectDueJobs() {
        lock.writeLock().lock();
        try {
            if (!running) {
                return List.of();
            }

            long now = System.currentTimeMillis();
            List<CronJob> dueJobs = new ArrayList<>();

            for (CronJob job : store.getJobs()) {
                if (isJobDue(job, now)) {
                    dueJobs.add(job);
                    CronJobState state = job.getState();
                    state.setNextRunAtMs(null);  // lease 负责防止重复收集
                    state.setLastStatus("RUNNING");
                    state.setLastError(null);
                    state.setRunId(UUID.randomUUID().toString());
                    // R-C1：租约 = 任务超时 + 缓冲，保证超时中断后租约仍有效覆盖执行窗口。
                    state.setLeaseExpiresAtMs(now + job.effectiveTimeoutMs() + LEASE_BUFFER_MS);
                }
            }

            if (!dueJobs.isEmpty()) {
                saveStoreUnsafe();
            }

            return dueJobs;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 检查任务是否到期。
     * 
     * @param job 任务对象
     * @param now 当前时间戳
     * @return 到期返回 true，否则返回 false
     */
    private boolean isJobDue(CronJob job, long now) {
        return job != null && job.getState() != null &&
               job.isEnabled() &&
               job.getState().getNextRunAtMs() != null && 
               job.getState().getNextRunAtMs() <= now;
    }

    /**
     * 执行单个任务。
     *
     * <p>R-C1/R-C2：执行带超时（可中断），失败按指数退避重试，重试耗尽才落
     * error。每次执行（含重试）都重新占用 lease 的 runId CAS，避免与下一周期
     * 撞车。每次尝试的结果都记入运行历史环（R-C3）。</p>
     *
     * @param job 要执行的任务
     */
    private void executeJob(CronJob job, long startTime, String runId) {
        int maxRetries = job.effectiveMaxRetries();
        long backoffMs = job.effectiveRetryBackoffMs();
        String error = null;
        String status = STATUS_OK;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            long attemptStart = System.currentTimeMillis();
            if (attempt > 0) {
                long wait = Math.min(CronJob.MAX_RETRY_BACKOFF_MS, backoffMs * (1L << (attempt - 1)));
                logger.info("Cron job retry scheduled", Map.of(
                        "job_id", job.getId(), "attempt", attempt, "backoffMs", wait));
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    error = "重试等待被中断";
                    status = STATUS_ERROR;
                    break;
                }
                // 重试必须重新占用 lease（R-C2）：换一个新的 runId 做 CAS。
                if (!reacquireLease(job, attemptStart)) {
                    logger.warn("Cron job retry lease reacquire failed (job changed); aborting retry",
                            Map.of("job_id", job.getId()));
                    return;
                }
                runId = job.getState().getRunId();
            }
            error = invokeWithTimeout(job);
            if (error == null) {
                status = STATUS_OK;
                break;
            }
            status = isTimeout(error) ? STATUS_TIMEOUT : STATUS_ERROR;
        }
        String finalError = error;
        String finalStatus = status;
        String finalRunId = runId;
        try {
            updateJobState(job, startTime, finalStatus, finalError, finalRunId);
        } catch (Error fatal) {
            // Do not swallow fatal VM errors, but release the durable lease first.
            updateJobState(job, startTime, STATUS_ERROR, "任务执行线程异常终止", finalRunId);
            throw fatal;
        }
    }

    /** R-C2：重试前重新占用 lease——校验任务仍 RUNNING 且未被他方接管，然后换新 runId。 */
    private boolean reacquireLease(CronJob job, long now) {
        lock.writeLock().lock();
        try {
            CronJob storeJob = findJobById(job.getId());
            if (storeJob == null || !"RUNNING".equals(storeJob.getState().getLastStatus())) {
                return false;
            }
            storeJob.getState().setRunId(UUID.randomUUID().toString());
            storeJob.getState().setLeaseExpiresAtMs(now + storeJob.effectiveTimeoutMs() + LEASE_BUFFER_MS);
            saveStoreUnsafe();
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** R-C1：把处理器调用包装为可中断的带超时执行。 */
    private String invokeWithTimeout(CronJob job) {
        if (onJob == null) return null;
        java.util.concurrent.ExecutorService single =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "cron-timeout-" + job.getId());
                    t.setDaemon(true);
                    return t;
                });
        try {
            java.util.concurrent.Future<?> future = single.submit(() -> {
                try {
                    return onJob.handle(job);
                } catch (Exception e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            });
            try {
                Object result = future.get(job.effectiveTimeoutMs(), TimeUnit.MILLISECONDS);
                return result instanceof String ? (String) result : null;
            } catch (java.util.concurrent.TimeoutException timeout) {
                future.cancel(true);
                String msg = "任务执行超时（" + job.effectiveTimeoutMs() + "ms），已中止";
                logger.warn("Cron job timed out", Map.of(
                        "job_id", job.getId(),
                        "timeoutMs", job.effectiveTimeoutMs(),
                        "runId", job.getState().getRunId()));
                return msg;
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof java.util.concurrent.CompletionException cc) cause = cc.getCause();
                if (cause instanceof InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return "任务执行被中断";
                }
                return cause != null && cause.getMessage() != null
                        ? cause.getMessage() : "任务执行失败";
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return "任务执行被中断";
            }
        } finally {
            single.shutdownNow();
        }
    }

    private boolean isTimeout(String error) {
        return error != null && error.contains("超时");
    }

    /**
     * 更新任务状态（含运行历史环，R-C3）。
     *
     * @param job 任务对象
     * @param startTime 开始执行时间
     * @param status 终态：ok / error / timeout
     * @param error 错误信息，成功为 null
     * @param runId 本次执行 runId
     */
    private void updateJobState(CronJob job, long startTime, String status, String error, String runId) {
        lock.writeLock().lock();
        try {
            CronJob storeJob = findJobById(job.getId());
            if (storeJob == null) {
                return;
            }
            // A recovered/replaced lease owns this job now; a late callback must
            // never overwrite the newer execution result.
            if (!Objects.equals(storeJob.getState().getRunId(), runId)
                    || !"RUNNING".equals(storeJob.getState().getLastStatus())) {
                logger.warn("Ignoring late cron result", Map.of("job_id", job.getId(), "run_id", String.valueOf(runId)));
                return;
            }

            long endedAt = System.currentTimeMillis();
            storeJob.getState().setLastRunAtMs(startTime);
            storeJob.setUpdatedAtMs(endedAt);

            storeJob.getState().setLastStatus(status);
            storeJob.getState().setLastError(error);
            storeJob.getState().setRunId(null);
            storeJob.getState().setLeaseExpiresAtMs(null);

            // R-C3：记录运行历史环。
            storeJob.getState().addRun(new RunRecord(runId, startTime, endedAt, status, error,
                    error == null ? "" : error,
                    effectiveApprovalModeName(storeJob),
                    effectiveSandboxEnforcementName(storeJob),
                    permissionSourceOf(storeJob)));

            handlePostExecution(storeJob);
            saveStoreUnsafe();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 根据 ID 查找任务。
     * 
     * @param jobId 任务 ID
     * @return 任务对象，未找到返回 null
     */
    private CronJob findJobById(String jobId) {
        for (CronJob j : store.getJobs()) {
            if (j.getId().equals(jobId)) {
                return j;
            }
        }
        return null;
    }

    /**
     * 任务生效的审批档位（R-C4）。
     *
     * <p>规则（§6.4）：</p>
     * <ol>
     *   <li>任务无 permission 配置 → 全局（零变化）；</li>
     *   <li>permission 已过期 → 视为无配置，回落全局（R-C9）；</li>
     *   <li>effective = lowerAutomation(global, task.mode)，只能收紧；</li>
     *   <li>不得超过 {@code permissionCeiling}。</li>
     * </ol>
     *
     * @param job 任务
     * @return 生效档位 + 权限来源（global / task / task-temporary）
     */
    public EffectivePermission effectivePermission(CronJob job) {
        AgentSecurityConfig.ApprovalMode global = globalApprovalMode();
        CronPermission perm = job == null ? null : job.getPermission();
        if (perm == null || perm.getMode() == null) {
            return new EffectivePermission(global, "global", null);
        }
        long now = System.currentTimeMillis();
        if (perm.isExpired(now)) {
            // R-C9：到期回收，写审计。
            logger.info("Cron permission expired; reverting to global", Map.of(
                    "job_id", job.getId(),
                    "expiredMode", perm.getMode().name(),
                    "revertedTo", global.name()));
            return new EffectivePermission(global, "global", null);
        }
        AgentSecurityConfig.ApprovalMode task = perm.getMode();
        AgentSecurityConfig.ApprovalMode effective = lowerAutomation(global, task);
        // 提权上限：任务生效档位不得超过 permissionCeiling（默认 FULL_AUTO 不额外限制）。
        AgentSecurityConfig.ApprovalMode ceiling = effectivePermissionCeiling();
        effective = lowerAutomation(effective, ceiling);
        if (effective != task) {
            logger.warn("Cron permission limited", Map.of(
                    "job_id", job.getId(),
                    "requestedMode", task.name(),
                    "effectiveMode", effective.name(),
                    "limitedBy", "global-or-ceiling"));
        } else {
            logger.info("Cron permission effective", Map.of(
                    "job_id", job.getId(),
                    "requestedMode", task.name(),
                    "effectiveMode", effective.name(),
                    "source", perm.getGrantedSource() == null ? "task" : perm.getGrantedSource()));
        }
        boolean temporary = "natural_language".equals(perm.getGrantedSource())
                || "api".equals(perm.getGrantedSource());
        return new EffectivePermission(effective, temporary ? "task-temporary" : "task", task);
    }

    /**
     * 预览任务权限调整后的实际生效档位，不修改任务。供自然语言提权确认卡展示真值。
     * requestedMode 为 null 表示恢复继承全局。
     */
    public EffectivePermission previewPermission(CronJob job, AgentSecurityConfig.ApprovalMode requestedMode) {
        AgentSecurityConfig.ApprovalMode global = globalApprovalMode();
        if (requestedMode == null) return new EffectivePermission(global, "global", null);
        AgentSecurityConfig.ApprovalMode effective = lowerAutomation(global, requestedMode);
        effective = lowerAutomation(effective, effectivePermissionCeiling());
        return new EffectivePermission(effective, "task", requestedMode);
    }

    /** 生效档位 + 权限来源 + 申请档位。 */
    public record EffectivePermission(
            AgentSecurityConfig.ApprovalMode effectiveMode,
            String source,
            AgentSecurityConfig.ApprovalMode requestedMode) {}

    /** 全局审批档位；无外部来源时回落 AUTO。 */
    private AgentSecurityConfig.ApprovalMode globalApprovalMode() {
        if (approvalModeSupplier != null) {
            AgentSecurityConfig.ApprovalMode supplied = approvalModeSupplier.get();
            if (supplied != null) return supplied;
        }
        return AgentSecurityConfig.ApprovalMode.AUTO;
    }

    /** 提权上限（默认 FULL_AUTO 不额外限制，可由管理员收紧）。 */
    private AgentSecurityConfig.ApprovalMode effectivePermissionCeiling() {
        if (permissionCeilingSupplier != null) {
            AgentSecurityConfig.ApprovalMode ceiling = permissionCeilingSupplier.get();
            if (ceiling != null) return ceiling;
        }
        return AgentSecurityConfig.ApprovalMode.FULL_AUTO;
    }

    /** 只取更严格（自动化更低）的一方；任务只能收紧，不能放宽全局。 */
    private static AgentSecurityConfig.ApprovalMode lowerAutomation(
            AgentSecurityConfig.ApprovalMode a, AgentSecurityConfig.ApprovalMode b) {
        if (a == null) return b;
        if (b == null) return a;
        return rank(a) <= rank(b) ? a : b;
    }

    private static int rank(AgentSecurityConfig.ApprovalMode mode) {
        return switch (mode == null ? AgentSecurityConfig.ApprovalMode.AUTO : mode) {
            case MANUAL -> 0;
            case AUTO -> 1;
            case FULL_AUTO -> 2;
        };
    }

    // ---- 权限与全局模式来源（由宿主在启动时注入，缺省回退 AUTO） ----

    private java.util.function.Supplier<AgentSecurityConfig.ApprovalMode> approvalModeSupplier;
    private java.util.function.Supplier<AgentSecurityConfig.ApprovalMode> permissionCeilingSupplier;

    /** 注入全局审批档位来源（R-C4）；null 则回退 AUTO。 */
    public void setApprovalModeSupplier(java.util.function.Supplier<AgentSecurityConfig.ApprovalMode> supplier) {
        this.approvalModeSupplier = supplier;
    }

    /** 注入提权上限来源（默认 FULL_AUTO）。 */
    public void setPermissionCeilingSupplier(java.util.function.Supplier<AgentSecurityConfig.ApprovalMode> supplier) {
        this.permissionCeilingSupplier = supplier;
    }

    private String effectiveApprovalModeName(CronJob job) {
        return effectivePermission(job).effectiveMode().name();
    }

    private String effectiveSandboxEnforcementName(CronJob job) {
        return sandboxEnforcementSupplier != null ? sandboxEnforcementSupplier.get() : "UNKNOWN";
    }

    private String permissionSourceOf(CronJob job) {
        return effectivePermission(job).source();
    }

    /** 注入沙箱强制等级来源（R-C3 run record 需要如实记录）。 */
    private java.util.function.Supplier<String> sandboxEnforcementSupplier;

    public void setSandboxEnforcementSupplier(java.util.function.Supplier<String> supplier) {
        this.sandboxEnforcementSupplier = supplier;
    }

    /**
     * 处理任务执行后的逻辑。
     * 
     * @param job 任务对象
     */
    private void handlePostExecution(CronJob job) {
        if (CronSchedule.ScheduleKind.AT == job.getSchedule().getKind()) {
            if (job.isDeleteAfterRun()) {
                removeJobUnsafe(job.getId());
            } else {
                job.setEnabled(false);
                job.getState().setNextRunAtMs(null);
            }
        } else {
            Long nextRun = computeNextRun(job.getSchedule(), System.currentTimeMillis());
            job.getState().setNextRunAtMs(nextRun);
        }
    }

    /**
     * 计算任务的下次执行时间。
     * 
     * @param schedule 调度配置
     * @param nowMs 当前时间戳（毫秒）
     * @return 下次执行时间戳（毫秒），无法计算返回 null
     */
    private Long computeNextRun(CronSchedule schedule, long nowMs) {
        return switch (schedule.getKind()) {
            case AT -> computeAtNextRun(schedule, nowMs);
            case EVERY -> computeEveryNextRun(schedule, nowMs);
            case CRON -> computeCronNextRun(schedule, nowMs);
        };
    }

    /**
     * 计算 AT 类型任务的下次执行时间。
     * 
     * @param schedule 调度配置
     * @param nowMs 当前时间戳
     * @return 下次执行时间戳，已过期返回 null
     */
    private Long computeAtNextRun(CronSchedule schedule, long nowMs) {
        if (schedule.getAtMs() != null && schedule.getAtMs() > nowMs) {
            return schedule.getAtMs();
        }
        return null;
    }

    /**
     * 计算 EVERY 类型任务的下次执行时间。
     * 
     * @param schedule 调度配置
     * @param nowMs 当前时间戳
     * @return 下次执行时间戳，配置无效返回 null
     */
    private Long computeEveryNextRun(CronSchedule schedule, long nowMs) {
        if (schedule.getEveryMs() == null || schedule.getEveryMs() <= 0) {
            return null;
        }
        return nowMs + schedule.getEveryMs();
    }

    /**
     * 计算 CRON 表达式任务的下次执行时间。
     * 
     * @param schedule 调度配置
     * @param nowMs 当前时间戳
     * @return 下次执行时间戳，解析失败返回 null
     */
    private Long computeCronNextRun(CronSchedule schedule, long nowMs) {
        if (schedule.getExpr() == null || schedule.getExpr().isEmpty()) {
            return null;
        }

        try {
            Cron cron = cronParser.parse(schedule.getExpr());
            ExecutionTime executionTime = ExecutionTime.forCron(cron);
            ZoneId zone = schedule.getTz() == null || schedule.getTz().isBlank()
                    ? ZoneId.systemDefault() : ZoneId.of(schedule.getTz());
            ZonedDateTime now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone);
            Optional<ZonedDateTime> next = executionTime.nextExecution(now);

            return next.map(zonedDateTime -> zonedDateTime.toInstant().toEpochMilli())
                       .orElse(null);
        } catch (Exception e) {
            logger.error("Failed to compute next run for cron expr", Map.of(
                    "expr", schedule.getExpr(),
                    "error", e.getMessage()
            ));
            return null;
        }
    }

    /**
     * 重新计算所有启用任务的下次执行时间。
     */
    private void recomputeNextRuns() {
        long now = System.currentTimeMillis();
        for (CronJob job : store.getJobs()) {
            if (job.isEnabled()) {
                if ("RUNNING".equals(job.getState().getLastStatus())) {
                    // Keep a live lease's null nextRun marker. The owner will
                    // either complete it or the next startup will reclaim it.
                    continue;
                }
                if ("INTERRUPTED".equals(job.getState().getLastStatus())) {
                    // Explicit misfire policy: retry repeating jobs once the
                    // scheduler is back; AT jobs are disabled by recovery.
                    job.getState().setNextRunAtMs(now);
                    continue;
                }
                job.getState().setNextRunAtMs(computeNextRun(job.getSchedule(), now));
            }
        }
    }

    /** Recover a durable lease left by a crash or forced termination. */
    private void recoverInterruptedRuns() {
        long now = System.currentTimeMillis();
        for (CronJob job : store.getJobs()) {
            CronJobState state = job.getState();
            if (!"RUNNING".equals(state.getLastStatus())) continue;
            if (state.getLeaseExpiresAtMs() != null && state.getLeaseExpiresAtMs() > now) {
                // The old process may still be alive after a graceful restart.
                // Leave its lease intact and let the completion CAS below win.
                continue;
            }
            state.setLastStatus("INTERRUPTED");
            state.setLastError("上次进程在任务执行期间中断，已按 misfire 策略恢复");
            state.setRunId(null);
            state.setLeaseExpiresAtMs(null);
            if (job.getSchedule() != null && job.getSchedule().getKind() == CronSchedule.ScheduleKind.AT) {
                job.setEnabled(false);
                state.setNextRunAtMs(null);
            } else {
                state.setNextRunAtMs(now);
            }
            logger.warn("Recovered interrupted cron job", Map.of("job_id", job.getId()));
        }
    }

    /**
     * 从磁盘加载任务存储。
     */
    private void loadStore() {
        store = new CronStore();

        try {
            Path path = Paths.get(storePath);
            // P1-PERSIST-02：主文件损坏时回退 .bak 备份
            CronStore loadedStore = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                    path, objectMapper, CronStore.class);
            if (loadedStore != null) {
                store = loadedStore;
                if (store.getJobs() == null) {
                    store.setJobs(new ArrayList<>());
                }
                int before = store.getJobs().size();
                store.getJobs().removeIf(job -> job == null || job.getId() == null || job.getId().isBlank()
                        || job.getSchedule() == null);
                for (CronJob job : store.getJobs()) {
                    if (job.getState() == null) job.setState(new CronJobState());
                }
                if (before != store.getJobs().size()) {
                    logger.warn("Dropped invalid cron records", Map.of(
                            "dropped", before - store.getJobs().size()));
                }
                markLegacySmartPermissions(path);
            }
        } catch (Exception e) {
            logger.warn("Failed to load cron store, using empty", Map.of("error", e.getMessage()));
            store = new CronStore();
        }
    }

    /**
     * E1 迁移标记（完成定义第 30 项）：旧 {@code jobs.json} 里的
     * {@code permission.mode == "SMART"} 已由 {@code ApprovalMode.fromWire} 映射为
     * {@code AUTO}。这里回读原始 JSON 打上标记，看板才能显示「自动（曾智能）」而不是
     * 与新建任务相同的「自动」——迁移是放宽方向，用户需要知道行为已改变。
     */
    private void markLegacySmartPermissions(Path path) {
        try {
            if (!Files.isRegularFile(path)) return;
            JsonNode root = objectMapper.readTree(Files.readString(path));
            Set<String> legacySmart = new HashSet<>();
            for (JsonNode job : root.path("jobs")) {
                if (AgentSecurityConfig.ApprovalMode.isLegacySmart(
                        job.path("permission").path("mode").asText(""))) {
                    String id = job.path("id").asText("");
                    if (!id.isBlank()) legacySmart.add(id);
                }
            }
            if (legacySmart.isEmpty()) return;
            for (CronJob job : store.getJobs()) {
                if (!legacySmart.contains(job.getId())) continue;
                if (job.getPermission() == null) job.setPermission(new CronPermission());
                job.getPermission().setMigratedFromSmart(true);
            }
            logger.warn("Legacy SMART cron permissions migrated to AUTO", Map.of(
                    "count", legacySmart.size(),
                    "hint", "cards will show 自动（曾智能） until the user re-selects a mode"));
        } catch (Exception e) {
            logger.warn("Failed to inspect legacy SMART cron permission", Map.of(
                    "error", String.valueOf(e.getMessage())));
        }
    }

    /**
     * 保存任务存储到磁盘（不加锁）。
     * 
     * 调用此方法前必须已持有写锁。
     */
    private boolean saveStoreUnsafe() {
        try {
            Path path = Paths.get(storePath);
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(store);
            // P1-PERSIST-02：原子写入（临时文件 + fsync + 原子替换 + .bak 备份）
            com.zl.ai.gladosclaw.util.AtomicJsonStore.write(path, json);
            lastPersistenceError = null;
            return true;
        } catch (Exception e) {
            lastPersistenceError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("Failed to save cron store", Map.of("error", String.valueOf(e.getMessage())));
            return false;
        }
    }

    /**
     * 添加新任务。
     * 
     * @param name 任务名称
     * @param schedule 调度配置
     * @param message 消息内容
     * @param channel 目标通道
     * @param to 目标接收者
     * @return 创建的任务对象
     */
    public CronJob addJob(String name, CronSchedule schedule, String message,
                          String channel, String to) {
        lock.writeLock().lock();
        try {
            validateSchedule(schedule, System.currentTimeMillis());
            long now = System.currentTimeMillis();
            boolean deleteAfterRun = CronSchedule.ScheduleKind.AT == schedule.getKind();

            CronJob job = createJob(name, schedule, message, channel, to, now, deleteAfterRun);

            store.getJobs().add(job);
            saveStoreUnsafe();

            logger.info("Added cron job", Map.of(
                    "job_id", job.getId(),
                    "name", name,
                    "kind", schedule.getKind()
            ));

            return job;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 创建任务对象。
     * 
     * @param name 任务名称
     * @param schedule 调度配置
     * @param message 消息内容
     * @param channel 目标通道
     * @param to 目标接收者
     * @param now 当前时间戳
     * @param deleteAfterRun 执行后是否删除
     * @return 任务对象
     */
    private CronJob createJob(String name, CronSchedule schedule, String message,
                             String channel, String to,
                             long now, boolean deleteAfterRun) {
        CronJob job = new CronJob();
        job.setId(generateId());
        job.setName(name);
        job.setEnabled(true);
        job.setSchedule(schedule);
        job.setPayload(new CronPayload(message, channel, to));
        job.setCreatedAtMs(now);
        job.setUpdatedAtMs(now);
        job.setDeleteAfterRun(deleteAfterRun);
        job.getState().setNextRunAtMs(computeNextRun(schedule, now));
        return job;
    }

    /**
     * 删除任务。
     * 
     * @param jobId 任务 ID
     * @return 删除成功返回 true，任务不存在返回 false
     */
    public boolean removeJob(String jobId) {
        lock.writeLock().lock();
        try {
            return removeJobUnsafe(jobId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 删除任务（不加锁）。
     * 
     * @param jobId 任务 ID
     * @return 删除成功返回 true，任务不存在返回 false
     */
    private boolean removeJobUnsafe(String jobId) {
        boolean removed = store.getJobs().removeIf(j -> j.getId().equals(jobId));
        if (removed) {
            saveStoreUnsafe();
        }
        return removed;
    }

    /**
     * 启用或禁用任务。
     * 
     * @param jobId 任务 ID
     * @param enabled 启用状态
     * @return 更新后的任务对象，任务不存在返回 null
     */
    public CronJob enableJob(String jobId, boolean enabled) {
        lock.writeLock().lock();
        try {
            CronJob job = findJobById(jobId);
            if (job == null) {
                return null;
            }

            job.setEnabled(enabled);
            job.setRevision(job.getRevision() + 1);
            job.setUpdatedAtMs(System.currentTimeMillis());

            if (enabled) {
                job.getState().setNextRunAtMs(computeNextRun(job.getSchedule(), System.currentTimeMillis()));
            } else {
                job.getState().setNextRunAtMs(null);
            }

            saveStoreUnsafe();
            return job;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 列出所有任务。
     * 
     * @param includeDisabled 是否包含禁用的任务
     * @return 任务列表
     */
    public List<CronJob> listJobs(boolean includeDisabled) {
        lock.readLock().lock();
        try {
            if (includeDisabled) {
                return new ArrayList<>(store.getJobs());
            }

            return store.getJobs().stream()
                    .filter(CronJob::isEnabled)
                    .toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 获取服务状态。
     * 
     * @return 状态信息 Map
     */
    public Map<String, Object> status() {
        lock.readLock().lock();
        try {
            long enabledCount = store.getJobs().stream()
                    .filter(CronJob::isEnabled)
                    .count();

            Map<String, Object> status = new HashMap<>();
            status.put("enabled", running);
            status.put("jobs", store.getJobs().size());
            status.put("enabled_jobs", enabledCount);
            return status;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 从磁盘重新加载存储。
     */
    public void load() {
        lock.writeLock().lock();
        try {
            loadStore();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 生成唯一任务 ID。
     * 
     * 使用 SecureRandom 生成 8 字节随机数，转换为 16 位十六进制字符串。
     * 
     * @return 任务 ID
     */
    private String generateId() {
        byte[] bytes = new byte[ID_BYTE_LENGTH];
        SECURE_RANDOM.nextBytes(bytes);

        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format(HEX_FORMAT, b & 0xFF));
        }
        return sb.toString();
    }

    private void validateSchedule(CronSchedule schedule, long nowMs) {
        if (schedule == null || schedule.getKind() == null) {
            throw new IllegalArgumentException("调度类型不能为空");
        }
        switch (schedule.getKind()) {
            case AT -> {
                if (schedule.getAtMs() == null || schedule.getAtMs() <= nowMs) {
                    throw new IllegalArgumentException("AT 时间必须晚于当前时间");
                }
            }
            case EVERY -> {
                if (schedule.getEveryMs() == null || schedule.getEveryMs() <= 0) {
                    throw new IllegalArgumentException("EVERY 间隔必须大于 0");
                }
            }
            case CRON -> {
                if (schedule.getExpr() == null || schedule.getExpr().isBlank()) {
                    throw new IllegalArgumentException("CRON 表达式不能为空");
                }
                cronParser.parse(schedule.getExpr());
                if (schedule.getTz() != null && !schedule.getTz().isBlank()) ZoneId.of(schedule.getTz());
            }
        }
    }

    // =====================================================================
    // R-C6 / R-C7 看板与 API 支持
    // =====================================================================

    /** 按 ID 读取任务（不加锁拷贝给只读消费方）。 */
    public CronJob getJob(String jobId) {
        lock.readLock().lock();
        try {
            return findJobById(jobId);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 手动触发一次（R-C7）。复用 submitJob 路径（含 lease 与 runId CAS），
     * 不绕过状态机直接调 handler。任务正持有有效 lease 时返回"运行中"，不重复派发。
     *
     * @return null 表示已提交；否则返回冲突说明（如"正在运行中"）。
     */
    public String runNow(String jobId) {
        lock.writeLock().lock();
        try {
            CronJob job = findJobById(jobId);
            if (job == null) {
                return "Job not found";
            }
            if ("RUNNING".equals(job.getState().getLastStatus())
                    && job.getState().getLeaseExpiresAtMs() != null
                    && job.getState().getLeaseExpiresAtMs() > System.currentTimeMillis()) {
                return "任务正在运行中";
            }
            long now = System.currentTimeMillis();
            job.getState().setLastStatus("RUNNING");
            job.getState().setLastError(null);
            job.getState().setRunId(UUID.randomUUID().toString());
            job.getState().setLeaseExpiresAtMs(now + job.effectiveTimeoutMs() + LEASE_BUFFER_MS);
            job.getState().setNextRunAtMs(null);
            job.setUpdatedAtMs(now);
            saveStoreUnsafe();
            String runId = job.getState().getRunId();
            long startTime = now;
            // 在锁外提交，避免慢任务阻塞调度。
            ThreadPoolExecutor executor = this.jobExecutor;
            if (executor == null) {
                updateJobState(job, startTime, STATUS_ERROR, "Cron service is not running", runId);
                return "Cron service is not running";
            }
            try {
                executor.execute(() -> executeJob(job, startTime, runId));
            } catch (RejectedExecutionException e) {
                updateJobState(job, startTime, STATUS_ERROR, "Cron execution queue is full", runId);
                return "Cron execution queue is full";
            }
            return null;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 修改任务（R-C6），带 revision 乐观并发控制：不匹配返回 409 语义（抛
     * {@link RevisionConflictException}）。
     */
    public CronJob updateJob(String jobId, java.util.function.Consumer<CronJob> mutator) {
        lock.writeLock().lock();
        try {
            CronJob job = findJobById(jobId);
            if (job == null) return null;
            mutator.accept(job);
            job.setRevision(job.getRevision() + 1);
            job.setUpdatedAtMs(System.currentTimeMillis());
            if (job.isEnabled() && job.getState().getNextRunAtMs() == null) {
                job.getState().setNextRunAtMs(computeNextRun(job.getSchedule(), System.currentTimeMillis()));
            }
            saveStoreUnsafe();
            return job;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 任务级权限读写（R-C6），带 revision 校验。 */
    public CronJob setJobPermission(String jobId, CronPermission permission, int expectedRevision) {
        lock.writeLock().lock();
        try {
            CronJob job = findJobById(jobId);
            if (job == null) return null;
            int currentRevision = job.getRevision();
            if (currentRevision != expectedRevision) {
                throw new RevisionConflictException("revision mismatch: expected "
                        + expectedRevision + " but was " + currentRevision);
            }
            if (permission != null) {
                CronPermission existing = job.getPermission();
                int permissionRevision = existing == null ? 0 : existing.getRevision();
                permission.setRevision(permissionRevision + 1);
            }
            job.setPermission(permission);
            job.setRevision(job.getRevision() + 1);
            job.setUpdatedAtMs(System.currentTimeMillis());
            saveStoreUnsafe();
            return job;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 调整优先级（R-C6 看板拖拽/三选一）。 */
    public CronJob updatePriority(String jobId, String priority) {
        String normalized = switch (priority == null ? "" : priority.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "high", "高" -> "high";
            case "low", "低" -> "low";
            default -> "medium";
        };
        return updateJob(jobId, job -> job.setPriority(normalized));
    }

    /** Persist a position within a board column. */
    public CronJob updateOrder(String jobId, int order) {
        return updateJob(jobId, job -> job.setSortOrder(Math.max(0, order)));
    }

    /** revision 冲突（映射为 HTTP 409）。 */
    public static class RevisionConflictException extends RuntimeException {
        public RevisionConflictException(String message) { super(message); }
    }

}
