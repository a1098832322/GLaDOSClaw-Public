package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.OutboundMediaPolicy;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 显式文件发送工具（FR-BOT-M04）。
 *
 * <p>这是"本轮可外发产出物"的唯一显式语义：只有经过本工具登记的文件才会进入
 * BOT 出站附件。普通工具读取到的文件不会自动发送，避免模型把任意读取结果
 * 当成可外发文件。</p>
 *
 * <p>两道闸门缺一不可：</p>
 * <ol>
 *   <li>本工具走 {@link OperationApproval} 的操作级授权——"向外部渠道发送本地文件"
 *       在远程安全策略下默认需要人工确认，并在无 UI 回退时转为拒绝；</li>
 *   <li>附件在真正发送前还要过 {@link OutboundMediaPolicy} 的路径包含性、
 *       敏感目录、大小、数量与 MIME 校验。</li>
 * </ol>
 */
public class SendFileTool implements Tool, OutboundAttachmentProducer,
        SecurityApprovalAware, WorkspaceAware {

    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    /** 本次执行登记的出站附件（仅执行线程可见，见 {@link OutboundAttachmentProducer}）。 */
    private final ThreadLocal<List<OutboundAttachment>> attachedFiles = new ThreadLocal<>();

    public SendFileTool() {
        this(null);
    }

    public SendFileTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
    }

    @Override
    public String name() {
        return "send_file";
    }

    @Override
    public String description() {
        return "把工作空间内的文件作为附件发送给当前用户（图片、PDF、TXT、ZIP 等）。"
                + "只有确实需要用户拿到文件本体时才使用；文件必须位于工作空间内，"
                + "可执行文件与敏感目录下的文件会被拒绝。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new HashMap<>();
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要发送的文件路径（工作空间内，相对或绝对路径均可）");
        properties.put("path", pathParam);

        Map<String, Object> captionParam = new HashMap<>();
        captionParam.put("type", "string");
        captionParam.put("description", "可选的附件说明，会随附件一起展示给用户");
        properties.put("caption", captionParam);

        params.put("properties", properties);
        params.put("required", new String[]{"path"});
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        Object rawPath = args == null ? null : args.get("path");
        if (rawPath == null || String.valueOf(rawPath).isBlank()) {
            throw new IllegalArgumentException("path 参数是必需的");
        }
        String resolved = resolvePath(String.valueOf(rawPath).trim());
        String caption = args.get("caption") == null ? "" : String.valueOf(args.get("caption")).trim();

        Path workspace = workspaceRoot();
        Path contained = OutboundMediaPolicy.resolveContainedFile(resolved, workspace);
        if (contained == null) {
            return "Error: 只能发送受控工作空间内的普通文件：" + resolved;
        }
        if (OutboundMediaPolicy.touchesSensitivePath(contained)) {
            return "Error: 该文件位于敏感目录（凭据/密钥/系统状态），不允许外发";
        }
        String fileName = contained.getFileName().toString();
        String mimeType = OutboundMediaPolicy.guessMimeType(fileName);
        if (OutboundMediaPolicy.isExecutable(fileName, mimeType)) {
            return "Error: 可执行文件默认不允许外发：" + fileName;
        }

        // 操作级授权：向外部渠道发送本地文件属于外部副作用，远程策略下默认需确认。
        if (securityGuard != null) {
            boolean outsideWorkspace = securityGuard.isPathOutsideWorkspace(contained.toString());
            OperationDescriptor operation = OperationDescriptor.builder(name(),
                            OperationDescriptor.OperationKind.NETWORK_REQUEST)
                    .action("send_file")
                    .path(contained.toString())
                    .read(true)
                    .externalSideEffect(true)
                    .risk(OperationDescriptor.Risk.NORMAL)
                    .withinWorkspace(!outsideWorkspace)
                    .authority(approvalExecutionContext.get(), approvalSessionKey.get())
                    .build();
            String policyError = OperationApproval.check(securityGuard, approvalService,
                    approvalSessionKey.get(), approvalExecutionContext.get(), operation,
                    "Agent 请求把工作空间文件发送给用户：" + fileName,
                    "send_file " + contained, contained.toString());
            if (policyError != null) throw new SecurityException(policyError);
        }

        long size;
        try {
            size = Files.size(contained);
        } catch (java.io.IOException e) {
            return "Error: 无法读取文件大小：" + fileName;
        }
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE)
                .fileName(fileName)
                .mimeType(mimeType)
                .sizeBytes(size)
                .workspacePath(contained.toString())
                .caption(caption.isEmpty() ? null : caption)
                .build();
        register(attachment);
        return "已登记待发送附件：" + fileName + "（" + size + " 字节）";
    }

    private void register(OutboundAttachment attachment) {
        List<OutboundAttachment> current = attachedFiles.get();
        if (current == null) {
            current = new ArrayList<>();
            attachedFiles.set(current);
        }
        current.add(attachment);
    }

    // ==================== OutboundAttachmentProducer ====================

    @Override
    public List<OutboundAttachment> drainOutboundAttachments() {
        List<OutboundAttachment> attachments = attachedFiles.get();
        attachedFiles.remove();
        return attachments == null ? List.of() : List.copyOf(attachments);
    }

    // ==================== SecurityApprovalAware / WorkspaceAware ====================

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) approvalExecutionContext.remove(); else approvalExecutionContext.set(context);
    }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); approvalExecutionContext.remove(); }
    @Override public void setExecutionWorkspace(String workspace) {
        if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace);
    }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }

    /** 相对路径基于当前执行工作空间解析，与 read_file/write_file 同口径。 */
    private String resolvePath(String path) {
        Path candidate = Paths.get(path);
        if (candidate.isAbsolute()) return path;
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) return Paths.get(base, path).normalize().toString();
        if (securityGuard == null || securityGuard.getWorkspace() == null) return path;
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }

    private Path workspaceRoot() {
        String base = executionWorkspace.get();
        if (base == null || base.isBlank()) {
            base = securityGuard == null ? null : securityGuard.getWorkspace();
        }
        if (base == null || base.isBlank()) return null;
        try {
            return Paths.get(base.replace("~", System.getProperty("user.home")))
                    .toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
