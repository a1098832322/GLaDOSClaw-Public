package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;

import java.util.*;

/**
 * 团队管理工具
 * <p>
 * 允许 LLM 管理智能体团队：列出、创建、更新、删除、添加/移除成员、广播消息、启动协作。
 * </p>
 */
public class TeamTool implements Tool {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("tools");

    private final TeamRegistry teamRegistry;
    private final AgentRegistry agentRegistry;
    private final MultiAgentService multiAgentService;

    public TeamTool(TeamRegistry teamRegistry, AgentRegistry agentRegistry, MultiAgentService multiAgentService) {
        this.teamRegistry = teamRegistry;
        this.agentRegistry = agentRegistry;
        this.multiAgentService = multiAgentService;
    }

    @Override
    public String name() {
        return "team";
    }

    @Override
    public String description() {
        return "管理智能体团队。支持以下操作：\n" +
               "- list: 列出所有团队\n" +
               "- create: 创建新团队（指定 name、member_ids 等）\n" +
               "- update: 更新团队配置\n" +
               "- delete: 删除团队\n" +
               "- add_member: 向团队添加成员\n" +
               "- remove_member: 从团队移除成员\n" +
               "- broadcast: 向团队所有成员广播消息\n" +
               "- task: 向团队委派任务（启动多智能体协作）\n\n" +
               "团队消息支持使用 [#teamId: 消息] 格式的方括号标签进行广播。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new LinkedHashMap<>();

        // operation
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("type", "string");
        operation.put("description", "操作类型: list, create, update, delete, add_member, remove_member, broadcast, task");
        operation.put("enum", Arrays.asList("list", "create", "update", "delete", "add_member", "remove_member", "broadcast", "task"));
        properties.put("operation", operation);

        // team_id
        Map<String, Object> teamId = new LinkedHashMap<>();
        teamId.put("type", "string");
        teamId.put("description", "团队 ID（update/delete/add_member/remove_member/broadcast/task 操作必需）");
        properties.put("team_id", teamId);

        // name
        Map<String, Object> name = new LinkedHashMap<>();
        name.put("type", "string");
        name.put("description", "团队名称（create/update 操作使用）");
        properties.put("name", name);

        // description
        Map<String, Object> description = new LinkedHashMap<>();
        description.put("type", "string");
        description.put("description", "团队描述（可选）");
        properties.put("description", description);

        // member_ids
        Map<String, Object> memberIds = new LinkedHashMap<>();
        memberIds.put("type", "array");
        memberIds.put("description", "成员智能体 ID 列表（create 操作使用）");
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "string");
        memberIds.put("items", items);
        properties.put("member_ids", memberIds);

        // leader_id
        Map<String, Object> leaderId = new LinkedHashMap<>();
        leaderId.put("type", "string");
        leaderId.put("description", "队长智能体 ID（可选）");
        properties.put("leader_id", leaderId);

        // agent_id (for add_member/remove_member)
        Map<String, Object> agentId = new LinkedHashMap<>();
        agentId.put("type", "string");
        agentId.put("description", "智能体 ID（add_member/remove_member 操作使用）");
        properties.put("agent_id", agentId);

        // message
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "string");
        message.put("description", "消息内容（broadcast 操作使用）");
        properties.put("message", message);

        // task (for task delegation)
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("type", "string");
        task.put("description", "任务描述（task 操作使用）");
        properties.put("task", task);

        params.put("properties", properties);
        params.put("required", List.of("operation"));

        return params;
    }

    @Override
    @SuppressWarnings("unchecked")
    public String execute(Map<String, Object> args) throws ToolException {
        String operation = (String) args.get("operation");
        if (operation == null) {
            throw new ToolException("缺少必要参数: operation");
        }

        try {
            return switch (operation.toLowerCase()) {
                case "list" -> handleList();
                case "create" -> handleCreate(args);
                case "update" -> handleUpdate(args);
                case "delete" -> handleDelete(args);
                case "add_member" -> handleAddMember(args);
                case "remove_member" -> handleRemoveMember(args);
                case "broadcast" -> handleBroadcast(args);
                case "task" -> handleTask(args);
                default -> "不支持的操作: " + operation;
            };
        } catch (IllegalArgumentException e) {
            throw new ToolException(e.getMessage());
        } catch (Exception e) {
            logger.error("Team tool execution failed", Map.of("operation", operation, "error", e.getMessage()));
            throw new ToolException("团队操作失败: " + e.getMessage());
        }
    }

    private String handleList() {
        List<TeamDefinition> teams = teamRegistry.listAll();
        if (teams.isEmpty()) {
            return "暂无已定义的团队。";
        }

        StringBuilder sb = new StringBuilder("已定义的团队 (").append(teams.size()).append("):\n\n");
        for (TeamDefinition team : teams) {
            sb.append(String.format("- **%s** (`%s`)\n", team.getName(), team.getId()));
            if (team.getDescription() != null && !team.getDescription().isBlank()) {
                sb.append("  ").append(team.getDescription()).append("\n");
            }
            sb.append(String.format("  成员: %d 人", team.getMemberCount()));
            if (team.getLeaderId() != null) {
                AgentDefinition leader = agentRegistry.get(team.getLeaderId());
                sb.append(String.format(" | 队长: %s",
                        leader != null ? leader.getName() : team.getLeaderId()));
            }
            sb.append("\n");

            // 列出成员
            List<AgentDefinition> members = teamRegistry.getMembers(team.getId());
            for (AgentDefinition member : members) {
                sb.append(String.format("    - %s (`%s`) %s\n",
                        member.getName(), member.getId(),
                        team.isLeader(member.getId()) ? "⭐" : ""));
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String handleCreate(Map<String, Object> args) throws Exception {
        String name = (String) args.get("name");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("创建团队需要提供 name 参数");
        }

        String id = "team-" + name.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (teamRegistry.exists(id)) {
            id = id + "-" + UUID.randomUUID().toString().substring(0, 6);
        }

        TeamDefinition team = TeamDefinition.builder(id, name)
                .description((String) args.get("description"))
                .leaderId((String) args.get("leader_id"))
                .build();

        // 设置成员
        List<String> memberIds = (List<String>) args.get("member_ids");
        if (memberIds != null) {
            for (String memberId : memberIds) {
                if (agentRegistry.exists(memberId)) {
                    team.addMember(memberId);
                }
            }
        }

        teamRegistry.create(team);
        return String.format("团队创建成功！\n- ID: `%s`\n- 名称: %s\n- 成员: %d\n\n"
                + "可以使用 `[#%s: 消息]` 格式向该团队广播消息。",
                id, name, team.getMemberCount(), id);
    }

    private String handleUpdate(Map<String, Object> args) throws Exception {
        String teamId = (String) args.get("team_id");
        if (teamId == null || teamId.isBlank()) {
            throw new IllegalArgumentException("更新团队需要提供 team_id 参数");
        }

        TeamDefinition existing = teamRegistry.get(teamId);
        if (existing == null) {
            return "错误: 团队不存在: " + teamId;
        }

        if (args.containsKey("name")) existing.setName((String) args.get("name"));
        if (args.containsKey("description")) existing.setDescription((String) args.get("description"));
        if (args.containsKey("leader_id")) existing.setLeaderId((String) args.get("leader_id"));

        teamRegistry.update(existing);
        return "团队更新成功: " + teamId;
    }

    private String handleDelete(Map<String, Object> args) throws Exception {
        String teamId = (String) args.get("team_id");
        if (teamId == null || teamId.isBlank()) {
            throw new IllegalArgumentException("删除团队需要提供 team_id 参数");
        }

        if (!teamRegistry.exists(teamId)) {
            return "错误: 团队不存在: " + teamId;
        }

        teamRegistry.delete(teamId);
        return "团队已删除: " + teamId;
    }

    private String handleAddMember(Map<String, Object> args) throws Exception {
        String teamId = (String) args.get("team_id");
        String agentId = (String) args.get("agent_id");

        if (teamId == null || agentId == null) {
            throw new IllegalArgumentException("需要提供 team_id 和 agent_id");
        }

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }
        if (!agentRegistry.exists(agentId)) {
            return "错误: 智能体不存在: " + agentId;
        }

        team.addMember(agentId);
        teamRegistry.update(team);
        return "已将智能体 " + agentId + " 加入团队 " + teamId;
    }

    private String handleRemoveMember(Map<String, Object> args) throws Exception {
        String teamId = (String) args.get("team_id");
        String agentId = (String) args.get("agent_id");

        if (teamId == null || agentId == null) {
            throw new IllegalArgumentException("需要提供 team_id 和 agent_id");
        }

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }

        team.removeMember(agentId);
        teamRegistry.update(team);
        return "已将智能体 " + agentId + " 从团队 " + teamId + " 中移除";
    }

    private String handleBroadcast(Map<String, Object> args) {
        String teamId = (String) args.get("team_id");
        String message = (String) args.get("message");

        if (teamId == null || teamId.isBlank()) {
            throw new IllegalArgumentException("广播消息需要提供 team_id");
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("广播消息需要提供 message");
        }

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }

        multiAgentService.broadcastToTeam("main", teamId, message);
        return String.format("消息已广播到团队 **%s** (%d 名成员)。\n消息内容: %s",
                team.getName(), team.getMemberCount(),
                message.length() > 100 ? message.substring(0, 100) + "..." : message);
    }

    private String handleTask(Map<String, Object> args) {
        String teamId = (String) args.get("team_id");
        String task = (String) args.get("task");

        if (teamId == null || teamId.isBlank()) {
            throw new IllegalArgumentException("任务委派需要提供 team_id");
        }
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("任务委派需要提供 task");
        }

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }

        // 启动团队协作
        String result = multiAgentService.launchTeamCollaboration(teamId, task);
        return "团队任务结果 (" + team.getName() + "):\n\n" + result;
    }
}
