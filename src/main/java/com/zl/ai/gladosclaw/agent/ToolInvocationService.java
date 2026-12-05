package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.reflection.*;
import com.zl.ai.gladosclaw.hooks.HookContext;
import com.zl.ai.gladosclaw.hooks.HookDecision;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.hooks.HookEvent;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ProviderLogSanitizer;
import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.team.TeamCoAuthorService;
import com.zl.ai.gladosclaw.tools.ExecutionContextAware;
import com.zl.ai.gladosclaw.tools.ImageAttachingTool;
import com.zl.ai.gladosclaw.tools.InternalApprovalAware;
import com.zl.ai.gladosclaw.tools.StreamAwareTool;
import com.zl.ai.gladosclaw.tools.ToolContextAware;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolAuthorizationDecision;
import com.zl.ai.gladosclaw.tools.ToolInvocationAuthorizer;
import com.zl.ai.gladosclaw.tools.SecurityApprovalAware;
import com.zl.ai.gladosclaw.tools.SessionAware;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.WorkspaceAware;
import com.zl.ai.gladosclaw.runtime.WorkspaceContext;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.ToolOperationCapabilityResolver;
import com.zl.ai.gladosclaw.tools.ToolCapability;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Executes one tool call and owns the PreToolUse/PostToolUse hook protocol. */
final class ToolInvocationService {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tools");
    private static final ToolOperationCapabilityResolver OPERATION_RESOLVER =
            new ToolOperationCapabilityResolver();
    private final ToolRegistry tools;
    private final ToolInvocationAuthorizer authorizer = new ToolInvocationAuthorizer();
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();
    private volatile SecurityApprovalService securityApprovalService;
    /**
     * 执行器作用域的工作空间。
     *
     * <p>刻意用实例字段而不是 {@link ThreadLocal}：工具调用可能被
     * {@link ParallelToolCallScheduler} 派到 worker 线程执行，ThreadLocal 在那种情况下
     * 读不到值，规范化路径与 workspace 归属判断会静默退化为"未知"。</p>
     */
    private volatile String executionWorkspace;

    /**
     * 进程默认工作空间（{@code Config.getWorkspacePath()}），与 {@link #executionWorkspace}
     * 分开保存：桌面用户可以把会话工作空间切到另一个目录，但默认工作空间下的资源
     * （memory.md/user.md/uploads 等）仍应算"在工作空间内"，不应因为切换会话工作空间
     * 就被判定为外部访问——见 {@code ToolOperationCapabilityResolver.withinWorkspace}。
     */
    private volatile String defaultWorkspace;

    /** 用户在本轮触发器中点名的生图模型（请求级覆盖；空 = 自动选型）。 */
    private volatile String preferredImageModel;

    /**
     * 工具回传的多模态图片附件暂存区，按 tool_call_id 索引。
     *
     * <p>存在的唯一原因：{@link ParallelToolCallScheduler} 的契约规定 worker 线程
     * 只能返回结果字符串、不得写消息列表。因此工具在 worker 线程登记图片，
     * 由 {@link ReActExecutor} 在提交阶段（主线程）用 {@link #takeAttachedImages(String)}
     * 取走——取走即删除，正常情况下不会残留。</p>
     */
    private final Map<String, List<String>> pendingImages = new ConcurrentHashMap<>();

    /**
     * 工具登记的出站附件暂存区，按 tool_call_id 索引（FR-BOT-M04）。
     *
     * <p>与 {@link #pendingImages} 同样的线程契约，但语义不同：图片是给<b>模型看</b>的
     * 多模态内容，出站附件是明确要<b>发给用户</b>的产出物。只有工具显式登记为
     * "本轮可外发产出物"的文件才会进入这里，普通读取结果不会。</p>
     */
    private final Map<String, List<com.zl.ai.gladosclaw.bus.OutboundAttachment>> pendingOutboundAttachments =
            new ConcurrentHashMap<>();

    /**
     * 生图工具的产出物暂存区，按 tool_call_id 索引（与 {@link #pendingImages} 同一套
     * worker 契约：worker 线程排空登记，提交阶段由 {@code ReActExecutor} 取走）。
     */
    private final Map<String, List<com.zl.ai.gladosclaw.tools.GeneratedImage>> pendingGeneratedImages =
            new ConcurrentHashMap<>();

    /**
     * 生视频工具的产出物暂存区，按 tool_call_id 索引（需求 VGI-16：与生图同一套 worker
     * 契约，视频本体落在工作空间、这里只存受控引用）。
     */
    private final Map<String, List<com.zl.ai.gladosclaw.tools.GeneratedVideo>> pendingGeneratedVideos =
            new ConcurrentHashMap<>();
    private final Map<String, com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker.Result> pendingDeletions = new ConcurrentHashMap<>();

    com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker.Result pendingDeletions(String id) {
        return id == null ? null : pendingDeletions.get(id);
    }
    void clearPendingDeletions(String id) { if (id != null) pendingDeletions.remove(id); }

    ToolInvocationService(ToolRegistry tools) {
        this.tools = tools;
    }

    void setHookDispatcher(HookDispatcher dispatcher) {
        hookDispatcher = dispatcher == null ? HookDispatcher.noop() : dispatcher;
    }

    void setSecurityApprovalService(SecurityApprovalService service) {
        securityApprovalService = service;
    }

    void setExecutionWorkspace(String workspace) {
        executionWorkspace = workspace == null || workspace.isBlank() ? null : workspace;
    }

    void setDefaultWorkspace(String workspace) {
        defaultWorkspace = workspace == null || workspace.isBlank() ? null : workspace;
    }

    void setPreferredImageModel(String modelName) {
        preferredImageModel = modelName == null || modelName.isBlank() ? null : modelName;
    }

    /**
     * 线程绑定的工作空间优先（子代理在 worker 线程上为单个任务设置），
     * 其次是执行器作用域的工作空间。
     */
    private String effectiveWorkspace() {
        String context = WorkspaceContext.current();
        return context == null || context.isBlank() ? executionWorkspace : context;
    }

    /** Compatibility overload for package-level callers that do not use stage budgets. */
    String execute(ToolCall toolCall, String sessionKey,
                   com.zl.ai.gladosclaw.providers.LLMProvider.EnhancedStreamCallback callback,
                   AgentExecutionContext executionContext,
                   FeedbackManager feedbackManager, String feedbackSessionKey) {
        return execute(toolCall, sessionKey, callback, executionContext, feedbackManager,
                feedbackSessionKey, null);
    }

    String execute(ToolCall toolCall, String sessionKey,
                   com.zl.ai.gladosclaw.providers.LLMProvider.EnhancedStreamCallback callback,
                   AgentExecutionContext executionContext,
                   FeedbackManager feedbackManager, String feedbackSessionKey,
                   ExecutionStageBudget stageBudget) {
        String toolName = toolCall.getName();
        if (toolName != null && toolName.startsWith("mcp_")) {
            for (var entry : com.zl.ai.gladosclaw.capability.CapabilityPackScope.current().packs()) {
                for (var server : com.zl.ai.gladosclaw.capability.PackMcpDeclaration.read(entry.pack())) {
                    if (toolName.startsWith("mcp_" + server.getName() + "_")
                            && !Boolean.TRUE.equals(entry.mcpConsents().get(server.getName()))) {
                        return "Error: 该能力包的 MCP 服务尚未逐项获得用户同意";
                    }
                }
            }
        }
        Map<String, Object> effectiveArgs = toolCall.getArguments();
        // FR-TM-R07：Git 协作署名（可选开关，默认关闭；关闭时完全不改命令）
        effectiveArgs = applyCoAuthorIfApplicable(toolName, sessionKey, effectiveArgs);
        ToolAuthorizationDecision authorization = authorizer.authorize(toolName, effectiveArgs,
                executionContext == null ? null : executionContext.toolInvocationPolicy());
        if (authorization.decision() != ToolAuthorizationDecision.Decision.ALLOW) {
            String reason = authorization.reason() == null ? "tool invocation not authorized" : authorization.reason();
            if (securityApprovalService != null) {
                securityApprovalService.recordExecutionBlocked(toolName, sessionKey, executionContext, reason);
            }
            record(feedbackManager, feedbackSessionKey, toolName, false);
            return "Error: tool authorization denied: " + reason;
        }
        Tool tool = tools.get(toolName).orElse(null);
        if (tool != null) {
            if (tool instanceof com.zl.ai.gladosclaw.tools.ExecTool exec) exec.setApprovalSessionKey(sessionKey);
            if (tool instanceof SecurityApprovalAware aware) {
                aware.setApprovalService(securityApprovalService);
                aware.setApprovalSessionKey(sessionKey);
                aware.setApprovalExecutionContext(executionContext);
            }
            // 内部二次闸门（如 web_fetch 的内网强确认）只借用审批通道，
            // 不豁免下方的工具级能力闸门，因此与上面的契约分开绑定。
            if (tool instanceof InternalApprovalAware aware) {
                aware.setInternalApprovalContext(securityApprovalService, sessionKey, executionContext);
            }
            if (executionContext != null) {
                if (tool instanceof ExecutionContextAware aware) aware.setExecutionContext(executionContext);
            }
            if (tool instanceof WorkspaceAware aware) {
                aware.setExecutionWorkspace(effectiveWorkspace());
            }
            if (tool instanceof SessionAware aware) aware.setSessionKey(sessionKey);
            if (tool instanceof com.zl.ai.gladosclaw.tools.ImageModelAware aware) {
                aware.setPreferredImageModel(preferredImageModel);
            }
            if (sessionKey != null && sessionKey.contains(":")) {
                String[] parts = sessionKey.split(":", 2);
                if (tool instanceof ToolContextAware aware) aware.setChannelContext(parts[0], parts[1]);
            }
            if (tool instanceof StreamAwareTool aware) aware.setStreamCallback(callback);
        }

        Runnable restoreApprovalBudget = securityApprovalService == null
                ? () -> { } : securityApprovalService.bindExecutionBudget(stageBudget);
        try {
            HookContext preContext = HookContext.builder(HookEvent.PRE_TOOL_USE)
                    .sessionKey(sessionKey).toolName(toolName).toolInput(effectiveArgs).build();
            HookDecision preDecision = hookDispatcher.fire(HookEvent.PRE_TOOL_USE, preContext);
            if (preDecision.isDeny()) {
                String reason = preDecision.getReason() == null ? "blocked by hook" : preDecision.getReason();
                record(feedbackManager, feedbackSessionKey, toolName, false);
                return "Error: blocked by hook: " + reason;
            }
            if (preDecision.getModifiedInput() != null) effectiveArgs = preDecision.getModifiedInput();

            // One final authorization boundary covers tools that predate the
            // SecurityApprovalAware contract (message, cron, network, plugin
            // management, harness and future extensions). It deliberately runs
            // after hook input transforms so approval fingerprints match what
            // will actually execute.
            if (tool != null && !(tool instanceof SecurityApprovalAware)
                    && securityApprovalService != null) {
                String gateError = checkCapabilityGate(toolName, effectiveArgs, sessionKey, executionContext);
                if (gateError != null) {
                    securityApprovalService.recordExecutionBlocked(toolName, sessionKey, executionContext, gateError);
                    record(feedbackManager, feedbackSessionKey, toolName, false);
                    return "Error: " + gateError;
                }
            }

            OperationDescriptor executionOperation = resolveExecutionOperation(toolName, tool,
                    effectiveArgs, sessionKey, executionContext);
            boolean success = false;
            boolean executionStarted = false;
            boolean postDenied = false;
            long executionStartedAt = System.nanoTime();
            String result = "Error: tool execution did not produce a result";
            List<String> attachedImages;
            List<com.zl.ai.gladosclaw.bus.OutboundAttachment> outboundAttachments;
            List<com.zl.ai.gladosclaw.tools.GeneratedImage> generatedImages;
            List<com.zl.ai.gladosclaw.tools.GeneratedVideo> generatedVideos;
            try {
                if (securityApprovalService != null) {
                    securityApprovalService.recordExecutionStarted(executionOperation, toolCall.getId(),
                            sessionKey, executionContext);
                    executionStarted = true;
                }
                result = tools.execute(toolName, effectiveArgs);
                success = isSuccessfulResult(result);
            } catch (Exception e) {
                // 工具失败文本会成为 tool 消息并持久化到会话，此后每一轮迭代与后续回合
                // 都会重发。这里只保留「失败了」这一必要语义，凭据与超长原文必须去掉——
                // 上游错误体里可能带 Authorization 片段或密钥形状的文本（需求 §6.5）。
                result = "Error: " + ProviderLogSanitizer.safeExcerpt(e.getMessage());
            } finally {
                // 无论成功与否都排空工具登记的图片与出站附件，避免残留到该工具的下一次调用
                attachedImages = drainAttachedImages(tool);
                outboundAttachments = drainOutboundAttachments(tool);
                generatedImages = drainGeneratedImages(tool);
                generatedVideos = drainGeneratedVideos(tool);
                if (tool instanceof com.zl.ai.gladosclaw.tools.ExecTool exec) {
                    var deletions = exec.drainWorkspaceDeletions();
                    if (deletions != null && toolCall.getId() != null) pendingDeletions.put(toolCall.getId(), deletions);
                }
            }

            try {
                HookContext postContext = HookContext.builder(HookEvent.POST_TOOL_USE)
                        .sessionKey(sessionKey).toolName(toolName).toolInput(effectiveArgs).toolOutput(result).build();
                HookDecision postDecision = hookDispatcher.fire(HookEvent.POST_TOOL_USE, postContext);
                if (postDecision.isDeny()) {
                    String reason = postDecision.getReason() == null ? "blocked by hook" : postDecision.getReason();
                    result = "Error: blocked by hook: " + reason;
                    success = false;
                    postDenied = true;
                } else if (postDecision.getModifiedOutput() != null) {
                    result = postDecision.getModifiedOutput();
                    success = isSuccessfulResult(result);
                }
            } finally {
                if (securityApprovalService != null && executionStarted) {
                    // N-03：结构化终态——取消/超时/结果未知/后置拒绝不再伪装成普通成败
                    // （此前 ExecTool 的"命令已取消/命令超时"串不以 Error: 开头，会被记成 SUCCEEDED）。
                    securityApprovalService.recordExecutionFinished(executionOperation, toolCall.getId(),
                            sessionKey, executionContext,
                            postDenied ? SecurityApprovalService.ExecutionTerminalState.POST_DENIED
                                    : classifyTerminal(result, success),
                            parseExitCode(result), result, elapsedMillis(executionStartedAt));
                }
            }
            // 只有确实执行成功、且未被 Hook 拦截的调用才把图片附件交给对话
            if (success && !attachedImages.isEmpty()) {
                pendingImages.put(toolCall.getId(), attachedImages);
            }
            // 出站附件同样只在成功且未被拦截时登记，避免把失败执行的半成品发给用户
            if (success && !outboundAttachments.isEmpty()) {
                pendingOutboundAttachments.put(toolCall.getId(), outboundAttachments);
            }
            // 生图产出同理：成功才交付给对话流展示
            if (success && generatedImages != null && !generatedImages.isEmpty()) {
                pendingGeneratedImages.put(toolCall.getId(), generatedImages);
            }
            // 生视频产出同理：成功才交付（需求 VGI-16）
            if (success && generatedVideos != null && !generatedVideos.isEmpty()) {
                pendingGeneratedVideos.put(toolCall.getId(), generatedVideos);
            }
            record(feedbackManager, feedbackSessionKey, toolName, success);
            return result;
        } finally {
            clearInvocationContext(tool);
            restoreApprovalBudget.run();
        }
    }

    private String checkCapabilityGate(String toolName, Map<String, Object> args,
                                       String sessionKey, AgentExecutionContext context) {
        ToolCapability capability = tools.capabilityOf(toolName);
        if (!capability.declared()) return "工具能力未声明，默认拒绝执行";
        String workspace = effectiveWorkspace();
        // 注册级能力说不清同一个工具的不同动作（skills 的 list 与 install 差别极大），
        // 因此资源、读写与网络目标一律由按动作解析的结果决定；解析不出来时返回
        // UNKNOWN，交给策略层强制人工确认，绝不按只读放行。
        ToolOperationCapabilityResolver.ResolvedOperation resolved = OPERATION_RESOLVER.resolve(
                toolName, args, tools, context, sessionKey, workspace, defaultWorkspace);
        OperationDescriptor operation = resolved.descriptor();
        return OperationApproval.check(null, securityApprovalService, sessionKey, context, operation,
                "工具 " + toolName + " 请求 " + capability.capabilities(),
                firstNonBlank(operation.argv()), "tool:" + toolName);
    }

    private OperationDescriptor resolveExecutionOperation(String toolName, Tool tool,
                                                           Map<String, Object> args,
                                                           String sessionKey,
                                                           AgentExecutionContext context) {
        if (tool instanceof com.zl.ai.gladosclaw.tools.ExecTool exec) {
            return exec.describeOperation(args);
        }
        return OPERATION_RESOLVER.resolve(toolName, args, tools, context, sessionKey,
                effectiveWorkspace()).descriptor();
    }

    private static boolean isSuccessfulResult(String result) {
        if (result == null || result.startsWith("Error:")) return false;
        return !result.matches("(?s).*(?:退出代码|exit code|exit status)\\s*[:：]\\s*[1-9][0-9]*.*");
    }

    /**
     * N-03：把工具结果分类为结构化终态。取消/超时/预算耗尽等受控中止有精确
     * 匹配（前缀级），其余保持既有成败语义；无法归类时不假装成败。
     */
    private static SecurityApprovalService.ExecutionTerminalState classifyTerminal(
            String result, boolean success) {
        if (result == null) return SecurityApprovalService.ExecutionTerminalState.UNKNOWN;
        if (result.startsWith("错误: 命令已取消")
                || result.startsWith("Error: tool call aborted")
                || result.startsWith("操作已取消")) {
            return SecurityApprovalService.ExecutionTerminalState.CANCELLED;
        }
        if (result.startsWith("错误: 命令超时")) {
            return SecurityApprovalService.ExecutionTerminalState.TIMEOUT;
        }
        return success ? SecurityApprovalService.ExecutionTerminalState.SUCCEEDED
                : SecurityApprovalService.ExecutionTerminalState.FAILED;
    }

    private static Integer parseExitCode(String result) {
        if (result == null) return null;
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?s)(?:退出代码|exit code|exit status)\\s*[:：]\\s*(-?[0-9]+)")
                .matcher(result);
        if (!matcher.find()) return null;
        try { return Integer.valueOf(matcher.group(1)); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static long elapsedMillis(long startedNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                Math.max(0L, System.nanoTime() - startedNanos));
    }

    private static String firstNonBlank(List<String> values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    /**
     * 取走并清空某次工具调用登记的多模态图片附件。
     *
     * <p>由 {@link ReActExecutor} 在提交阶段（主线程）调用；取走即删除，
     * 未登记过（调用被中止或工具无图片能力）时返回空列表。</p>
     *
     * @param toolCallId 工具调用 ID
     * @return 该次调用登记的图片绝对路径，按登记顺序
     */
    List<String> takeAttachedImages(String toolCallId) {
        if (toolCallId == null) {
            return List.of();
        }
        List<String> images = pendingImages.remove(toolCallId);
        return images == null ? List.of() : images;
    }

    /** 排空工具在本次执行中登记的图片（必须在 worker 线程内、紧跟 execute 之后调用）。 */
    private static List<String> drainAttachedImages(Tool tool) {
        if (!(tool instanceof ImageAttachingTool attaching)) {
            return List.of();
        }
        try {
            List<String> images = attaching.drainAttachedImages();
            return images == null ? List.of() : images;
        } catch (RuntimeException e) {
            logger.warn("Failed to drain image attachments from tool", Map.of(
                    "tool", tool.name(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
    }

    /**
     * 取走并清空某次工具调用登记的出站附件（FR-BOT-M04）。
     *
     * <p>与 {@link #takeAttachedImages(String)} 分开存放：出站附件需要走媒体安全边界，
     * 且只有明确支持媒体的通道才会消费。</p>
     */
    List<com.zl.ai.gladosclaw.bus.OutboundAttachment> takeOutboundAttachments(String toolCallId) {
        if (toolCallId == null) {
            return List.of();
        }
        List<com.zl.ai.gladosclaw.bus.OutboundAttachment> attachments =
                pendingOutboundAttachments.remove(toolCallId);
        return attachments == null ? List.of() : attachments;
    }

    /** 排空工具登记的出站附件（必须在 worker 线程内、紧跟 execute 之后调用）。 */
    private static List<com.zl.ai.gladosclaw.bus.OutboundAttachment> drainOutboundAttachments(Tool tool) {
        if (!(tool instanceof com.zl.ai.gladosclaw.tools.OutboundAttachmentProducer producer)) {
            return List.of();
        }
        try {
            List<com.zl.ai.gladosclaw.bus.OutboundAttachment> attachments = producer.drainOutboundAttachments();
            return attachments == null ? List.of() : attachments;
        } catch (RuntimeException e) {
            logger.warn("Failed to drain outbound attachments from tool", Map.of(
                    "tool", tool.name(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
    }

    /**
     * 排空工具在本次执行中产生的生成图（必须在 worker 线程内、紧跟 execute 之后调用）。
     */
    private static List<com.zl.ai.gladosclaw.tools.GeneratedImage> drainGeneratedImages(Tool tool) {
        if (!(tool instanceof com.zl.ai.gladosclaw.tools.ImageProducingTool producing)) {
            return List.of();
        }
        try {
            List<com.zl.ai.gladosclaw.tools.GeneratedImage> images = producing.drainGeneratedImages();
            return images == null ? List.of() : images;
        } catch (RuntimeException e) {
            logger.warn("Failed to drain generated images from tool", Map.of(
                    "tool", tool.name(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
    }

    /**
     * 取走某次工具调用产生的生成图（提交阶段主线程调用；取走即删除）。
     */
    List<com.zl.ai.gladosclaw.tools.GeneratedImage> takeGeneratedImages(String toolCallId) {
        if (toolCallId == null) {
            return List.of();
        }
        List<com.zl.ai.gladosclaw.tools.GeneratedImage> images = pendingGeneratedImages.remove(toolCallId);
        return images == null ? List.of() : images;
    }

    /**
     * 排空工具在本次执行中产生的生成视频（必须在 worker 线程内、紧跟 execute 之后调用）。
     */
    private static List<com.zl.ai.gladosclaw.tools.GeneratedVideo> drainGeneratedVideos(Tool tool) {
        if (!(tool instanceof com.zl.ai.gladosclaw.tools.VideoProducingTool producing)) {
            return List.of();
        }
        try {
            List<com.zl.ai.gladosclaw.tools.GeneratedVideo> videos = producing.drainGeneratedVideos();
            return videos == null ? List.of() : videos;
        } catch (RuntimeException e) {
            logger.warn("Failed to drain generated videos from tool", Map.of(
                    "tool", tool.name(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
    }

    /**
     * 取走某次工具调用产生的生成视频（提交阶段主线程调用；取走即删除）。
     */
    List<com.zl.ai.gladosclaw.tools.GeneratedVideo> takeGeneratedVideos(String toolCallId) {
        if (toolCallId == null) {
            return List.of();
        }
        List<com.zl.ai.gladosclaw.tools.GeneratedVideo> videos = pendingGeneratedVideos.remove(toolCallId);
        return videos == null ? List.of() : videos;
    }

    /**
     * FR-TM-R07：共享会话的 git commit 命令注入 Co-authored-by trailer。
     * 仅当 TeamCoAuthorService 已激活、开关开启、共享会话且命令确为 git commit 时生效；
     * 其他情况原样返回（关闭开关 = 现有 Git 行为完全不变）。
     */
    private Map<String, Object> applyCoAuthorIfApplicable(String toolName, String sessionKey,
                                                          Map<String, Object> args) {
        if (!"exec".equals(toolName) || args == null || sessionKey == null) return args;
        TeamCoAuthorService coAuthor = TeamCoAuthorService.active();
        if (coAuthor == null) return args;
        Object command = args.get("command");
        if (!(command instanceof String text)) return args;
        String injected = coAuthor.injectIntoGitCommit(sessionKey, text);
        if (injected == null || injected.equals(text)) return args;
        Map<String, Object> modified = new java.util.HashMap<>(args);
        modified.put("command", injected);
        return modified;
    }

    private static void clearInvocationContext(Tool tool) {
        if (tool instanceof SecurityApprovalAware aware) aware.clearApprovalContext();
        if (tool instanceof InternalApprovalAware aware) aware.clearInternalApprovalContext();
        if (tool instanceof ExecutionContextAware aware) aware.clearExecutionContext();
        if (tool instanceof WorkspaceAware aware) aware.clearExecutionWorkspace();
        if (tool instanceof ToolContextAware aware) aware.clearChannelContext();
        if (tool instanceof SessionAware aware) aware.clearSessionKey();
        if (tool instanceof com.zl.ai.gladosclaw.tools.ImageModelAware aware) aware.clearPreferredImageModel();
        if (tool instanceof StreamAwareTool aware) aware.setStreamCallback(null);
    }

    private static void record(FeedbackManager manager, String sessionKey, String toolName, boolean success) {
        if (manager != null && sessionKey != null) manager.recordToolResult(sessionKey, toolName, success);
    }
}
