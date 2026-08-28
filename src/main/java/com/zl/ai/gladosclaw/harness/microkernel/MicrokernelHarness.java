package com.zl.ai.gladosclaw.harness.microkernel;

import com.zl.ai.gladosclaw.agent.ReActExecutor;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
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
public class MicrokernelHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);

    private final HarnessComponents components;
    private final HarnessConfig config;
    private volatile HarnessStatus status = HarnessStatus.IDLE;
    private volatile boolean aborted;
    private String executionId;
    private ExecutorService workerPool;
    private volatile CancellationToken cancellationToken;

    public MicrokernelHarness(HarnessComponents components, HarnessConfig config) {
        this.components = components;
        this.config = config;
    }

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        if (components.provider() == null) {
            return HarnessResult.failed(executionId, "LLM Provider 未配置");
        }
        this.executionId = "micro-" + UUID.randomUUID().toString().substring(0, 8);
        this.aborted = false;
        this.cancellationToken = new CancellationToken();
        this.status = HarnessStatus.RUNNING;
        long started = System.currentTimeMillis();

        int poolSize = config.getParam("workerPoolSize", 4);
        long budgetTokens = context.getTokenBudget() > 0 ? context.getTokenBudget()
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
        ApprovalGateway gateway = new ApprovalGateway(context.getApprovalCallback(), policy);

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

            while (!remaining.isEmpty() && !aborted && !budget.isExhausted()) {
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
                    this.status = HarnessStatus.BLOCKED;
                    break;
                }
            }

            long totalTokens = tasks.stream().mapToLong(MicroTask::getTokensUsed).sum();
            if (aborted) {
                return HarnessResult.failed(executionId, "已中止").withMeta("tokens", totalTokens);
            }
            if (this.status == HarnessStatus.BLOCKED) {
                return HarnessResult.failed(executionId, "资源预算耗尽").withMeta("tokens", totalTokens);
            }
            String output = aggregate(tasks);
            HarnessResult result = HarnessResult.completed(output, executionId, tasks.size(), totalTokens);
            result.setStartedAt(started);
            logger.info("Microkernel harness completed", Map.of(
                    "executionId", executionId, "tasks", tasks.size(), "tokens", totalTokens));
            this.status = HarnessStatus.COMPLETED;
            return result;
        } catch (Exception e) {
            logger.warn("Microkernel harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            workerPool.shutdownNow();
            workerPool = null;
            cancellationToken = null;
            if (approvalRegistry != null) {
                approvalRegistry.remove(executionId);
            }
        }
    }

    /** 执行单个工作单元：审批 → Worker 运行 → 预算扣减 */
    private void runTask(MicroTask t, HarnessContext ctx, ResourceBudget budget, ApprovalGateway gateway) {
        if (aborted) { t.setStatus("FAILED"); return; }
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
            String out = ex.execute(messages, "micro:" + executionId, cancellationToken);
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
        this.aborted = true;
        if (cancellationToken != null) cancellationToken.cancel();
        ExecutorService pool = this.workerPool;
        if (pool != null) pool.shutdownNow();
        this.status = HarnessStatus.ABORTED;
    }

    @Override
    public HarnessStatus getStatus() {
        return status;
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.MICROKERNEL;
    }
}
