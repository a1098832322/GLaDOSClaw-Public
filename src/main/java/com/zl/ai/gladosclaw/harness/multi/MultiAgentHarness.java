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

    @Override
    public HarnessStatus getStatus() {
        MultiAgentService svc = components.multiAgentService();
        if (svc == null || teamId == null) return HarnessStatus.IDLE;
        TaskBoard tb = svc.loadTaskBoard(teamId);
        boolean hasActive = tb.getPendingAndActive().stream().findAny().isPresent();
        boolean hasAnyTask = !tb.tasks.isEmpty();
        if (!hasActive && hasAnyTask) {
            return HarnessStatus.COMPLETED; // 无进行中任务且看板非空 → 本轮完成
        }
        return HarnessStatus.RUNNING;
    }

    @Override
    public ArchitectureType getType() {
        return ArchitectureType.MULTI_AGENT;
    }
}
