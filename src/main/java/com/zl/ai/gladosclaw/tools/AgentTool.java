package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;
import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;

import java.util.*;

/**
 * 智能体管理工具
 * <p>
 * 允许 LLM 管理持久化智能体：列出、创建、更新、删除、激活、发送消息。
 * 扩展了现有的 {@code spawn} 工具，提供完整的智能体生命周期管理。
 * </p>
 */
public class AgentTool implements Tool {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("tools");

    private final AgentRegistry agentRegistry;
    private final MultiAgentService multiAgentService;

    public AgentTool(AgentRegistry agentRegistry, MultiAgentService multiAgentService) {
        this.agentRegistry = agentRegistry;
        this.multiAgentService = multiAgentService;
    }

    @Override
    public String name() {
        return "agent";
    }

    @Override
    public String description() {
        return "管理持久化 AI 智能体。支持以下操作：\n" +
               "- list: 列出所有已注册的智能体\n" +
               "- create: 创建新智能体（指定 name、system_prompt 等）\n" +
               "- update: 更新已有智能体的配置\n" +
               "- delete: 删除智能体（不可恢复）\n" +
               "- message: 向指定智能体发送消息（消息将加入其队列）\n" +
               "- status: 查看智能体的状态和队列信息\n\n" +
               "智能体之间的通信支持使用 [@agentId: 消息] 格式的方括号标签。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new LinkedHashMap<>();

        // operation
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("type", "string");
        operation.put("description", "操作类型: list, create, update, delete, message, status");
        operation.put("enum", Arrays.asList("list", "create", "update", "delete", "message", "status"));
        properties.put("operation", operation);

        // agent_id
        Map<String, Object> agentId = new LinkedHashMap<>();
        agentId.put("type", "string");
        agentId.put("description", "智能体 ID（update/delete/message/status 操作必需）");
        properties.put("agent_id", agentId);

        // name
        Map<String, Object> name = new LinkedHashMap<>();
        name.put("type", "string");
        name.put("description", "显示名称（create/update 操作使用）");
        properties.put("name", name);

        // description
        Map<String, Object> description = new LinkedHashMap<>();
        description.put("type", "string");
        description.put("description", "智能体描述（可选）");
        properties.put("description", description);

        // system_prompt
        Map<String, Object> systemPrompt = new LinkedHashMap<>();
        systemPrompt.put("type", "string");
        systemPrompt.put("description", "系统提示词，定义智能体的行为和专业领域（create/update 操作使用）");
        properties.put("system_prompt", systemPrompt);

        // model
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("type", "string");
        model.put("description", "模型标识（可选，不指定则使用默认模型）");
        properties.put("model", model);

        // provider
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("type", "string");
        provider.put("description", "LLM 提供商标识（可选）");
        properties.put("provider", provider);

        // message
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "string");
        message.put("description", "要发送的消息内容（message 操作使用）");
        properties.put("message", message);

        // allowed_tools
        Map<String, Object> allowedTools = new LinkedHashMap<>();
        allowedTools.put("type", "array");
        allowedTools.put("description", "允许使用的工具列表（可选，不指定则允许全部工具）");
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "string");
        allowedTools.put("items", items);
        properties.put("allowed_tools", allowedTools);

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
                case "message" -> handleMessage(args);
                case "status" -> handleStatus(args);
                default -> "不支持的操作: " + operation;
            };
        } catch (IllegalArgumentException e) {
            throw new ToolException(e.getMessage());
        } catch (Exception e) {
            logger.error("Agent tool execution failed", Map.of("operation", operation, "error", e.getMessage()));
            throw new ToolException("智能体操作失败: " + e.getMessage());
        }
    }

    private String handleList() {
        List<AgentDefinition> agents = agentRegistry.listAll();
        if (agents.isEmpty()) {
            return "暂无已注册的智能体。";
        }

        StringBuilder sb = new StringBuilder("已注册的智能体 (").append(agents.size()).append("):\n\n");
        for (AgentDefinition agent : agents) {
            sb.append(String.format("- **%s** (`%s`)\n", agent.getName(), agent.getId()));
            if (agent.getDescription() != null && !agent.getDescription().isBlank()) {
                sb.append("  ").append(agent.getDescription()).append("\n");
            }
            sb.append(String.format("  状态: %s | 模型: %s | 工具数: %d\n",
                    agent.getStatus(),
                    agent.getModel() != null ? agent.getModel() : "默认",
                    agent.getAllowedTools() != null ? agent.getAllowedTools().size() : 0));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String handleCreate(Map<String, Object> args) throws Exception {
        String name = (String) args.get("name");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("创建智能体需要提供 name 参数");
        }

        String systemPrompt = (String) args.get("system_prompt");
        if (systemPrompt == null || systemPrompt.isBlank()) {
            throw new IllegalArgumentException("创建智能体需要提供 system_prompt 参数");
        }

        // 生成 ID
        String id = "agent-" + name.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (agentRegistry.exists(id)) {
            id = id + "-" + UUID.randomUUID().toString().substring(0, 6);
        }

        AgentDefinition agent = AgentDefinition.builder(id, name, systemPrompt)
                .description((String) args.get("description"))
                .model((String) args.get("model"))
                .provider((String) args.get("provider"))
                .status("idle")
                .build();

        // 设置允许的工具
        List<String> allowedTools = (List<String>) args.get("allowed_tools");
        if (allowedTools != null) {
            agent.setAllowedTools(allowedTools);
        }

        agentRegistry.create(agent);
        return String.format("智能体创建成功！\n- ID: `%s`\n- 名称: %s\n- 模型: %s\n\n"
                + "可以使用 `[@%s: 消息]` 格式向该智能体发送消息。",
                id, name,
                agent.getModel() != null ? agent.getModel() : "默认",
                id);
    }

    private String handleUpdate(Map<String, Object> args) throws Exception {
        String agentId = (String) args.get("agent_id");
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("更新智能体需要提供 agent_id 参数");
        }

        AgentDefinition existing = agentRegistry.get(agentId);
        if (existing == null) {
            return "错误: 智能体不存在: " + agentId;
        }

        // 更新字段
        if (args.containsKey("name")) existing.setName((String) args.get("name"));
        if (args.containsKey("description")) existing.setDescription((String) args.get("description"));
        if (args.containsKey("system_prompt")) existing.setSystemPrompt((String) args.get("system_prompt"));
        if (args.containsKey("model")) existing.setModel((String) args.get("model"));
        if (args.containsKey("provider")) existing.setProvider((String) args.get("provider"));

        @SuppressWarnings("unchecked")
        List<String> allowedTools = (List<String>) args.get("allowed_tools");
        if (allowedTools != null) existing.setAllowedTools(allowedTools);

        agentRegistry.update(existing);
        if (multiAgentService != null) {
            multiAgentService.invalidateRoleAgent(agentId);
        }
        return "智能体更新成功: " + agentId;
    }

    private String handleDelete(Map<String, Object> args) throws Exception {
        String agentId = (String) args.get("agent_id");
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("删除智能体需要提供 agent_id 参数");
        }

        if (!agentRegistry.exists(agentId)) {
            return "错误: 智能体不存在: " + agentId;
        }

        if (multiAgentService != null) {
            multiAgentService.deleteAgent(agentId);
        } else {
            agentRegistry.delete(agentId);
        }
        return "智能体已删除: " + agentId;
    }

    private String handleMessage(Map<String, Object> args) {
        String agentId = (String) args.get("agent_id");
        String message = (String) args.get("message");

        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("发送消息需要提供 agent_id 参数");
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("发送消息需要提供 message 参数");
        }

        if (!agentRegistry.exists(agentId)) {
            return "错误: 智能体不存在: " + agentId;
        }

        multiAgentService.sendMessageToAgent("main", agentId, message);
        return String.format("消息已发送给智能体 `%s`。\n消息内容: %s", agentId,
                message.length() > 100 ? message.substring(0, 100) + "..." : message);
    }

    private String handleStatus(Map<String, Object> args) {
        String agentId = (String) args.get("agent_id");
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("查看状态需要提供 agent_id 参数");
        }

        AgentDefinition agent = agentRegistry.get(agentId);
        if (agent == null) {
            return "错误: 智能体不存在: " + agentId;
        }

        int queueSize = multiAgentService.getPendingMessageCount(agentId);
        List<AgentMessageQueue.QueuedMessage> pending = multiAgentService.getPendingMessages(agentId);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("智能体状态: **%s** (`%s`)\n\n", agent.getName(), agent.getId()));
        sb.append(String.format("- 状态: %s\n", agent.getStatus()));
        sb.append(String.format("- 模型: %s\n", agent.getModel() != null ? agent.getModel() : "默认"));
        sb.append(String.format("- 提供者: %s\n", agent.getProvider() != null ? agent.getProvider() : "默认"));
        sb.append(String.format("- 待处理消息: %d\n", queueSize));
        sb.append(String.format("- 工作空间: %s\n",
                agent.getWorkspacePath() != null ? agent.getWorkspacePath() : "自动"));
        sb.append(String.format("- 创建时间: %s\n", new java.util.Date(agent.getCreatedAt())));

        if (!pending.isEmpty()) {
            sb.append("\n待处理消息:\n");
            for (AgentMessageQueue.QueuedMessage msg : pending) {
                sb.append(String.format("  - [来自: %s] %s\n",
                        msg.getSenderAgentId() != null ? msg.getSenderAgentId() : "系统",
                        msg.getContent().length() > 80
                                ? msg.getContent().substring(0, 80) + "..."
                                : msg.getContent()));
            }
        }

        return sb.toString();
    }
}
