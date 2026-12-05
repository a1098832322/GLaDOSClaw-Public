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
import com.zl.ai.gladosclaw.security.ApprovalCardSanitizer;

/**
 * 文件写入工具
 * 
 * 允许Agent向本地文件系统写入内容。
 * 支持创建新文件和覆盖现有文件。
 * 
 * 功能特点：
 * - 自动创建父目录（如果不存在）
 * - 支持写入任意文本内容
 * - 提供明确的成功/失败反馈
 * 
 * 安全考虑：
 * - 目前没有路径限制，未来可添加工作空间限制
 * - 建议在生产环境中限制可写入的目录范围
 * - 应考虑添加文件大小限制防止磁盘填满
 * 
 * 使用场景：
 * - 生成配置文件
 * - 创建代码文件
 * - 保存处理结果
 * - 记录日志信息
 * - 编辑现有文件内容
 */
public class WriteFileTool implements Tool, SecurityApprovalAware, WorkspaceAware {
    
    private static final long MAX_CONTENT_SIZE_BYTES = 10 * 1024 * 1024; // 10MB
    
    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public WriteFileTool() {
        this.securityGuard = null;
    }
    
    public WriteFileTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
    }
    
    @Override
    public String name() {
        return "write_file";
    }
    
    @Override
    public String description() {
        return "将内容写入文件";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        
        Map<String, Object> properties = new HashMap<>();
        
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要写入的文件路径");
        properties.put("path", pathParam);
        
        Map<String, Object> contentParam = new HashMap<>();
        contentParam.put("type", "string");
        contentParam.put("description", "要写入文件的内容");
        properties.put("content", contentParam);
        
        params.put("properties", properties);
        params.put("required", new String[]{"path", "content"});
        
        return params;
    }
    
    /**
     * 将路径解析为相对于 workspace 的绝对路径。
     *
     * 当 AI 传入相对路径（如 "foo.md"）时，若直接交给 SecurityGuard 检查，
     * JVM 会将其解析到当前工作目录而非 workspace，导致路径落在 workspace 之外被拦截。
     * 此方法确保相对路径始终基于 workspace 解析。
     */
    private String resolveAgainstWorkspace(String path) {
        if (Paths.get(path).isAbsolute()) {
            return path;
        }
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) return Paths.get(base, path).normalize().toString();
        if (securityGuard == null) return path;
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String path = (String) args.get("path");
        String content = (String) args.get("content");
        
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("路径参数是必需的");
        }
        if (content == null) {
            throw new IllegalArgumentException("内容参数是必需的");
        }
        
        // 将相对路径解析为相对于 workspace 的绝对路径，防止路径被解析到 JVM 工作目录
        String resolvedPathString = resolveAgainstWorkspace(path);

        // 统一授权：目录范围与操作策略在一次决策里处理，只产生一张卡（A14）。
        if (securityGuard != null) {
            String isolatedWorkspace = executionWorkspace.get();
            boolean isolated = com.zl.ai.gladosclaw.security.FileOperationApproval
                    .isIsolatedWorkspace(securityGuard, isolatedWorkspace);
            String oldContent = "";
            try {
                if (Files.isRegularFile(Paths.get(resolvedPathString))) {
                    oldContent = Files.readString(Paths.get(resolvedPathString));
                }
            } catch (IOException ignored) {
                // The write policy still decides; an unavailable preview is not authorization.
            }
            OperationDescriptor operation = OperationDescriptor.builder(name(),
                            OperationDescriptor.OperationKind.FILE_WRITE)
                    .path(resolvedPathString).write(true).read(true)
                    .risk(OperationDescriptor.Risk.NORMAL)
                    .withinWorkspace(isolated
                            || !securityGuard.isPathOutsideWorkspace(resolvedPathString))
                    .hardDeny(isolated
                            && securityGuard.checkWritePathWithinWorkspace(resolvedPathString, isolatedWorkspace) != null)
                    .authority(approvalExecutionContext.get(), approvalSessionKey.get())
                    .build();
            if (approvalService != null) {
                approvalService.registerPreview(operation, ApprovalCardSanitizer.diff(
                        resolvedPathString, oldContent, content));
            }
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.FILE_WRITE,
                    resolvedPathString, true, true,
                    "Agent 请求修改项目文件：" + resolvedPathString,
                    "write " + resolvedPathString, isolatedWorkspace, isolatedWorkspace);
            if (policyError != null) throw new SecurityException(policyError);
        }

        // 检查内容大小
        long contentBytes = content.getBytes().length;
        if (contentBytes > MAX_CONTENT_SIZE_BYTES) {
            return "写入内容过大（" + contentBytes + " 字节），超过最大限制 " + MAX_CONTENT_SIZE_BYTES + " 字节";
        }
        
        try {
            Path filePath = Paths.get(resolvedPathString);
            Path parentDir = filePath.getParent();
            if (parentDir != null) {
                Files.createDirectories(parentDir);
            }
            Files.writeString(filePath, content);
            return "文件写入成功";
        } catch (IOException e) {
            return "写入文件失败: " + e.getMessage();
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
}
