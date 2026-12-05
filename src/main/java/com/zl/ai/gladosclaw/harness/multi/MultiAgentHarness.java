package com.zl.ai.gladosclaw.harness.multi;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.Harness;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessException;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TaskBoard;
import com.zl.ai.gladosclaw.multiagent.TaskStatusSnapshot;

import java.util.Map;

/**
 * 多智能体型 Harness：Supervisor 拆解 + 专业 Agent 协作。
 *
 * <p>复用现有团队群聊模式（MultiAgentService）。团队是异步轮询执行，故采用
 * <strong>异步提交 + 轮询/回调</strong>语义：execute() 广播任务到团队并立即返回
 * RUNNING + executionId；getStatus() 由任务看板推导完成状态。
 */
public class MultiAgentHarness implements Harness {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final HarnessComponents components;
    private final HarnessConfig config;
    private volatile String executionId;
    private volatile String teamId;
    private volatile long submittedAt;

    public MultiAgentHarness(HarnessComponents components, HarnessConfig config) {
        this.components = components;
        this.config = config;
        this.teamId = config.getParam("teamId", (String) null);
    }

    @Override
    public HarnessResult execute(HarnessContext context) throws HarnessException {
        MultiAgentService svc = components.multiAgentService();
        if (svc == null) {
            return HarnessResult.failed(executionId, "多智能体服务不可用");
        }
        if (teamId == null || teamId.isBlank()) {
            return HarnessResult.failed(executionId, "缺少 teamId 参数");
        }
        this.executionId = "multi-" + teamId + "-" + System.currentTimeMillis();
        this.submittedAt = System.currentTimeMillis();

        // 异步提交：广播任务到团队，立即返回
        svc.setThreadTeamId(teamId);
        try {
            svc.broadcastToTeam("web", teamId, context.getGoal());
        } finally {
            svc.clearThreadTeamId();
        }

        logger.info("Multi-agent harness submitted", Map.of(
                "executionId", executionId, "teamId", teamId, "goal", context.getGoal()));
        return HarnessResult.submitted(executionId, "任务已提交给团队 " + teamId + "，团队将协作完成。");
    }

    @Override
    public void abort() {
        MultiAgentService svc = components.multiAgentService();
        if (svc == null || teamId == null) return;
        String supervisorId = config.getParam("supervisorId", (String) null);
        if (supervisorId != null && !supervisorId.isBlank()) {
            svc.abortAgent(supervisorId);
        }
        logger.info("Multi-agent harness abort requested", Map.of("teamId", teamId));
    }

    /**
     * 由任务看板推导执行状态。
     *
     * <p>本方法是被外部高频轮询的热路径：改用 {@link MultiAgentService#loadTaskStatuses}
     * 的最小投影（仅 createdAt + status），不再在每次轮询时于团队锁内做全量看板深拷贝
     * （ARCH-P1-02）。判定顺序与原实现完全一致。</p>
     */
    @Override
    public HarnessStatus getStatus() {
        MultiAgentService svc = components.multiAgentService();
        if (svc == null || teamId == null) return HarnessStatus.IDLE;
        java.util.List<TaskStatusSnapshot> submittedTasks =
                svc.loadTaskStatuses(teamId).stream()
                        .filter(task -> task.createdAt() >= submittedAt)
                        .toList();
        if (submittedTasks.isEmpty()) return HarnessStatus.RUNNING;
        if (submittedTasks.stream().anyMatch(task ->
                task.status() == TaskBoard.Status.PENDING || task.status() == TaskBoard.Status.IN_PROGRESS)) {
            return HarnessStatus.RUNNING;
        }
        if (submittedTasks.stream().anyMatch(task -> task.status() == TaskBoard.Status.BLOCKED)) {
            return HarnessStatus.BLOCKED;
        }
        if (submittedTasks.stream().allMatch(task -> task.status() == TaskBoard.Status.CANCELLED)) {
            return HarnessStatus.ABORTED;
        }
        if (submittedTasks.stream().allMatch(task ->
                task.status() == TaskBoard.Status.DONE || task.status() == TaskBoard.Status.CANCELLED)) {
            return HarnessStatus.COMPLETED;
        }
        return HarnessStatus.RUNNING;
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.MULTI_AGENT;
    }
}
