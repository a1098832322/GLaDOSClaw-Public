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
 * 文件读取工具
 * 
 * 允许Agent读取本地文件系统中的文件内容。
 * 这是系统中最基础和常用的工具之一。
 * 
 * 功能特点：
 * - 支持读取任意路径的文本文件
 * - 返回完整的文件内容作为字符串
 * - 提供清晰的错误信息处理
 * 
 * 安全考虑：
 * - 目前没有路径限制，未来可添加工作空间限制
 * - 建议在生产环境中限制可访问的目录范围
 * 
 * 使用场景：
 * - 读取配置文件内容
 * - 查看代码文件
 * - 获取文档内容进行分析
 * - 读取数据文件进行处理
 */
public class ReadFileTool implements Tool, SecurityApprovalAware, WorkspaceAware {
    
    private static final long MAX_FILE_SIZE_BYTES = 10 * 1024 * 1024; // 10MB
    
    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public ReadFileTool() {
        this.securityGuard = null;
    }
    
    public ReadFileTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
    }
    
    @Override
    public String name() {
        return "read_file";
    }
    
    @Override
    public String description() {
        return "读取文件内容";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        
        Map<String, Object> properties = new HashMap<>();
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要读取的文件路径");
        properties.put("path", pathParam);
        
        params.put("properties", properties);
        params.put("required", new String[]{"path"});
        
        return params;
    }
    
    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String path = (String) args.get("path");
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("路径参数是必需的");
        }
        
        // P2-FILE-01：相对路径统一基于 workspace 解析，与 WriteFile/EditFile 一致
        String resolvedPath = resolvePath(path);

        // 统一授权：目录范围与操作策略在一次决策里处理，只产生一张卡（A14）。
        if (securityGuard != null) {
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.FILE_READ,
                    resolvedPath, true, false,
                    "Agent 请求读取文件：" + resolvedPath, "read " + resolvedPath,
                    executionWorkspace.get(), executionWorkspace.get());
            if (policyError != null) throw new SecurityException(policyError);
        }

        try {
            Path filePath = Paths.get(resolvedPath);
            
            // 检查文件是否存在
            if (!Files.exists(filePath)) {
                return "文件不存在: " + path;
            }
            
            // 检查是否为常规文件
            if (!Files.isRegularFile(filePath)) {
                return "路径不是一个常规文件: " + path;
            }
            
            // 检查文件大小
            long fileSize = Files.size(filePath);
            if (fileSize > MAX_FILE_SIZE_BYTES) {
                return "文件过大（" + fileSize + " 字节），超过最大限制 " + MAX_FILE_SIZE_BYTES + " 字节";
            }
            return Files.readString(filePath);
        } catch (IOException e) {
            throw new ToolException("读取文件失败: " + e.getMessage(), e);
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

    /**
     * P2-FILE-01：相对路径统一基于 workspace 解析（与 WriteFile/EditFile 一致）。
     * 如果 guard 存在且路径不是绝对路径，则相对于 workspace 解析。
     */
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
