package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.channels.Channel;
import com.zl.ai.gladosclaw.channels.ChannelContextRedactor;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.ConversationWorkspaceResolver;
import com.zl.ai.gladosclaw.hooks.HookContext;
import com.zl.ai.gladosclaw.hooks.HookDecision;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.hooks.HookEvent;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamWorkspacePolicy;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 消息路由器，负责将入站消息分发到不同的处理逻辑。
 *
 * <p>从 AgentRuntime 中抽取的消息路由逻辑，包括指令处理、用户消息处理、
 * 系统消息处理、流式输出支持等功能。</p>
 */
class MessageRouter {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("router");
    private static final String PROVIDER_NOT_CONFIGURED_MSG =
            "⚠️ LLM Provider 未配置，请通过 Web Console 的 Settings -> Models 页面配置 API Key 后再试。";
    private static final String DEFAULT_EMPTY_RESPONSE = "已完成处理但没有回复内容。";
    private static final int LOG_PREVIEW_LENGTH = 80;
    private static final long CORRECTION_DEDUP_WINDOW_MS = 10 * 60_000L;
    private static final long MAX_CORRECTIONS_FILE_BYTES = 256 * 1024L;
    private static final int MAX_CORRECTION_DEDUP_ENTRIES = 1_024;
    private static final Pattern DIRECT_CHINESE_CORRECTION = Pattern.compile(
            "(?:你|你的(?:回答|方案|做法)?|你刚才(?:的)?(?:回答|方案)?).{0,16}(?:不对|错了|有问题|搞错了|不准确|不正确)");
    private static final Pattern DIRECT_ENGLISH_CORRECTION = Pattern.compile(
            "\\b(?:you(?:'re| are) wrong|your (?:answer|response) is (?:wrong|incorrect)|"
                    + "that's not (?:right|correct)|don't do that)\\b",
            Pattern.CASE_INSENSITIVE);

    private final ProviderManager providerManager;
    private final MessageBus bus;
    private final SessionManager sessions;
    private final ContextBuilder contextBuilder;
    private final Config config;
    private final ActiveExecutionRegistry activeExecutions;
    private final Map<String, Long> recentCorrections = new ConcurrentHashMap<>();

    private volatile ChannelManager channelManager;

    /** 团队会话归属（FR-TM-R06 guest 工作区策略需要） */
    @Setter
    private volatile com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore;

    /** Hook 调度器；未注入时等价于无 hook 零开销。 */
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();

    /** 会话轮次注册表；未注入时不记录轮次（单测与嵌入式用法保持零副作用）。 */
    private volatile TurnRegistry turnRegistry;

    MessageRouter(ProviderManager providerManager, MessageBus bus,
                  SessionManager sessions, ContextBuilder contextBuilder, Config config,
                  ActiveExecutionRegistry activeExecutions) {
        this.providerManager = providerManager;
        this.bus = bus;
        this.sessions = sessions;
        this.contextBuilder = contextBuilder;
        this.config = config;
        this.activeExecutions = activeExecutions;
    }

    /**
     * 专家身份服务的取值入口（晚绑定）。
     *
     * <p>{@code ExpertIdentityService} 由 WebConsoleServer 在运行时晚绑定到
     * {@code AgentRuntime}，而 MessageRouter 在构造时就已存在，因此这里用取值函数
     * 而不是直接持有实例：拿不到就跳过标题快照，不影响消息主流程。</p>
     */
    private volatile java.util.function.Supplier<com.zl.ai.gladosclaw.multiagent.ExpertIdentityService>
            expertIdentityServiceSupplier;

    /** 普通聊天图片 Markdown 的兜底恢复器（FR-08）；按配置懒构建。 */
    private volatile ChatImageMarkdownRecovery imageRecovery;

    private ChatImageMarkdownRecovery imageRecovery() {
        ChatImageMarkdownRecovery recovery = imageRecovery;
        if (recovery == null) {
            synchronized (this) {
                if (imageRecovery == null) {
                    imageRecovery = ChatImageMarkdownRecovery.forConfig(config);
                }
                recovery = imageRecovery;
            }
        }
        return recovery;
    }

    void setExpertIdentityServiceSupplier(
            java.util.function.Supplier<com.zl.ai.gladosclaw.multiagent.ExpertIdentityService> supplier) {
        this.expertIdentityServiceSupplier = supplier;
    }

    /** 注入会话轮次注册表，使每条顶层消息都能记录当前轮次归属。 */
    void setTurnRegistry(TurnRegistry turnRegistry) {
        this.turnRegistry = turnRegistry;
    }

    void setChannelManager(ChannelManager channelManager) {
        this.channelManager = channelManager;
    }

    /**
     * 注入 Hook 调度器。未注入时，{@link #routeUser} 中的 SessionStart/UserPromptSubmit/Stop
     * 切点调用等价于直接放行，零副作用。
     */
    void setHookDispatcher(HookDispatcher hookDispatcher) {
        this.hookDispatcher = hookDispatcher == null ? HookDispatcher.noop() : hookDispatcher;
    }

    // ==================== 主路由入口 ====================

    /**
     * 路由消息到对应的处理逻辑。
     *
     * @param msg 入站消息
     * @return 处理结果
     */
    String route(InboundMessage msg) throws Exception {
        logIncoming(msg);

        if (msg.isCommand()) {
            return routeCommand(msg);
        }

        if ("system".equals(msg.getChannel())) {
            return routeSystem(msg);
        }
        return routeUser(msg);
    }

    // ==================== 指令消息处理 ====================

    /**
     * 路由指令消息（如 /new）。
     */
    String routeCommand(InboundMessage msg) {
        String command = msg.getCommand();

        if (InboundMessage.COMMAND_NEW_SESSION.equals(command)) {
            return handleNewSessionCommand(msg);
        }

        logger.warn("Unknown command received", Map.of("command", command));
        String unknownResponse = "未知指令: /" + command;
        publishReplyIfNeeded(msg, unknownResponse);
        return unknownResponse;
    }

    /**
     * 处理 /new 指令：开启全新会话。
     */
    String handleNewSessionCommand(InboundMessage msg) {
        String newSessionKey = msg.getSessionKey();

        sessions.getOrCreate(newSessionKey);

        logger.info("New session created by /new command", Map.of(
                "new_session_key", newSessionKey,
                "channel", msg.getChannel(),
                "sender_id", logAlias(msg.getChannel(), msg.getSenderId())));

        String response = "✨ 新会话已开启，让我们开始新的对话吧！";
        publishReplyIfNeeded(msg, response);
        return response;
    }

    // ==================== 用户消息处理 ====================

    /**
     * 路由用户消息到 LLM 处理。
     *
     * <p>本方法织入了 3 个 Hook 切点：</p>
     * <ul>
     *   <li><b>SessionStart</b>：当前 sessionKey 是否在本轮处理前已经存在于 {@link SessionManager} 内，
     *       若不存在则视为新会话开始并触发。返回的 {@code additionalContext} 会被追加到会话 summary。</li>
     *   <li><b>UserPromptSubmit</b>：消息被写入 session 之前。DENY 直接回复 reason；
     *       modifyPrompt 改写 {@code msg.content}，后续流程使用改写后的内容。</li>
     *   <li><b>Stop</b>：LLM 生成完整回复后、持久化与出站之前。modifyOutput 可改写最终回复。</li>
     * </ul>
     */
    String routeUser(InboundMessage msg) throws Exception {
        if (!providerManager.isConfigured()) {
            publishReplyIfNeeded(msg, PROVIDER_NOT_CONFIGURED_MSG);
            return PROVIDER_NOT_CONFIGURED_MSG;
        }

        // FR-TM-R04：外部群聊 → 人类共享会话联动（稳定路由 + prompter 记录）
        linkGroupSession(msg);

        String sessionKey = msg.getSessionKey();
        // BOT/cron and other inbound channels never inherit a web session's pack binding.
        try (com.zl.ai.gladosclaw.capability.CapabilityPackScope.Reclaim ignoredPacks =
                     com.zl.ai.gladosclaw.capability.CapabilityPackScope.install(
                             providerManager.getCapabilityPackService().snapshot(sessionKey))) {

        // ---------- SessionStart（首次出现才触发） ----------
        boolean sessionPreexists = sessions.getSessionKeys().contains(sessionKey);
        if (!sessionPreexists) {
            fireSessionStart(sessionKey);
        }

        // ---------- UserPromptSubmit ----------
        String effectiveContent = msg.getContent();
        HookContext promptCtx = HookContext.builder(HookEvent.USER_PROMPT_SUBMIT)
                .sessionKey(sessionKey)
                .prompt(effectiveContent)
                .build();
        HookDecision promptDecision = hookDispatcher.fire(HookEvent.USER_PROMPT_SUBMIT, promptCtx);
        if (promptDecision.isDeny()) {
            String reason = promptDecision.getReason() == null
                    ? "Request blocked by hook"
                    : promptDecision.getReason();
            logger.info("UserPromptSubmit hook denied request", Map.of(
                    "session_key", sessionKey == null ? "" : sessionKey,
                    "reason", reason));
            publishReplyIfNeeded(msg, reason);
            return reason;
        }
        if (promptDecision.getModifiedPrompt() != null) {
            effectiveContent = promptDecision.getModifiedPrompt();
            msg.setContent(effectiveContent);
            logger.info("UserPromptSubmit hook modified prompt", Map.of(
                    "session_key", sessionKey == null ? "" : sessionKey));
        }
        if (promptDecision.getAdditionalContext() != null) {
            appendSessionContext(sessionKey, promptDecision.getAdditionalContext());
        }

        // PreTurn 同步压缩（Codex run_pre_sampling_compact）：必须在 buildContext / addMessage
        // 之前完成，保证本轮采样用的是压缩后的历史，且这条用户消息不会被摘要掉。
        // 外部通道的 StreamEvent.format() 对 COMPACTION 返回空串，因此无需回调即可保持静默。
        compactBeforeTurn(sessionKey, msg, null, null);

        // 入站路径不自行解析专家身份：BOT/cron 等通道会话不绑定专家（§7.2 修订），
        // 专家身份由 Web 主对话入口安装到 ExpertIdentityScope（流式与非流式两条路径
        // 都安装）。这里只把已安装的身份落到本轮执行器上——见下方 applyExpertToolRestriction。
        ContextBuilder.BuiltContext builtContext = buildContext(sessionKey, msg);
        List<Message> messages = builtContext.messages();
        // FR-DR-R04：Lane 2 子代理召回（默认关闭；意图+Lane1 无强命中双条件；超时不阻塞）
        String lane2 = maybeEscalateRecall(effectiveContent, memoryRecallFilter(msg));
        if (lane2 != null && !messages.isEmpty()) {
            Message recallBlock = Message.system(lane2);
            recallBlock.setProvenance("memory-recall-lane2");
            messages.add(messages.size() - 1, recallBlock);
        }
        sessions.addMessage(sessionKey, "user", effectiveContent);
        sessions.save(sessions.getOrCreate(sessionKey));
        snapshotExpertTitleIfAbsent(sessionKey, effectiveContent);

        // 用户纠错检测：识别用户纠正/否定 AI 的消息，触发反思
        detectUserCorrection(effectiveContent, sessionKey);
        providerManager.getCapabilityPackService().learnFromCorrection(sessionKey, effectiveContent,
                msg.getAuthenticatedActor());

        ProviderComponents comps = providerManager.getComponents();
        if (comps != null && comps.feedbackManager != null) {
            comps.feedbackManager.recordMessageExchange(sessionKey);
        }

        boolean usedStreaming = isStreamingChannel(msg);
        // 轮次归属：在 try 外声明，异常路径才能写入真实终态（用户取消 != 执行失败）。
        TurnRegistry turns = this.turnRegistry;
        String turnRootExecutionId = null;
        CancellationToken turnCancellationToken = null;
        // FR-BOT-M04：本轮产出物在 executor 关闭前取走，出站时按通道媒体能力决定是否附带
        List<com.zl.ai.gladosclaw.bus.OutboundAttachment> outboundAttachments = List.of();
        String response;
        try (ProviderExecution execution = providerManager.acquireExecution(msg.getMaintenanceTask(),
                msg.getReasoningSelection(), msg.getSecuritySelection(), msg.getModelSelection(),
                ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)));
             ActiveExecutionRegistry.Registration ignored = activeExecutions.register(sessionKey, execution.executor())) {
            ReActExecutor executor = execution.executor();
            // 分段构成随本轮消息一起注入：执行器需要在拿到实测 usage 后归一化并随消息落盘。
            executor.setContextComposition(builtContext.composition());
            // 生图模型点名（请求级覆盖）：用户在触发器中选择图像模型时随本轮传入
            if (msg.getModelSelection() != null) {
                executor.setPreferredImageModel(msg.getModelSelection().imageModel());
            }
            bindAuthoritativeContext(executor, msg, sessionKey);
            applyExpertToolRestrictionFromScope(executor);
            applyExternalSenderPolicy(executor, msg);
            // FR-TM-R06：会话创建者为 guest 时，应用层 fail-closed 阻止高风险工具
            applyGuestWorkspacePolicy(executor, sessionKey);
            // FR-TM-R03：会话固化的个人 Provider 账号（无则用全局默认；失败可回退）
            String accountKey = resolvePinnedAccountKey(sessionKey, executor);
            turnRootExecutionId = execution.rootExecutionId();
            turnCancellationToken = execution.cancellationToken();
            if (turns != null) turns.begin(sessionKey, turnRootExecutionId);
            try {
                response = ensureNonBlank(
                        executeWithStreamingIfSupported(executor, msg, messages, sessionKey, usedStreaming),
                        DEFAULT_EMPTY_RESPONSE);
            } catch (Exception executionError) {
                if (accountKey != null && !usedStreaming && isAuthError(executionError)
                        && providerAccountFallbackEnabled()) {
                    logger.warn("Personal provider account failed; falling back to global account", Map.of(
                            "session_key", sessionKey == null ? "" : sessionKey));
                    executor.setApiKeyOverride(null);
                    response = ensureNonBlank(
                            executeWithStreamingIfSupported(executor, msg, messages, sessionKey, usedStreaming),
                            DEFAULT_EMPTY_RESPONSE);
                } else {
                    throw executionError;
                }
            } finally {
                executor.setApiKeyOverride(null);
            }

            // ---------- Stop ----------
            HookContext stopCtx = HookContext.builder(HookEvent.STOP)
                    .sessionKey(sessionKey)
                    .prompt(effectiveContent)
                    .toolOutput(response)
                    .build();
            HookDecision stopDecision = hookDispatcher.fire(HookEvent.STOP, stopCtx);
            if (stopDecision.isDeny()) {
                String reason = stopDecision.getReason() == null
                        ? "Response blocked by hook"
                        : stopDecision.getReason();
                logger.info("Stop hook denied response", Map.of(
                        "session_key", sessionKey == null ? "" : sessionKey, "reason", reason));
                response = reason;
            } else if (stopDecision.getModifiedOutput() != null) {
                response = stopDecision.getModifiedOutput();
                logger.info("Stop hook modified response", Map.of(
                        "session_key", sessionKey == null ? "" : sessionKey));
            }

            // KB-06：Stop hook 可能整体替换回答，执行器已追加的引用块会随之丢失。
            // 按执行器暴露的本轮命中来源重新收口；流式正文与引用已在执行阶段发出，
            // 替换后的内容本就不会回放，这里不再向通道重复补发。
            response = reapplyKnowledgeCitations(response, executor.getTurnKnowledgeSources());

            persistAndSummarize(sessionKey, response, executor, execution.components());
            outboundAttachments = executor.drainOutboundAttachments();
            if (turns != null) {
                turns.complete(sessionKey, turnRootExecutionId, TurnRegistry.STATE_COMPLETED);
            }
        } catch (Exception | Error turnFailure) {
            if (turns != null) {
                turns.complete(sessionKey, turnRootExecutionId,
                        turnCancellationToken != null && turnCancellationToken.isCancelled()
                                ? TurnRegistry.STATE_CANCELLED : TurnRegistry.STATE_FAILED);
            }
            throw turnFailure;
        }
        publishReplyIfNeeded(msg, response, outboundAttachments);
        return response;
        }
    }

    /**
     * 触发 SessionStart 事件：新会话首次出现时调用，将 Hook 返回的 additionalContext
     * 追加到 session summary 作为持久化上下文。
     */
    private void fireSessionStart(String sessionKey) {
        HookContext ctx = HookContext.builder(HookEvent.SESSION_START)
                .sessionKey(sessionKey)
                .build();
        HookDecision decision = hookDispatcher.fire(HookEvent.SESSION_START, ctx);
        if (decision.getAdditionalContext() != null) {
            appendSessionContext(sessionKey, decision.getAdditionalContext());
            logger.info("SessionStart hook injected context", Map.of(
                    "session_key", sessionKey == null ? "" : sessionKey));
        }
    }

    /**
     * 将一段 hook 注入的上下文追加到会话 summary。为避免把 summary 撑爆，单次追加内容超过 4KB 会截断。
     */
    private void appendSessionContext(String sessionKey, String additionalContext) {
        if (sessionKey == null || additionalContext == null || additionalContext.isEmpty()) {
            return;
        }
        sessions.getOrCreate(sessionKey); // 确保 session 存在
        String existing = sessions.getSummary(sessionKey);
        String appended = additionalContext.length() > 4096
                ? additionalContext.substring(0, 4096) + "..."
                : additionalContext;
        String merged = (existing == null || existing.isEmpty())
                ? appended
                : existing + "\n\n" + appended;
        sessions.setSummary(sessionKey, merged);
    }

    /**
     * 判断当前消息的目标通道是否支持流式输出。
     */
    boolean isStreamingChannel(InboundMessage msg) {
        if (channelManager == null || "cli".equals(msg.getChannel())) {
            return false;
        }
        Channel channel = channelManager.getChannel(msg.getChannel()).orElse(null);
        return channel != null && channel.supportsStreaming();
    }

    /**
     * 根据目标通道是否支持流式输出，选择对应的 LLM 执行路径。
     *
     * <p>若通道支持流式（如钉钉），则先发送占位消息告知用户正在处理，
     * LLM 完成后通过通道直接发送完整回复，避免重复发送。</p>
     *
     * @param msg           入站消息，用于获取通道名称和 chatId
     * @param messages      已构建好的上下文消息列表
     * @param sessionKey    当前会话 key
     * @param usedStreaming 是否走流式路径
     * @return LLM 生成的完整回复内容
     */
    private String executeWithStreamingIfSupported(ReActExecutor executor, InboundMessage msg,
                                                   List<Message> messages,
                                                   String sessionKey,
                                                   boolean usedStreaming) throws Exception {
        if (!usedStreaming) {
            return executor.execute(messages, sessionKey);
        }

        Channel channel = channelManager.getChannel(msg.getChannel()).orElse(null);
        LLMProvider.StreamCallback streamingCallback = channel.createStreamingCallback(msg.getChatId());

        logger.info("Using streaming output for channel", Map.of("channel", msg.getChannel()));
        return executor.executeStream(messages, sessionKey, streamingCallback);
    }

    /**
     * 外部通道发送者的策略绑定（FR-CH-R05 / FR-BOT-S03）。
     *
     * <p>两条规则叠加，互不替代：</p>
     * <ol>
     *   <li>非 owner 的控制面硬限制——内置、不依赖配置即可生效；</li>
     *   <li>来源通道的专用安全策略——按 {@code accountId > channelId > channelType > 全局}
     *       解析后覆盖审批模式、文件范围与拒绝工具，并随执行快照流向子代理、重试与并发。</li>
     * </ol>
     *
     * <p>通道身份、配对状态与 owner 判定全部来自服务端上下文，
     * 不接受模型工具参数、Prompt 或普通消息文本的覆盖。</p>
     */
    private void applyExternalSenderPolicy(ReActExecutor executor, InboundMessage msg) {
        if (msg == null || executor == null || msg.getChannel() == null
                || "cli".equalsIgnoreCase(msg.getChannel()) || "web".equalsIgnoreCase(msg.getChannel())) return;
        AgentExecutionContext base = executor.getExecutionContext();
        if (base == null) return;

        Map<String, Object> settings = config.getChannels().state(msg.getChannel()).getSettings();
        boolean owner = isChannelOwner(settings, msg.getSenderId());
        com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.Source source =
                new com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.Source(
                        msg.getChannel(), resolveChannelType(msg.getChannel()), resolveAccountId(msg),
                        msg.getSenderId(), owner, isPaired(msg.getChannel(), msg.getSenderId()));
        com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.Resolution resolution =
                com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.resolve(config, source);

        ToolInvocationPolicy policy = base.toolInvocationPolicy();
        Set<String> denied = new HashSet<>(policy.deniedTools());
        if (!owner) denied.addAll(Set.of("cron", "gateway", "sessions_spawn", "sessions_send"));
        if (resolution.overridden()) denied.addAll(resolution.deniedTools());

        ToolInvocationPolicy updated = new ToolInvocationPolicy(
                policy.allowedTools(), denied, policy.networkAllowed(), policy.processAllowed(),
                policy.sandboxPolicy(),
                resolution.overridden() ? resolution.approvalMode() : policy.approvalMode(),
                resolution.overridden() ? resolution.fileAccess() : policy.fileAccess(),
                policy.approvalPolicyVersion(),
                resolution.overridden() ? resolution.policy() : policy.channelSecurity());

        if (!updated.equals(policy)) {
            executor.setExecutionContext(withPolicy(base, updated));
        }
        if (resolution.overridden() || !owner) {
            auditChannelPolicyBinding(msg, source, resolution, owner);
        }
    }

    /** 通道类型：优先取通道契约声明的类型，未注册时退化为通道名。 */
    private String resolveChannelType(String channel) {
        if (channelManager == null) return channel;
        return channelManager.getChannel(channel).map(Channel::channelType).orElse(channel);
    }

    /** 账号维度来自入站元数据（服务端从插件规范化事件中提取），缺失时按默认账号。 */
    private static String resolveAccountId(InboundMessage msg) {
        Map<String, String> metadata = msg.getMetadata();
        if (metadata == null) return "default";
        String accountId = metadata.get("accountId");
        return accountId == null || accountId.isBlank() ? "default" : accountId;
    }

    /** 配对状态来自通道配对存储；存储不可用时按未配对处理（保守）。 */
    private boolean isPaired(String channel, String senderId) {
        if (channelManager == null || senderId == null || senderId.isBlank()) return false;
        try {
            return channelManager.getPairingStore().isApproved(channel, senderId);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 通道策略绑定审计（§9.2）：记录生效模式、命中层级与拒绝工具数量。 */
    private void auditChannelPolicyBinding(InboundMessage msg,
                                           com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.Source source,
                                           com.zl.ai.gladosclaw.security.ChannelSecurityPolicyResolver.Resolution resolution,
                                           boolean owner) {
        Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("channel", msg.getChannel());
        extra.put("channelType", source.channelType());
        extra.put("channel_policy_mode", resolution.policy().getMode().name());
        extra.put("approval_fallback", resolution.policy().getApprovalFallback().name());
        extra.put("policy_source_level", resolution.sourceLevel());
        extra.put("owner", owner);
        extra.put("paired", source.paired());
        extra.put("denied_tools", resolution.deniedTools().size());
        extra.put("decision", resolution.overridden() ? "CHANNEL_POLICY_APPLIED" : "GLOBAL_POLICY");
        AuditLog.event("bot.channelPolicy", "channel:" + msg.getChannel(),
                logAlias(msg.getChannel(), msg.getSenderId()),
                String.valueOf(extra.get("decision")), extra);
    }

    /**
     * 专家工具交集（§11.2）：专家 allowedTools 只能收紧，不能扩大权限。
     * 空白名单 = 不额外收紧；结果随执行快照流向子代理、重试与并发调用。
     */
    static ToolInvocationPolicy expertToolPolicy(AgentExecutionContext base,
                                                 java.util.List<String> expertAllowedTools) {
        var expertTools = new HashSet<>(expertAllowedTools);
        var currentAllowed = base.toolInvocationPolicy().allowedTools();
        // 空 = 不受限：与专家白名单求交；非空 = 双重白名单再求交
        var intersected = currentAllowed.isEmpty()
                ? expertTools
                : new HashSet<>(currentAllowed.stream().filter(expertTools::contains).toList());
        var policy = base.toolInvocationPolicy();
        return new ToolInvocationPolicy(intersected, policy.deniedTools(),
                policy.networkAllowed(), policy.processAllowed(), policy.sandboxPolicy(),
                policy.approvalMode(), policy.fileAccess(), policy.approvalPolicyVersion(),
                policy.channelSecurity());
    }

    /**
     * 把当前线程上已安装的专家身份作用域落到本轮执行器（§11.2 工具交集）。
     *
     * <p>作用域由 Web 主对话入口安装：流式走 {@code processDirectStreamNow}，
     * 非流式走 {@code processDirect}。BOT/cron/子代理路径从不安装作用域，
     * 因此这里对它们是 no-op——通道会话不会因为共用入站实现而意外获得专家身份。</p>
     */
    static void applyExpertToolRestrictionFromScope(ReActExecutor executor) {
        var expertView = com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.current();
        if (expertView == null || !expertView.hasToolRestrictions()) return;
        applyExpertToolRestriction(executor,
                new com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution(
                        expertView, null, null));
    }

    /**
     * 把专家身份约束应用到执行器：工具交集 + 身份快照（供子代理继承）。
     * 由 Web 主对话流式路径（{@code AgentRuntime.processDirectStream}）调用。
     * 入站（非流式/BOT/cron）路径不承载专家身份。
     */
    static void applyExpertToolRestriction(ReActExecutor executor,
                                          com.zl.ai.gladosclaw.multiagent.ExpertIdentityService.Resolution resolution) {
        if (executor == null || resolution == null || !resolution.available()
                || !resolution.view().hasToolRestrictions()) {
            return;
        }
        AgentExecutionContext base = executor.getExecutionContext();
        if (base == null) return;
        ToolInvocationPolicy updated = expertToolPolicy(base, resolution.view().allowedTools());
        executor.setExecutionContext(withPolicy(base, updated));
    }

    /** 复制执行上下文并替换工具策略，其余字段（含取消令牌与执行 id）保持不变。 */
    static AgentExecutionContext withPolicy(AgentExecutionContext base, ToolInvocationPolicy policy) {
        return new AgentExecutionContext(base.provider(), base.providerName(), base.actualModel(),
                base.maxIterations(), base.maxTokens(), base.modelContextWindow(), base.thinkingEnabled(),
                base.temperature(), base.maxParallelToolCalls(), base.tokenUsageStore(), base.hookDispatcher(),
                base.revision(), base.cancellationToken(), policy, base.executionId(),
                base.parentExecutionId(), base.rootExecutionId(), base.actorId(), base.tenantId(),
                base.projectId(), base.sessionId(), base.reasoningProtocol(), base.reasoningLevel(),
                base.reasoningLevels(), base.reasoningDisableValue(), base.teamId(),
                base.definitionName(), base.supportsVision(), base.sessionWorkspace());
    }

    /** FR-CH-R05：ownerIds / ownerId 判定（供审计与测试复用）。 */
    static boolean isChannelOwner(Map<String, Object> settings, String senderId) {
        return stringList(settings.get("ownerIds")).contains(senderId)
                || Objects.equals(senderId, String.valueOf(settings.getOrDefault("ownerId", "")));
    }

    /**
     * FR-TM-R06：guest 工作区策略落地。
     *
     * <p>按会话创建者解析策略：restricted（guest / 未知用户）时禁止高风险工具
     * （进程执行、共享工作区写入），并明确记录能力限制——强隔离未实现前不伪装。</p>
     */
    void applyGuestWorkspacePolicy(ReActExecutor executor, String sessionKey) {
        if (executor == null || teamSessionStore == null
                || config.getTeam() == null || !config.getTeam().isEnabled()) {
            return;
        }
        var ownership = teamSessionStore.get(sessionKey);
        if (ownership == null) return;
        TeamWorkspacePolicy.Policy policy = TeamWorkspacePolicy.resolve(config, ownership.creator);
        if (!policy.restricted()) return;
        AgentExecutionContext base = executor.getExecutionContext();
        if (base == null) return;

        Set<String> denied = new HashSet<>(base.toolInvocationPolicy().deniedTools());
        denied.addAll(policy.deniedTools());
        ToolInvocationPolicy restricted = new ToolInvocationPolicy(
                base.toolInvocationPolicy().allowedTools(), denied,
                base.toolInvocationPolicy().networkAllowed(), base.toolInvocationPolicy().processAllowed(),
                base.toolInvocationPolicy().sandboxPolicy(), base.toolInvocationPolicy().approvalMode(),
                base.toolInvocationPolicy().approvalPolicyVersion());
        executor.setExecutionContext(new AgentExecutionContext(base.provider(), base.providerName(),
                base.actualModel(), base.maxIterations(), base.maxTokens(), base.modelContextWindow(),
                base.thinkingEnabled(), base.temperature(), base.maxParallelToolCalls(), base.tokenUsageStore(),
                base.hookDispatcher(), base.revision(), base.cancellationToken(), restricted,
                base.executionId(), base.parentExecutionId(), base.rootExecutionId(), base.actorId(),
                base.tenantId(), base.projectId(), base.sessionId(), base.reasoningProtocol(), base.reasoningLevel(),
                base.reasoningLevels(), base.reasoningDisableValue(), base.teamId(),
                base.definitionName(), base.supportsVision(), base.sessionWorkspace()));
        // 明确告知能力限制（不伪装成已隔离）
        try {
            com.zl.ai.gladosclaw.security.AuditLog.event("team.guestWorkspacePolicy", ownership.creator,
                    sessionKey, "restricted:" + String.join(",", policy.deniedTools()));
        } catch (RuntimeException ignored) {
            // 审计失败不影响请求
        }
        logger.info("Guest workspace policy applied (application-layer fail-closed)", Map.of(
                "session_key", sessionKey,
                "creator", ownership.creator,
                "private_workspace", policy.privateWorkspace(),
                "denied_tools", policy.deniedTools().toString()));
    }

    /**
     * FR-CH-R05：非 owner 外部渠道发送者的控制面硬限制。
     * 内置硬规则，不依赖配置即可生效；在普通/流式、子代理派生（child 继承 policy）、
     * Provider 切换与并发请求下均随 AgentExecutionContext 快照生效，不会丢失。
     */
    static AgentExecutionContext restrictedForExternalSender(AgentExecutionContext base) {
        Set<String> denied = new HashSet<>(base.toolInvocationPolicy().deniedTools());
        denied.addAll(Set.of("cron", "gateway", "sessions_spawn", "sessions_send"));
        ToolInvocationPolicy restricted = new ToolInvocationPolicy(
                base.toolInvocationPolicy().allowedTools(), denied,
                base.toolInvocationPolicy().networkAllowed(), base.toolInvocationPolicy().processAllowed(),
                base.toolInvocationPolicy().sandboxPolicy(), base.toolInvocationPolicy().approvalMode(),
                base.toolInvocationPolicy().fileAccess(),
                base.toolInvocationPolicy().approvalPolicyVersion(),
                base.toolInvocationPolicy().channelSecurity());
        return withPolicy(base, restricted);
    }

    private void bindAuthoritativeContext(ReActExecutor executor, InboundMessage msg, String sessionKey) {
        AgentExecutionContext base = executor.getExecutionContext();
        if (base == null) return;
        String actor = msg.getAuthenticatedActor();
        if (actor == null || actor.isBlank()) {
            actor = "cli".equalsIgnoreCase(msg.getChannel())
                    ? "local:default"
                    : (msg.getChannel() == null ? "unknown" : msg.getChannel()) + ":"
                    + (msg.getSenderId() == null ? "unknown" : msg.getSenderId());
        }
        com.zl.ai.gladosclaw.session.Session session = sessions.getOrCreate(sessionKey);
        String sessionWorkspace = session.getMetadata() == null ? null : session.getMetadata().getWorkspacePath();
        executor.setExecutionContext(
                base.withAuthority(actor, base.tenantId(), base.projectId(), sessionKey, sessionWorkspace));
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Collection<?> collection)) return List.of();
        return collection.stream().filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(String::valueOf).toList();
    }

    /**
     * 将回复发布到出站队列，使 ChannelManager 能将消息路由到对应通道。
     * 仅对来自外部通道的消息发布（跳过 CLI 直接调用）。
     */
    private void publishReplyIfNeeded(InboundMessage msg, String response) {
        publishReplyIfNeeded(msg, response, List.of());
    }

    /**
     * 带媒体附件的回复发布（FR-BOT-M04）。
     *
     * <p>附件只在目标通道<b>确实声明了媒体能力</b>时附带：Web 控制台与 CLI 沿用原有
     * 消息路径与回放格式，不因为支持插件 BOT 而改变；未实现能力协商的旧通道
     * 默认只有文本能力，因此也不会被挂上附件。</p>
     */
    private void publishReplyIfNeeded(InboundMessage msg, String response,
                                      List<com.zl.ai.gladosclaw.bus.OutboundAttachment> attachments) {
        String channel = msg.getChannel();
        if ("cli".equals(channel)) {
            return;
        }
        OutboundMessage outbound = new OutboundMessage(channel, msg.getChatId(), response);
        outbound.setSessionKey(msg.getSessionKey());
        if (attachments != null && !attachments.isEmpty() && channelSupportsMedia(channel)) {
            outbound.setAttachments(attachments);
        }
        bus.publishOutbound(outbound);
    }

    /**
     * 目标通道是否具备媒体外发能力。
     *
     * <p>Web 显式排除：控制台消息走自己的渲染路径，出站附件对它没有意义，
     * 排除后也能避免对未注册的 "web" 通道做能力协商。</p>
     */
    private boolean channelSupportsMedia(String channel) {
        if (channelManager == null || channel == null || "web".equalsIgnoreCase(channel)) return false;
        Channel target = channelManager.getChannel(channel).orElse(null);
        return target != null && target.capabilities().supportsMedia();
    }

    // ==================== 系统消息处理 ====================

    /**
     * 路由系统消息到 LLM 处理。
     */
    String routeSystem(InboundMessage msg) throws Exception {
        String[] origin = parseOrigin(msg.getChatId());
        String originChannel = origin[0];
        String originChatId = origin[1];
        logger.info("Processing system message", Map.of(
                "sender_id", logAlias(originChannel, msg.getSenderId()),
                "chat_id", logAlias(originChannel, originChatId)));
        // 优先使用调用方显式指定的会话键（如 cron-{id} / heartbeat:default）；
        // 未指定时回退到 originChannel:originChatId（兼容 subagent 完成通知等内嵌来源的会话）
        String sessionKey = msg.hasExplicitSessionKey()
                ? msg.getSessionKey()
                : (originChannel + ":" + originChatId);
        boolean continuation = msg.getMetadata() != null
                && "true".equalsIgnoreCase(msg.getMetadata().get("continuation"));
        String userMessage = continuation
                ? "[System continuation: 后台子代理已结束，请基于任务结果继续本轮主对话。] " + msg.getContent()
                : "[System: " + msg.getSenderId() + "] " + msg.getContent();

        InboundMessage syntheticMessage =
                new InboundMessage(originChannel, msg.getSenderId(), originChatId, userMessage);
        if (msg.getMetadata() != null && !msg.getMetadata().isEmpty()) {
            // Preserve whether this is child output or a runtime settlement notice;
            // downstream transcript/activity projections must not credit notices to the child.
            syntheticMessage.setMetadata(msg.getMetadata());
        }
        ContextBuilder.BuiltContext builtContext = buildContext(sessionKey, syntheticMessage);
        List<Message> messages = builtContext.messages();
        sessions.addMessage(sessionKey, "user", userMessage);
        sessions.save(sessions.getOrCreate(sessionKey));

        String response;
        try (ProviderExecution execution = providerManager.acquireExecution(null, null, null, null,
                ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)));
             ActiveExecutionRegistry.Registration ignored = activeExecutions.register(sessionKey, execution.executor())) {
            ReActExecutor executor = execution.executor();
            executor.setContextComposition(builtContext.composition());
            response = ensureNonBlank(
                    executor.execute(messages, sessionKey), "Background task completed.");
            persistAndSummarize(sessionKey, response, executor, execution.components());
        }

        bus.publishOutbound(new OutboundMessage(originChannel, originChatId, response));
        return response;
    }

    // ==================== 上下文与会话辅助 ====================

    /**
     * PreTurn 同步压缩：在 {@code buildContext} 与 {@code addMessage} 之前阻塞本轮 turn。
     *
     * <p>对齐 Codex 的 {@code run_pre_sampling_compact}：压缩与采样串行，且发生在记录
     * 新用户输入之前，因此触发压缩的这条消息不可能被摘要掉。失败一律降级为"用原历史
     * 继续本轮"，只有上下文已逼近硬窗口且压缩失败时才抛出可读错误。</p>
     *
     * @return 压缩结果；未启用/未达阈值/被跳过时返回 {@code null}
     */
    SessionSummarizer.CompactionResult compactBeforeTurn(String sessionKey, InboundMessage msg,
            LLMProvider.StreamCallback callback, CancellationToken cancellationToken) {
        return compactBeforeTurn(sessionKey, msg, callback, cancellationToken, null);
    }

    SessionSummarizer.CompactionResult compactBeforeTurn(String sessionKey, InboundMessage msg,
            LLMProvider.StreamCallback callback, CancellationToken cancellationToken,
            ModelSelection modelSelection) {
        if (!config.getAgent().isCompressionEnabled() || !config.getAgent().isSyncCompression()) return null;
        if (sessionKey == null || !sessions.getSessionKeys().contains(sessionKey)) return null;
        // 后台维护轮（记忆整理等）不阻塞主链路，也不与用户轮争抢会话写锁。
        if (msg != null && msg.getMaintenanceTask() != null && !msg.getMaintenanceTask().isBlank()) return null;
        ProviderManager.CompactionContext owned = modelSelection == null
                ? null : providerManager.acquireCompactionContext(modelSelection);
        SessionSummarizer summarizer = owned == null
                ? providerManager.getSummarizer() : owned.summarizer();
        if (summarizer == null) return null;
        try {
            SessionSummarizer.CompactionProbe probe = summarizer.probe(
                    sessionKey, SessionSummarizer.Trigger.PRE_TURN);
            if (!probe.shouldCompact()) {
                logger.debug("PreTurn compaction not needed", Map.of(
                        "session_key", sessionKey, "tokens", probe.tokens(), "threshold", probe.threshold()));
                return null;
            }

        Map<String, Object> startMeta = new LinkedHashMap<>();
        startMeta.put("stage", "PRE_TURN");
        startMeta.put("tokens", probe.tokens());
        startMeta.put("contextWindow", probe.contextWindow());
        startMeta.put("threshold", probe.threshold());
        startMeta.put("beforeMessages", probe.messages());
        emitCompaction(callback, StreamEvent.compaction("STARTED",
                String.format("正在压缩上下文（%s / %s tokens），本轮回复稍后开始…",
                        formatTokens(probe.tokens()), formatTokens(probe.contextWindow())),
                startMeta));

        SessionSummarizer.CompactionResult result;
        long startedAt = System.currentTimeMillis();
        try {
            result = summarizer.compactBlocking(sessionKey,
                    SessionSummarizer.Trigger.PRE_TURN, cancellationToken);
        } catch (RuntimeException failure) {
            result = SessionSummarizer.CompactionResult.failed("FAILED",
                    failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(),
                    probe.tokens(), probe.messages(), startedAt);
        }

        String phase = result.applied() ? "COMPLETED"
                : ("NOT_NEEDED".equals(result.reason()) || "EMPTY_HISTORY".equals(result.reason()))
                    ? "SKIPPED" : "FAILED";
        String label = switch (phase) {
            case "COMPLETED" -> String.format("上下文已压缩：%s → %s tokens，保留 %d 条最近消息（耗时 %.1fs），正在继续本轮…",
                    formatTokens(result.beforeTokens()), formatTokens(result.afterTokens()),
                    result.afterMessages(), result.durationMs() / 1000.0);
            case "SKIPPED" -> "上下文无需压缩，已继续本轮";
            default -> "上下文压缩失败，本轮继续使用原历史：" + (result.errorMessage() == null
                    ? result.reason() : result.errorMessage());
        };
        Map<String, Object> endMeta = new LinkedHashMap<>();
        endMeta.put("stage", "PRE_TURN");
        endMeta.put("beforeTokens", result.beforeTokens());
        endMeta.put("afterTokens", result.afterTokens());
        endMeta.put("beforeMessages", result.beforeMessages());
        endMeta.put("afterMessages", result.afterMessages());
        endMeta.put("keptMessages", result.afterMessages());
        endMeta.put("durationMs", result.durationMs());
        endMeta.put("reason", result.reason());
        endMeta.put("message", result.errorMessage() == null ? "" : result.errorMessage());
        emitCompaction(callback, StreamEvent.compaction(phase, label, endMeta));

        logger.info("PreTurn compaction finished", Map.of(
                "session_key", sessionKey,
                "phase", phase,
                "reason", result.reason(),
                "before_tokens", result.beforeTokens(),
                "after_tokens", result.afterTokens(),
                "duration_ms", result.durationMs()));

        // 压缩失败且上下文已逼近硬窗口：不要把必然 400 的请求发给 Provider。
        if (!result.applied() && !"SKIPPED".equals(phase)
                && probe.tokens() > (long) probe.contextWindow() * 95 / 100) {
            throw new IllegalStateException(String.format(
                    "上下文已接近模型窗口上限（%s / %s tokens），自动压缩失败，已停止本轮请求以避免服务端报错。原因：%s",
                    formatTokens(probe.tokens()), formatTokens(probe.contextWindow()),
                    result.errorMessage() == null ? result.reason() : result.errorMessage()));
        }
            return result;
        } finally {
            if (owned != null) owned.close();
        }
    }

    private static String formatTokens(int tokens) {
        return tokens >= 10_000 ? String.format(Locale.ROOT, "%.1fk", tokens / 1000.0)
                : Integer.toString(tokens);
    }

    private static void emitCompaction(LLMProvider.StreamCallback callback, StreamEvent event) {
        if (callback instanceof LLMProvider.EnhancedStreamCallback enhanced) enhanced.onEvent(event);
    }

    /**
     * 构建上下文消息列表。
     */
    ContextBuilder.BuiltContext buildContext(String sessionKey, InboundMessage msg) {
        return buildContext(sessionKey, msg, null);
    }

    ContextBuilder.BuiltContext buildContext(String sessionKey, InboundMessage msg, ModelSelection modelSelection) {
        return contextBuilder.buildMessagesWithComposition(
                chatHistoryForContext(sessionKey),
                sessions.getSummary(sessionKey),
                msg.getContent(), null, msg.getChannel(), msg.getChatId(), sessionKey,
                shouldAliasSessionIdentifiers(msg),
                memoryRecallFilter(msg),
                ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)),
                modelSelection == null ? null : providerManager.resolveContextWindowFor(modelSelection),
                modelSelection == null ? null : providerManager.resolveMaxOutputTokensFor(modelSelection));
    }

    /**
     * 构建带图片的上下文（多模态）。
     */
    ContextBuilder.BuiltContext buildContextWithImages(String sessionKey, InboundMessage msg, List<String> images) {
        return buildContextWithImages(sessionKey, msg, images, null);
    }

    ContextBuilder.BuiltContext buildContextWithImages(String sessionKey, InboundMessage msg, List<String> images,
                                                       ModelSelection modelSelection) {
        return contextBuilder.buildMessagesWithComposition(
                chatHistoryForContext(sessionKey),
                sessions.getSummary(sessionKey),
                msg.getContent(), images, msg.getChannel(), msg.getChatId(), sessionKey,
                shouldAliasSessionIdentifiers(msg),
                memoryRecallFilter(msg),
                ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)),
                modelSelection == null ? null : providerManager.resolveContextWindowFor(modelSelection),
                modelSelection == null ? null : providerManager.resolveMaxOutputTokensFor(modelSelection));
    }

    ContextBuilder.BuiltContext buildRetryContext(String sessionKey, InboundMessage msg, List<String> images,
                                                  String userId) {
        List<Message> history = new java.util.ArrayList<>();
        for (Message item : chatHistoryForContext(sessionKey)) {
            if (userId.equals(item.getMessageId())) break;
            history.add(item);
        }
        return contextBuilder.buildMessagesWithComposition(history, sessions.getSummary(sessionKey),
                msg.getContent(), images, msg.getChannel(), msg.getChatId(), sessionKey,
                shouldAliasSessionIdentifiers(msg), memoryRecallFilter(msg),
                ConversationWorkspaceResolver.resolve(config, sessions.getOrCreate(sessionKey)));
    }

    /**
     * 团队隔离时的记忆召回可见性过滤（验收报告 §4.1 P0）。
     *
     * <p>无认证身份（CLI/系统/后台）、团队未启用或归属存储缺失时返回 {@code null}
     * （保持历史全量行为）；隔离生效但身份不可解析、或判定过程异常时 fail closed
     * （注入空记忆，绝不退化成全量）。</p>
     */
    private com.zl.ai.gladosclaw.memory.MemoryRecallFilter memoryRecallFilter(InboundMessage msg) {
        if (teamSessionStore == null) return null;
        String actor = msg == null ? null : msg.getAuthenticatedActor();
        if (actor == null || actor.isBlank()) return null;
        try {
            com.zl.ai.gladosclaw.web.MemoryActorScope scope =
                    com.zl.ai.gladosclaw.web.MemoryActorScope.of(config, teamSessionStore, actor);
            if (!scope.enforced()) return null;
            return new com.zl.ai.gladosclaw.memory.MemoryRecallFilter(
                    scope.failClosed(), scope.visibility(), scope::canSeeSession);
        } catch (RuntimeException e) {
            // 身份解析/归属判定异常不阻塞回复：fail closed（注入空记忆）
            logger.warn("Memory recall actor scope unavailable; injecting no memory", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return new com.zl.ai.gladosclaw.memory.MemoryRecallFilter(true, entry -> false, key -> false);
        }
    }

    /**
     * 供聊天 LLM 使用的历史（需求 §14 FR-12.3：执行上下文隔离）。
     *
     * <p>AI 生图模式写入的消息与其提示词/图片<b>不得</b>自动注入普通聊天请求：
     * 聊天与生图共用同一条历史时间线仅用于展示、归档与权限判定。跨模式引用必须由
     * 用户在生图模式里显式选择具体图片/文本，系统不做隐式拼接。</p>
     */
    List<Message> chatHistoryForContext(String sessionKey) {
        return sessions.getHistory(sessionKey).stream()
                .filter(message -> !isImageModeMessage(message))
                .toList();
    }

    /** 是否属于 AI 生图模式的消息（旧会话无该字段，按聊天消息处理）。 */
    private static boolean isImageModeMessage(Message message) {
        String mode = message.getMode();
        return Message.MODE_IMAGE.equals(mode) || Message.MODE_IMAGE_EDIT.equals(mode);
    }

    /**
     * FR-TM-R04：外部群聊 → 人类共享会话联动。
     *
     * <p>渠道设置（可选）：</p>
     * <pre>
     * groupSessionMap: { "&lt;chatId&gt;": { "sessionKey": "web:team-x", "defaultOwner": "alice" } }
     * senderUserMap:   { "&lt;senderId&gt;": "alice" }
     * </pre>
     * <ul>
     *   <li>命中映射的群消息：稳定路由到配置的共享会话（同一群永远同一会话，跨群隔离）；</li>
     *   <li>senderId 映射到启用团队用户时：记录 prompter；未知/未映射 sender
     *       不得继承任何用户身份（不写 prompter）；</li>
     *   <li>defaultOwner 仅在共享会话首次建立时应用，不覆盖人工指派；</li>
     *   <li>DM 不走映射（仍走 pairing）；presence 仅代表 Web 在线状态。</li>
     * </ul>
     */
    private void linkGroupSession(InboundMessage msg) {
        if (teamSessionStore == null || config.getTeam() == null || !config.getTeam().isEnabled()) return;
        if (msg == null || msg.getChannel() == null || msg.getChatId() == null) return;
        Map<String, Object> settings = config.getChannels().state(msg.getChannel()).getSettings();
        if (!(settings.get("groupSessionMap") instanceof Map<?, ?> map)) return;
        if (!(map.get(msg.getChatId()) instanceof Map<?, ?> link)) return;

        String mappedKey = textValue(link.get("sessionKey"));
        if (mappedKey.isBlank()) return;
        msg.setSessionKey(mappedKey);

        // senderId → 团队用户映射（精确匹配，不信任可伪造的显示名）
        String username = null;
        if (settings.get("senderUserMap") instanceof Map<?, ?> users) {
            username = textValue(users.get(msg.getSenderId()));
        }
        var team = config.getTeam();
        if (username == null || username.isBlank()
                || team.getUser(username) == null || !team.getUser(username).isEnabled()) {
            logger.info("Group message from unmapped sender; no user identity inherited", Map.of(
                    "channel", msg.getChannel(),
                    "chat_id", logAlias(msg.getChannel(), msg.getChatId())));
            return;
        }

        msg.setAuthenticatedActor(username);

        boolean firstEstablish = teamSessionStore.get(mappedKey) == null;
        teamSessionStore.ensure(mappedKey, username);
        teamSessionStore.recordPrompter(mappedKey, username);
        if (firstEstablish) {
            String defaultOwner = textValue(link.get("defaultOwner"));
            if (!defaultOwner.isBlank() && team.getUser(defaultOwner) != null) {
                teamSessionStore.assign(mappedKey, defaultOwner, username, team);
            }
        }
        logger.info("Group message linked to shared session", Map.of(
                "channel", msg.getChannel(),
                "chat_id", logAlias(msg.getChannel(), msg.getChatId()),
                "session_key", mappedKey,
                "prompter", username));
    }

    private static String textValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** Lane 2 召回服务（懒创建；默认关闭时 maybeEscalate 直接返回 null）。 */
    private volatile com.zl.ai.gladosclaw.memory.RecallEscalationService recallEscalation;

    /** FR-TM-R03：每人 Provider 账号存储（懒创建）。 */
    private volatile com.zl.ai.gladosclaw.team.ProviderAccountStore providerAccountStore;

    /**
     * FR-TM-R03：解析会话固化账号的 API key。
     * 无固化账号 / 账号禁用 / 解析失败时返回 null（使用全局默认账号）。
     */
    private String resolvePinnedAccountKey(String sessionKey, ReActExecutor executor) {
        try {
            if (teamSessionStore == null || !config.getTeam().isEnabled()) return null;
            var ownership = teamSessionStore.get(sessionKey);
            if (ownership == null || ownership.providerAccountId == null
                    || ownership.providerAccountId.isBlank()) {
                return null;
            }
            if (providerAccountStore == null) {
                synchronized (this) {
                    if (providerAccountStore == null) {
                        providerAccountStore = new com.zl.ai.gladosclaw.team.ProviderAccountStore(
                                config.getWorkspacePath());
                    }
                }
            }
            var account = providerAccountStore.find(ownership.creator, ownership.providerAccountId);
            String key = providerAccountStore.resolveKey(account);
            if (key != null) {
                logger.info("Using personal provider account for session", Map.of(
                        "session_key", sessionKey,
                        "account_id", ownership.providerAccountId));
                executor.setApiKeyOverride(key);
            }
            return key;
        } catch (Exception e) {
            logger.warn("Failed to resolve pinned provider account; using global default", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    /** 个人账号认证失败是否回退全局账号（默认开启）。 */
    private boolean providerAccountFallbackEnabled() {
        return config.getTeam() == null || config.getTeam().isProviderAccountFallback();
    }

    /** 判定是否为认证类错误（401/403/Unauthorized）。 */
    static boolean isAuthError(Throwable error) {
        if (error == null || error.getMessage() == null) return false;
        String message = error.getMessage().toLowerCase();
        return message.contains("401") || message.contains("403") || message.contains("unauthorized");
    }

    private String maybeEscalateRecall(String content, com.zl.ai.gladosclaw.memory.MemoryRecallFilter filter) {
        try {
            ProviderComponents comps = providerManager.getComponents();
            if (comps == null || comps.provider == null) return null;
            if (recallEscalation == null) {
                synchronized (this) {
                    if (recallEscalation == null) {
                        recallEscalation = new com.zl.ai.gladosclaw.memory.RecallEscalationService(
                                contextBuilder.getMemoryStore(), sessions, comps.provider,
                                () -> config.getAgent().getModel(),
                                config.getDreaming().getLane2());
                    }
                }
            }
            return recallEscalation.maybeEscalate(content, filter);
        } catch (Exception e) {
            logger.warn("Lane 2 escalation skipped", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null; // 失败绝不阻塞回复
        }
    }

    /**
     * FR-CH-R02：外部渠道在 contextVisibility=minimal（默认）时，
     * 系统提示词中的会话标识使用不可逆别名；full 显式放行；web/cli 不裁剪。
     */
    private boolean shouldAliasSessionIdentifiers(InboundMessage msg) {
        if (msg == null || msg.getChannel() == null) return false;
        if ("cli".equalsIgnoreCase(msg.getChannel()) || "web".equalsIgnoreCase(msg.getChannel())) return false;
        return ChannelContextRedactor.isMinimal(
                ChannelContextRedactor.resolve(config.getChannels().state(msg.getChannel()).getSettings()));
    }

    /**
     * 持久化单次 LLM 调用的用量快照。
     *
     * <p>上下文窗口取本轮执行器实际路由到的模型上限；只有执行器没记录时才退回主模型窗口。
     * 统一查主模型会让"选了 A 模型、但消息显示 B 模型窗口"的历史对不上号，
     * 明细面板要拿它当分母，所以必须按轮次取。</p>
     */
    private Message.TokenUsage tokenUsageSnapshot(ReActExecutor executor, LLMResponse.UsageInfo usage) {
        Integer routedWindow = executor.getModelContextWindow();
        String routedSource = executor.getContextWindowSource();
        ContextWindowInfo fallbackWindow = providerManager.getModelContextWindowInfo();
        boolean hasRoutedWindow = routedWindow != null && routedWindow > 0;
        Message.TokenUsage tokenUsage = new Message.TokenUsage(
                usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens(),
                hasRoutedWindow ? routedWindow : fallbackWindow.tokens());
        tokenUsage.setContextWindowSource(hasRoutedWindow && routedSource != null && !routedSource.isBlank()
                ? routedSource : fallbackWindow.source().wireValue());
        tokenUsage.setCachedTokens(usage.getCachedTokens());
        // 构成逐条持久化：分段只在请求期可得，不落盘的话刷新后就只剩总量。
        List<Message.TokenUsage.ContextSegment> segments = executor.getLastContextSegments();
        if (segments != null && !segments.isEmpty()) {
            tokenUsage.setContextSegments(segments);
            tokenUsage.setContextSegmentsSource(executor.getLastContextSegmentsSource());
        }
        return tokenUsage;
    }

    /**
     * 保存助手回复并按需触发会话摘要。
     */
    void persistAndSummarize(String sessionKey, String response, ReActExecutor executor,
                             ProviderComponents comps) {
        persistAndSummarize(sessionKey, response, executor, comps, null);
    }

    /**
     * 持久化本轮回复；{@code continuationOf} 非空时表示这是"继续生成"，
     * 结果必须追加到指定的部分消息上，而不是新增第二条 assistant 消息（需求 §7.5/§11.3）。
     *
     * @param continuationOf 目标部分消息的 messageId；null 表示普通轮次
     */
    void persistAndSummarize(String sessionKey, String response, ReActExecutor executor,
                             ProviderComponents comps, String continuationOf) {
        persistAndSummarize(sessionKey, response, executor, comps, continuationOf, null);
    }

    void persistAndSummarize(String sessionKey, String response, ReActExecutor executor,
                             ProviderComponents comps, String continuationOf, String retryOf) {
        if (continuationOf != null) {
            appendContinuation(sessionKey, response, executor, comps, continuationOf);
            return;
        }
        // 需求 FR-08：普通聊天文本中的图片 Markdown 做一次兜底恢复——受信主机的
        // 外链下载落盘为工作空间资产，其余保持原样。这只是兼容性兜底，不是主生图实现。
        ChatImageMarkdownRecovery.Result imageRecoveryResult =
                imageRecovery().recover(response, executor.getActorId());
        response = imageRecoveryResult.content();

        Message assistantMsg = new Message("assistant", response);
        assistantMsg.setModelInfo(executor.getModelInfo());
        attachExpertSnapshot(assistantMsg);

        // 从 ReActExecutor 获取最近一次 LLM 调用的 Token 消耗，附加到消息上
        if (executor.getLastUsage() != null) {
            assistantMsg.setTokenUsage(tokenUsageSnapshot(executor, executor.getLastUsage()));
        }

        // 存储思考过程内容（用于历史回放）
        String thinkingContent = executor.getLastThinkingContent();
        if (thinkingContent != null && !thinkingContent.isEmpty()) {
            assistantMsg.setThinkingContent(thinkingContent);
        }

        // 生图产出：挂工作空间相对引用到最终 assistant 消息上持久化，图片本体留在
        // workspace/uploads/generated-images/。历史 JSON 不再随图片数量膨胀，回看时
        // 浏览器经 /api/files 读取（同一套路径白名单与归属授权）。
        com.zl.ai.gladosclaw.tools.GeneratedImageAttachments.attach(
                assistantMsg, executor.takeTurnGeneratedImages());
        com.zl.ai.gladosclaw.tools.GeneratedVideoAttachments.attach(
                assistantMsg, executor.takeTurnGeneratedVideos());

        assistantMsg.setStreamStatus(Message.STREAM_STATUS_COMPLETED);
        if (retryOf != null) assistantMsg.setMessageId(retryOf);
        sessions.addFullMessage(sessionKey, assistantMsg);
        sessions.save(sessions.getOrCreate(sessionKey));
        if (config.getAgent().isCompressionEnabled() && !config.getAgent().isSyncCompression()
                && comps != null) {
            // async 回退模式保留轮次后压缩。
            // sync 模式统一在 PreTurn 压缩，这里跳过，避免两条路径争抢会话写锁。
            comps.summarizer.maybeSummarize(sessionKey);
        }

        // 触发用户画像更新（异步执行，不阻塞主流程）
        triggerUserProfileUpdate(sessionKey);
    }

    /**
     * 把"继续生成"的结果追加到原部分消息上（需求 §7.5/§7.7/§10.5）。
     *
     * <p>只更新同一条 assistant 消息：追加去重后的正文与思考内容，状态回到
     * {@code completed}，并递增 continuationAttempt。绝不新增第二条消息，避免
     * 历史里出现"伪完整"的重复回复。</p>
     */
    private void appendContinuation(String sessionKey, String response, ReActExecutor executor,
                                    ProviderComponents comps, String continuationOf) {
        com.zl.ai.gladosclaw.session.Session session = sessions.getOrCreate(sessionKey);
        Message target = session.getMessages().stream()
                .filter(message -> continuationOf.equals(message.getMessageId()))
                .findFirst()
                .orElse(null);
        if (target == null) {
            throw new IllegalStateException("部分消息不存在或已被新的会话内容覆盖");
        }
        String previous = target.getContent() == null ? "" : target.getContent();
        // 需求 §7.7：仅做有限边界去重，找不到可靠重叠时不强行删除内容
        ContinuationMerge.Result mergeResult = ContinuationMerge.apply(target, response,
                executor.getLastThinkingContent(), ReActExecutor::contentHash);
        // 续写期间新产出的图片/附件挂到同一条消息上，保持"一次回复一条消息"的历史结构
        com.zl.ai.gladosclaw.tools.GeneratedImageAttachments.attach(
                target, executor.takeTurnGeneratedImages());
        com.zl.ai.gladosclaw.tools.GeneratedVideoAttachments.attach(
                target, executor.takeTurnGeneratedVideos());

        LLMResponse.UsageInfo usage = executor.getLastUsage();
        if (usage != null) {
            target.setTokenUsage(tokenUsageSnapshot(executor, usage));
        }

        session.replaceMessage(continuationOf, target);
        sessions.save(session);
        if (config.getAgent().isCompressionEnabled() && !config.getAgent().isSyncCompression()
                && comps != null) {
            comps.summarizer.maybeSummarize(sessionKey);
        }
        triggerUserProfileUpdate(sessionKey);
        logger.info("Stream continuation appended", Map.of(
                "session", sessionKey,
                "message_id", continuationOf,
                "dedup_applied", mergeResult.dedupApplied(),
                "stripped_chars", mergeResult.strippedChars(),
                "continuation_attempt", mergeResult.attempt()));
    }

    /**
     * 专家会话首条用户消息固化标题快照（验收 §3 P1）。
     *
     * <p>只写一次：用户改名后不被覆盖；专家改名也不改写历史标题。</p>
     */
    private void snapshotExpertTitleIfAbsent(String sessionKey, String content) {
        var service = expertIdentityServiceSupplier == null ? null : expertIdentityServiceSupplier.get();
        if (service == null) return;
        try {
            service.snapshotTitleIfAbsent(sessionKey, content);
        } catch (RuntimeException e) {
            logger.warn("Failed to snapshot expert session title", Map.of(
                    "session", String.valueOf(sessionKey),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * 给本轮 assistant 消息挂上专家身份快照（验收 §3 P1）。
     *
     * <p>会话元数据只记录"绑定时"的版本，无法回答"这一轮用的哪一版 Prompt"。
     * 逐轮快照让改了专家配置之后旧轮次仍保留原版本、新轮次记录新版本，
     * 多次切换专家也可追溯。普通助手消息不挂（{@code expert} 保持 null）。</p>
     */
    private static void attachExpertSnapshot(Message assistantMsg) {
        var expertView = com.zl.ai.gladosclaw.agent.context.ExpertIdentityScope.current();
        if (expertView == null) return;
        Message.ExpertSnapshot snapshot = new Message.ExpertSnapshot();
        snapshot.setExpertId(expertView.expertId());
        snapshot.setConfigVersion(expertView.configVersion());
        snapshot.setModel(expertView.model());
        snapshot.setProvider(expertView.provider());
        snapshot.setAllowedTools(expertView.allowedTools() == null
                ? List.of() : List.copyOf(expertView.allowedTools()));
        assistantMsg.setExpert(snapshot);
    }

    /**
     * 触发用户画像更新。
     * 
     * 在后台线程中异步执行，避免阻塞主对话流程。
     * 
     * @param sessionKey 会话标识符
     */
    private void triggerUserProfileUpdate(String sessionKey) {
        try {
            // 从 AgentRuntime 获取 UserProfileManager
            // 注意：这里需要通过某种方式访问 AgentRuntime 实例
            // 由于 MessageRouter 是包私有类，我们可以通过构造函数注入
            // 但为了简化，我们暂时不在这里实现，而是由外部调用
            logger.debug("User profile update triggered for session", Map.of(
                    "session_key", sessionKey
            ));
        } catch (Exception e) {
            logger.warn("Failed to trigger user profile update", Map.of(
                    "session_key", sessionKey,
                    "error", e.getMessage()
            ));
        }
    }

    // ==================== 静态工具方法 ====================

    /**
     * 解析原始来源信息（channel:chatId）。
     */
    static String[] parseOrigin(String chatId) {
        String[] parts = chatId.split(":", 2);
        return parts.length == 2
                ? parts
                : new String[]{"cli", chatId};
    }

    /**
     * 确保字符串非空，否则返回默认值。
     */
    static String ensureNonBlank(String value, String fallback) {
        return StringUtils.isBlank(value) ? fallback : value;
    }

    /**
     * Stop hook 替换回答后重新追加本轮检索命中的编号来源列表（KB-06）。
     *
     * <p>已存在 {@code **参考来源**} 时不重复追加；传输层不补发流式内容，因此
     * {@code streamEmitter} 固定为 null。执行器已因中断/预算/降级抑制兜底时，传入的
     * 来源列表为空，天然无操作。</p>
     */
    static String reapplyKnowledgeCitations(String response,
                                            List<KnowledgeCitationSupport.Source> sources) {
        return KnowledgeCitationSupport.ensureCitations(response, sources, null);
    }

    /**
     * 记录入站消息日志。
     */
    private void logIncoming(InboundMessage msg) {
        logIncoming(msg.getChannel(), msg.getSessionKey(), msg.getContent(),
                msg.getChatId(), msg.getSenderId());
    }

    /**
     * 记录入站消息日志（简化版）。
     */
    private void logIncoming(String channel, String sessionKey, String content,
                             String chatId, String senderId) {
        Map<String, Object> fields = new java.util.HashMap<>();
        fields.put("channel", channel);
        fields.put("session_key", sessionKey);
        fields.put("preview", StringUtils.truncate(content, LOG_PREVIEW_LENGTH));
        if (chatId != null) {
            fields.put("chat_id", logAlias(channel, chatId));
        }
        if (senderId != null) {
            fields.put("sender_id", logAlias(channel, senderId));
        }
        logger.info("Processing message", fields);
    }

    /**
     * FR-CH-R02：结构化日志中的渠道会话/发送者标识，在 contextVisibility=minimal
     * （默认）时输出不可逆别名；full 显式放行；web/cli 原样。
     */
    private String logAlias(String channel, String raw) {
        if (raw == null) return "";
        if (channel == null || "cli".equalsIgnoreCase(channel) || "web".equalsIgnoreCase(channel)) return raw;
        return ChannelContextRedactor.isMinimal(
                ChannelContextRedactor.resolve(config.getChannels().state(channel).getSettings()))
                ? ChannelContextRedactor.alias(channel, raw)
                : raw;
    }

    // ==================== 用户纠错检测 ====================

    private void detectUserCorrection(String content, String sessionKey) {
        if (!isUserCorrection(content) || !shouldRecordCorrection(content, sessionKey)) return;

        logger.info("User correction detected", Map.of(
                "sessionKey", sessionKey != null ? sessionKey : "",
                "preview", content.length() > 80 ? content.substring(0, 80) : content
        ));

        // 写入 self-improving corrections.md（下次对话自动加载到 SelfImprovingSection）
        try {
            java.nio.file.Path correctionsFile = java.nio.file.Paths.get(
                    System.getProperty("user.home"), "self-improving", "corrections.md");
            java.nio.file.Files.createDirectories(correctionsFile.getParent());
            if (java.nio.file.Files.exists(correctionsFile)
                    && java.nio.file.Files.size(correctionsFile) >= MAX_CORRECTIONS_FILE_BYTES) {
                logger.warn("Corrections file reached size limit", Map.of(
                        "path", correctionsFile.toString(), "max_bytes", MAX_CORRECTIONS_FILE_BYTES));
                return;
            }
            String entry = "[" + java.time.Instant.now() + "] " + sessionKey + "\n"
                    + "CONTEXT: user correction\n"
                    + "REFLECTION: " + (content.length() > 300 ? content.substring(0, 300) : content) + "\n"
                    + "---\n";
            java.nio.file.Files.writeString(correctionsFile, entry,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    static boolean isUserCorrection(String content) {
        if (content == null || content.isBlank()) return false;
        return DIRECT_CHINESE_CORRECTION.matcher(content).find()
                || DIRECT_ENGLISH_CORRECTION.matcher(content).find();
    }

    private boolean shouldRecordCorrection(String content, String sessionKey) {
        long now = System.currentTimeMillis();
        if (recentCorrections.size() >= MAX_CORRECTION_DEDUP_ENTRIES) {
            recentCorrections.entrySet().removeIf(entry -> now - entry.getValue() >= CORRECTION_DEDUP_WINDOW_MS);
            if (recentCorrections.size() >= MAX_CORRECTION_DEDUP_ENTRIES) recentCorrections.clear();
        }
        String normalized = content.trim().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
        String key = (sessionKey == null ? "" : sessionKey) + ':' + Integer.toUnsignedString(normalized.hashCode());
        Long previous = recentCorrections.put(key, now);
        return previous == null || now - previous >= CORRECTION_DEDUP_WINDOW_MS;
    }
}
