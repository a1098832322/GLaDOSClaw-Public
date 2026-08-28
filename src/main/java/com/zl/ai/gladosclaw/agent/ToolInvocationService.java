package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.reflection.*;
import com.zl.ai.gladosclaw.hooks.HookContext;
import com.zl.ai.gladosclaw.hooks.HookDecision;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.hooks.HookEvent;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.tools.ExecutionContextAware;
import com.zl.ai.gladosclaw.tools.StreamAwareTool;
import com.zl.ai.gladosclaw.tools.ToolContextAware;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.ToolAuthorizationDecision;
import com.zl.ai.gladosclaw.tools.ToolInvocationAuthorizer;
import com.zl.ai.gladosclaw.tools.SecurityApprovalAware;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;

import java.util.Map;

/** Executes one tool call and owns the PreToolUse/PostToolUse hook protocol. */
final class ToolInvocationService {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tools");
    private final ToolRegistry tools;
    private final ToolInvocationAuthorizer authorizer = new ToolInvocationAuthorizer();
    private volatile HookDispatcher hookDispatcher = HookDispatcher.noop();
    private volatile SecurityApprovalService securityApprovalService;

    ToolInvocationService(ToolRegistry tools) {
        this.tools = tools;
    }

    void setHookDispatcher(HookDispatcher dispatcher) {
        hookDispatcher = dispatcher == null ? HookDispatcher.noop() : dispatcher;
    }

    void setSecurityApprovalService(SecurityApprovalService service) {
        securityApprovalService = service;
    }

    String execute(ToolCall toolCall, String sessionKey,
                   com.zl.ai.gladosclaw.providers.LLMProvider.EnhancedStreamCallback callback,
                   AgentExecutionContext executionContext,
                   FeedbackManager feedbackManager, String feedbackSessionKey) {
        String toolName = toolCall.getName();
        Map<String, Object> effectiveArgs = toolCall.getArguments();
        ToolAuthorizationDecision authorization = authorizer.authorize(toolName, effectiveArgs,
                executionContext == null ? null : executionContext.toolInvocationPolicy());
        if (authorization.decision() != ToolAuthorizationDecision.Decision.ALLOW) {
            String reason = authorization.reason() == null ? "tool invocation not authorized" : authorization.reason();
            record(feedbackManager, feedbackSessionKey, toolName, false);
            return "Error: tool authorization denied: " + reason;
        }
        Tool tool = tools.get(toolName).orElse(null);
        if (tool != null) {
            if (tool instanceof com.zl.ai.gladosclaw.tools.ExecTool exec) exec.setApprovalSessionKey(sessionKey);
            if (tool instanceof SecurityApprovalAware aware) {
                aware.setApprovalService(securityApprovalService);
                aware.setApprovalSessionKey(sessionKey);
            }
            if (executionContext != null) {
                if (tool instanceof ExecutionContextAware aware) aware.setExecutionContext(executionContext);
            }
            if (sessionKey != null && sessionKey.contains(":")) {
                String[] parts = sessionKey.split(":", 2);
                if (tool instanceof ToolContextAware aware) aware.setChannelContext(parts[0], parts[1]);
            }
            if (tool instanceof StreamAwareTool aware) aware.setStreamCallback(callback);
        }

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

            boolean success = false;
            String result;
            try {
                result = tools.execute(toolName, effectiveArgs);
                success = result != null && !result.startsWith("Error:");
            } catch (Exception e) {
                result = "Error: " + e.getMessage();
            }

            HookContext postContext = HookContext.builder(HookEvent.POST_TOOL_USE)
                    .sessionKey(sessionKey).toolName(toolName).toolInput(effectiveArgs).toolOutput(result).build();
            HookDecision postDecision = hookDispatcher.fire(HookEvent.POST_TOOL_USE, postContext);
            if (postDecision.isDeny()) {
                String reason = postDecision.getReason() == null ? "blocked by hook" : postDecision.getReason();
                result = "Error: blocked by hook: " + reason;
                success = false;
            } else if (postDecision.getModifiedOutput() != null) {
                result = postDecision.getModifiedOutput();
                success = result != null && !result.startsWith("Error:");
            }
            record(feedbackManager, feedbackSessionKey, toolName, success);
            return result;
        } finally {
            clearInvocationContext(tool);
        }
    }

    private static void clearInvocationContext(Tool tool) {
        if (tool instanceof SecurityApprovalAware aware) aware.clearApprovalContext();
        if (tool instanceof ExecutionContextAware aware) aware.clearExecutionContext();
        if (tool instanceof ToolContextAware aware) aware.clearChannelContext();
        if (tool instanceof StreamAwareTool aware) aware.setStreamCallback(null);
    }

    private static void record(FeedbackManager manager, String sessionKey, String toolName, boolean success) {
        if (manager != null && sessionKey != null) manager.recordToolResult(sessionKey, toolName, success);
    }
}
