package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.collaboration.*;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.agent.SessionSummarizer;
import com.zl.ai.gladosclaw.tools.CollaborateTool;
import com.zl.ai.gladosclaw.tools.TaskBoardTool;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolException;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 多智能体服务
 * <p>
 * 持久化多智能体和多团队系统的核心编排服务。负责：
 * <ul>
 *   <li>管理智能体和团队的生命周期</li>
 *   <li>后台轮询消费各智能体的消息队列</li>
 *   <li>解析响应中的路由标签并分发消息</li>
 *   <li>桥接持久化智能体和现有的 {@link AgentOrchestrator} 协同系统</li>
 * </ul>
 * </p>
 */
public class MultiAgentService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent");

    /** 消息轮询间隔（秒） */
    private static final long POLL_INTERVAL_SEC = 2;

    private final AgentRegistry agentRegistry;
    private final TeamRegistry teamRegistry;
    private final AgentMessageQueue messageQueue;
    private final LLMProvider provider;
    private final ToolRegistry tools;
    private final SessionManager sessions;
    private final String workspace;
    private volatile int maxToolIterations;   // 来自环境配置（支持热更新）
    private volatile int maxTokens;           // 来自环境配置（支持热更新）

    /** 当前正在处理的消息所属团队（线程局部），供 CollaborateTool 消息回调使用 */
    final ThreadLocal<String> currentTeamId = new ThreadLocal<>();

    /** 会话摘要器（团队 agent 上下文自动压缩） */
    private final SessionSummarizer summarizer;

    /** Token 用量追踪（团队模式下所有 agent 的 LLM 调用统计） */
    private final TokenUsageStore tokenUsageStore;

    /** 压缩/协作编排用的默认模型名（来自环境配置） */
    private final String defaultModel;

    /** 按 agent 配置的 provider 名 + model 名解析 LLMProvider */
    private final java.util.function.BiFunction<String, String, LLMProvider> providerResolver;

    /** 模型名解析器：将配置的模型名（可能含连字符）解析为 API 实际模型名 */
    private final java.util.function.Function<String, String> modelResolver;

    /** 识图模型名（环境配置 → 模型选择中的识图模型），可为空 */
    private volatile String visionModel;

    /** 判断某模型展示名是否支持识图（多模态），由外部注入 */
    private volatile java.util.function.Function<String, Boolean> visionSupportChecker;

    /** 团队省 Token 模式：true=缓存优化的精简 prompt，false=完全体详细 prompt（支持热更新） */
    private volatile boolean economyMode;

    /** 团队上下文自动压缩开关（支持热更新；压缩器本身在构造时按启动值创建） */
    private volatile boolean compressionEnabled;

    /** 智能体执行器缓存：agentId -> RoleAgent */
    private final ConcurrentHashMap<String, RoleAgent> activeAgents = new ConcurrentHashMap<>();

    /** 团队消息历史：teamId -> 消息列表（每条消息格式："[agentName] content"） */
    private final ConcurrentHashMap<String, List<TeamMessage>> teamHistory = new ConcurrentHashMap<>();

    /** 团队共享记忆：teamId -> TeamMemory */
    private final ConcurrentHashMap<String, TeamMemory> teamMemories = new ConcurrentHashMap<>();

    /** 团队任务看板：teamId -> TaskBoard */
    private final ConcurrentHashMap<String, TaskBoard> taskBoards = new ConcurrentHashMap<>();

    /** 任务看护线程 */
    private ScheduledExecutorService taskWatchdog;
    private static final long TASK_STALL_MS = 5 * 60 * 1000; // 5 分钟无活动 = 卡住
    private static final long IDLE_NUDGE_MS = 5 * 60 * 1000; // 5 分钟全队空闲 = 自动催办
    private static final long DELIVERY_TIMEOUT_MS = 60 * 1000; // 60 秒未处理 = 投递失败
    private static final long SUMMARY_NUDGE_MS = 3 * 60 * 1000; // 队长 3 分钟未汇报 = 再次催办
    private static final long SUMMARY_HARD_TIMEOUT_MS = 10 * 60 * 1000; // 队长 10 分钟未汇报 = 强制进入结算

    /** 消息投递追踪：targetAgentId → 投递时间戳（检测队长消息是否送达） */
    private final ConcurrentHashMap<String, Long> messageDeliveryTimes = new ConcurrentHashMap<>();

    /** Agent 间私聊消息（按团队隔离）：teamId → (conversationKey → 消息列表) */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<TeamMessage>>> privateMessages = new ConcurrentHashMap<>();

    /** 团队催办追踪：teamId → 上次催办时间戳（防止重复催办） */
    private final ConcurrentHashMap<String, Long> lastNudgeTimes = new ConcurrentHashMap<>();

    /** 团队评分记录缓存：teamId → AgentRating */
    private final ConcurrentHashMap<String, AgentRating> teamRatings = new ConcurrentHashMap<>();

    /** 全局 Agent 得分 */
    private volatile AgentScore agentScore;

    /** 队长选举投票箱：teamId → (agentId → candidateId) */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> electionBallots = new ConcurrentHashMap<>();
    private volatile boolean electionInProgress = false;

    /** 团队任务看板变更时间：teamId → 最后更新时间戳（前端轮询用） */
    private final ConcurrentHashMap<String, Long> lastTaskUpdateTimes = new ConcurrentHashMap<>();

    /** 队长汇报待办：teamId → 请求时间戳（本轮任务已完成，等待队长向用户总结汇报） */
    private final ConcurrentHashMap<String, Long> pendingCaptainSummary = new ConcurrentHashMap<>();

    /** 队长最近一次群聊发言时间：teamId → 时间戳（用于判断队长是否已汇报） */
    private final ConcurrentHashMap<String, Long> lastCaptainPostTime = new ConcurrentHashMap<>();

    /** 队长汇报催办节流：teamId → 上次催办时间戳 */
    private final ConcurrentHashMap<String, Long> lastSummaryNudge = new ConcurrentHashMap<>();

    /** 本轮评分参与成员：teamId -> Set<agentId>（评分结算时仅对参与成员更新得分，未参与的成员得分保持不变） */
    private final ConcurrentHashMap<String, java.util.Set<String>> roundParticipants = new ConcurrentHashMap<>();

    /** 调度线程（单线程轮询） */
    private ScheduledExecutorService scheduler;
    /** worker 线程池（多线程执行 agent 任务） */
    private ExecutorService workerPool;
    private volatile boolean running = false;

    /** 团队消息记录 */
    public static class TeamMessage {
        public String agentId;
        public String agentName;
        public String content;
        public long timestamp;
        public String direction; // "user" = 用户发言, "agent" = 智能体回复, "system" = 系统消息
        public String streamingId; // 非 null 表示流式消息未完成，前端可据此显示打字动画
        public java.util.List<String> images; // 用户消息附带的图片路径列表（相对路径，如 uploads/xxx.jpg）

        /** 无参构造器（Jackson 反序列化需要） */
        public TeamMessage() {}

        public TeamMessage(String agentId, String agentName, String content, long timestamp, String direction) {
            this.agentId = agentId;
            this.agentName = agentName;
            this.content = content;
            this.timestamp = timestamp;
            this.direction = direction;
        }
    }

    public MultiAgentService(AgentRegistry agentRegistry,
                            TeamRegistry teamRegistry,
                            AgentMessageQueue messageQueue,
                            LLMProvider provider,
                            ToolRegistry tools,
                            SessionManager sessions,
                            String workspace,
                            int maxToolIterations,
                            int maxTokens,
                            boolean compressionEnabled,
                            String compressionModel,
                            java.util.function.BiFunction<String, String, LLMProvider> providerResolver,
                            java.util.function.Function<String, String> modelResolver,
                            boolean economyMode) {
        this.agentRegistry = agentRegistry;
        this.teamRegistry = teamRegistry;
        this.messageQueue = messageQueue;
        this.provider = provider;
        this.tools = tools;
        this.sessions = sessions;
        this.workspace = workspace;
        this.maxToolIterations = maxToolIterations > 0 ? maxToolIterations : 10;
        this.maxTokens = maxTokens > 0 ? maxTokens : 16384;
        this.defaultModel = compressionModel != null && !compressionModel.isBlank() ? compressionModel : null;
        this.providerResolver = providerResolver != null ? providerResolver : (p, m) -> provider;
        this.modelResolver = modelResolver != null ? modelResolver : (m) -> m;
        this.economyMode = economyMode;
        this.compressionEnabled = compressionEnabled;

        // Token 用量追踪（团队模式下所有 agent 的 LLM 调用统计）
        this.tokenUsageStore = new TokenUsageStore(workspace);

        // 创建团队 agent 会话压缩器（复用环境配置中的压缩开关和主模型）
        if (compressionEnabled && provider != null && defaultModel != null) {
            // 使用字段 this.modelResolver（已在上面回退为非空），避免 CLI 模式传入 null 参数时 NPE
            String resolvedCompressionModel = this.modelResolver.apply(defaultModel);
            this.summarizer = new SessionSummarizer(sessions, provider, resolvedCompressionModel, 16384, null, null);
        } else {
            this.summarizer = null;
            if (compressionEnabled) {
                logger.warn("Compression disabled: no valid compression model configured");
            }
        }

        // 注入协同消息处理器：将协同 Agent 发言实时写入团队群聊历史
        if (tools != null) {
            tools.get("collaborate").ifPresent(t -> {
                if (t instanceof CollaborateTool ct) {
                    ct.setAgentRegistry(agentRegistry);
                    ct.setCollaborationMessageHandler((agentName, content) -> {
                        String tid = currentTeamId.get();
                        if (tid != null) {
                            // 协同进度以系统消息写入群聊
                            recordSystemMessage(tid, content);
                        }
                    });
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // 持久化
    // -------------------------------------------------------------------------

    private static final ObjectMapper HISTORY_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private String getHistoryFilePath(String teamId) {
        return teamRegistry.getTeamsDir() + java.io.File.separator + teamId + "-history.json";
    }

    private void loadTeamHistory(String teamId) {
        try {
            java.io.File f = new java.io.File(getHistoryFilePath(teamId));
            if (!f.exists()) return;
            com.fasterxml.jackson.core.type.TypeReference<List<TeamMessage>> tr =
                    new com.fasterxml.jackson.core.type.TypeReference<List<TeamMessage>>() {};
            List<TeamMessage> loaded = HISTORY_MAPPER.readValue(f, tr);
            if (loaded != null && !loaded.isEmpty()) {
                teamHistory.put(teamId, Collections.synchronizedList(new ArrayList<>(loaded)));
                logger.info("Team history loaded", Map.of("teamId", teamId, "messages", loaded.size()));
            }
        } catch (Exception e) {
            logger.warn("Failed to load team history", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    private void saveTeamHistory() {
        for (Map.Entry<String, List<TeamMessage>> entry : teamHistory.entrySet()) {
            try {
                List<TeamMessage> history;
                synchronized (entry.getValue()) {
                    history = new ArrayList<>(entry.getValue());
                }
                java.io.File f = new java.io.File(getHistoryFilePath(entry.getKey()));
                f.getParentFile().mkdirs();
                HISTORY_MAPPER.writeValue(f, history);
            } catch (Exception e) {
                logger.warn("Failed to save team history",
                        Map.of("teamId", entry.getKey(), "error", e.getMessage()));
            }
        }
    }

    /**
     * 热更新团队模式运行参数（由配置保存接口调用，无需重启即可生效）。
     * 传入 0/负数时保持原值（例如压缩模型未配置时）。
     */
    public void reloadRuntimeConfig(int maxToolIterations, int maxTokens,
                                    boolean compressionEnabled, boolean economyMode) {
        if (maxToolIterations > 0) this.maxToolIterations = maxToolIterations;
        if (maxTokens > 0) this.maxTokens = maxTokens;
        this.compressionEnabled = compressionEnabled;
        this.economyMode = economyMode;
        logger.info("MultiAgentService runtime config updated", Map.of(
                "maxToolIterations", this.maxToolIterations,
                "maxTokens", this.maxTokens,
                "compressionEnabled", this.compressionEnabled,
                "economyMode", this.economyMode));
    }

    /** 注入识图模型名（环境配置 → 模型选择中的识图模型），可为空 */
    public void setVisionModel(String visionModel) {
        this.visionModel = visionModel;
    }

    /** 注入"模型是否支持识图"判断函数（输入模型展示名，输出是否支持多模态） */
    public void setVisionSupportChecker(java.util.function.Function<String, Boolean> checker) {
        this.visionSupportChecker = checker;
    }

    /** 标记成员本轮参与过讨论/工作（评分结算时据此决定是否更新其得分） */
    private void markRoundParticipant(String teamId, String agentId) {
        if (teamId == null || agentId == null) return;
        roundParticipants.computeIfAbsent(teamId, k -> ConcurrentHashMap.newKeySet()).add(agentId);
    }

    // -------------------------------------------------------------------------
    // 生命周期
    // -------------------------------------------------------------------------

    /**
     * 启动后台消息处理循环。
     */
    public void start() {
        if (running) return;
        running = true;

        // 加载所有团队的历史消息和私聊记录
        for (TeamDefinition team : teamRegistry.listAll()) {
            loadTeamHistory(team.getId());
            loadPrivateMessages(team.getId());
        }

        // 调度器：单线程轮询，不阻塞
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "multiagent-sched");
            t.setDaemon(true);
            return t;
        });

        // worker 池：多线程并行执行 agent 任务
        int workers = Math.max(4, Runtime.getRuntime().availableProcessors());
        workerPool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "multiagent-worker");
            t.setDaemon(true);
            return t;
        });

        scheduler.scheduleWithFixedDelay(this::pollAndProcess, 1, POLL_INTERVAL_SEC, TimeUnit.SECONDS);

        // 任务看护线程：每 5 分钟检查卡住的任务
        taskWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "multiagent-watchdog");
            t.setDaemon(true);
            return t;
        });
        taskWatchdog.scheduleWithFixedDelay(this::watchdogCheck, 5, 5, TimeUnit.MINUTES);

        logger.info("MultiAgentService started", Map.of(
                "pollIntervalSec", POLL_INTERVAL_SEC, "workerThreads", workers));
    }

    /**
     * 停止后台消息处理循环。
     */
    public void stop() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        if (taskWatchdog != null) {
            taskWatchdog.shutdownNow();
            taskWatchdog = null;
        }
        // 将所有活跃智能体状态重置为空闲
        activeAgents.keySet().forEach(id -> {
            AgentDefinition agent = agentRegistry.get(id);
            if (agent != null && "busy".equals(agent.getStatus())) {
                agent.setStatus("idle");
            }
        });
        activeAgents.clear();
        logger.info("MultiAgentService stopped");
    }

    // -------------------------------------------------------------------------
    // 后台轮询
    // -------------------------------------------------------------------------

    /**
     * 轮询所有智能体，检查待处理消息并处理。
     */
    private void pollAndProcess() {
        if (!running) return;

        long now = System.currentTimeMillis();
        List<AgentDefinition> agents = agentRegistry.listAll();
        for (AgentDefinition agent : agents) {
            if (!messageQueue.hasPending(agent.getId())) {
                continue;
            }

            // 跳过正在处理或已离线的智能体
            if ("busy".equals(agent.getStatus())) {
                // 正在处理，清除投递追踪
                messageDeliveryTimes.remove(agent.getId());
                continue;
            }
            if ("offline".equals(agent.getStatus())) {
                continue; // 离线 agent 不处理消息，消息保留在队列中
            }

            // 检测消息投递是否超时（>60s 仍未处理 → 通知队长重发）
            Long deliveredAt = messageDeliveryTimes.get(agent.getId());
            if (deliveredAt != null && (now - deliveredAt) > DELIVERY_TIMEOUT_MS) {
                List<TeamDefinition> agentTeams = teamRegistry.getTeamsForAgent(agent.getId());
                for (TeamDefinition team : agentTeams) {
                    String leaderId = team.getLeaderId();
                    if (leaderId != null && !leaderId.isBlank()) {
                        recordSystemMessage(team.getId(),
                                "⏰ 消息发送给 " + agent.getName() + " 已超过 60 秒未处理，请队长检查并重新发送");
                    }
                }
                messageDeliveryTimes.remove(agent.getId());
            }

            // 提交到 worker 池并行处理
            final String agentId = agent.getId();
            workerPool.submit(() -> {
                try {
                    processAgentMessages(agentId);
                } catch (Exception e) {
                    logger.error("Error processing agent messages", Map.of(
                            "agentId", agentId, "error", e.getMessage()));
                    AgentDefinition ag = agentRegistry.get(agentId);
                    if (ag != null) ag.setStatus("idle");
                }
            });
        }
    }

    /**
     * 消费并处理指定智能体的所有待处理消息。
     */
    private void processAgentMessages(String agentId) {
        AgentDefinition agentDef = agentRegistry.get(agentId);
        if (agentDef == null) return;

        // 标记为忙碌
        agentDef.setStatus("busy");

        List<AgentMessageQueue.QueuedMessage> messages = messageQueue.dequeueAll(agentId);
        if (messages.isEmpty()) {
            agentDef.setStatus("idle");
            return;
        }

        logger.info("Processing agent messages", Map.of(
                "agentId", agentId,
                "agentName", agentDef.getName(),
                "messageCount", messages.size()));

        // 检查智能体配置是否有效
        if (!agentDef.isConfigValid()) {
            logger.warn("Agent config invalid, skipping message processing", Map.of(
                    "agentId", agentId, "agentName", agentDef.getName()));
            for (AgentMessageQueue.QueuedMessage msg : messages) {
                String teamId = msg.getMetadata().get("teamId");
                if (teamId != null) {
                    recordSystemMessage(teamId,
                            "🚫 " + agentDef.getName() + " 配置无效（未设置模型或提供商），暂不可用，已跳过消息处理。");
                }
            }
            agentDef.setStatus("idle");
            return;
        }

        // 获取或创建 RoleAgent
        RoleAgent roleAgent = getOrCreateRoleAgent(agentDef);

        // 逐条处理消息
        for (AgentMessageQueue.QueuedMessage msg : messages) {
            String teamId = msg.getMetadata().get("teamId");
            try {
                // 设置当前团队上下文（供 CollaborateTool 回调写入群聊历史）
                if (teamId != null) {
                    currentTeamId.set(teamId);
                    // 仅用户消息或系统消息时发送"正在分析"通知；agent 间私聊不刷屏
                    boolean isUserFacing = msg.getSenderAgentId() == null
                            || "web".equals(msg.getSenderAgentId())
                            || "user".equals(msg.getSenderAgentId())
                            || "system".equals(msg.getSenderAgentId())
                            || "main".equals(msg.getSenderAgentId());
                    if (isUserFacing) {
                        recordSystemMessage(teamId, "🤖 " + agentDef.getName() + " 正在分析消息...");
                    }
                }
                String prompt = buildProcessingPrompt(msg, agentDef);
                String response = roleAgent.answer(prompt);

                if (response == null || response.isBlank()) {
                    continue;
                }

                // 只要产生了任何响应（含 [SKIP]），即视为参与本轮讨论
                markRoundParticipant(teamId, agentId);

                // 智能体判断无需回复 → 不记录、不展示
                // 只检查头尾：[SKIP] 可能在开头（纯跳过）或末尾（解释后跳过）
                String trimmed = response.trim();
                String upper = trimmed.toUpperCase();
                if (upper.startsWith("[SKIP]") || upper.endsWith("[SKIP]")
                        || trimmed.startsWith("[跳过]") || trimmed.endsWith("[跳过]")
                        || "无需回复".equals(trimmed) || "NO_ACTION".equalsIgnoreCase(trimmed)) {
                    logger.debug("Agent skipped response", Map.of("agentId", agentId));
                    recordPerformanceEvent(teamId, agentId, "skip");
                    continue;
                }

                // 保存到会话历史
                sessions.addMessage(agentDef.getSessionKey(), "assistant", response);

                // 解析响应中的路由标签并转发（携带当前消息跳数，限制互相@轮数）
                String cleanResponse = processAgentResponse(agentId, response, msg.getHopCount());

                // 剥离路由标签后，再次检查是否为跳过标记
                // （场景：AI 在路由标签后附加 [SKIP]，如 "[@agentB: xxx]\n[SKIP]"）
                if (cleanResponse == null || cleanResponse.isBlank()) {
                    continue;
                }
                String cleanTrimmed = cleanResponse.trim();
                String cleanUpper = cleanTrimmed.toUpperCase();
                if (cleanUpper.startsWith("[SKIP]") || cleanUpper.endsWith("[SKIP]")
                        || cleanTrimmed.startsWith("[跳过]") || cleanTrimmed.endsWith("[跳过]")
                        || "无需回复".equals(cleanTrimmed) || "NO_ACTION".equalsIgnoreCase(cleanTrimmed)) {
                    logger.debug("Agent skipped response after tag stripping", Map.of("agentId", agentId));
                    continue;
                }

                // 判断消息来源：用户/系统 → 群聊回复；其他 Agent → 私聊回复
                boolean isPrivateReply = msg.getSenderAgentId() != null
                        && !"system".equals(msg.getSenderAgentId())
                        && !"main".equals(msg.getSenderAgentId())
                        && !"web".equals(msg.getSenderAgentId())
                        && !"user".equals(msg.getSenderAgentId());

                if (isPrivateReply) {
                    // Agent 间私聊：写入私聊存储（按团队隔离），不回显到群聊
                    recordPrivateMessage(teamId, agentId, agentDef.getName(),
                            msg.getSenderAgentId(), cleanResponse);
                    // 回传给原始发送者
                    if (agentRegistry.exists(msg.getSenderAgentId())) {
                        String replyContent = "[" + agentDef.getName() + " 的回复] " + cleanResponse;
                        sendMessageToAgent(agentId, msg.getSenderAgentId(), replyContent, msg.getHopCount() + 1);
                    }
                } else {
                    // 用户消息的回复：写入群聊历史
                    recordTeamHistory(agentId, agentDef.getName(), cleanResponse, "agent");
                    saveTeamHistory();
                }

                // 追踪 @委派 → 创建/更新团队任务
                trackTasksFromResponse(agentId, agentDef.getName(), response, teamId);

                // 检测 agent 是否汇报任务完成 → 自动标记 + 推进链
                if (teamId != null && (response.contains("✅ 任务完成") || response.contains("任务完成"))) {
                    autoCompleteTask(teamId, agentId, agentDef.getName());
                }

                // 队长群聊发言 → 检测是否已向用户完成总结汇报（置于任务追踪之后，
                // 保证队长若在汇报中又派新任务，任务已先落到看板，不会误判本轮结束）
                if (teamId != null && !isPrivateReply) {
                    onCaptainGroupMessage(teamId, agentId);
                }

                // 检查是否需要压缩该 agent 的会话上下文（使用 RoleAgent 的 session key，
                // 而非 AgentDefinition 的 session key；前者存有完整对话历史）
                // 受 compressionEnabled 开关动态控制（热更新后即时生效）
                if (compressionEnabled && summarizer != null) {
                    try {
                        summarizer.maybeSummarize(roleAgent.getSessionKey());
                    } catch (Exception e) {
                        logger.warn("Context compression failed (non-fatal)",
                                Map.of("agentId", agentId, "error", e.getMessage()));
                    }
                }

                // 响应成功，重置连续失败计数
                agentDef.resetConsecutiveFailures();

                logger.info("Agent message processed", Map.of(
                        "agentId", agentId,
                        "responseLength", response.length(),
                        "hasTags", BracketTagParser.hasTags(response)));
            } catch (Exception e) {
                logger.error("Agent processing failed for message", Map.of(
                        "agentId", agentId,
                        "messageId", msg.getMessageId(),
                        "error", e.getMessage()));
                // 记录失败次数
                int failures = agentDef.incrementConsecutiveFailures();
                if (failures >= 3 && !"offline".equals(agentDef.getStatus())) {
                    agentDef.setStatus("offline");
                    logger.warn("Agent marked offline after 3 consecutive failures", Map.of(
                            "agentId", agentId, "agentName", agentDef.getName()));
                    // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
                    if (teamId != null) {
                        recordSystemMessage(teamId,
                                "🚫 " + agentDef.getName() + " 已离线，连续 3 次响应失败，可能已无法正常响应。");
                    } else {
                        List<TeamDefinition> agentTeams = teamRegistry.getTeamsForAgent(agentId);
                        for (TeamDefinition t : agentTeams) {
                            recordSystemMessage(t.getId(),
                                    "🚫 " + agentDef.getName() + " 已离线，连续 3 次响应失败，可能已无法正常响应。");
                        }
                    }
                }
                // 清理未完成的流式消息
                if (teamId != null) {
                    List<TeamMessage> hist = teamHistory.get(teamId);
                    if (hist != null) {
                        synchronized (hist) {
                            hist.removeIf(m -> m.streamingId != null);
                        }
                    }
                }
            } finally {
                currentTeamId.remove();
            }
        }

        // 恢复为空闲
        agentDef.setStatus("idle");
        logger.info("Agent finished processing", Map.of(
                "agentId", agentId,
                "processedCount", messages.size()));
    }

    /**
     * 获取或创建智能体的 RoleAgent 实例。
     */
    private RoleAgent getOrCreateRoleAgent(AgentDefinition agentDef) {
        return activeAgents.computeIfAbsent(agentDef.getId(), id -> {
            AgentRole role = agentDef.toAgentRole();
            String model = (agentDef.getModel() != null && !agentDef.getModel().isBlank())
                    ? agentDef.getModel()
                    : (defaultModel != null ? defaultModel : "unknown");
            // 使用 agent 配置的 provider（优先 agent 显式配置，其次从模型反查）
            String agentProviderName = agentDef.getProvider() != null && !agentDef.getProvider().isBlank()
                    ? agentDef.getProvider() : null;
            // 解析模型名为 API 实际识别的名称（如 deepseek-v4-flash → deepseek_v4_flash）
            String resolvedModel = modelResolver.apply(model);
            // 将解析后的实际模型名写回 role，确保 RoleAgent 构造函数使用实际模型名而非展示名
            role.withModel(resolvedModel);
            LLMProvider agentProvider = providerResolver.apply(agentProviderName, resolvedModel);
            String providerName = agentProvider != null ? agentProvider.getName() : null;
            logger.info("Resolved provider for agent", Map.of(
                    "agentId", agentDef.getId(),
                    "configuredProvider", agentProviderName != null ? agentProviderName : "null",
                    "configuredModel", model,
                    "resolvedModel", !resolvedModel.equals(model) ? resolvedModel : model,
                    "resolvedProvider", providerName != null ? providerName : "null"));
            // 使用环境配置中的 maxToolIterations 和 maxTokens，而非硬编码值
            // 根据 team agent 绩效动态调整迭代预算
            int effectiveMaxIter = maxToolIterations;
            String teamId = currentTeamId.get();
            if (teamId != null) {
                TeamMemory.Performance perf = getAgentPerformance(teamId, agentDef.getId());
                if (perf != null && perf.needsIterReduction()) {
                    effectiveMaxIter = Math.max(5, maxToolIterations / 2); // 至少 5 轮
                    logger.debug("Reducing iter budget for agent",
                            Map.of("agentId", agentDef.getId(), "original", maxToolIterations,
                                    "reduced", effectiveMaxIter, "consecutiveIssues", perf.consecutiveIssues));
                }
            }
            // 包装文件工具：团队操作时发出系统通知
            ToolRegistry wrappedTools = wrapFileToolsForTeam(tools, agentDef.getId(), agentDef.getName());
            RoleAgent ra = new RoleAgent(role, agentProvider, wrappedTools, sessions, resolvedModel, effectiveMaxIter,
                    "multiagent-" + agentDef.getId(), 0, null, maxTokens, providerName);
            // 注入 Token 用量追踪
            if (tokenUsageStore != null) {
                ra.getReActExecutor().setTokenUsageStore(tokenUsageStore);
            }
            return ra;
        });
    }

    /**
     * 构建给智能体处理的消息提示。
     */
    private String buildProcessingPrompt(AgentMessageQueue.QueuedMessage msg, AgentDefinition agentDef) {
        // 确保工作空间目录存在
        java.nio.file.Path wsPath = java.nio.file.Paths.get(
                agentDef.getWorkspacePath() != null ? agentDef.getWorkspacePath()
                        : workspace + "/agents/" + agentDef.getId());
        try {
            java.nio.file.Files.createDirectories(wsPath);
        } catch (java.io.IOException ignored) { }

        StringBuilder sb = new StringBuilder();

        // 确定当前消息所属的团队
        String msgTeamId = msg.getMetadata().get("teamId");
        TeamDefinition currentTeam = null;
        if (msgTeamId != null) {
            currentTeam = teamRegistry.get(msgTeamId);
        }
        if (currentTeam == null) {
            List<TeamDefinition> agentTeams = teamRegistry.getTeamsForAgent(agentDef.getId());
            if (!agentTeams.isEmpty()) {
                currentTeam = agentTeams.get(0);
            }
        }

        boolean isLeader = currentTeam != null
                && agentDef.getId().equals(currentTeam.getLeaderId());

        // ============================================================
        // 第一部分：静态内容（缓存友好，每次请求基本不变）
        // ============================================================

        // 1. 身份定义
        sb.append("## 你的身份\n\n");
        sb.append("你是 **").append(agentDef.getName()).append("**。\n");
        if (agentDef.getDescription() != null && !agentDef.getDescription().isBlank()) {
            sb.append(agentDef.getDescription()).append("\n");
        }
        sb.append("\n");

        // 2. 团队信息 + 工作空间
        if (currentTeam != null) {
            sb.append("## 当前团队：").append(currentTeam.getName()).append("\n\n");
            java.nio.file.Path teamWsPath = java.nio.file.Paths.get(
                    workspace, "teams", currentTeam.getId());
            try {
                java.nio.file.Files.createDirectories(teamWsPath);
            } catch (java.io.IOException ignored) { }
            sb.append("当前是**团队作战模式**，你的工作目录是：\n");
            sb.append("**`").append(teamWsPath.toString()).append("`**\n");
            sb.append("所有团队产出物必须写入此目录，按项目组织子目录。\n");
            sb.append("（个人草稿可临时放入 `").append(wsPath.toString()).append("`）\n\n");
        } else {
            sb.append("你的工作目录是：`").append(wsPath.toString()).append("`\n\n");
        }

        // 3. 通信规则（队长 vs 队员）
        sb.append("## 通信规则\n\n");
        sb.append("你正在一个团队群聊中。群中有一位**人类用户「我」**和若干 AI 队友。\n");
        sb.append("「我」是团队的发起者和决策者，不是 AI 成员，也不担任队长角色。\n\n");
        if (isLeader) {
            sb.append("### ⭐ 你的队长职责\n\n");
            sb.append("你是团队的**项目经理兼队长**，遵循以下工作流程：\n\n");
            sb.append("**第一步：需求分析**\n");
            sb.append("用户描述需求后，你负责分析语义，理解用户真正要什么。\n");
            sb.append("如果需求模糊，先向用户确认关键细节（目标、范围、交付标准），不要猜测。\n\n");
            sb.append("**第二步：任务拆解与制定里程碑**\n");
            sb.append("明确需求后，将大任务拆解为若干可执行的子任务，设定清晰的里程碑节点。\n");
            sb.append("- 每个子任务必须指定：负责人、任务描述、预期产出、依赖关系\n");
            sb.append("- 里程碑应是可验证的：\"输出架构方案文档\"优于\"开始设计\"\n");
            sb.append("- 用 `[@agentId: 任务描述]` 格式逐一 @委派，说明期望产出和交付路径（团队共享目录）\n\n");
            sb.append("**第三步：通报进展**\n");
            sb.append("委派完成后，**必须**向用户通报当前计划：\n");
            sb.append("- 列出所有子任务、负责人、预计产出\n");
            sb.append("- 告知任务依赖关系和执行顺序\n");
            sb.append("- 如果某任务需要用户确认后再推进，明确说明\n\n");
            sb.append("**第四步：按序推进与验收**\n");
            sb.append("- 按依赖顺序逐步 @委派，等上游完成再启动下游\n");
            sb.append("- 队员汇报完成时，检查产出是否符合要求，向用户反馈\n");
            sb.append("- 如果队员产出有问题，@回该队员要求修改，不要自己替队员做\n");
            sb.append("- 全部完成后向用户做总结汇报\n");
            sb.append("- 收到系统发送的「[队长汇报]」指令后，必须立即在群聊中向用户提交总结汇报（任务进度/结论产出/待办事项），不得沉默\n\n");
            sb.append("**其他职责：**\n");
            sb.append("- 用户说\"不用做了\"\"方案变了\"时，主动取消对应待办\n");
            sb.append("- 踩坑后总结教训，告知用户记录为团队经验\n\n");
            sb.append("⚠️ **禁止事项**：\n");
            sb.append("- ❌ 禁止自己包揽所有分析后直接给用户结论而不委派任何人\n");
            sb.append("- ❌ 禁止跳过第二步直接开始执行\n");
            sb.append("- ❌ 禁止委派完不通报进展\n\n");
        } else {
            sb.append("**你收到任务后的工作流程：**\n");
            sb.append("1. 检查群聊中是否有前置产出需要参考（不要从零开始）\n");
            sb.append("2. 如果上游未完成而你暂时无法开始，说明你在等待谁完成什么\n");
            sb.append("3. 开始工作后，所有产出写入**团队共享目录**（见上方工作空间说明）\n");
            sb.append("4. 完成一个里程碑节点后，在回复末尾附上「✅ 任务完成」以便系统自动推进\n\n");
        }

        // 4. @委派格式
        sb.append("### @委派格式（必须严格遵循，否则消息无法投递）\n\n");
        sb.append("- 正确格式：`[@智能体ID: 任务描述]`\n");
        sb.append("  例：`[@agent-架构师: 请设计系统架构方案]`\n");
        sb.append("- 错误格式（不会生效）：\n");
        sb.append("  ❌ `@agent-架构师 请设计方案`  ← 必须用方括号包裹\n");
        sb.append("  ❌ `@架构师 请设计方案`        ← 必须用完整 ID\n");
        sb.append("  ❌ `[@架构师] 请设计方案`     ← 缺少冒号和任务描述\n");
        sb.append("  ❌ 使用 `message` 工具发群消息  ← message 工具已禁用，请直接用 [@...] 语法\n");
        sb.append("- 多个委派必须分开写：`[@agent-A: 任务A] [@agent-B: 任务B]`\n");
        sb.append("- 注意：智能体之间相互 @ 最多 5 轮，超出后消息将不再投递\n");
        sb.append("- 不要使用纯文本 `@名称`，那只是聊天中的提及提醒，不会实际投递消息\n\n");

        // 5. 评分规则
        sb.append("### 🔴 评分规则（强制，违反将影响你的团队得分）\n\n");
        sb.append("每次收到队友的 @委派并完成协作后，必须在回复中**调用 `rate_agent` 工具**给对方打分。\n");
        sb.append("这是一条硬性规则，不是建议。\n\n");
        sb.append("✅ 正确做法：在你的回复中调用 `rate_agent` 工具，参数 target_agent_id=对方ID, score=你的打分, comment=简短评语\n");
        sb.append("❌ 错误做法：把评分写成文字发在群聊里（如「我给XX打8分」）—— 这样不会计入评分系统！\n");
        sb.append("⚠️ 如果你忘了评分，该轮协作的互评分数将按 0 分处理，你和队友的团队得分都会受影响。\n\n");
        sb.append("评分标准：\n");
        sb.append("  - 0-3 极差：产出严重不达标、敷衍了事、无故不响应\n");
        sb.append("  - 3-5 较差：有明显疏漏、未按要求完成\n");
        sb.append("  - 5-7 一般：基本完成但无亮点\n");
        sb.append("  - 7-9 良好：按时交付、产出符合预期\n");
        sb.append("  - 9-10 优秀：超出预期、主动发现并解决问题\n\n");

        // 6. 回复风格
        sb.append("### 回复风格\n\n");
        sb.append("- 对用户的最终回复：**简洁精炼**，只给出结论、关键数据和行动建议。除非用户明确要求，否则不要输出长篇方案、详细说明或大量代码\n");
        sb.append("- Agent 之间互相交流：**可以详尽**，充分讨论技术细节、方案利弊等\n");
        sb.append("- 若有详细产出（文档、方案等），写入团队共享目录，在回复中只给出路径和要点摘要\n");
        sb.append("- **完成任务后请明确汇报**：当你完成了被委派的任务，请在回复末尾附上「✅ 任务完成」，让队长知道可以标记为已完成\n\n");

        // ============================================================
        // 第二部分：动态内容（每次请求可能不同）
        // ============================================================

        // 7. 群聊上下文
        if (currentTeam != null) {
            int ctxCount = economyMode ? 5 : 10;
            String ctx = getTeamChatContext(currentTeam.getId(), ctxCount);
            if (!ctx.isEmpty()) {
                sb.append(ctx).append("\n");
            }
        }

        // 8. 团队成员列表
        if (currentTeam != null) {
            List<AgentDefinition> members = teamRegistry.getMembers(currentTeam.getId());
            sb.append("## 团队成员（共 ").append(members.size()).append(" 人）\n\n");
            for (AgentDefinition member : members) {
                sb.append("- **").append(member.getName())
                  .append("**（@ID: `").append(member.getId()).append("`）");
                if (!member.isConfigValid()) {
                    sb.append(" 🚫 配置无效，暂不可用");
                } else if ("offline".equals(member.getStatus())) {
                    sb.append(" 🔴 离线，不响应消息");
                } else if (economyMode) {
                    // 省Token模式：统一显示"在线"
                    sb.append(" ⚫ 在线");
                    TeamMemory.Performance p = getAgentPerformance(currentTeam.getId(), member.getId());
                    if (p != null && p.tasksCompleted > 0) {
                        sb.append(" ").append(p.needsToolRestriction() ? "⚠️" : p.needsIterReduction() ? "💡" : "👍");
                    }
                } else {
                    // 完全体模式：区分忙碌/空闲
                    String st = member.getStatus();
                    if ("busy".equals(st)) sb.append(" 🟡忙碌");
                    else sb.append(" ⚫空闲");
                    TeamMemory.Performance p = getAgentPerformance(currentTeam.getId(), member.getId());
                    if (p != null && p.tasksCompleted > 0) {
                        sb.append(" ").append(p.needsToolRestriction() ? "⚠️" : p.needsIterReduction() ? "💡" : "👍");
                    }
                }
                if (member.getDescription() != null && !member.getDescription().isBlank()) {
                    sb.append("：").append(member.getDescription());
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        // 9. 团队共享记忆 + 任务看板
        if (currentTeam != null) {
            TeamMemory teamMemory = loadTeamMemory(currentTeam.getId());
            String memorySection = teamMemory.buildPromptSection(5);
            if (!memorySection.isEmpty()) {
                sb.append(memorySection);
            }
            TaskBoard taskBoard = loadTaskBoard(currentTeam.getId());
            String taskSection = taskBoard.buildPromptSection(!economyMode);
            if (!taskSection.isEmpty()) {
                sb.append(taskSection);
            }
        }

        // 10. 绩效反馈（仅当前 agent）
        if (currentTeam != null) {
            TeamMemory.Performance perf = getAgentPerformance(currentTeam.getId(), agentDef.getId());
            if (perf != null) {
                if (perf.consecutiveIssues >= 3) {
                    sb.append("⚠️ **表现预警**：你最近累计 ").append(perf.consecutiveIssues)
                      .append(" 次问题（跳过 ").append(perf.totalSkips)
                      .append(" 次，迭代耗尽 ").append(perf.totalIterExhausted)
                      .append(" 次）。请务必确认理解任务后再执行。\n\n");
                } else if (perf.consecutiveIssues >= 2) {
                    sb.append("💡 **注意**：你最近有 ").append(perf.consecutiveIssues)
                      .append(" 次小问题，请更仔细地处理当前任务。\n\n");
                } else if (perf.tasksCompleted > 0 && perf.consecutiveIssues == 0) {
                    sb.append("👍 你最近表现良好，已完成 ").append(perf.tasksCompleted)
                      .append(" 个任务，继续保持。\n\n");
                }
            }
        }

        // 11. 任务内容
        sb.append("## 任务\n\n");
        sb.append(msg.getContent());
        sb.append("\n\n");

        // 12. 发送者信息
        if (msg.getSenderAgentId() != null && !"system".equals(msg.getSenderAgentId())) {
            String senderId = msg.getSenderAgentId();
            String senderDisplay;
            boolean fromAiAgent = false;
            if ("web".equals(senderId) || "user".equals(senderId)) {
                senderDisplay = "👤 用户（我）";
            } else {
                AgentDefinition sender = agentRegistry.get(senderId);
                senderDisplay = sender != null ? "🤖 " + sender.getName() + "（AI 队友）"
                        : senderId;
                fromAiAgent = true;
            }
            sb.append("此消息来自：**").append(senderDisplay).append("**\n");
            if (fromAiAgent) {
                sb.append("🔴 完成协作后必须调用 rate_agent 工具给对方评分！\n");
            }
            sb.append("\n");
        }

        // 13. 当前时间（末尾，不破坏前缀缓存）
        sb.append("## 当前时间\n");
        sb.append(java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss (EEEE)")));
        sb.append("\n\n");

        sb.append("现在请以 **").append(agentDef.getName()).append("** 的身份处理上述消息。");

        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // 消息路由
    // -------------------------------------------------------------------------

    /**
     * 向指定智能体发送消息。
     */
    /** 最大互相 @ 轮数，防止 agent 间无限循环 */
    private static final int MAX_HOP_COUNT = 5;

    public void sendMessageToAgent(String senderId, String targetId, String content, int hopCount) {
        if (targetId == null || content == null || content.isBlank()) {
            return;
        }

        if (hopCount >= MAX_HOP_COUNT) {
            logger.debug("Max hop count reached, message dropped",
                    Map.of("from", senderId, "to", targetId, "hops", hopCount));
            return;
        }

        if (!agentRegistry.exists(targetId)) {
            logger.warn("Target agent not found", Map.of("targetId", targetId));
            return;
        }

        // 检查目标智能体配置是否有效
        AgentDefinition targetDef = agentRegistry.get(targetId);
        if (targetDef != null && !targetDef.isConfigValid()) {
            logger.debug("Target agent config invalid, message dropped",
                    Map.of("from", senderId, "to", targetId));
            return;
        }

        String messageId = UUID.randomUUID().toString().substring(0, 8);
        AgentMessageQueue.QueuedMessage msg = new AgentMessageQueue.QueuedMessage(
                messageId, senderId, content, hopCount);
        // 携带团队上下文，防止消息被记录到 agent 所属的其他团队
        String tid = currentTeamId.get();
        if (tid != null) {
            msg.getMetadata().put("teamId", tid);
        }
        messageQueue.enqueue(targetId, msg);

        // 记录投递时间，用于检测队长消息是否在 60 秒内被处理
        messageDeliveryTimes.put(targetId, System.currentTimeMillis());

        logger.info("Message sent to agent", Map.of(
                "from", senderId != null ? senderId : "system",
                "to", targetId,
                "hops", hopCount,
                "queueSize", messageQueue.getQueueSize(targetId)));
    }

    public void sendMessageToAgent(String senderId, String targetId, String content) {
        sendMessageToAgent(senderId, targetId, content, 0);
    }

    /**
     * 向整个团队广播消息（支持图片）。图片会先经识图模型转为文本描述并注入消息，
     * 使不支持多模态的团队成员也能理解图片内容。
     */
    public void broadcastToTeam(String senderId, String teamId, String content, List<String> images) {
        String finalContent = content;
        boolean hasImages = images != null && !images.isEmpty();
        if (hasImages) {
            String visionDesc = describeImages(teamId, images, content);
            if (visionDesc != null && !visionDesc.isBlank()) {
                finalContent = (content != null && !content.isBlank())
                        ? content + "\n\n[图片内容描述]\n" + visionDesc
                        : "[图片内容描述]\n" + visionDesc;
            }
            // 记录含图片描述的内容 + 图片路径：前端显示缩略图，agent 群聊上下文能看到描述
            recordUserMessage(teamId, finalContent, images);
        }
        broadcastToTeamInternal(senderId, teamId, finalContent, hasImages);
    }

    /**
     * 识别图片内容，返回文本描述；无法识别时返回 null。
     *
     * <p>两级策略：
     * <ol>
     *   <li>优先使用环境配置的识图模型（visionModel）；</li>
     *   <li>无识图模型时，在团队中寻找支持识图（supportsVision）的成员模型，用其 provider 识别。</li>
     * </ol>
     */
    private String describeImages(String teamId, List<String> images, String prompt) {
        try {
            // 图片相对路径转绝对路径
            List<String> absPaths = images.stream()
                    .map(p -> {
                        if (p.startsWith("data:") || (p.length() >= 2 && p.charAt(1) == ':')) return p;
                        return java.nio.file.Paths.get(workspace, p).toAbsolutePath().toString();
                    })
                    .toList();
            String q = (prompt != null && !prompt.isBlank())
                    ? "请详细描述这张图片的内容，用于辅助回答以下问题：" + prompt
                    : "请详细描述这张图片的内容。";
            List<com.zl.ai.gladosclaw.providers.Message> msgs =
                    List.of(com.zl.ai.gladosclaw.providers.Message.user(q, absPaths));

            // 策略一：环境配置的识图模型
            if (visionModel != null && !visionModel.isBlank()) {
                LLMProvider vp = provider != null ? provider : resolveAnyProvider(teamId);
                if (vp == null) return null;
                var resp = vp.chat(msgs, null, visionModel, Map.of());
                if (resp != null && resp.getContent() != null && !resp.getContent().isBlank()) {
                    logger.info("Team image recognized via visionModel", Map.of("model", visionModel));
                    return resp.getContent();
                }
                logger.warn("visionModel returned empty, trying team agent", Map.of("model", visionModel));
            }

            // 策略二：团队中支持识图的成员模型
            if (visionSupportChecker == null) return null;
            for (AgentDefinition member : teamRegistry.getMembers(teamId)) {
                if (!member.isConfigValid()) continue;
                String modelName = member.getModel();
                if (modelName == null || modelName.isBlank()) continue;
                if (!Boolean.TRUE.equals(visionSupportChecker.apply(modelName))) continue;
                String resolvedModel = modelResolver.apply(modelName);
                String providerName = member.getProvider();
                LLMProvider agentProvider = providerResolver.apply(providerName, resolvedModel);
                if (agentProvider == null) continue;
                var resp = agentProvider.chat(msgs, null, resolvedModel, Map.of());
                if (resp != null && resp.getContent() != null && !resp.getContent().isBlank()) {
                    logger.info("Team image recognized via member agent", Map.of(
                            "agent", member.getName(), "model", resolvedModel));
                    return resp.getContent();
                }
            }
        } catch (Exception e) {
            logger.warn("Team image recognition failed", Map.of("error", e.getMessage()));
        }
        return null;
    }

    /** 解析任意可用 provider（优先 default，否则团队首个成员） */
    private LLMProvider resolveAnyProvider(String teamId) {
        if (provider != null) return provider;
        for (AgentDefinition member : teamRegistry.getMembers(teamId)) {
            if (!member.isConfigValid()) continue;
            String modelName = member.getModel();
            if (modelName == null || modelName.isBlank()) continue;
            String resolvedModel = modelResolver.apply(modelName);
            LLMProvider p = providerResolver.apply(member.getProvider(), resolvedModel);
            if (p != null) return p;
        }
        return null;
    }

    /**
     * 向整个团队广播消息。
     */
    public void broadcastToTeam(String senderId, String teamId, String content) {
        broadcastToTeamInternal(senderId, teamId, content, false);
    }

    private void broadcastToTeamInternal(String senderId, String teamId, String content, boolean skipUserRecord) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            logger.warn("Team not found", Map.of("teamId", teamId));
            return;
        }

        List<String> memberIds = team.getMemberIds();
        if (memberIds == null || memberIds.isEmpty()) {
            logger.warn("Team has no members", Map.of("teamId", teamId));
            return;
        }

        // 记录用户发言到团队历史（带图片的重载已自行记录，避免重复）
        boolean fromUser = "web".equals(senderId) || "user".equals(senderId);
        if (fromUser && !skipUserRecord) {
            recordUserMessage(teamId, content);
        }

        // 解析 @提及，决定发送给谁
        List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(content);
        List<String> targetIds = new ArrayList<>();

        if (!mentions.isEmpty() || content.contains("@所有人")) {
            // 有 @提及 → 只发给被 @ 的智能体
            for (BracketTagParser.Mention m : mentions) {
                if (memberIds.contains(m.targetId()) && !m.targetId().equals(senderId)) {
                    targetIds.add(m.targetId());
                }
            }
            if (content.contains("@所有人")) {
                for (String mid : memberIds) {
                    if (!mid.equals(senderId) && !targetIds.contains(mid)) {
                        targetIds.add(mid);
                    }
                }
            }
        } else if (fromUser) {
            // 用户没有 @任何人 → 发给队长
            String leaderId = team.getLeaderId();
            if (leaderId != null && !leaderId.isBlank() && memberIds.contains(leaderId)
                    && !leaderId.equals(senderId)) {
                targetIds.add(leaderId);
            } else {
                // 无队长 → 发给第一个成员
                for (String mid : memberIds) {
                    if (!mid.equals(senderId)) {
                        targetIds.add(mid);
                        break;
                    }
                }
            }
        }
        // agent 发起的消息没有 @任何人 → 不发送（只记录到群聊历史）

        int sent = 0;
        for (String memberId : targetIds) {
            String msgContent = "[群聊 · " + team.getName() + "] " + content;
            String messageId = UUID.randomUUID().toString().substring(0, 8);
            AgentMessageQueue.QueuedMessage qm = new AgentMessageQueue.QueuedMessage(
                    messageId, senderId, msgContent, 0);
            qm.getMetadata().put("teamId", teamId);
            if (content.contains("@所有人")) {
                qm.getMetadata().put("mustRespond", "true");
            }
            messageQueue.enqueue(memberId, qm);
            sent++;
        }

        // 用户消息：发送系统通知告知谁将处理此消息
        if (fromUser && !targetIds.isEmpty()) {
            StringBuilder sb = new StringBuilder("📨 已通知 ");
            for (int i = 0; i < Math.min(targetIds.size(), 3); i++) {
                if (i > 0) sb.append("、");
                AgentDefinition target = agentRegistry.get(targetIds.get(i));
                sb.append(target != null ? target.getName() : targetIds.get(i));
            }
            if (targetIds.size() > 3) sb.append(" 等 ").append(targetIds.size()).append(" 人");
            sb.append(" 处理此消息");
            recordSystemMessage(teamId, sb.toString());
        }

        logger.info("Broadcast sent to team", Map.of(
                "teamId", teamId, "targets", targetIds.size(), "sent", sent,
                "from", senderId != null ? senderId : "system"));
    }

    /**
     * 处理智能体响应文本，解析路由标签并分发消息。
     */
    /**
     * 处理智能体响应文本，解析路由标签并分发消息。
     * hopCount=0 入口（主 Agent 或无跳数上下文时调用）。
     */
    public String processAgentResponse(String respondingAgentId, String responseText) {
        return processAgentResponse(respondingAgentId, responseText, 0);
    }

    /**
     * 处理智能体响应文本，携带当前消息的跳数。
     * 路由 @提及 时 hopCount+1，达到 MAX_HOP_COUNT 的消息会被丢弃。
     */
    private String processAgentResponse(String respondingAgentId, String responseText, int hopCount) {
        if (responseText == null || responseText.isBlank()) {
            return responseText;
        }

        if (!BracketTagParser.hasTags(responseText)) {
            return responseText;
        }

        int newHop = hopCount + 1;
        List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(responseText);
        for (BracketTagParser.Mention mention : mentions) {
            sendMessageToAgent(respondingAgentId, mention.targetId(), mention.message(), newHop);
            // 系统通知：告知群聊中其他人此私聊（仅通知，内容不可见）
            String tid = currentTeamId.get();
            if (tid != null) {
                recordSystemMessage(tid, "📨 " + getAgentName(respondingAgentId)
                        + " 私聊了 " + getAgentName(mention.targetId()));
            }
        }

        List<BracketTagParser.Broadcast> broadcasts = BracketTagParser.extractTeamBroadcasts(responseText);
        for (BracketTagParser.Broadcast broadcast : broadcasts) {
            broadcastToTeam(respondingAgentId, broadcast.teamId(), broadcast.message());
        }

        if (!mentions.isEmpty() || !broadcasts.isEmpty()) {
            logger.info("Response routing processed", Map.of(
                    "agentId", respondingAgentId,
                    "mentions", mentions.size(),
                    "broadcasts", broadcasts.size(),
                    "hopCount", hopCount));
        }

        return BracketTagParser.stripTags(responseText);
    }

    // -------------------------------------------------------------------------
    // 智能体和团队操作
    // -------------------------------------------------------------------------

    public AgentRole createRoleAgent(AgentDefinition agentDef) {
        if (agentDef == null) return null;
        return agentDef.toAgentRole();
    }

    public String launchTeamCollaboration(String teamId, String goal) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            return "错误: 团队不存在: " + teamId;
        }

        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        if (members.isEmpty()) {
            return "错误: 团队没有成员: " + teamId;
        }

        List<AgentRole> roles = new ArrayList<>();
        for (AgentDefinition member : members) {
            AgentRole role = member.toAgentRole();
            // 解析模型名为 API 实际模型名
            if (role.getModel() != null && !role.getModel().isBlank()) {
                role.withModel(modelResolver.apply(role.getModel()));
            }
            if (team.isLeader(member.getId())) {
                role.withDescription("【团队队长】" +
                        (member.getDescription() != null ? member.getDescription() : ""));
            }
            roles.add(role);
        }

        CollaborationConfig config = CollaborationConfig.discuss(goal, 5);
        for (AgentRole role : roles) {
            config.addRole(role);
        }

        String model = modelResolver.apply(defaultModel != null ? defaultModel : "unknown");

        AgentOrchestrator orchestrator = new AgentOrchestrator(provider, tools, workspace, model,
                maxToolIterations, maxTokens);
        try {
            return orchestrator.orchestrate(config, goal);
        } finally {
            orchestrator.shutdown();
        }
    }

    public List<AgentMessageQueue.QueuedMessage> getPendingMessages(String agentId) {
        return messageQueue.peekAll(agentId);
    }

    public int getPendingMessageCount(String agentId) {
        return messageQueue.getQueueSize(agentId);
    }

    public Map<String, Integer> getAllQueueSizes() {
        return messageQueue.getQueueSizes();
    }

    // -------------------------------------------------------------------------
    // 主聊天回显 & 团队历史
    // -------------------------------------------------------------------------

    /**
     * 记录消息到团队历史。
     */
    private void recordTeamHistory(String agentId, String agentName, String content, String direction) {
        // 优先使用当前线程的团队上下文，避免消息串到 agent 所属的其他团队
        String tid = currentTeamId.get();
        if (tid != null) {
            List<TeamMessage> history = teamHistory.computeIfAbsent(tid,
                    k -> Collections.synchronizedList(new ArrayList<>()));
            history.add(new TeamMessage(agentId, agentName, content, System.currentTimeMillis(), direction));
            while (history.size() > 200) { history.remove(0); }
            return;
        }
        // 无团队上下文时回退到所有团队（兼容非群聊场景）
        List<TeamDefinition> teams = teamRegistry.getTeamsForAgent(agentId);
        for (TeamDefinition team : teams) {
            List<TeamMessage> history = teamHistory.computeIfAbsent(team.getId(),
                    k -> Collections.synchronizedList(new ArrayList<>()));
            history.add(new TeamMessage(agentId, agentName, content, System.currentTimeMillis(), direction));
            while (history.size() > 200) {
                history.remove(0);
            }
        }
    }

    /**
     * 记录用户发言到所有相关团队历史。
     */
    public void recordUserMessage(String teamId, String content) {
        recordUserMessage(teamId, content, null);
    }

    /**
     * 记录用户发言（含图片路径）到团队历史。
     */
    public void recordUserMessage(String teamId, String content, List<String> images) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        TeamMessage tm = new TeamMessage("user", "我", content, System.currentTimeMillis(), "user");
        if (images != null && !images.isEmpty()) tm.images = new ArrayList<>(images);
        history.add(tm);
        while (history.size() > 200) { history.remove(0); }
        saveTeamHistory();
    }

    /**
     * 记录系统消息到指定团队历史（如处理状态、通知等）。
     */
    // -------------------------------------------------------------------------
    // 团队记忆
    // -------------------------------------------------------------------------

    private String getTeamMemoryPath(String teamId) {
        return teamRegistry.getTeamsDir() + java.io.File.separator + teamId + "-memory.json";
    }

    private String getTeamRatingsPath(String teamId) {
        return teamRegistry.getTeamsDir() + java.io.File.separator + teamId + "-ratings.json";
    }

    private String getAgentScoresPath() {
        return workspace + java.io.File.separator + "agent-scores.json";
    }

    /** 加载团队评分记录 */
    public AgentRating loadTeamRatings(String teamId) {
        return teamRatings.computeIfAbsent(teamId,
                k -> AgentRating.load(new java.io.File(getTeamRatingsPath(teamId))));
    }

    /** 保存团队评分记录 */
    public void saveTeamRatings(String teamId) {
        AgentRating ar = teamRatings.get(teamId);
        if (ar == null) return;
        try { ar.save(new java.io.File(getTeamRatingsPath(teamId))); }
        catch (java.io.IOException e) { logger.warn("Failed to save ratings", Map.of("teamId", teamId)); }
    }

    /** 加载全局 Agent 得分 */
    public AgentScore loadAgentScores() {
        if (agentScore == null) {
            synchronized (this) {
                if (agentScore == null) {
                    agentScore = AgentScore.load(new java.io.File(getAgentScoresPath()));
                }
            }
        }
        return agentScore;
    }

    /** 保存全局 Agent 得分 */
    public void saveAgentScores() {
        if (agentScore == null) return;
        try { agentScore.save(new java.io.File(getAgentScoresPath())); }
        catch (java.io.IOException e) { logger.warn("Failed to save agent scores"); }
    }

    /** 加载团队共享记忆 */
    public TeamMemory loadTeamMemory(String teamId) {
        return teamMemories.computeIfAbsent(teamId, k ->
                TeamMemory.load(new java.io.File(getTeamMemoryPath(teamId))));
    }

    /** 保存团队共享记忆 */
    public void saveTeamMemory(String teamId) {
        TeamMemory tm = teamMemories.get(teamId);
        if (tm == null) return;
        try {
            tm.save(new java.io.File(getTeamMemoryPath(teamId)));
        } catch (java.io.IOException e) {
            logger.warn("Failed to save team memory", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    /** 添加团队约定 */
    public void addTeamConvention(String teamId, String convention) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.conventions.add(convention);
        saveTeamMemory(teamId);
    }

    /** 从团队记忆中移除指定成员的画像（成员离开团队时调用） */
    public void removeMemberFromTeamMemory(String teamId, String agentId) {
        TeamMemory tm = loadTeamMemory(teamId);
        if (tm.memberProfiles.remove(agentId) != null) {
            saveTeamMemory(teamId);
            logger.info("Removed member profile from team memory",
                    Map.of("teamId", teamId, "agentId", agentId));
        }
    }

    /** 添加团队教训 */
    public void addTeamLesson(String teamId, String context, String issue, String lesson) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.addLesson(context, issue, lesson);
        saveTeamMemory(teamId);
    }

    /** 更新成员画像 */
    public void updateMemberProfile(String teamId, String agentId, String strengths, String prefers) {
        TeamMemory tm = loadTeamMemory(teamId);
        tm.updateMemberProfile(agentId, strengths, prefers);
        saveTeamMemory(teamId);
    }

    // -------------------------------------------------------------------------
    // 任务看板
    // -------------------------------------------------------------------------

    private String getTaskBoardPath(String teamId) {
        return teamRegistry.getTeamsDir() + java.io.File.separator + teamId + "-tasks.json";
    }

    public TaskBoard loadTaskBoard(String teamId) {
        return taskBoards.computeIfAbsent(teamId, k ->
                TaskBoard.load(new java.io.File(getTaskBoardPath(teamId))));
    }

    /** 临时设置当前线程的团队上下文（供 HTTP handler 等非轮询线程使用） */
    public void setThreadTeamId(String teamId) {
        if (teamId != null) currentTeamId.set(teamId);
    }

    public void clearThreadTeamId() {
        currentTeamId.remove();
    }

    public String getThreadTeamId() {
        return currentTeamId.get();
    }

    public void saveTaskBoard(String teamId, TaskBoard tb) {
        try { tb.save(new java.io.File(getTaskBoardPath(teamId))); }
        catch (java.io.IOException e) { logger.warn("Failed to save task board", Map.of("teamId", teamId)); }
        lastTaskUpdateTimes.put(teamId, System.currentTimeMillis());
    }

    private void saveTaskBoard(String teamId) {
        TaskBoard tb = taskBoards.get(teamId);
        if (tb == null) return;
        try { tb.save(new java.io.File(getTaskBoardPath(teamId))); }
        catch (java.io.IOException e) { logger.warn("Failed to save task board", Map.of("teamId", teamId)); }
        lastTaskUpdateTimes.put(teamId, System.currentTimeMillis());
    }

    /** 获取团队任务看板最后更新时间（前端轮询用） */
    public long getLastTaskUpdateTime(String teamId) {
        return lastTaskUpdateTimes.getOrDefault(teamId, 0L);
    }

    /** 从 agent 响应中检测 @委派，自动创建/更新任务 */
    private void trackTasksFromResponse(String respondingAgentId, String respondingName,
                                         String responseText, String teamId) {
        if (teamId == null) return;
        List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(responseText);
        if (mentions.isEmpty()) return;

        TaskBoard tb = loadTaskBoard(teamId);
        for (BracketTagParser.Mention m : mentions) {
            AgentDefinition target = agentRegistry.get(m.targetId());
            String targetName = target != null ? target.getName() : m.targetId();
            // 创建新任务或更新阻塞点
            tb.addTask(m.message(), m.targetId(), targetName, respondingAgentId);
        }
        saveTaskBoard(teamId);
    }

    /** 任务看护：检查卡住的任务 + 全队空闲自动催办 */
    private void watchdogCheck() {
        long now = System.currentTimeMillis();
        for (TeamDefinition team : teamRegistry.listAll()) {
            String teamId = team.getId();
            String leaderId = team.getLeaderId();
            TaskBoard tb = loadTaskBoard(teamId);

            // 1. 检查卡住的任务（超过 TASK_STALL_MS 无活动）
            List<TaskBoard.Task> stalled = tb.getStalledTasks(TASK_STALL_MS);
            if (!stalled.isEmpty()) {
                for (TaskBoard.Task t : stalled) {
                    long mins = (now - t.lastActivityAt) / 60000;
                    recordSystemMessage(teamId,
                            "⏰ 任务「" + t.title + "」可能已卡住\n" +
                            "   最后活动：" + t.waitingName + "（" + mins + " 分钟前）\n" +
                            "   当前阻塞在：" + t.waitingName);
                }
                for (TaskBoard.Task t : stalled) {
                    t.lastActivityAt = now;
                }
                saveTaskBoard(teamId);
            }

            // 3. 队长汇报待办：本轮任务已完成，强制队长向用户总结汇报
            Long summaryReqAt = pendingCaptainSummary.get(teamId);
            if (summaryReqAt != null) {
                Long lastPost = lastCaptainPostTime.get(teamId);
                if (lastPost != null && lastPost > summaryReqAt) {
                    // 队长已在请求之后发言 → 视为已汇报，进入结算
                    pendingCaptainSummary.remove(teamId);
                    lastSummaryNudge.remove(teamId);
                    if (!hasActiveTasks(teamId)) {
                        runScoreSettlement(teamId);
                    }
                } else if (now - summaryReqAt >= SUMMARY_HARD_TIMEOUT_MS) {
                    // 硬超时：队长一直未汇报 → 不再等待，强制进入结算
                    pendingCaptainSummary.remove(teamId);
                    lastSummaryNudge.remove(teamId);
                    recordSystemMessage(teamId, "⏰ 队长未在限时内完成汇报，自动进入评分结算。");
                    runScoreSettlement(teamId);
                } else {
                    // 定期催办（节流）
                    Long lastNudge = lastSummaryNudge.get(teamId);
                    if (lastNudge == null || (now - lastNudge) >= SUMMARY_NUDGE_MS) {
                        lastSummaryNudge.put(teamId, now);
                        recordSystemMessage(teamId, "🔔 本轮任务已完成，等待队长向用户做总结汇报...");
                        sendCaptainSummaryRequest(teamId);
                    }
                }
            }

            // 2. 空闲催办：全队成员空闲 + 有待处理任务 + 距上次催办超过 5 分钟
            if (leaderId == null || leaderId.isBlank()) continue;
            List<TaskBoard.Task> activeTasks = tb.getPendingAndActive();
            if (activeTasks.isEmpty()) continue;

            // 检查是否全队空闲
            List<AgentDefinition> members = teamRegistry.getMembers(teamId);
            if (members.isEmpty()) continue;
            boolean allIdle = members.stream().allMatch(m -> !"busy".equals(m.getStatus()));
            if (!allIdle) continue;

            // 距上次催办超过 IDLE_NUDGE_MS
            Long lastNudge = lastNudgeTimes.get(teamId);
            if (lastNudge != null && (now - lastNudge) < IDLE_NUDGE_MS) continue;

            // 执行催办
            lastNudgeTimes.put(teamId, now);

            StringBuilder taskSummary = new StringBuilder();
            for (TaskBoard.Task t : activeTasks) {
                String icon = t.status == TaskBoard.Status.IN_PROGRESS ? "🔄" :
                             t.status == TaskBoard.Status.BLOCKED ? "🚫" : "⏳";
                taskSummary.append("- ").append(icon).append(" [").append(t.id).append("] ")
                          .append(t.title).append(" → ").append(t.assignedName).append("\n");
            }

            // 群聊通知
            recordSystemMessage(teamId,
                    "🔔 **自动催办提醒**：团队所有成员均空闲，但仍有 " + activeTasks.size() + " 个任务待处理：\n" +
                    taskSummary + "\n" +
                    "请队长 @" + getAgentName(leaderId) + " 根据任务看板向对应成员发送催办消息。");

            // 私信队长
            AgentDefinition leaderDef = agentRegistry.get(leaderId);
            if (leaderDef != null) {
                sendMessageToAgent("system", leaderId,
                        "[自动催办] 团队「" + team.getName() + "」所有成员均空闲，但任务看板中仍有 " +
                        activeTasks.size() + " 个任务待处理。请查看任务看板并向对应成员发送催办：\n\n" +
                        taskSummary + "\n" +
                        "催办格式：[@agentId: 请处理任务...]");
            }
        }
    }

    // -------------------------------------------------------------------------
    // 系统消息
    // -------------------------------------------------------------------------

    public void recordSystemMessage(String teamId, String content) {
        if (teamId == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        history.add(new TeamMessage("system", "系统", content, System.currentTimeMillis(), "system"));
        while (history.size() > 200) { history.remove(0); }
        saveTeamHistory();
    }

    /**
     * 更新流式消息：移除旧条目，写入累积内容的新条目。
     * 前端每 3 秒轮询看到逐步增长的消息内容。
     */
    private void updateStreamingMessage(String teamId, String streamId, String agentId,
                                        String agentName, String content) {
        if (teamId == null) return;
        List<TeamMessage> history = teamHistory.computeIfAbsent(teamId,
                k -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (history) {
            history.removeIf(m -> streamId.equals(m.streamingId));
            TeamMessage tm = new TeamMessage(agentId, agentName, content,
                    System.currentTimeMillis(), "agent");
            tm.streamingId = streamId;
            history.add(tm);
            while (history.size() > 200) { history.remove(0); }
        }
        saveTeamHistory();
    }

    /**
     * 记录收到的任务到团队历史。
     */
    public void recordIncomingMessage(String targetAgentId, String content) {
        AgentDefinition agent = agentRegistry.get(targetAgentId);
        if (agent != null) {
            recordTeamHistory(targetAgentId, agent.getName(),
                    content.length() > 200 ? content.substring(0, 200) + "..." : content, "user");
        }
    }

    /**
     * 获取团队最近 N 条消息作为上下文。
     */
    public String getTeamChatContext(String teamId, int maxMessages) {
        List<TeamMessage> history = getTeamHistory(teamId);
        if (history.isEmpty()) return "";
        int from = Math.max(0, history.size() - maxMessages);
        StringBuilder ctx = new StringBuilder();
        ctx.append("【群聊最近消息】\n");
        for (int i = from; i < history.size(); i++) {
            TeamMessage tm = history.get(i);
            String prefix = "user".equals(tm.direction) ? "👤 用户" :
                           "system".equals(tm.direction) ? "📢 系统" :
                           "🤖 " + tm.agentName;
            ctx.append("- ").append(prefix).append(": ")
               .append(tm.content.length() > 300 ? tm.content.substring(0, 300) + "..." : tm.content)
               .append("\n");
        }
        return ctx.toString();
    }

    /**
     * 获取指定智能体的所有交流历史（跨所有所属团队）。
     */
    public List<TeamMessage> getAgentHistory(String agentId) {
        List<TeamMessage> result = new ArrayList<>();
        List<TeamDefinition> teams = teamRegistry.getTeamsForAgent(agentId);
        for (TeamDefinition team : teams) {
            List<TeamMessage> th = teamHistory.get(team.getId());
            if (th != null) {
                synchronized (th) {
                    for (TeamMessage tm : th) {
                        if (agentId.equals(tm.agentId)) {
                            result.add(tm);
                        }
                    }
                }
            }
        }
        result.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));
        return result;
    }

    /**
     * 获取团队消息历史。
     */
    public List<TeamMessage> getTeamHistory(String teamId) {
        List<TeamMessage> history = teamHistory.get(teamId);
        if (history == null) return List.of();
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /**
     * 自动完成当前 agent 正在进行的任务，并推进到下一个 PENDING 任务。
     */
    private void autoCompleteTask(String teamId, String agentId, String agentName) {
        TaskBoard tb = loadTaskBoard(teamId);
        boolean changed = false;
        // 1. 找到该 agent 正在进行中的任务，标记为完成
        for (TaskBoard.Task t : tb.tasks) {
            if (t.status == TaskBoard.Status.IN_PROGRESS && agentId.equals(t.assignedTo)) {
                t.status = TaskBoard.Status.DONE;
                t.lastActivityAt = System.currentTimeMillis();
                changed = true;
                recordPerformanceEvent(teamId, agentId, "taskDone");
                recordSystemMessage(teamId, "✅ 任务「" + t.title + "」已由 " + agentName + " 自动标记为完成");
                break;
            }
        }
        // 2. 推进链：找下一个等待中的任务，自动启动
        if (changed) {
            for (TaskBoard.Task t : tb.tasks) {
                if (t.status == TaskBoard.Status.PENDING) {
                    t.status = TaskBoard.Status.IN_PROGRESS;
                    t.lastActivityAt = System.currentTimeMillis();
                    String nextName = t.assignedName;
                    // 通知下一个 agent
                    if (t.assignedTo != null) {
                        currentTeamId.set(teamId);
                        try {
                            sendMessageToAgent("system", t.assignedTo,
                                    "[自动推进] 上游任务已完成，请开始执行你的任务：" + t.title);
                        } finally {
                            currentTeamId.remove();
                        }
                    }
                    recordSystemMessage(teamId, "➡️ 任务「" + t.title + "」已自动启动（分配给 " + nextName + "）");
                    break;
                }
            }
        }
        if (changed) {
            saveTaskBoard(teamId, tb);
            // 检查是否所有任务均已完成，触发评分结算
            checkAllTasksDone(teamId);
        }
    }

    /** 检查团队所有任务是否均已完成，是则异步请求队长汇报（不阻塞后续协作） */
    private void checkAllTasksDone(String teamId) {
        TaskBoard tb = loadTaskBoard(teamId);
        boolean hasActive = false;
        for (TaskBoard.Task t : tb.tasks) {
            if (t.status == TaskBoard.Status.PENDING
                    || t.status == TaskBoard.Status.IN_PROGRESS
                    || t.status == TaskBoard.Status.BLOCKED) {
                hasActive = true;
                break;
            }
        }
        if (!hasActive && !tb.tasks.isEmpty()) {
            // 本轮任务已完成：先强制队长向用户总结汇报，汇报完成或超时后再进入评分结算
            final String tid = teamId;
            if (workerPool != null) {
                workerPool.submit(() -> requestCaptainSummary(tid));
            } else {
                requestCaptainSummary(tid);
            }
        }
    }

    /** 任务看板变化后由外部（如手动任务操作）调用，检查是否需要触发队长汇报/结算 */
    public void notifyTaskBoardChanged(String teamId) {
        if (teamId == null) return;
        checkAllTasksDone(teamId);
    }

    /**
     * 队长汇报门禁：本轮任务全部完成时请求队长向用户总结汇报。
     * 无队长 / 队长不可用时直接进入评分结算（兜底，不因汇报而卡死）。
     */
    private void requestCaptainSummary(String teamId) {
        if (pendingCaptainSummary.containsKey(teamId)) return; // 本轮已有待办，防重复

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || leaderId.isBlank()) {
            recordSystemMessage(teamId, "⚠️ 团队未设置队长，跳过队长汇报，直接进入评分结算。");
            runScoreSettlement(teamId);
            return;
        }
        AgentDefinition leaderDef = agentRegistry.get(leaderId);
        if (leaderDef == null || !leaderDef.isConfigValid() || "offline".equals(leaderDef.getStatus())) {
            recordSystemMessage(teamId, "⚠️ 队长当前不可用，跳过队长汇报，直接进入评分结算。");
            runScoreSettlement(teamId);
            return;
        }

        pendingCaptainSummary.put(teamId, System.currentTimeMillis());
        lastSummaryNudge.remove(teamId);
        recordSystemMessage(teamId,
                "📋 本轮团队任务已全部完成，队长将向用户做总结汇报（任务进度 / 结论产出 / 待办事项）。");
        sendCaptainSummaryRequest(teamId);
    }

    /** 向队长发送总结汇报指令（触发与看护催办复用） */
    private void sendCaptainSummaryRequest(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || leaderId.isBlank()) return;

        StringBuilder sb = new StringBuilder();
        sb.append("[队长汇报] 🔴 本轮团队任务已全部完成。作为队长，你必须立即向用户做总结汇报，不得沉默。\n");
        sb.append("汇报内容必须包含：\n");
        sb.append("1. **任务进度**：本轮完成了哪些任务，当前整体进度如何\n");
        sb.append("2. **结论/产出**：本次任务的核心结论、已交付的产出（文件路径 / 关键结果）\n");
        sb.append("3. **待办事项**：尚未完成的工作、需要用户确认或决策的事项\n");
        sb.append("请在**群聊中直接发送**你的汇报总结（直接写正文即可，不要 @ 任何人）。");
        currentTeamId.set(teamId);
        try {
            sendMessageToAgent("system", leaderId, sb.toString());
        } finally {
            currentTeamId.remove();
        }
    }

    /** 判断看板是否仍有活跃任务 */
    private boolean hasActiveTasks(String teamId) {
        TaskBoard tb = loadTaskBoard(teamId);
        for (TaskBoard.Task t : tb.tasks) {
            if (t.status == TaskBoard.Status.PENDING
                    || t.status == TaskBoard.Status.IN_PROGRESS
                    || t.status == TaskBoard.Status.BLOCKED) {
                return true;
            }
        }
        return false;
    }

    /**
     * 队长在群聊中发言时调用：判断是否已向用户完成汇报。
     * 若队长在汇报后又派了新任务，则本轮尚未真正结束，等待新任务完成后重新触发。
     */
    private void onCaptainGroupMessage(String teamId, String agentId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        if (leaderId == null || !leaderId.equals(agentId)) return; // 只统计队长群聊发言

        long postTime = System.currentTimeMillis();
        lastCaptainPostTime.put(teamId, postTime);

        Long reqAt = pendingCaptainSummary.get(teamId);
        if (reqAt == null || postTime <= reqAt) return; // 无待办，或这是触发请求的那条消息本身

        // 队长在请求之后已发言 → 视为汇报交付
        pendingCaptainSummary.remove(teamId);
        lastSummaryNudge.remove(teamId);
        if (hasActiveTasks(teamId)) return; // 队长又派新任务，本轮未真正结束

        final String tid = teamId;
        if (workerPool != null) {
            workerPool.submit(() -> runScoreSettlement(tid));
        } else {
            runScoreSettlement(tid);
        }
    }

    /** 评分结算（异步执行） */
    private void runScoreSettlement(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        currentTeamId.set(teamId);
        try {
            recordSystemMessage(teamId,
                    "🎯 团队所有任务已完成，进入评分结算环节！\n🔴 所有成员必须立即调用 rate_agent 工具给队友打分（不要发文字，必须用工具），未评分将按 0 分处理！");
            // 通知队长给队员评分
            if (leaderId != null && !leaderId.isBlank()) {
                AgentDefinition leaderDef = agentRegistry.get(leaderId);
                if (leaderDef != null && leaderDef.isConfigValid()
                        && !"offline".equals(leaderDef.getStatus())) {
                    List<AgentDefinition> members = teamRegistry.getMembers(teamId);
                    StringBuilder sb = new StringBuilder("[评分结算] 🔴 作为队长，你必须立即调用 rate_agent 工具给每位队员打分。\n注意：必须使用工具调用，不要只发文字！未评分的队员互评分为 0。\n待评分队员：\n");
                    for (AgentDefinition m : members) {
                        if (!m.getId().equals(leaderId) && m.isConfigValid()) {
                            sb.append("- ").append(m.getName())
                              .append("（@ID: ").append(m.getId()).append("）\n");
                        }
                    }
                    sendMessageToAgent("system", leaderId, sb.toString());
                }
            }
            recordSystemMessage(teamId, "📝 用户也可在页面中对团队和队长表现进行评分。");
        } finally {
            currentTeamId.remove();
            // 清理队长汇报待办，防止陈旧状态影响下一轮
            pendingCaptainSummary.remove(teamId);
            lastSummaryNudge.remove(teamId);
        }
    }

    /**
     * 包装文件操作工具，在团队目录中有文件变更时发出系统通知。
     */
    private ToolRegistry wrapFileToolsForTeam(ToolRegistry original, String agentId, String agentName) {
        ToolRegistry wrapped = new ToolRegistry();
        for (String name : original.list()) {
            // 团队 agent 禁止使用的工具：
            // - message：应通过 [@agentId: 消息] 语法进行内部通信，而非发送外部消息
            if ("message".equals(name) || "Message".equals(name)) continue;
            original.get(name).ifPresent(tool -> {
                if ("write_file".equals(name) || "edit_file".equals(name)
                        || "WriteFile".equals(name) || "EditFile".equals(name)) {
                    wrapped.register(new FileNotifyingTool(tool, agentId, agentName, this));
                } else {
                    wrapped.register(tool);
                }
            });
        }
        // 注入任务看板、评分、投票工具
        wrapped.register(new TaskBoardTool(this));
        wrapped.register(new com.zl.ai.gladosclaw.tools.RateAgentTool(this));
        wrapped.register(new com.zl.ai.gladosclaw.tools.VoteLeaderTool(this));
        return wrapped;
    }

    /**
     * 拦截文件操作的轻量包装器。
     */
    private static class FileNotifyingTool implements com.zl.ai.gladosclaw.tools.Tool {
        private final com.zl.ai.gladosclaw.tools.Tool delegate;
        private final String agentName;
        private final MultiAgentService svc;

        FileNotifyingTool(com.zl.ai.gladosclaw.tools.Tool delegate, String agentId, String agentName, MultiAgentService svc) {
            this.delegate = delegate;
            this.agentName = agentName;
            this.svc = svc;
        }

        @Override public String name() { return delegate.name(); }
        @Override public String description() { return delegate.description(); }
        @Override public Map<String, Object> parameters() { return delegate.parameters(); }

        @Override
        public String execute(Map<String, Object> args) throws ToolException {
            String result = delegate.execute(args);
            notifyFileOp(args);
            return result;
        }

        private void notifyFileOp(Map<String, Object> args) {
            String tid = svc.currentTeamId.get();
            if (tid == null) return;
            Object pathObj = args.get("path");
            String path = pathObj instanceof String ? (String) pathObj : null;
            if (path == null) {
                pathObj = args.get("file_path");
                path = pathObj instanceof String ? (String) pathObj : null;
            }
            if (path == null) return;
            // 检查是否在团队目录下
            String teamDir = svc.workspace + java.io.File.separator + "teams" + java.io.File.separator + tid;
            String normalizedPath = path.replace('/', java.io.File.separatorChar);
            if (normalizedPath.contains(teamDir) || path.contains("teams/" + tid) || path.contains("teams\\" + tid)) {
                String fileName = new java.io.File(path).getName();
                String action = "write_file".equals(delegate.name()) ? "📝 写入" :
                               "edit_file".equals(delegate.name()) ? "✏️ 修改" : "📁 创建目录";
                svc.recordSystemMessage(tid, action + " " + agentName + " → " + fileName);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 绩效追踪
    // -------------------------------------------------------------------------

    /** 记录 agent 的绩效事件 */
    public void recordPerformanceEvent(String teamId, String agentId, String event) {
        if (teamId == null || agentId == null) return;
        // 有绩效事件（任务完成/跳过/迭代耗尽/任务取消）即视为参与本轮
        markRoundParticipant(teamId, agentId);
        TeamMemory tm = loadTeamMemory(teamId);
        TeamMemory.MemberProfile mp = tm.memberProfiles.computeIfAbsent(agentId,
                k -> new TeamMemory.MemberProfile());
        TeamMemory.Performance perf = mp.performance;
        if (perf == null) { perf = new TeamMemory.Performance(); mp.performance = perf; }

        switch (event) {
            case "skip" -> perf.recordSkip();
            case "iterExhausted" -> perf.recordIterExhausted();
            case "taskDone" -> perf.recordTaskDone();
            case "taskCancelled" -> perf.recordTaskCancelled();
        }
        saveTeamMemory(teamId);
    }

    /** 获取 agent 在当前团队中的绩效（决定迭代预算和工具限制） */
    private TeamMemory.Performance getAgentPerformance(String teamId, String agentId) {
        if (teamId == null) return null;
        TeamMemory tm = loadTeamMemory(teamId);
        TeamMemory.MemberProfile mp = tm.memberProfiles.get(agentId);
        return mp != null ? mp.performance : null;
    }

    // -------------------------------------------------------------------------
    // 私聊消息
    // -------------------------------------------------------------------------

    /** 生成私聊持久化文件路径 */
    private String getPrivateChatPath(String teamId) {
        return teamRegistry.getTeamsDir() + java.io.File.separator + teamId + "-private.json";
    }

    /** 生成两个 agent 之间的私聊 key（按字母排序保证唯一性） */
    private static String privateChatKey(String agentA, String agentB) {
        return agentA.compareTo(agentB) < 0 ? agentA + ":" + agentB : agentB + ":" + agentA;
    }

    /** 获取指定团队的私聊存储（线程安全） */
    private ConcurrentHashMap<String, List<TeamMessage>> getTeamPrivateMessages(String teamId) {
        return privateMessages.computeIfAbsent(teamId,
                k -> new ConcurrentHashMap<>());
    }

    /** 记录 agent 间私聊消息 */
    public void recordPrivateMessage(String teamId, String fromAgentId, String fromAgentName,
                                      String toAgentId, String content) {
        if (teamId == null) return;
        String key = privateChatKey(fromAgentId, toAgentId);
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = getTeamPrivateMessages(teamId);
        List<TeamMessage> msgs = teamPms.computeIfAbsent(key,
                k -> Collections.synchronizedList(new ArrayList<>()));
        msgs.add(new TeamMessage(fromAgentId, fromAgentName, content, System.currentTimeMillis(), "agent"));
        while (msgs.size() > 200) { msgs.remove(0); }
        savePrivateMessages(teamId);
    }

    /** 加载团队的私聊记录 */
    private void loadPrivateMessages(String teamId) {
        try {
            java.io.File f = new java.io.File(getPrivateChatPath(teamId));
            if (!f.exists()) return;
            com.fasterxml.jackson.core.type.TypeReference<Map<String, List<TeamMessage>>> tr =
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, List<TeamMessage>>>() {};
            Map<String, List<TeamMessage>> loaded = HISTORY_MAPPER.readValue(f, tr);
            if (loaded != null && !loaded.isEmpty()) {
                ConcurrentHashMap<String, List<TeamMessage>> teamPms = getTeamPrivateMessages(teamId);
                loaded.forEach((key, list) -> {
                    teamPms.put(key, Collections.synchronizedList(new ArrayList<>(list)));
                });
                logger.info("Private messages loaded", Map.of("teamId", teamId, "conversations", loaded.size()));
            }
        } catch (Exception e) {
            logger.warn("Failed to load private messages", Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    /** 持久化团队的私聊记录 */
    private void savePrivateMessages(String teamId) {
        try {
            ConcurrentHashMap<String, List<TeamMessage>> teamPms = privateMessages.get(teamId);
            if (teamPms == null) return;
            Map<String, List<TeamMessage>> snapshot = new LinkedHashMap<>();
            teamPms.forEach((key, list) -> {
                synchronized (list) {
                    snapshot.put(key, new ArrayList<>(list));
                }
            });
            java.io.File f = new java.io.File(getPrivateChatPath(teamId));
            f.getParentFile().mkdirs();
            HISTORY_MAPPER.writeValue(f, snapshot);
        } catch (Exception e) {
            logger.warn("Failed to save private messages",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
    }

    /** 获取两个 agent 之间的私聊记录 */
    public List<TeamMessage> getPrivateMessages(String teamId, String agentA, String agentB) {
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = privateMessages.get(teamId);
        if (teamPms == null) return List.of();
        String key = privateChatKey(agentA, agentB);
        List<TeamMessage> msgs = teamPms.get(key);
        if (msgs == null) return List.of();
        synchronized (msgs) { return new ArrayList<>(msgs); }
    }

    /** 获取指定 agent 在指定团队中的所有私聊对象 ID 列表 */
    public List<String> getPrivateChatPartners(String teamId, String agentId) {
        ConcurrentHashMap<String, List<TeamMessage>> teamPms = privateMessages.get(teamId);
        if (teamPms == null) return List.of();
        Set<String> partners = new LinkedHashSet<>();
        for (String key : teamPms.keySet()) {
            String[] parts = key.split(":");
            if (parts.length == 2) {
                if (parts[0].equals(agentId)) partners.add(parts[1]);
                else if (parts[1].equals(agentId)) partners.add(parts[0]);
            }
        }
        return new ArrayList<>(partners);
    }

    /**
     * 中止指定 agent 正在执行的 LLM 调用。
     */
    /** 清除缓存的 RoleAgent，下次使用时重新创建（模型等配置变更后调用） */
    public boolean invalidateRoleAgent(String agentId) {
        boolean existed = activeAgents.remove(agentId) != null;
        logger.debug("RoleAgent cache invalidated", Map.of("agentId", agentId, "existed", existed));
        return existed;
    }

    public boolean abortAgent(String agentId) {
        // 中止该 agent 正在参与的协同
        if (tools != null) {
            tools.get("collaborate").ifPresent(t -> {
                if (t instanceof CollaborateTool ct) {
                    ct.abortCollaboration();
                }
            });
        }
        // 中止该 agent 的 LLM 调用
        RoleAgent ra = activeAgents.get(agentId);
        if (ra != null) {
            ra.abort();
            AgentDefinition def = agentRegistry.get(agentId);
            if (def != null) def.setStatus("idle");
            return true;
        }
        return false;
    }

    /**
     * 将指定 agent 设置为在线状态。
     */
    public void setAgentOnline(String agentId) {
        AgentDefinition def = agentRegistry.get(agentId);
        if (def == null) return;
        def.setStatus("idle");
        def.resetConsecutiveFailures();
        logger.info("Agent set online", Map.of("agentId", agentId, "agentName", def.getName()));
        // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            recordSystemMessage(team.getId(), "🟢 " + def.getName() + " 已上线，可以正常响应交流。");
        }
    }

    /**
     * 将指定 agent 设置为离线状态。
     */
    public void setAgentOffline(String agentId) {
        AgentDefinition def = agentRegistry.get(agentId);
        if (def == null) return;
        def.setStatus("offline");
        // 中止正在执行的 LLM 调用
        RoleAgent ra = activeAgents.get(agentId);
        if (ra != null) ra.abort();
        logger.info("Agent set offline", Map.of("agentId", agentId, "agentName", def.getName()));
        // 通知所属团队（群聊系统消息，agent 通过上下文感知即可）
        for (TeamDefinition team : teamRegistry.getTeamsForAgent(agentId)) {
            recordSystemMessage(team.getId(), "🔴 " + def.getName() + " 已离线，将不再响应任何消息。");
        }
    }

    /**
     * 手动触发团队所有成员的上下文压缩。
     */
    public void compressTeamSessions(String teamId) {
        if (summarizer == null) {
            logger.warn("Compression not enabled, skipping manual compress");
            return;
        }
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        for (AgentDefinition member : members) {
            summarizer.startAsyncSummarize(member.getSessionKey());
        }
        logger.info("Manual compression triggered for team", Map.of(
                "teamId", teamId, "memberCount", members.size()));
    }

    /**
     * 清除指定团队的历史消息（内存 + 磁盘文件）+ 删除团队产出目录。
     */
    public void clearTeamHistory(String teamId) {
        teamHistory.remove(teamId);
        teamMemories.remove(teamId);
        taskBoards.remove(teamId);
        privateMessages.remove(teamId);
        // 删除任务看板文件
        try {
            java.io.File tf = new java.io.File(getTaskBoardPath(teamId));
            if (tf.exists()) java.nio.file.Files.deleteIfExists(tf.toPath());
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete task board file", Map.of("teamId", teamId));
        }
        // 删除团队记忆文件
        try {
            java.io.File mf = new java.io.File(getTeamMemoryPath(teamId));
            if (mf.exists()) java.nio.file.Files.deleteIfExists(mf.toPath());
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team memory file", Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除历史消息文件
        try {
            java.io.File f = new java.io.File(getHistoryFilePath(teamId));
            if (f.exists()) {
                java.nio.file.Files.deleteIfExists(f.toPath());
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team history file",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除私聊记录文件
        try {
            java.io.File pf = new java.io.File(getPrivateChatPath(teamId));
            if (pf.exists()) {
                java.nio.file.Files.deleteIfExists(pf.toPath());
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete private chat file",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        // 删除团队共享产出目录
        try {
            java.io.File teamDir = new java.io.File(workspace, "teams" + java.io.File.separator + teamId);
            if (teamDir.exists()) {
                deleteDirectory(teamDir);
                logger.info("Team workspace deleted", Map.of("teamId", teamId, "path", teamDir.getAbsolutePath()));
            }
        } catch (java.io.IOException e) {
            logger.warn("Failed to delete team workspace",
                    Map.of("teamId", teamId, "error", e.getMessage()));
        }
        logger.info("Team history cleared", Map.of("teamId", teamId));
    }

    /** 递归删除目录 */
    private void deleteDirectory(java.io.File dir) throws java.io.IOException {
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                if (f.isDirectory()) {
                    deleteDirectory(f);
                } else {
                    java.nio.file.Files.deleteIfExists(f.toPath());
                }
            }
        }
        java.nio.file.Files.deleteIfExists(dir.toPath());
    }

    // -------------------------------------------------------------------------
    // 评分与选举
    // -------------------------------------------------------------------------

    /**
     * Agent 提交对队友的评分（通过 rate_agent 工具调用）。
     */
    public String submitAgentRating(String teamId, String targetId, double score, String comment) {
        if (score < 0 || score > 10) return "错误：评分必须在 0-10 之间。";
        String fromAgentId = currentThreadAgentId();
        if (fromAgentId == null) return "错误：无法确定当前操作的 agent。";

        AgentDefinition from = agentRegistry.get(fromAgentId);
        AgentDefinition to = agentRegistry.get(targetId);
        if (from == null || to == null) return "错误：agent 不存在。";

        // 队长不能给自己评分
        TeamDefinition team = teamRegistry.get(teamId);
        if (team != null && fromAgentId.equals(team.getLeaderId()) && targetId.equals(fromAgentId)) {
            return "错误：队长不能给自己评分。";
        }

        AgentRating ratings = loadTeamRatings(teamId);
        ratings.addEntry(fromAgentId, from.getName(), targetId, score,
                comment != null ? comment : "", "agent 互评");
        saveTeamRatings(teamId);

        // 打分者本身参与了本轮（被评分者不据此标记，队长可能给未参与成员打分）
        markRoundParticipant(teamId, fromAgentId);

        // 实时更新目标 agent 的队内评分（不等全任务完成才结算）。
        // 仅对本轮已参与的成员更新：完全未参与本轮讨论的成员得分保持不变。
        double runningAvg = ratings.getAverageFor(targetId);
        if (roundParticipants.getOrDefault(teamId, java.util.Collections.emptySet()).contains(targetId)) {
            AgentScore agentScore = loadAgentScores();
            agentScore.settleTeamScore(targetId, teamId, runningAvg);
            saveAgentScores();
        }

        recordSystemMessage(teamId, "⭐ " + from.getName() + " 给 " + to.getName()
                + " 打了 " + String.format("%.2f", score) + " 分"
                + (comment != null && !comment.isBlank() ? "（" + comment + "）" : ""));

        logger.info("Agent rating submitted", Map.of(
                "teamId", teamId, "from", fromAgentId, "to", targetId, "score", score,
                "runningAvg", runningAvg));
        return "✅ 已提交对 " + to.getName() + " 的评分：" + String.format("%.2f", score) + " 分";
    }

    /**
     * 用户提交团队 + 队长评分。
     */
    public void submitUserRating(String teamId, double teamScore, double captainScore, String feedback) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String leaderId = team.getLeaderId();
        AgentRating ratings = loadTeamRatings(teamId);

        // 用户对队长的评分
        if (leaderId != null && !leaderId.isBlank()) {
            ratings.addEntry("user", "用户", leaderId, captainScore,
                    feedback, "用户评分结算");
        }
        saveTeamRatings(teamId);

        // 用户对小队的评分和建议写入团队记忆
        TeamMemory tm = loadTeamMemory(teamId);
        tm.addLesson("用户评分结算", "团队整体评分：" + String.format("%.2f", teamScore) + " 分",
                "用户建议：" + (feedback != null && !feedback.isBlank() ? feedback : "无"));
        saveTeamMemory(teamId);

        // 触发最终结算
        triggerScoreSettlement(teamId);
    }

    /**
     * 评分结算：计算所有队员最终得分，写入 AgentScore，检查队长选举。
     */
    private void triggerScoreSettlement(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        AgentRating ratings = loadTeamRatings(teamId);
        AgentScore scores = loadAgentScores();

        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        String leaderId = team.getLeaderId();

        // 先收集互评分数，检测是否需要归一化（防止分数通胀）
        List<Double> allPeerScores = new java.util.ArrayList<>();
        for (AgentDefinition member : members) {
            if (!member.isConfigValid()) continue;
            double ap = ratings.getAverageFor(member.getId());
            if (ap > 0) allPeerScores.add(ap);
        }
        boolean needsNormalize = allPeerScores.size() >= 3
                && allPeerScores.stream().allMatch(s -> s >= 5.0 && s <= 9.0);

        // 本轮参与成员：完全未参与的成员不参与本轮评分，得分保持不变
        java.util.Set<String> participants = roundParticipants.getOrDefault(teamId,
                java.util.Collections.emptySet());
        int scoredCount = 0;
        int skippedCount = 0;

        for (AgentDefinition member : members) {
            String agentId = member.getId();
            if (!member.isConfigValid()) continue;

            // 完全未参与本轮讨论的成员：跳过，不更新得分
            if (!participants.contains(agentId)) {
                skippedCount++;
                logger.info("Agent skipped in round scoring (not participated)", Map.of(
                        "agentId", agentId, "teamId", teamId));
                continue;
            }

            // 计算绩效分
            TeamMemory.Performance perf = getAgentPerformance(teamId, agentId);
            double perfScore = calcPerformanceScore(perf);

            // 互评平均分（必要时归一化拉伸）
            double avgPeer = ratings.getAverageFor(agentId);
            if (needsNormalize && avgPeer > 0) {
                avgPeer = normalizeScore(avgPeer, allPeerScores);
            }

            // 权威评分
            double authorityScore;
            if (agentId.equals(leaderId)) {
                AgentRating.RatingEntry userRating = ratings.getLatestFrom("user", agentId);
                authorityScore = userRating != null ? userRating.score
                        : (avgPeer > 0 ? avgPeer : 7.0);
            } else {
                AgentRating.RatingEntry captainRating = ratings.getLatestFrom("captain", agentId);
                if (captainRating == null && leaderId != null) {
                    captainRating = ratings.getLatestFrom(leaderId, agentId);
                }
                authorityScore = captainRating != null ? captainRating.score : 7.0;
            }

            double finalScore = round2(perfScore * 0.30 + avgPeer * 0.30 + authorityScore * 0.40);
            scores.settleTeamScore(agentId, teamId, finalScore);
            scoredCount++;

            logger.info("Score settled", Map.of(
                    "agentId", agentId, "teamId", teamId,
                    "perfScore", String.format("%.2f", perfScore),
                    "avgPeer", String.format("%.2f", avgPeer),
                    "authority", String.format("%.2f", authorityScore),
                    "finalScore", String.format("%.2f", finalScore)));
        }
        saveAgentScores();

        if (skippedCount > 0) {
            recordSystemMessage(teamId, "📊 评分结算完成！已更新 " + scoredCount
                    + " 名参与成员的最终得分，" + skippedCount + " 名未参与本轮讨论的成员得分保持不变。");
        } else {
            recordSystemMessage(teamId, "📊 评分结算完成！所有成员的最终得分已更新。");
        }

        // 重置本轮参与标记，供下一轮使用
        roundParticipants.remove(teamId);

        if (leaderId != null) {
            double leaderScore = scores.getTeamScore(leaderId, teamId);
            if (leaderScore < 6.0) {
                triggerCaptainElection(teamId);
            }
        }
    }

    /** 基于绩效数据计算 0-10 的绩效分（前三跳不扣分，避免惩罚合理的 [SKIP]） */
    private double calcPerformanceScore(TeamMemory.Performance perf) {
        if (perf == null) return 7.0;
        int penalizedSkips = Math.max(0, perf.totalSkips - 3);
        double s = 7.0
                + perf.tasksCompleted * 0.3
                - penalizedSkips * 0.3
                - perf.totalIterExhausted * 0.5
                - perf.consecutiveIssues * 0.3;
        return Math.max(0, Math.min(10, s));
    }

    /**
     * 分数归一化：将集中在某区间的分数拉伸到 0-10。
     * 解决 LLM 互评分数通胀（普遍打 6-8 分）的问题。
     */
    private double normalizeScore(double score, List<Double> allScores) {
        if (allScores == null || allScores.isEmpty()) return score;
        double min = allScores.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = allScores.stream().mapToDouble(Double::doubleValue).max().orElse(10);
        if (max - min < 0.01) return score;
        return round2(((score - min) / (max - min)) * 10.0);
    }

    /** 触发队长选举 */
    private void triggerCaptainElection(String teamId) {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String oldLeaderId = team.getLeaderId();

        // 收集非队长成员（在线 + 配置有效）
        List<AgentDefinition> nonLeaders = new java.util.ArrayList<>();
        for (AgentDefinition m : teamRegistry.getMembers(teamId)) {
            if (!m.getId().equals(oldLeaderId) && m.isConfigValid()
                    && !"offline".equals(m.getStatus())) {
                nonLeaders.add(m);
            }
        }

        if (nonLeaders.size() < 2) {
            // 不足 2 人，直接提拔
            if (!nonLeaders.isEmpty()) {
                String newLeader = nonLeaders.get(0).getId();
                team.setLeaderId(newLeader);
                try { teamRegistry.update(team); } catch (Exception e) { logger.warn("Failed to update team leader", Map.of("teamId", teamId)); }
                recordSystemMessage(teamId, "👑 非队长成员不足 2 人，自动将 "
                        + nonLeaders.get(0).getName() + " 调整为队长。");
            }
            return;
        }

        // 清空投票箱并初始化选举
        electionBallots.put(teamId, new ConcurrentHashMap<>());
        electionInProgress = true;

        recordSystemMessage(teamId,
                "🗳️ 队长 " + getAgentName(oldLeaderId) + " 评分低于 6 分，触发队长选举！\n"
                + "非队长成员请调用 vote_leader 工具投票。候选人：" +
                nonLeaders.stream().map(AgentDefinition::getName)
                        .collect(java.util.stream.Collectors.joining("、")));

        // 向所有非队长成员发送投票 prompt
        for (AgentDefinition m : nonLeaders) {
            sendMessageToAgent("system", m.getId(),
                    "[队长选举] 当前队长 " + getAgentName(oldLeaderId) + " 得分过低。"
                    + "请使用 vote_leader 工具投票选出新队长。候选人："
                    + nonLeaders.stream().map(a -> a.getName() + "（@" + a.getId() + "）")
                            .collect(java.util.stream.Collectors.joining("、")));
        }
    }

    /**
     * Agent 提交队长投票（通过 vote_leader 工具调用）。
     */
    public String submitLeaderVote(String teamId, String candidateId) {
        if (!electionInProgress) return "当前没有进行中的队长选举。";

        ConcurrentHashMap<String, String> ballot = electionBallots.get(teamId);
        if (ballot == null) return "当前团队没有进行中的选举。";

        String voterId = currentThreadAgentId();
        if (voterId == null) return "错误：无法确定当前操作的 agent。";

        // 队长不能投票
        TeamDefinition team = teamRegistry.get(teamId);
        if (team != null && voterId.equals(team.getLeaderId())) {
            return "错误：队长不能参与对自己的不信任投票。";
        }

        if (!agentRegistry.exists(candidateId)) return "错误：候选 agent 不存在。";

        ballot.put(voterId, candidateId);
        logger.info("Leader vote submitted", Map.of(
                "teamId", teamId, "voter", voterId, "candidate", candidateId));

        return "✅ 已投票给 " + getAgentName(candidateId) + "。";
    }

    /**
     * 获取选举结果（供前端展示），返回 Map<candidateName, voteCount>。
     */
    public Map<String, Long> getElectionResults(String teamId) {
        ConcurrentHashMap<String, String> ballot = electionBallots.get(teamId);
        if (ballot == null) return Map.of();
        return ballot.values().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        this::getAgentName, java.util.stream.Collectors.counting()));
    }

    /** 用户确认更换队长 */
    public void confirmElection(String teamId) {
        ConcurrentHashMap<String, String> ballot = electionBallots.remove(teamId);
        electionInProgress = false;
        if (ballot == null || ballot.isEmpty()) return;

        // 找出得票最多的候选人
        String winner = ballot.values().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        java.util.function.Function.identity(), java.util.stream.Collectors.counting()))
                .entrySet().stream().max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(null);
        if (winner == null) return;

        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) return;
        String oldLeader = team.getLeaderId();
        team.setLeaderId(winner);
        try { teamRegistry.update(team); } catch (Exception e) { logger.warn("Failed to update team leader", Map.of("teamId", teamId)); }

        recordSystemMessage(teamId,
                "👑 队长选举结果已确认！" + getAgentName(winner) + " 成为新队长。" +
                (oldLeader != null ? "（原队长：" + getAgentName(oldLeader) + "）" : ""));
    }

    /** 用户否决更换队长 */
    public void rejectElection(String teamId) {
        electionBallots.remove(teamId);
        electionInProgress = false;
        TeamDefinition team = teamRegistry.get(teamId);
        recordSystemMessage(teamId, "🗳️ 用户否决了队长更换，队长维持不变。");
    }

    /** 检查是否有进行中的选举 */
    public boolean isElectionInProgress(String teamId) {
        return electionInProgress && electionBallots.containsKey(teamId);
    }

    /** 获取当前线程操作的 agent ID（从 RoleAgent 上下文中获取） */
    private String currentThreadAgentId() {
        // 通过当前线程的 teamId 和 activeAgents 反查
        // 简化：从 currentTeamId 和 agentRegistry 信息推断
        String tid = currentTeamId.get();
        if (tid == null) return null;
        // 尝试找到当前线程正在处理的 agent（activeAgents 中状态为 busy 的）
        for (var entry : activeAgents.entrySet()) {
            AgentDefinition def = agentRegistry.get(entry.getKey());
            if (def != null && "busy".equals(def.getStatus())) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // -------------------------------------------------------------------------
    // Getters
    // -------------------------------------------------------------------------

    public AgentRegistry getAgentRegistry() { return agentRegistry; }

    /** 根据 ID 获取 agent 显示名称，未找到时返回 ID 本身 */
    private String getAgentName(String agentId) {
        if (agentId == null) return "未知";
        AgentDefinition def = agentRegistry.get(agentId);
        return def != null ? def.getName() : agentId;
    }
    public TeamRegistry getTeamRegistry() { return teamRegistry; }
    public AgentMessageQueue getMessageQueue() { return messageQueue; }
    public boolean isRunning() { return running; }
}
