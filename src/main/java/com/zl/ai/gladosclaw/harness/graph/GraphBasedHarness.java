package com.zl.ai.gladosclaw.harness.graph;

import com.zl.ai.gladosclaw.collaboration.CollaborationExecutorPool;
import com.zl.ai.gladosclaw.collaboration.ExecutionContext;
import com.zl.ai.gladosclaw.collaboration.SharedContext;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowDefinition;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowEngine;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowGenerator;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.Harness;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessException;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.Map;
import java.util.UUID;

/**
 * 图执行型 Harness：将任务拆解为 DAG 节点按依赖执行。
 *
 * <p>复用 {@link WorkflowEngine}（拓扑排序/并行/重试/条件分支/审批/自反思）与
 * {@link WorkflowGenerator}（LLM 动态生成工作流，失败回退）。
 */
public class GraphBasedHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final HarnessComponents components;
    private final HarnessConfig config;
    private volatile boolean running;
    private volatile boolean aborted;
    private String executionId;
    private volatile CancellationToken cancellationToken;

    public GraphBasedHarness(HarnessComponents components, HarnessConfig config) {
        this.components = components;
        this.config = config;
    }

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        if (components.provider() == null) {
            return HarnessResult.failed(executionId, "LLM Provider 未配置");
        }
        this.executionId = "graph-" + UUID.randomUUID().toString().substring(0, 8);
        this.running = true;
        this.aborted = false;
        this.cancellationToken = new CancellationToken();
        long started = System.currentTimeMillis();

        CollaborationExecutorPool pool = null;
        try {
            // 1. 解析工作流：显式传入 或 LLM 动态生成
            WorkflowDefinition workflow = resolveWorkflow(context.getGoal());
            if (workflow == null) {
                return HarnessResult.failed(executionId, "工作流生成失败");
            }

            // 2. 构建执行上下文
            SharedContext shared = new SharedContext(context.getGoal(), context.getGoal());
            shared.setMeta("cancellationToken", cancellationToken);
            CheckpointStore checkpointStore = new CheckpointStore(components.workspace());
            Object resumeId = config.getParam("resumeExecutionId");
            if (resumeId != null && !String.valueOf(resumeId).isBlank()) {
                checkpointStore.restore(String.valueOf(resumeId), shared);
            }
            if (Boolean.TRUE.equals(config.getParam("checkpointEnabled", Boolean.FALSE))) {
                shared.setMeta("checkpoint.sink", (java.util.function.Consumer<com.zl.ai.gladosclaw.collaboration.workflow.WorkflowContext>)
                        workflowContext -> checkpointStore.save(executionId, shared, workflowContext));
            }
            if (context.getTokenBudget() > 0) shared.setTokenBudget(context.getTokenBudget());
            if (context.getApprovalCallback() != null) {
                shared.setMeta("approvalCallback", context.getApprovalCallback());
            }

            String model = config.getModel() != null ? config.getModel() : components.model();
            ExecutionContext ec = new ExecutionContext(
                    components.provider(), components.tools(), components.workspace(),
                    model, config.getMaxIterations(), config.getMaxTokens(),
                    components.modelsConfig());

            // 3. 执行（自建线程池，结束关闭，不依赖全局 orchestrator）
            pool = new CollaborationExecutorPool();
            WorkflowEngine engine = new WorkflowEngine(pool);
            String output = engine.execute(workflow, shared, ec);

            if (cancellationToken.isCancelled()) {
                HarnessResult cancelled = HarnessResult.failed(executionId, "图执行已取消");
                cancelled.setStatus(HarnessStatus.ABORTED);
                cancelled.setStartedAt(started);
                return cancelled;
            }

            HarnessResult result = HarnessResult.completed(output, executionId,
                    shared.getHistory().size(), shared.getTotalTokensUsed());
            result.setStartedAt(started);

            // 4. 可选检查点落盘（观察用；恢复失败节点需 WorkflowEngine 增加 checkpoint 钩子）
            if (Boolean.TRUE.equals(config.getParam("checkpointEnabled", Boolean.FALSE))) {
                checkpointStore.save(executionId, shared);
            }

            logger.info("Graph harness completed", Map.of(
                    "executionId", executionId, "tokens", shared.getTotalTokensUsed(),
                    "outputLength", output != null ? output.length() : 0));
            return result;
        } catch (Exception e) {
            logger.warn("Graph harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            if (cancellationToken != null && cancellationToken.isCancelled()) {
                HarnessResult cancelled = HarnessResult.failed(executionId, "图执行已取消");
                cancelled.setStatus(HarnessStatus.ABORTED);
                cancelled.setStartedAt(started);
                return cancelled;
            }
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            if (pool != null) pool.shutdown();
            this.running = false;
            this.cancellationToken = null;
        }
    }

    private WorkflowDefinition resolveWorkflow(String goal) {
        Object explicit = config.getParam("workflow");
        if (explicit instanceof WorkflowDefinition wf) {
            return wf;
        }
        WorkflowGenerator generator = new WorkflowGenerator(components.provider(),
                config.getModel() != null ? config.getModel() : components.model());
        return generator.generate(goal, null);
    }

    @Override
    public void abort() {
        this.aborted = true;
        if (cancellationToken != null) cancellationToken.cancel();
    }

    @Override
    public HarnessStatus getStatus() {
        if (aborted) return HarnessStatus.ABORTED;
        return running ? HarnessStatus.RUNNING : HarnessStatus.IDLE;
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.GRAPH;
    }
}
