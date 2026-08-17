package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.multiagent.MultiAgentService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 互评工具 — 允许 Agent 给其他队友打分。
 */
public class RateAgentTool implements Tool {

    private final MultiAgentService multiAgentService;

    public RateAgentTool(MultiAgentService svc) {
        this.multiAgentService = svc;
    }

    @Override public String name() { return "rate_agent"; }

    @Override
    public String description() {
        return "给团队中的其他成员评分（0-10分，可保留两位小数）。必须严格按以下标准打分：\n"
            + "评分标准：\n"
            + "- 0-3分：工作质量极差、敷衍了事、多次不响应或严重拖累团队进度\n"
            + "- 3-5分：工作质量较差、有明显疏漏、未按要求完成任务\n"
            + "- 5-7分：工作质量一般、基本完成任务但无亮点、或有小疏漏\n"
            + "- 7-9分：工作质量良好、按时交付、产出符合预期\n"
            + "- 9-10分：工作质量优秀、超出预期、主动发现并解决额外问题\n"
            + "注意：应基于对方的具体工作产出客观评分，避免全员给相同分数。每次与队友协作完成后都应给对方评分。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();

        Map<String, Object> targetParam = new LinkedHashMap<>();
        targetParam.put("type", "string");
        targetParam.put("description", "被评分的队友 ID（@ID 格式）");
        props.put("target_agent_id", targetParam);

        Map<String, Object> scoreParam = new LinkedHashMap<>();
        scoreParam.put("type", "number");
        scoreParam.put("description", "评分，0-10 之间，可保留两位小数");
        props.put("score", scoreParam);

        Map<String, Object> commentParam = new LinkedHashMap<>();
        commentParam.put("type", "string");
        commentParam.put("description", "简短评语（可选）");
        props.put("comment", commentParam);

        params.put("properties", props);
        params.put("required", List.of("target_agent_id", "score"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String targetId = (String) args.get("target_agent_id");
        double score;
        try {
            score = Double.parseDouble(String.valueOf(args.get("score")));
        } catch (NumberFormatException e) {
            return "错误：score 必须是数字";
        }
        String comment = (String) args.getOrDefault("comment", "");

        // 从当前团队上下文获取评分方
        String teamId = multiAgentService.getThreadTeamId();
        if (teamId == null || teamId.isBlank()) {
            return "错误：无法确定团队上下文，请在群聊中使用此工具。";
        }

        return multiAgentService.submitAgentRating(teamId, targetId, score, comment);
    }
}
