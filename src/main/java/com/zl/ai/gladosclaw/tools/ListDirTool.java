package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * 目录列表工具
 * 用于查看目录下的文件和子目录
 */
public class ListDirTool implements Tool, SecurityApprovalAware, WorkspaceAware {
    
    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public ListDirTool() {
        this.securityGuard = null;
    }
    
    public ListDirTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
    }
    
    @Override
    public String name() {
        return "list_dir";
    }
    
    @Override
    public String description() {
        return "列出路径下的文件和目录";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        
        Map<String, Object> properties = new HashMap<>();
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要列表的路径");
        properties.put("path", pathParam);
        
        params.put("properties", properties);
        params.put("required", new String[]{});
        
        return params;
    }
    
    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String path = (String) args.get("path");
        if (path == null || path.isEmpty()) {
            path = ".";
        }
        
        // P2-FILE-01：相对路径统一基于 workspace 解析
        String resolvedPath = resolvePath(path);

        // 统一授权：目录范围与操作策略在一次决策里处理，只产生一张卡（A14）。
        if (securityGuard != null) {
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.DIRECTORY_LIST,
                    resolvedPath, true, false,
                    "Agent 请求列出目录：" + resolvedPath, "list " + resolvedPath,
                    executionWorkspace.get(), executionWorkspace.get());
            if (policyError != null) throw new SecurityException(policyError);
        }

        try {
            Path dirPath = Paths.get(resolvedPath);
            if (!Files.exists(dirPath)) {
                return "目录不存在: " + path;
            }
            if (!Files.isDirectory(dirPath)) {
                return "路径不是目录: " + path;
            }
            
            StringBuilder result = new StringBuilder();
            try (var entries = Files.list(dirPath)) {
                entries.forEach(p -> {
                    if (Files.isDirectory(p)) {
                        result.append("DIR:  ").append(p.getFileName()).append("\n");
                    } else {
                        result.append("FILE: ").append(p.getFileName()).append("\n");
                    }
                });
            }
            
            return result.toString();
        } catch (IOException e) {
            throw new ToolException("列表目录失败: " + e.getMessage(), e);
        }
    }

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) approvalExecutionContext.remove(); else approvalExecutionContext.set(context);
    }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); approvalExecutionContext.remove(); }
    @Override public void setExecutionWorkspace(String workspace) { if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace); }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }

    private String resolvePath(String path) {
        Path p = Paths.get(path);
        if (p.isAbsolute()) {
            return path;
        }
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) return Paths.get(base, path).normalize().toString();
        if (securityGuard == null || securityGuard.getWorkspace() == null) return path;
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }
}
