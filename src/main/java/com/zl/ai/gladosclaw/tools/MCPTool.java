package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.mcp.MCPClient;
import com.zl.ai.gladosclaw.mcp.MCPManager;
import com.zl.ai.gladosclaw.mcp.MCPMessage;
import com.zl.ai.gladosclaw.mcp.MCPServerInfo;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.runtime.SideEffectOperation;
import com.zl.ai.gladosclaw.runtime.SideEffectOperationRegistry;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 直接工具 — 将 MCP 服务器的每个工具直接注册为独立的 Tool。
 *
 * 将 MCP 服务器的每个工具直接暴露给 LLM，MCPTool 让 LLM
 * 直接看到每个 MCP 工具的名称、描述和参数 schema，无需间接调用。
 *
 * 工具名格式：mcp_{serverName}_{toolName}
 * 例如：mcp_my-mcp-server_search_documents
 */
public class MCPTool implements Tool, ExecutionContextAware, SecurityApprovalAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("mcp");
    private static final ObjectMapper objectMapper = new ObjectMapper();

    @Getter
    private final String serverName;
    @Getter
    private final String toolName;
    private final String registeredName;
    private final MCPServerInfo.ToolInfo toolInfo;
    private volatile MCPClient client;
    private final MCPManager manager;
    private final ThreadLocal<CancellationToken> cancellationToken = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();
    private final SideEffectOperationRegistry operationRegistry = new SideEffectOperationRegistry();
    private volatile SecurityApprovalService approvalService;
    @Setter
    private volatile SecurityGuard securityGuard;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();

    public MCPTool(String serverName, MCPServerInfo.ToolInfo toolInfo,
                   MCPClient client, MCPManager manager) {
        this.serverName = serverName;
        this.toolName = toolInfo.getName();
        this.registeredName = "mcp_" + serverName + "_" + toolInfo.getName();
        this.toolInfo = toolInfo;
        this.client = client;
        this.manager = manager;
    }

    @Override
    public String name() {
        return registeredName;
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) {
            executionContext.remove();
            cancellationToken.remove();
        } else {
            executionContext.set(context);
            cancellationToken.set(context.cancellationToken());
        }
    }

    @Override
    public String description() {
        String desc = toolInfo.getDescription();
        return desc != null && !desc.isEmpty()
                ? desc
                : "MCP tool: " + toolName + " (server: " + serverName + ")";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> inputSchema = toolInfo.getInputSchema();
        if (inputSchema != null && !inputSchema.isEmpty()) {
            return inputSchema;
        }
        // 没有 schema 时返回空 object schema
        Map<String, Object> emptySchema = new HashMap<>();
        emptySchema.put("type", "object");
        emptySchema.put("properties", new HashMap<>());
        return emptySchema;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        AgentExecutionContext context = executionContext.get();
        if (context != null
                && !context.toolInvocationPolicy().networkAllowed()
                && manager.isNetworkServer(serverName)) {
            return "Error: MCP network access is disabled by the execution policy";
        }
        String argumentFingerprint = SideEffectOperation.stableIdempotencyKey(
                "mcp-arguments", context == null ? "" : context.executionId(),
                context == null ? "" : context.rootExecutionId(), serverName, canonicalArguments(args));
        OperationDescriptor approvalOperation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .path(serverName).argv(List.of(toolName, "args#" + argumentFingerprint))
                .networkTargets(List.of(serverName)).externalSideEffect(true)
                .risk(OperationDescriptor.Risk.UNKNOWN).effectScope("external")
                .withinWorkspace(true).sandboxAvailable(false)
                .authority(context, approvalSessionKey.get()).build();
        String approvalError = OperationApproval.check(securityGuard, approvalService,
                approvalSessionKey.get(), context, approvalOperation,
                "MCP 工具需要访问外部服务器：" + serverName, toolName, serverName);
        if (approvalError != null) return "Error: " + approvalError;
        // 检查连接状态，如果断开则尝试自动重连
        if (!client.isConnected()) {
            try {
                logger.info("MCP server disconnected, attempting reconnect",
                        Map.of("server", serverName, "tool", toolName));
                MCPClient newClient = manager.reconnect(serverName);
                this.client = newClient;
                logger.info("MCP server reconnected successfully",
                        Map.of("server", serverName));
            } catch (Exception reconnectError) {
                logger.error("MCP server reconnect failed", Map.of(
                        "server", serverName, "error", reconnectError.getMessage()));
                return "Error: MCP server '" + serverName + "' disconnected and reconnect failed: "
                        + reconnectError.getMessage();
            }
        }

        // 构造 MCP tools/call 请求参数
        Map<String, Object> mcpParams = new HashMap<>();
        mcpParams.put("name", toolName);
        if (args != null && !args.isEmpty()) {
            mcpParams.put("arguments", args);
        }

        AgentExecutionContext currentContext = executionContext.get();
        String actor = currentContext == null ? "" : currentContext.executionId();
        String rootExecutionId = currentContext == null ? "" : currentContext.rootExecutionId();
        SideEffectOperation candidate = SideEffectOperation.create(
                name(), actor, rootExecutionId, serverName, toolName + " args#" + argumentFingerprint, false);
        SideEffectOperation operation = operationRegistry.registerOrReuse(candidate);
        if (operation != candidate) {
            return "MCP 操作未重复执行（操作 " + operation.operationId() + "，外部状态 "
                    + operation.state().name() + "，幂等键 " + operation.idempotencyKey() + "）";
        }
        operation.start();
        operation.beginCommit();

        try {
            logger.info("Calling MCP tool", Map.of(
                    "server", serverName,
                    "tool", toolName
            ));

            MCPMessage response = client.sendRequest("tools/call", mcpParams, cancellationToken.get());
            operation.commit();

            if (response.getResult() != null) {
                return formatResult(response.getResult());
            } else {
                return "MCP tool call succeeded but returned no result";
            }

        } catch (MCPClient.MCPException e) {
            operation.requestCancel();
            operation.markCancellationUnconfirmed();
            logger.error("MCP tool call failed", Map.of(
                    "server", serverName, "tool", toolName, "error", e.getMessage()));
            return "Error: MCP tool call failed - " + e.getMessage();
        } catch (Exception e) {
            operation.requestCancel();
            operation.markCancellationUnconfirmed();
            logger.error("MCP tool call error", Map.of(
                    "server", serverName, "tool", toolName, "error", e.getMessage()));
            return "Error: " + e.getMessage();
        }
    }

    /**
     * 更新底层 MCPClient 引用（重连后调用）
     */
    public void updateClient(MCPClient newClient) {
        this.client = newClient;
    }

    public SideEffectOperation getOperation(String operationId) {
        return operationRegistry.get(operationId);
    }

    @Override
    public void setApprovalService(SecurityApprovalService service) {
        this.approvalService = service;
    }

    @Override
    public void setApprovalSessionKey(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) approvalSessionKey.remove();
        else approvalSessionKey.set(sessionKey);
    }

    @Override
    public void setApprovalExecutionContext(AgentExecutionContext context) {
        setExecutionContext(context);
    }

    @Override
    public void clearApprovalContext() {
        approvalSessionKey.remove();
        executionContext.remove();
        cancellationToken.remove();
    }

    private String canonicalArguments(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return "{}";
        try {
            return objectMapper.writeValueAsString(new java.util.TreeMap<>(args));
        } catch (Exception ignored) {
            return String.valueOf(args);
        }
    }

    /**
     * 格式化 MCP 工具调用结果
     */
    @SuppressWarnings("unchecked")
    private String formatResult(Map<String, Object> result) {
        try {
            if (result.containsKey("content")) {
                Object content = result.get("content");
                if (content instanceof List) {
                    List<Map<String, Object>> contentList = (List<Map<String, Object>>) content;
                    StringBuilder resultBuilder = new StringBuilder();
                    for (Map<String, Object> item : contentList) {
                        String type = (String) item.get("type");
                        if ("text".equals(type)) {
                            resultBuilder.append(item.get("text")).append("\n");
                        } else {
                            resultBuilder.append("[").append(type).append("]\n");
                        }
                    }
                    return resultBuilder.toString().trim();
                } else {
                    return String.valueOf(content);
                }
            }
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
        } catch (Exception e) {
            logger.warn("Failed to format result", Map.of("error", e.getMessage()));
            return result.toString();
        }
    }
}
