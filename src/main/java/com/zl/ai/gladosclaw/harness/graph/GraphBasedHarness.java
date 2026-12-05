package com.zl.ai.gladosclaw.harness.graph;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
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
import com.zl.ai.gladosclaw.harness.HarnessSecurityContexts;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import lombok.RequiredArgsConstructor;

import java.util.Map;
import java.util.UUID;

/**
 * 图执行型 Harness：将任务拆解为 DAG 节点按依赖执行。
 *
 * <p>复用 {@link WorkflowEngine}（拓扑排序/并行/重试/条件分支/审批/自反思）与
 * {@link WorkflowGenerator}（LLM 动态生成工作流，失败回退）。
 */
@RequiredArgsConstructor
public class GraphBasedHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final HarnessComponents components;
    private final HarnessConfig config;
    private volatile boolean running;
    private volatile boolean aborted;
    private String executionId;
    private volatile CancellationToken cancellationToken;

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
        // 提到 try 之外：catch 的中止分支也需要访问共享上下文来落检查点
        SharedContext shared = null;
        CheckpointStore checkpointStore = null;
        final boolean checkpointEnabled =
                Boolean.TRUE.equals(config.getParam("checkpointEnabled", Boolean.FALSE));
        try {
            // 1. 解析工作流：显式传入 或 LLM 动态生成
            WorkflowDefinition workflow = resolveWorkflow(context.getGoal());
            if (workflow == null) {
                return HarnessResult.failed(executionId, "工作流生成失败");
            }

            // 2. 构建执行上下文
            shared = new SharedContext(context.getGoal(), context.getGoal());
            shared.setMeta("cancellationToken", cancellationToken);
            checkpointStore = new CheckpointStore(components.workspace());
            // 供 lambda 捕获（外层局部变量需可变，故取一个 final 别名）
            final CheckpointStore storeRef = checkpointStore;
            final SharedContext sharedRef = shared;
            Object resumeId = config.getParam("resumeExecutionId");
            if (resumeId != null && !String.valueOf(resumeId).isBlank()) {
                checkpointStore.restore(String.valueOf(resumeId), shared);
            }
            if (checkpointEnabled) {
                shared.setMeta("checkpoint.sink", (java.util.function.Consumer<com.zl.ai.gladosclaw.collaboration.workflow.WorkflowContext>)
                        workflowContext -> storeRef.save(executionId, sharedRef, workflowContext));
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
            ec.setSecurityApprovalService(components.securityApprovalService());
            // 团队自动路由：把发起人/安全选择注入协同执行上下文，RoleAgent 派生时继承（FR-06）。
            AgentExecutionContext turnContext = HarnessSecurityContexts.buildFromProvider(
                    components.provider(), components.provider().getName(),
                    model, config.getMaxIterations(), config.getMaxTokens(),
                    context, components.securityApprovalService(), components.workspace());
            if (turnContext != null) {
                ec.setAgentExecutionContext(turnContext);
            }

            // 3. 执行（自建线程池，结束关闭，不依赖全局 orchestrator）
            pool = new CollaborationExecutorPool();
            WorkflowEngine engine = new WorkflowEngine(pool);
            String output = engine.execute(workflow, shared, ec);

            if (cancellationToken.isCancelled()) {
                return abortedResult(executionId, started, shared, checkpointStore, checkpointEnabled);
            }

            HarnessResult result = HarnessResult.completed(output, executionId,
                    shared.getHistory().size(), shared.getTotalTokensUsed());
            result.setStartedAt(started);

            // 4. 可选检查点落盘（观察用；恢复失败节点需 WorkflowEngine 增加 checkpoint 钩子）
            if (checkpointEnabled && !checkpointStore.save(executionId, shared)) {
                result.withMeta("checkpointSaved", false);
                logger.warn("Completion checkpoint save failed", Map.of("executionId", executionId));
            }

            logger.info("Graph harness completed", Map.of(
                    "executionId", executionId, "tokens", shared.getTotalTokensUsed(),
                    "outputLength", output != null ? output.length() : 0));
            return result;
        } catch (Exception e) {
            logger.warn("Graph harness failed", Map.of("executionId", executionId, "error", e.getMessage()));
            if (cancellationToken != null && cancellationToken.isCancelled() && shared != null) {
                return abortedResult(executionId, started, shared, checkpointStore, checkpointEnabled);
            }
            return HarnessResult.failed(executionId, String.valueOf(e.getMessage()));
        } finally {
            if (pool != null) pool.shutdown();
            this.running = false;
            this.cancellationToken = null;
        }
    }

    /**
     * 构造中止结果，并在启用检查点时保存"最后一致状态"（ARCH-P3-01）。
     *
     * <p>此前中止路径完全不落检查点，任务中止后无法继续。现在：</p>
     * <ul>
     *   <li>中止时保存共享上下文（历史、结论、token 用量），供后续恢复参考；</li>
     *   <li>保存失败必须显式暴露——把 {@code checkpointSaved=false} 写进 metadata
     *       并设置明确错误信息，而不是给出"可恢复"的假象。</li>
     * </ul>
     *
     * <p>限制：{@code completedNodes} 需要 {@code WorkflowEngine} 提供检查点钩子，
     * 当前中止路径只能保存共享上下文，尚不足以按失败节点精确续跑。</p>
     */
    private HarnessResult abortedResult(String executionId, long started, SharedContext shared,
                                        CheckpointStore checkpointStore, boolean checkpointEnabled) {
        HarnessResult aborted = HarnessResult.aborted(executionId,
                shared == null ? null : shared.getFinalConclusion(),
                shared == null ? 0L : shared.getTotalTokensUsed());
        aborted.setStartedAt(started);

        if (!checkpointEnabled || checkpointStore == null || shared == null) {
            return aborted;
        }

        boolean saved = checkpointStore.save(executionId, shared);
        aborted.withMeta("checkpointSaved", saved);
        if (saved) {
            logger.info("Abort checkpoint saved", Map.of("executionId", executionId));
        } else {
            aborted.setError("图执行已取消，且中止检查点保存失败：该执行无法恢复");
            logger.error("Abort checkpoint save failed; execution cannot be resumed",
                    Map.of("executionId", executionId));
        }
        return aborted;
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
