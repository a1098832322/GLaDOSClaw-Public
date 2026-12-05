package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.ApprovalCardSanitizer;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * 文件编辑工具 - 通过替换文本来编辑文件
 * 
 * 这个工具允许Agent精确地修改文件内容，通过查找并替换特定的文本片段。
 * 这是比 write_file 更安全的编辑方式，因为它只修改需要更改的部分。
 * 
 * 核心功能：
 * - 精确文本匹配：old_text 必须在文件中完全匹配（包括空白字符）
 * - 唯一性检查：确保 old_text 在文件中只出现一次，避免意外替换
 * - 原子操作：要么成功完成替换，要么文件保持不变
 * 
 * 安全特性：
 * - 可配置目录限制，防止编辑工作空间外的文件
 * - 路径规范化处理，防止目录遍历攻击
 * - 详细的错误信息，帮助定位问题
 * 
 * 使用场景：
 * - 修改代码文件中的特定函数
 * - 更新配置文件中的特定设置
 * - 修复文档中的错误
 * - 调整模板中的占位符
 * 
 * 注意事项：
 * - old_text 必须与文件中的内容完全匹配，包括空格和换行符
 * - 如果 old_text 出现多次，需要提供更多上下文使其唯一
 * - 建议先用 read_file 查看文件内容，再进行编辑
 */
public class EditFileTool implements Tool, SecurityApprovalAware, WorkspaceAware {
    
    private final SecurityGuard securityGuard;
    // 已废弃：使用 SecurityGuard 代替
    private final String allowedDir;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    /**
     * 创建无目录限制的编辑工具
     */
    public EditFileTool() {
        this.securityGuard = null;
        this.allowedDir = null;
    }
    
    /**
     * 创建带 SecurityGuard 的编辑工具
     */
    public EditFileTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
        this.allowedDir = null;
    }
    
    /**
     * 创建带目录限制的编辑工具（已废弃：使用 SecurityGuard 代替）
     * 
     * @param allowedDir 允许编辑的目录路径
     */
    @Deprecated
    public EditFileTool(String allowedDir) {
        this.securityGuard = null;
        this.allowedDir = allowedDir;
    }
    
    @Override
    public String name() {
        return "edit_file";
    }
    
    @Override
    public String description() {
        return "通过替换文本来编辑文件。old_text 必须完全匹配文件中的内容。";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        
        Map<String, Object> properties = new HashMap<>();
        
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要编辑的文件路径");
        properties.put("path", pathParam);
        
        Map<String, Object> oldTextParam = new HashMap<>();
        oldTextParam.put("type", "string");
        oldTextParam.put("description", "要查找并替换的确切文本");
        properties.put("old_text", oldTextParam);
        
        Map<String, Object> newTextParam = new HashMap<>();
        newTextParam.put("type", "string");
        newTextParam.put("description", "用于替换的文本");
        properties.put("new_text", newTextParam);
        
        params.put("properties", properties);
        params.put("required", new String[]{"path", "old_text", "new_text"});
        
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
        // 参数验证
        String path = (String) args.get("path");
        String oldText = (String) args.get("old_text");
        String newText = (String) args.get("new_text");
        
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("路径参数是必需的");
        }
        if (oldText == null) {
            throw new IllegalArgumentException("old_text 参数是必需的");
        }
        if (newText == null) {
            throw new IllegalArgumentException("new_text 参数是必需的");
        }
        
        // 将相对路径解析为相对于 workspace 的绝对路径，防止路径被解析到 JVM 工作目录
        String resolvedPathString = resolveAgainstWorkspace(path);
        Path resolvedPath = Paths.get(resolvedPathString).normalize();

        // 使用 allowedDir 进行旧式检查
        if (securityGuard == null && allowedDir != null && !allowedDir.isEmpty()) {
            Path allowedPath = Paths.get(allowedDir).toAbsolutePath().normalize();
            if (!resolvedPath.startsWith(allowedPath)) {
                throw new SecurityException("路径 " + path + " 在允许目录 " + allowedDir + " 之外");
            }
        }
        
        // 检查文件是否存在
        if (!Files.exists(resolvedPath)) {
            throw new IllegalArgumentException("文件未找到: " + path);
        }
        
        // 读取文件内容
        String content;
        try {
            content = Files.readString(resolvedPath);
        } catch (IOException e) {
            throw new ToolException("读取文件失败: " + e.getMessage(), e);
        }
        
        // 检查 old_text 是否存在
        if (!content.contains(oldText)) {
            throw new IllegalArgumentException("old_text 在文件中未找到。请确保它完全匹配，包括空格和换行符。");
        }
        
        // 检查 old_text 是否唯一
        int count = countOccurrences(content, oldText);
        if (count > 1) {
            throw new IllegalArgumentException("old_text 在文件中出现了 " + count + " 次。请提供更多上下文使其唯一。");
        }
        
        // 执行替换
        String newContent = content.replace(oldText, newText);

        // 使用 SecurityGuard 进行安全检查（推荐）。审批卡必须看到实际变更，
        // 因此授权检查放在读取并验证 old_text 之后、写入之前。
        if (securityGuard != null) {
            String isolatedWorkspace = executionWorkspace.get();
            boolean isolated = com.zl.ai.gladosclaw.security.FileOperationApproval
                    .isIsolatedWorkspace(securityGuard, isolatedWorkspace);
            OperationDescriptor operation = OperationDescriptor.builder(name(),
                            OperationDescriptor.OperationKind.FILE_EDIT)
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
                        resolvedPathString, content, newContent));
            }
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.FILE_EDIT,
                    resolvedPathString, true, true,
                    "Agent 请求修改项目文件：" + resolvedPathString,
                    "edit " + resolvedPathString, isolatedWorkspace, isolatedWorkspace);
            if (policyError != null) throw new SecurityException(policyError);
        }

        // 写入文件
        try {
            Files.writeString(resolvedPath, newContent);
            return "成功编辑 " + path;
        } catch (IOException e) {
            throw new ToolException("写入文件失败: " + e.getMessage(), e);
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
     * 计算子字符串在文本中出现的次数
     * 
     * @param text 要搜索的文本
     * @param substring 要查找的子字符串
     * @return 出现次数
     */
    private int countOccurrences(String text, String substring) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(substring, index)) != -1) {
            count++;
            index += substring.length();
        }
        return count;
    }
}
