package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessService;
import com.zl.ai.gladosclaw.harness.select.ArchitectureRecommendation;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Harness 工具：让 Agent（尤其队长）对任务进行智能选型并执行。
 *
 * <p>支持两种动作：select（仅返回推荐）与 run（选型并执行）。
 */
public class HarnessTool implements Tool {

    private final HarnessService harnessService;
    private final TeamRegistry teamRegistry;

    public HarnessTool(HarnessService harnessService) {
        this(harnessService, null);
    }

    public HarnessTool(HarnessService harnessService, TeamRegistry teamRegistry) {
        this.harnessService = harnessService;
        this.teamRegistry = teamRegistry;
    }

    @Override
    public String name() {
        return "harness";
    }

    @Override
    public String description() {
        return "对任务进行 Harness 智能选型并执行。支持四种架构：LOOP(循环单Agent)、GRAPH(图/DAG流水线)、"
            + "MICROKERNEL(微内核：Worker池+审批+预算)、MULTI_AGENT(多智能体团队协作)。"
            + "不指定架构时自动按任务特征选型。适合让团队队长判断子任务该用哪种执行方式。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();

        Map<String, Object> taskParam = new LinkedHashMap<>();
        taskParam.put("type", "string");
        taskParam.put("description", "任务描述");
        props.put("task", taskParam);

        Map<String, Object> actionParam = new LinkedHashMap<>();
        actionParam.put("type", "string");
        actionParam.put("description", "select=仅返回推荐；run=选型并执行（默认）");
        props.put("action", actionParam);

        Map<String, Object> archParam = new LinkedHashMap<>();
        archParam.put("type", "string");
        archParam.put("description", "指定架构（LOOP/GRAPH/MICROKERNEL/MULTI_AGENT）；不填则自动选型");
        props.put("architecture", archParam);

        Map<String, Object> teamParam = new LinkedHashMap<>();
        teamParam.put("type", "string");
        teamParam.put("description", "MULTI_AGENT 架构时指定团队 ID");
        props.put("teamId", teamParam);

        params.put("properties", props);
        params.put("required", List.of("task"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String task = (String) args.get("task");
        if (task == null || task.isBlank()) {
            return "错误：task 不能为空";
        }
        String action = args.getOrDefault("action", "run").toString().trim().toLowerCase();
        String architecture = args.containsKey("architecture") && args.get("architecture") != null
                ? args.get("architecture").toString().trim() : null;
        String teamId = args.containsKey("teamId") && args.get("teamId") != null
                ? args.get("teamId").toString().trim() : null;

        TeamDefinition team = teamId != null && teamRegistry != null ? teamRegistry.get(teamId) : null;
        String effectiveArchitecture = architecture;
        if (team != null && !"FOLLOW_SYSTEM".equalsIgnoreCase(team.getHarnessMode())) {
            effectiveArchitecture = team.getHarnessMode();
        }

        HarnessContext ctx = new HarnessContext(task);
        if (effectiveArchitecture != null && !effectiveArchitecture.isBlank()) {
            ctx.getParameters().put("type", effectiveArchitecture.toUpperCase());
        }
        if (teamId != null && !teamId.isBlank()) {
            ctx.getParameters().put("teamId", teamId);
            // Also carry the team into asynchronous/synchronous harness execution;
            // parameters alone are not visible to the concurrency context.
            ctx.getMetadata().put("teamId", teamId);
        }
        if (team != null && "MICROKERNEL".equalsIgnoreCase(effectiveArchitecture)) {
            if (team.getMicrokernelWorkerPoolSize() > 0) {
                ctx.getParameters().put("workerPoolSize", team.getMicrokernelWorkerPoolSize());
            }
            if (team.getMicrokernelBudgetTokens() > 0) {
                ctx.getParameters().put("budgetTokens", team.getMicrokernelBudgetTokens());
            }
        }

        // select 动作：只返回推荐
        if ("select".equals(action)) {
            ArchitectureRecommendation rec = effectiveArchitecture != null && !effectiveArchitecture.isBlank()
                    ? new ArchitectureRecommendation(ArchitectureType.valueOf(effectiveArchitecture.toUpperCase()), 1.0, "团队或显式指定")
                    : harnessService.select(task);
            return "推荐架构：" + rec.getType().name() + "，置信度 " + String.format("%.2f", rec.getConfidence())
                    + "。原因：" + rec.getReason();
        }

        // run 动作：选型并执行
        HarnessResult result = harnessService.executeSync(ctx);
        StringBuilder sb = new StringBuilder();
        ArchitectureRecommendation rec = ctx.getProfile() != null ? harnessService.select(ctx.getProfile()) : null;
        if (rec != null) {
            sb.append("【选型】").append(rec.getType().name())
              .append("（置信度 ").append(String.format("%.2f", rec.getConfidence())).append("）\n");
        }
        switch (result.getStatus()) {
            case COMPLETED -> sb.append("【结果】").append(result.getOutput() == null ? "(空)" : result.getOutput());
            case RUNNING -> sb.append("【结果】").append(result.getOutput() == null ? "任务已提交，异步执行中" : result.getOutput())
                    .append("（executionId: ").append(result.getExecutionId()).append("）");
            case BLOCKED -> sb.append("【结果】资源预算耗尽，任务未完成。");
            case ABORTED -> sb.append("【结果】执行已被中止。")
                    .append(result.getOutput() == null ? "" : "（已产生部分结果：" + result.getOutput() + "）");
            case ABORTING -> sb.append("【结果】正在中止执行，请稍后查询状态。");
            case QUEUED -> sb.append("【结果】任务已排队，尚未开始执行。");
            default -> sb.append("【失败】").append(result.getError() == null ? "未知错误" : result.getError());
        }
        return sb.toString();
    }
}
