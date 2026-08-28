package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.collaboration.AgentRole;
import com.zl.ai.gladosclaw.collaboration.CollaborationConfig;
import com.zl.ai.gladosclaw.collaboration.TeamTask;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowGenerator;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;


import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 多Agent协同工具
 * 允许主Agent启动多Agent协同完成复杂任务
 */
public class CollaborateTool implements Tool, StreamAwareTool, ExecutionContextAware {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("tools");
    
    /** 协同编排器 */
    private AgentOrchestrator orchestrator;
    
    /** LLM Provider（用于生成Workflow） */
    private LLMProvider provider;

    /** 模型名称 */
    private String model;
    private Supplier<AgentExecutionContext> contextSupplier;
    private Function<AgentExecutionContext, AgentOrchestrator> orchestratorFactory;
    private final ThreadLocal<AgentExecutionContext> invocationContext = new ThreadLocal<>();

    /** 流式回调（用于输出协同过程） */
    private final ThreadLocal<LLMProvider.EnhancedStreamCallback> streamCallback = new ThreadLocal<>();

    /** 协同消息处理器（将每个 Agent 发言写入群聊历史），参数为 (agentName, content) */
    private volatile java.util.function.BiConsumer<String, String> collaborationMessageHandler;

    /** 当前正在执行的编排器（用于外部中止协同） */
    private final Set<AgentOrchestrator> activeOrchestrators = ConcurrentHashMap.newKeySet();

    /** 智能体注册中心（用于查找已注册 agent 的模型配置） */
    private volatile com.zl.ai.gladosclaw.multiagent.AgentRegistry agentRegistry;
    
    public CollaborateTool() {
        // orchestrator 需要在注册时设置
    }
    
    public CollaborateTool(AgentOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    /** Uses a fresh orchestrator for every invocation, bound to that call's snapshot. */
    public CollaborateTool(Supplier<AgentExecutionContext> contextSupplier,
                           Function<AgentExecutionContext, AgentOrchestrator> orchestratorFactory) {
        this.contextSupplier = contextSupplier;
        this.orchestratorFactory = orchestratorFactory;
    }
    
    /**
     * 设置编排器
     */
    public void setOrchestrator(AgentOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }
    
    /**
     * 设置LLM上下文（用于生成Workflow）
     */
    public void setLLMContext(LLMProvider provider, String model) {
        this.provider = provider;
        this.model = model;
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) invocationContext.remove(); else invocationContext.set(context);
    }
    
    /**
     * 设置流式回调，用于输出协同的执行过程。
     */
    @Override
    public void setStreamCallback(LLMProvider.EnhancedStreamCallback callback) {
        if (callback == null) streamCallback.remove(); else streamCallback.set(callback);
    }

    /**
     * 设置协同消息处理器，每个协同 Agent 发言时会回调此处理器。
     * 用于将协同过程消息实时写入团队群聊历史。
     *
     * @param handler (agentName, content) -> void
     */
    public void setCollaborationMessageHandler(java.util.function.BiConsumer<String, String> handler) {
        this.collaborationMessageHandler = handler;
    }

    /** 设置智能体注册中心，使协同 agent 能查找已注册 agent 的模型配置 */
    public void setAgentRegistry(com.zl.ai.gladosclaw.multiagent.AgentRegistry registry) {
        this.agentRegistry = registry;
    }

    /** 中止正在执行的协同 */
    public void abortCollaboration() {
        for (AgentOrchestrator orchestrator : activeOrchestrators) {
            orchestrator.shutdown();
        }
    }
    
    @Override
    public String name() {
        return "collaborate";
    }
    
    @Override
    public String description() {
        return "启动多Agent协同完成复杂任务。三种模式：\n" +
                "- discuss: 多角色讨论/辩论/角色扮演，适合需要多视角分析、观点碰撞的场景\n" +
                "- tasks: 任务分解后并行执行，适合可拆分为独立子任务的场景\n" +
                "- workflow: 复杂多步骤流程编排（自动生成执行计划），适合有依赖关系的复杂任务";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new LinkedHashMap<>();

        // mode：3 种核心模式
        Map<String, Object> modeParam = new LinkedHashMap<>();
        modeParam.put("type", "string");
        modeParam.put("description", "协同模式: discuss(多角色讨论)/tasks(任务分解并行执行)/workflow(复杂流程编排)");
        modeParam.put("enum", Arrays.asList("discuss", "tasks", "workflow"));
        properties.put("mode", modeParam);

        // topic：协同目标
        Map<String, Object> topicParam = new LinkedHashMap<>();
        topicParam.put("type", "string");
        topicParam.put("description", "协同主题/目标，清晰描述要完成的任务");
        properties.put("topic", topicParam);

        // roles：参与角色
        Map<String, Object> rolesParam = new LinkedHashMap<>();
        rolesParam.put("type", "array");
        rolesParam.put("description", "参与角色列表，每个角色包含name(角色名)和prompt(角色系统提示词)");
        Map<String, Object> roleItem = new LinkedHashMap<>();
        roleItem.put("type", "object");
        Map<String, Object> roleProps = new LinkedHashMap<>();
        roleProps.put("name", Map.of("type", "string", "description", "角色名称"));
        roleProps.put("prompt", Map.of("type", "string", "description", "角色的系统提示词，定义角色的专业背景和行为"));
        roleItem.put("properties", roleProps);
        roleItem.put("required", Arrays.asList("name", "prompt"));
        rolesParam.put("items", roleItem);
        properties.put("roles", rolesParam);

        // max_rounds：最大轮次
        Map<String, Object> maxRoundsParam = new LinkedHashMap<>();
        maxRoundsParam.put("type", "integer");
        maxRoundsParam.put("description", "最大讨论轮次（仅discuss模式，默认3）");
        maxRoundsParam.put("default", 3);
        properties.put("max_rounds", maxRoundsParam);

        // style：可选的风格提示
        Map<String, Object> styleParam = new LinkedHashMap<>();
        styleParam.put("type", "string");
        styleParam.put("description", "可选风格提示。discuss模式: debate(辩论)/roleplay(角色扮演)/consensus(共识投票)/dynamic(动态路由)；tasks模式: parallel(扁平并行,默认)/hierarchy(层级汇报)");
        properties.put("style", styleParam);

        // context_summary：上下文摘要
        Map<String, Object> contextSummaryParam = new LinkedHashMap<>();
        contextSummaryParam.put("type", "string");
        contextSummaryParam.put("description", "当前对话的上下文摘要，帮助协同Agent理解背景（可选）");
        properties.put("context_summary", contextSummaryParam);

        params.put("properties", properties);
        params.put("required", Arrays.asList("mode", "topic", "roles"));

        return params;
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public String execute(Map<String, Object> args) throws ToolException {
        try {
            AgentExecutionContext context = invocationContext.get();
            if (context == null && contextSupplier != null) context = contextSupplier.get();
            AgentOrchestrator effectiveOrchestrator = orchestratorFactory != null && context != null
                    ? orchestratorFactory.apply(context) : orchestrator;
            if (effectiveOrchestrator == null) {
                throw new ToolException("协同编排器未初始化");
            }

        String modeStr = (String) args.get("mode");
        String topic = (String) args.get("topic");
        List<Map<String, Object>> rolesData = (List<Map<String, Object>>) args.get("roles");
        Integer maxRounds = args.get("max_rounds") != null
                ? ((Number) args.get("max_rounds")).intValue() : 3;
        String styleStr = (String) args.get("style");

        if (modeStr == null || topic == null) {
            throw new ToolException("缺少必要参数: mode 和 topic");
        }

        logger.info("启动协同", Map.of(
                "mode", modeStr,
                "topic", topic.length() > 50 ? topic.substring(0, 50) + "..." : topic
        ));

        try {
            // 构建配置
            CollaborationConfig config = buildConfig(modeStr, topic, maxRounds, styleStr, rolesData);

            // 解析角色
            parseRoles(config, rolesData);

            // 解析上下文摘要
            String contextSummary = (String) args.get("context_summary");
            if (contextSummary != null && !contextSummary.isEmpty()) {
                config.withMeta("contextSummary", contextSummary);
            }

            // workflow 模式：自动生成执行计划
            if (config.getMode() == CollaborationConfig.Mode.WORKFLOW && config.getWorkflow() == null) {
                LLMProvider workflowProvider = context != null ? context.provider() : provider;
                String workflowModel = context != null ? context.actualModel() : model;
                if (workflowProvider == null) {
                    throw new ToolException("workflow模式需要配置LLM Provider");
                }
                WorkflowGenerator generator = new WorkflowGenerator(workflowProvider, workflowModel);
                config.setWorkflow(generator.generate(topic, rolesData));
            }

            // 记录当前编排器，支持外部中止
            activeOrchestrators.add(effectiveOrchestrator);
            try {
            // 执行协同：如有消息处理器，走流式路径以便捕获轮次进度
            java.util.function.BiConsumer<String, String> msgHandler = this.collaborationMessageHandler;
            // 计算预计轮数（仅 discuss 模式有 maxRounds）
            int totalRounds = config.getMaxRounds() > 0 ? config.getMaxRounds() : 0;
            String roundInfo = totalRounds > 0 ? "，预计 " + totalRounds + " 轮" : "";
            String result;
            LLMProvider.EnhancedStreamCallback currentStreamCallback = streamCallback.get();
            if (currentStreamCallback != null || msgHandler != null) {
                LLMProvider.EnhancedStreamCallback effectiveCallback = event -> {
                    if (currentStreamCallback != null) {
                        currentStreamCallback.onEvent(event);
                    }
                    if (msgHandler != null) {
                        var type = event.getType();
                        if (type == StreamEvent.EventType.COLLABORATE_START) {
                            msgHandler.accept("协同进度", "👥 团队协同已启动" + roundInfo);
                        } else if (type == StreamEvent.EventType.COLLABORATE_ROUND) {
                            int cur = event.getMetadata() != null && event.getMetadata().containsKey("currentRound")
                                    ? ((Number) event.getMetadata().get("currentRound")).intValue() : 0;
                            int max = event.getMetadata() != null && event.getMetadata().containsKey("maxRounds")
                                    ? ((Number) event.getMetadata().get("maxRounds")).intValue() : totalRounds;
                            String rnd = max > 0 ? "第 " + cur + "/" + max + " 轮" : "第 " + cur + " 轮";
                            msgHandler.accept("协同进度", "🔄 协同进行中：" + rnd);
                        } else if (type == StreamEvent.EventType.COLLABORATE_END) {
                            msgHandler.accept("协同进度", "✅ 团队协同已完成");
                        }
                    }
                };
                result = effectiveOrchestrator.orchestrateWithStream(config, topic, effectiveCallback);
            } else {
                result = effectiveOrchestrator.orchestrate(config, topic);
            }

            logger.info("协同完成", Map.of("mode", modeStr));
            return result;
            } finally {
                activeOrchestrators.remove(effectiveOrchestrator);
            }

        } catch (IllegalArgumentException e) {
            throw new ToolException("无效的协同模式: " + modeStr);
        } catch (Exception e) {
            logger.error("协同执行失败", Map.of("error", e.getMessage()));
            throw new ToolException("协同执行失败: " + e.getMessage());
        }
        } finally {
            invocationContext.remove();
        }
    }

    /**
     * 根据 mode 和 style 构建 CollaborationConfig
     */
    private CollaborationConfig buildConfig(String modeStr, String topic, int maxRounds,
                                            String styleStr, List<Map<String, Object>> rolesData) {
        return switch (modeStr.toLowerCase()) {
            case "discuss" -> {
                CollaborationConfig config = CollaborationConfig.discuss(topic, maxRounds);
                if (styleStr != null) {
                    config.setDiscussStyle(parseDiscussStyle(styleStr));
                }
                yield config;
            }
            case "tasks" -> {
                CollaborationConfig config = CollaborationConfig.tasks(topic);
                if (styleStr != null) {
                    config.setTasksStyle(parseTasksStyle(styleStr));
                }
                // tasks 模式：自动将角色转换为任务
                if (rolesData != null) {
                    for (Map<String, Object> roleData : rolesData) {
                        String roleName = (String) roleData.get("name");
                        String rolePrompt = (String) roleData.get("prompt");
                        if (roleName != null && rolePrompt != null) {
                            AgentRole assignee = AgentRole.of(roleName, rolePrompt);
                            TeamTask task = new TeamTask(roleName, roleName, assignee);
                            task.setDescription(rolePrompt);
                            config.addTask(task);
                        }
                    }
                }
                yield config;
            }
            case "workflow" -> CollaborationConfig.workflow(topic, null);
            default -> throw new IllegalArgumentException("Unknown mode: " + modeStr);
        };
    }

    /**
     * 解析角色列表到配置中
     */
    @SuppressWarnings("unchecked")
    private void parseRoles(CollaborationConfig config, List<Map<String, Object>> rolesData) {
        if (rolesData == null) {
            return;
        }
        for (Map<String, Object> roleData : rolesData) {
            String roleName = (String) roleData.get("name");
            String rolePrompt = (String) roleData.get("prompt");
            if (roleName != null && rolePrompt != null) {
                AgentRole role = AgentRole.of(roleName, rolePrompt);
                // 从已注册的智能体定义中查找并应用模型配置
                if (agentRegistry != null) {
                    com.zl.ai.gladosclaw.multiagent.AgentDefinition def = findAgentByName(roleName);
                    if (def != null && def.getModel() != null && !def.getModel().isBlank()) {
                        role.withModel(def.getModel());
                    }
                }
                List<String> allowedTools = (List<String>) roleData.get("allowed_tools");
                if (allowedTools != null) {
                    allowedTools.forEach(role::addAllowedTool);
                }
                config.addRole(role);
            }
        }
    }

    /** 按名称模糊匹配已注册的智能体 */
    private com.zl.ai.gladosclaw.multiagent.AgentDefinition findAgentByName(String name) {
        if (agentRegistry == null || name == null) return null;
        // 精确匹配
        for (var agent : agentRegistry.listAll()) {
            if (name.equals(agent.getName())) return agent;
        }
        // 模糊匹配（名称包含关系）
        for (var agent : agentRegistry.listAll()) {
            if (agent.getName() != null && name.contains(agent.getName())) return agent;
        }
        return null;
    }

    private CollaborationConfig.DiscussStyle parseDiscussStyle(String style) {
        return switch (style.toLowerCase()) {
            case "debate" -> CollaborationConfig.DiscussStyle.DEBATE;
            case "roleplay" -> CollaborationConfig.DiscussStyle.ROLEPLAY;
            case "consensus" -> CollaborationConfig.DiscussStyle.CONSENSUS;
            case "dynamic" -> CollaborationConfig.DiscussStyle.DYNAMIC;
            default -> null;
        };
    }

    private CollaborationConfig.TasksStyle parseTasksStyle(String style) {
        return switch (style.toLowerCase()) {
            case "parallel" -> CollaborationConfig.TasksStyle.PARALLEL;
            case "hierarchy" -> CollaborationConfig.TasksStyle.HIERARCHY;
            default -> CollaborationConfig.TasksStyle.PARALLEL;
        };
    }
}
