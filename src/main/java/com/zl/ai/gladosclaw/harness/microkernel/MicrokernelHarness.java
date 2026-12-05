package com.zl.ai.gladosclaw.harness.microkernel;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.HarnessSecurityContexts;
import com.zl.ai.gladosclaw.harness.Harness;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessException;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.harness.microkernel.ApprovalGateway.ApprovalPolicy;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.runtime.ExecutionEvent;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 微内核型 Harness：轻量控制平面（调度器）+ Worker 池 + 审批网关 + 资源预算。
 *
 * <p>控制平面负责：Planner 拆解 → 依赖拓扑调度（并行）→ 高风险任务审批 → 资源预算管控 → 结果聚合。
 */
@RequiredArgsConstructor
public class MicrokernelHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);

    /** worker 池终止等待上限（秒）；超时说明任务未响应中断，仅告警不阻塞。 */
    private static final long POOL_TERMINATION_WAIT_SECONDS = 5L;

    private final HarnessComponents components;
    private final HarnessConfig config;

    /**
     * 显式 CAS 状态机（ARCH-P1-08）。
     *
     * <p>此前只有 {@code volatile HarnessStatus} + {@code volatile boolean aborted}，
     * 所有转移都是普通赋值：abort 线程与完成线程会互相覆盖，终态不可逆也无法保证。
     * 现在：IDLE → RUNNING → COMPLETED/FAILED/BLOCKED，abort 走
     * RUNNING → ABORTING → ABORTED，且 ABORTED 优先级高于 COMPLETED。</p>
     */
    private final java.util.concurrent.atomic.AtomicReference<HarnessStatus> status =
            new java.util.concurrent.atomic.AtomicReference<>(HarnessStatus.IDLE);

    /** 以下字段会被执行线程与 abort/轮询线程并发访问，需保证安全发布。 */
    private volatile String executionId;
    private volatile ExecutorService workerPool;
    private volatile CancellationToken cancellationToken;

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        if (components.provider() == null) {
            return HarnessResult.failed(executionId, "LLM Provider 未配置");
        }
        // 同一实例并发执行会让 executionId/workerPool 互相覆盖（ARCH-P0-02），明确拒绝
        HarnessStatus previous = status.get();
        if (previous == HarnessStatus.RUNNING || previous == HarnessStatus.ABORTING) {
            return HarnessResult.failed(executionId, "该 MicrokernelHarness 实例正在执行中，请勿并发调用 execute");
        }
        this.executionId = "micro-" + UUID.randomUUID().toString().substring(0, 8);
        this.cancellationToken = new CancellationToken();
        this.status.set(HarnessStatus.RUNNING);
        long started = System.currentTimeMillis();

        int poolSize = config.getParam("workerPoolSize", 4);
        long budgetTokens = context.getTokenBudget() > 0 ? context.getTokenBudget()
                : config.getTeamBudgetTokens() > 0 ? config.getTeamBudgetTokens()
                : config.getParam("budgetTokens", 0L);
        long timeoutMs = config.getTimeoutMs();
        ApprovalPolicy policy = config.getParam("approvalPolicy", ApprovalPolicy.RISKY_ACTIONS);

        workerPool = Executors.newFixedThreadPool(Math.max(1, poolSize), new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "micro-worker-" + THREAD_COUNTER.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
        ResourceBudget budget = new ResourceBudget(budgetTokens, timeoutMs);
        ApprovalGateway gateway = new ApprovalGateway(context.getApprovalCallback(), policy, context.getStageBudget());

        // 注册审批网关到共享注册表（供 Web /api/harness/approve 解析待审批项）
        @SuppressWarnings("unchecked")
        Map<String, ApprovalGateway> approvalRegistry =
                (Map<String, ApprovalGateway>) config.getParam("approvalRegistry");
        if (approvalRegistry != null) {
            approvalRegistry.put(executionId, gateway);
        }

        try {
            Planner planner = new Planner(components.provider(),
                    config.getModel() != null ? config.getModel() : components.model());
            List<MicroTask> tasks = planner.plan(context.getGoal());
            Map<String, MicroTask> byId = tasks.stream()
                    .collect(Collectors.toMap(MicroTask::getId, t -> t, (a, b) -> a));
            List<MicroTask> remaining = new ArrayList<>(tasks);

            while (!remaining.isEmpty() && !isAborted() && !budget.isExhausted()) {
                List<MicroTask> ready = remaining.stream()
                        .filter(t -> t.dependenciesDone(byId))
                        .collect(Collectors.toList());
                if (ready.isEmpty()) {
                    return HarnessResult.failed(executionId, "任务依赖无法满足（可能存在循环依赖）");
                }
                List<Future<?>> futures = new ArrayList<>();
                for (MicroTask t : ready) {
                    futures.add(workerPool.submit(() -> runTask(t, context, budget, gateway)));
                }
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Exception e) {
                        logger.warn("Micro worker interrupted", Map.of("error", e.getMessage()));
                    }
                }
                remaining.removeAll(ready);
                if (budget.isBlocked()) {
                    transition(HarnessStatus.RUNNING, HarnessStatus.BLOCKED);
                    break;
                }
            }

            long totalTokens = tasks.stream().mapToLong(MicroTask::getTokensUsed).sum();
            if (isAborted()) {
                // 中止是调用方的主动行为，与失败区分上报
                return HarnessResult.aborted(executionId, aggregate(tasks), totalTokens);
            }
            if (status.get() == HarnessStatus.BLOCKED) {
                return HarnessResult.failed(executionId, "资源预算耗尽").withMeta("tokens", totalTokens);
            }
            String output = aggregate(tasks);
            HarnessResult result = HarnessResult.completed(output, executionId, tasks.size(), totalTokens);
            result.setStartedAt(started);
            transition(HarnessStatus.RUNNING, HarnessStatus.COMPLETED);
            logger.info("Microkernel harness completed", Map.of(
                    "executionId", executionId, "tasks", tasks.size(), "tokens", totalTokens));
            return result;
        } catch (Exception e) {
            transition(HarnessStatus.RUNNING, HarnessStatus.FAILED);
            logger.warn("Microkernel harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            gateway.cancelPending();
            awaitPoolTermination();
            // ABORTING → ABORTED；未走 catch 的异常提前退出兜底为 FAILED
            if (!transition(HarnessStatus.ABORTING, HarnessStatus.ABORTED)) {
                transition(HarnessStatus.RUNNING, HarnessStatus.FAILED);
            }
            workerPool = null;
            cancellationToken = null;
            if (approvalRegistry != null) {
                approvalRegistry.remove(executionId);
            }
        }
    }

    /**
     * 关闭 worker 池并等待其真正终止（ARCH-P0-02）。
     *
     * <p>此前只有 {@code shutdownNow()} 且不等终止，无法确认 worker 是否已停；
     * 线程为 daemon，超时不会阻塞进程退出，但必须留下告警而不是静默放过。</p>
     */
    private void awaitPoolTermination() {
        ExecutorService pool = this.workerPool;
        if (pool == null) {
            return;
        }
        pool.shutdownNow();
        try {
            if (!pool.awaitTermination(POOL_TERMINATION_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                logger.warn("Microkernel worker pool did not terminate in time", Map.of(
                        "executionId", String.valueOf(executionId),
                        "waitSeconds", POOL_TERMINATION_WAIT_SECONDS));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while awaiting worker pool termination", Map.of(
                    "executionId", String.valueOf(executionId)));
        }
    }

    /** 仅在当前状态匹配时推进，返回是否推进成功。 */
    private boolean transition(HarnessStatus from, HarnessStatus to) {
        if (status.compareAndSet(from, to)) {
            logger.debug("Microkernel state transition", Map.of(
                    "executionId", String.valueOf(executionId),
                    "from", from.name(), "to", to.name()));
            return true;
        }
        return false;
    }

    /** 是否已请求中止或已中止（替代原先的 volatile boolean aborted）。 */
    private boolean isAborted() {
        HarnessStatus current = status.get();
        return current == HarnessStatus.ABORTING || current == HarnessStatus.ABORTED;
    }

    /** 执行单个工作单元：审批 → Worker 运行 → 预算扣减 */
    private void runTask(MicroTask t, HarnessContext ctx, ResourceBudget budget, ApprovalGateway gateway) {
        if (isAborted()) { t.setStatus("FAILED"); return; }
        t.setStatus("RUNNING");
        long estimate = Math.max(1024, t.getPrompt() == null ? 1024 : t.getPrompt().length() * 4L);
        long reservation = budget.reserve(estimate);
        if (reservation < 0) {
            t.setStatus("BLOCKED_BY_BUDGET");
            return;
        }
        t.setTokensReserved(reservation);
        if (!gateway.requestApproval(t, t.getPrompt())) {
            t.setStatus("SKIPPED");
            budget.settle(reservation, 0);
            t.setTokensReleased(reservation);
            return;
        }
        long actual = 0;
        try {
            ReActExecutor ex = new ReActExecutor(
                    components.provider(), components.tools(), components.sessions(),
                    config.getModel() != null ? config.getModel() : components.model(),
                    components.provider().getName(),
                    config.getMaxIterations(), config.getMaxTokens());
            ex.setExecutionId(executionId);
            ex.setMaxParallelToolCalls(config.getMaxParallelToolCalls());
            ex.setSecurityApprovalService(components.securityApprovalService());
            Object sink = ctx.getMetadata().get("executionEventSink");
            if (sink instanceof java.util.function.Consumer<?> consumer) {
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<ExecutionEvent> eventSink = (java.util.function.Consumer<ExecutionEvent>) consumer;
                ex.setExecutionEventSink(eventSink);
            }
            if (components.tokenUsageStore() != null) ex.setTokenUsageStore(components.tokenUsageStore());

            List<Message> messages = new ArrayList<>();
            if (t.getRole() != null && !t.getRole().isBlank()) {
                messages.add(new Message("system", "你是微内核 Worker，角色：" + t.getRole()));
            }
            messages.add(new Message("user", t.getPrompt()));
            // 团队自动路由：把发起人/安全选择注入工具执行上下文，避免回退全局默认（FR-06）。
            AgentExecutionContext turnContext = HarnessSecurityContexts.build(
                    ctx, ex, components.securityApprovalService(), components.workspace());
            String out = turnContext == null
                    ? ex.execute(messages, "micro:" + executionId, cancellationToken)
                    : ex.withExecutionContext(turnContext, () -> ex.execute(messages, "micro:" + executionId, cancellationToken));
            t.setResult(out);
            t.setStatus("COMPLETED");
            if (ex.getLastUsage() != null) {
                long used = ex.getLastUsage().getTotalTokens();
                t.setTokensUsed(used);
                actual = used;
            }
        } catch (Exception e) {
            t.setStatus("FAILED");
            logger.warn("Micro worker task failed", Map.of("taskId", t.getId(), "error", e.getMessage()));
        } finally {
            budget.settle(reservation, actual);
            t.setTokensReleased(Math.max(0, reservation - actual));
        }
    }

    private String aggregate(List<MicroTask> tasks) {
        StringBuilder sb = new StringBuilder();
        for (MicroTask t : tasks) {
            if ("COMPLETED".equals(t.getStatus()) && t.getResult() != null) {
                sb.append("### ").append(t.getName()).append("\n").append(t.getResult()).append("\n\n");
            }
        }
        return sb.toString();
    }

    @Override
    public void abort() {
        // 仅在执行中（或等待审批中）才置 ABORTING；终态不被改写
        if (!transition(HarnessStatus.RUNNING, HarnessStatus.ABORTING)) {
            transition(HarnessStatus.WAITING_APPROVAL, HarnessStatus.ABORTING);
        }
        CancellationToken token = this.cancellationToken;
        if (token != null) token.cancel();
        ExecutorService pool = this.workerPool;
        if (pool != null) pool.shutdownNow();
        // 实际 ABORTED 由执行线程在 finally 中落定，避免"已中止但 worker 仍在跑"的假象
    }

    @Override
    public HarnessStatus getStatus() {
        return status.get();
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.MICROKERNEL;
    }
}
