package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.multiagent.MultiAgentService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 队长选举投票工具 — 在评分结算后队长得分过低时触发。
 */
public class VoteLeaderTool implements Tool {

    private final MultiAgentService multiAgentService;

    public VoteLeaderTool(MultiAgentService svc) {
        this.multiAgentService = svc;
    }

    @Override public String name() { return "vote_leader"; }

    @Override
    public String description() {
        return "参与队长选举投票。在当前队长得分不达标时，选择你支持的新队长人选。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();

        Map<String, Object> candidateParam = new LinkedHashMap<>();
        candidateParam.put("type", "string");
        candidateParam.put("description", "你投票支持的候选队长 ID（@ID 格式）");
        props.put("candidate_agent_id", candidateParam);

        params.put("properties", props);
        params.put("required", List.of("candidate_agent_id"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String candidateId = (String) args.get("candidate_agent_id");
        String teamId = multiAgentService.getThreadTeamId();
        if (teamId == null || teamId.isBlank()) {
            return "错误：无法确定团队上下文。";
        }
        return multiAgentService.submitLeaderVote(teamId, candidateId);
    }
}
