package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.knowledge.IngestSource;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.security.FileOperationApproval;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把本地文件或文本写入指定知识库（append），或用新内容替换同一来源的旧文档（replace）。
 *
 * <p>路径解析与 {@link WriteFileTool} 一致：相对路径基于当前执行 workspace；只允许
 * {@code .md/.txt/.markdown}，单份内容 ≤900KB。审批在读取文件内容之前完成（文件大小
 * 检查只读元数据）。replace 会删除旧分段，属于不可逆操作，descriptor 标记
 * {@code forceConfirmation(true)}，即使 FULL_AUTO 也必须人工确认。</p>
 */
public class KnowledgeBaseIngestTool implements Tool, SecurityApprovalAware, WorkspaceAware {

    public static final String NAME = "knowledge_base_ingest";

    static final long MAX_SOURCE_BYTES = 900L * 1024;
    private static final List<String> ALLOWED_EXTENSIONS = List.of(".md", ".txt", ".markdown");
    private static final List<String> SOURCE_KEY_METADATA_KEYS = List.of("source", "id", "url", "path");
    private static final int MAX_CANDIDATES = 10;

    private final KnowledgeBaseService service;
    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public KnowledgeBaseIngestTool(KnowledgeBaseService service) {
        this(service, null);
    }

    public KnowledgeBaseIngestTool(KnowledgeBaseService service, SecurityGuard securityGuard) {
        this.service = service;
        this.securityGuard = securityGuard;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "把本地文件（path）或文本（text）存进指定知识库；用户说\"存进知识库/记到知识库/导入知识库\"时用它。"
                + "mode=append 追加，mode=replace 用新内容替换同一来源的旧文档（会清理旧分段，需要人工确认）";
    }

    @Override
    public Map<String, Object> parameters() {
        List<String> kbIds = service.listKnowledgeBaseIds();

        Map<String, Object> kbParam = new HashMap<>();
        kbParam.put("type", "string");
        kbParam.put("description", "目标知识库名称（与知识库页显示的名称一致；不是物理集合名）");
        if (!kbIds.isEmpty()) {
            kbParam.put("enum", kbIds.toArray(new String[0]));
        }

        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "要入库的本地文件路径（相对路径按当前工作区解析）；"
                + "只支持 .md/.txt/.markdown，≤900KB。与 text 二选一");

        Map<String, Object> textParam = new HashMap<>();
        textParam.put("type", "string");
        textParam.put("description", "要入库的文本内容（UTF-8 ≤900KB）。与 path 二选一");

        Map<String, Object> titleParam = new HashMap<>();
        titleParam.put("type", "string");
        titleParam.put("description", "文档标题（可选；省略时由正文首行推断）");

        Map<String, Object> sourceParam = new HashMap<>();
        sourceParam.put("type", "string");
        sourceParam.put("description", "稳定来源标识（仅 text 使用；path 入库自动使用绝对路径）");

        Map<String, Object> modeParam = new HashMap<>();
        modeParam.put("type", "string");
        modeParam.put("enum", new String[]{"append", "replace"});
        modeParam.put("description", "append=追加（默认）；replace=替换同一来源的旧文档（不可逆，需人工确认）");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("knowledge_base", kbParam);
        properties.put("path", pathParam);
        properties.put("text", textParam);
        properties.put("title", titleParam);
        properties.put("source", sourceParam);
        properties.put("mode", modeParam);

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", new String[]{"knowledge_base"});
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        Map<String, Object> values = args == null ? Map.of() : args;

        String kbId = nonBlank(values.get("knowledge_base"));
        if (kbId == null) {
            return "错误: 必须指定 'knowledge_base'";
        }
        if (!service.exists(kbId)) {
            // 不回候选的话，模型只会把同一个错名字再试一遍；列出真实库名能让它自己改正。
            return "错误: 知识库 '" + kbId + "' 不存在" + candidatesHint();
        }

        String mode = nonBlank(values.get("mode"));
        mode = mode == null ? "append" : mode.toLowerCase(Locale.ROOT);
        if (!"append".equals(mode) && !"replace".equals(mode)) {
            return "错误: mode 只支持 append 或 replace";
        }
        boolean replace = "replace".equals(mode);

        String path = nonBlank(values.get("path"));
        String text = nonBlank(values.get("text"));
        if ((path == null) == (text == null)) {
            return "错误: path 与 text 必须二选一（只能提供一个）";
        }

        String title = nonBlank(values.get("title"));
        String sourceArg = nonBlank(values.get("source"));

        String absolutePath = null;
        if (path != null) {
            // 先解析、规范化，再校验扩展名：否则 `a.md/../evil.pdf` 这类写法会
            // 用未规范化的原始字符串通过扩展名检查，实际却读到 .pdf。
            try {
                absolutePath = Paths.get(resolveAgainstWorkspace(path)).toAbsolutePath().normalize().toString();
            } catch (InvalidPathException e) {
                return "错误: 非法路径: " + e.getMessage();
            } catch (RuntimeException e) {
                return "错误: 非法路径: " + (e.getMessage() == null ? path : e.getMessage());
            }
            if (!hasAllowedExtension(absolutePath)) {
                return "错误: 只允许入库 .md/.txt/.markdown 文件: " + path;
            }
            try {
                Path file = Paths.get(absolutePath);
                if (!Files.isRegularFile(file)) {
                    return "错误: 文件不存在或不是常规文件: " + path;
                }
                long size = Files.size(file);
                if (size > MAX_SOURCE_BYTES) {
                    return "错误: 文件过大（" + size + " 字节），超过最大限制 " + MAX_SOURCE_BYTES + " 字节";
                }
            } catch (IOException e) {
                return "错误: 读取文件信息失败: " + e.getMessage();
            }
        } else {
            long textBytes = text.getBytes(StandardCharsets.UTF_8).length;
            if (textBytes > MAX_SOURCE_BYTES) {
                return "错误: 内容过大（" + textBytes + " 字节），超过最大限制 " + MAX_SOURCE_BYTES + " 字节";
            }
        }

        // 来源元数据：path 一律使用规范化绝对路径；text 优先显式 source，其次 title:。
        Map<String, String> metadata = new LinkedHashMap<>();
        if (absolutePath != null) {
            metadata.put("source", absolutePath);
        } else if (sourceArg != null) {
            metadata.put("source", sourceArg);
        } else if (title != null) {
            metadata.put("source", "title:" + title);
        }

        // replace 目标在发起审批前解析：目标不存在/歧义时不应先给用户弹审批卡。
        TargetResult replaceTarget = null;
        if (replace) {
            replaceTarget = resolveReplaceTarget(kbId, absolutePath, sourceArg, title);
            if (replaceTarget.error() != null) {
                return replaceTarget.error();
            }
        }

        // 审批在读取文件内容之前完成；文本参数已经在内存中，不涉及额外读取。
        if (securityGuard != null) {
            String resolvedTarget = replaceTarget == null ? null
                    : replaceTarget.document().title() + "（" + documentKeyOf(replaceTarget.document()) + "）";
            String policyError = authorize(kbId, mode, replace, absolutePath, sourceArg, title, resolvedTarget);
            if (policyError != null) {
                throw new SecurityException(policyError);
            }
        }

        String content;
        try {
            content = absolutePath != null
                    ? Files.readString(Paths.get(absolutePath), StandardCharsets.UTF_8)
                    : text;
        } catch (IOException e) {
            return "错误: 读取文件失败: " + e.getMessage();
        }
        if (content == null || content.isBlank()) {
            return "错误: 入库内容不能为空";
        }
        long contentBytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (contentBytes > MAX_SOURCE_BYTES) {
            return "错误: 内容过大（" + contentBytes + " 字节），超过最大限制 " + MAX_SOURCE_BYTES + " 字节";
        }

        IngestSource ingestSource = new IngestSource(title, content, metadata);
        String sourceKey = resolveSourceKey(metadata, content);
        try {
            if (replace) {
                KnowledgeBaseService.ReplaceResult result =
                        service.replaceSource(kbId, documentKeyOf(replaceTarget.document()), ingestSource);
                return "知识库 '" + kbId + "' 替换成功（replace）：写入 " + result.chunks()
                        + " 个分段，清理旧分段 " + result.deletedChunks()
                        + " 个；sourceKey: " + sourceKey;
            }
            int chunks = service.ingest(kbId, List.of(ingestSource));
            return "知识库 '" + kbId + "' 入库成功（append）：写入 " + chunks
                    + " 个分段；sourceKey: " + sourceKey;
        } catch (KnowledgeBaseException e) {
            return "错误: " + e.getMessage();
        }
    }

    /** 构造并提交审批；返回非 null 表示拒绝原因。 */
    private String authorize(String kbId, String mode, boolean replace, String absolutePath,
                             String sourceArg, String title, String resolvedTarget) {
        String isolatedWorkspace = executionWorkspace.get();
        boolean isolated = FileOperationApproval.isIsolatedWorkspace(securityGuard, isolatedWorkspace);
        boolean isolatedViolation = absolutePath != null && isolated
                && securityGuard.checkWritePathWithinWorkspace(absolutePath, isolatedWorkspace) != null;
        boolean outsideWorkspace = absolutePath != null && !isolated
                && securityGuard.isPathOutsideWorkspace(absolutePath);

        String target = resolvedTarget != null ? resolvedTarget
                : (absolutePath != null ? absolutePath
                : (sourceArg != null ? sourceArg : (title != null ? title : kbId)));
        OperationDescriptor operation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .paths(absolutePath == null ? List.of() : List.of(absolutePath))
                .read(absolutePath != null)
                .write(true)
                .delete(replace)
                .risk(replace ? OperationDescriptor.Risk.HIGH : OperationDescriptor.Risk.NORMAL)
                .networkTargets(service.networkEndpoints())
                .withinWorkspace(absolutePath == null || isolated || !outsideWorkspace)
                .hardDeny(isolatedViolation)
                .forceConfirmation(replace)
                .authority(approvalExecutionContext.get(), approvalSessionKey.get())
                .build();
        return OperationApproval.check(securityGuard, approvalService, approvalSessionKey.get(),
                approvalExecutionContext.get(), operation,
                "Agent 请求" + (replace ? "替换" : "写入") + "知识库 '" + kbId + "' 的文档：" + target,
                name() + " " + mode + " " + target, executionWorkspace.get());
    }

    /**
     * replace 目标解析：path → 对应 sourceKey；否则 source 精确匹配（兼容冒号后的裸值）；
     * 否则唯一 title。0 个/多个都返回可读错误与候选 sourceKey。
     */
    private TargetResult resolveReplaceTarget(String kbId, String absolutePath,
                                              String sourceArg, String title) {
        if (absolutePath == null && sourceArg == null && title == null) {
            return TargetResult.error("错误: replace 需要 path、source 或 title 以定位目标文档");
        }

        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents(kbId);
        if (documents == null || documents.isEmpty()) {
            return TargetResult.error("错误: 知识库 '" + kbId + "' 还没有已登记的文档，无法 replace；请先用 append 入库");
        }

        List<KnowledgeBaseCatalog.DocumentEntry> matched;
        if (absolutePath != null) {
            matched = matchBySource(documents, "source:" + absolutePath, absolutePath);
        } else if (sourceArg != null) {
            matched = matchBySource(documents, sourceArg, sourceArg);
        } else if (title != null) {
            matched = new ArrayList<>();
            for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
                if (title.equals(document.title())) {
                    matched.add(document);
                }
            }
        } else {
            return TargetResult.error("错误: replace 需要 path、source 或 title 以定位目标文档");
        }

        if (matched.isEmpty()) {
            return TargetResult.error("错误: 未找到要替换的文档；可用 sourceKey: " + describeCandidates(documents));
        }
        if (matched.size() > 1) {
            return TargetResult.error("错误: 目标文档不唯一，请用 source 精确指定；候选: "
                    + describeCandidates(matched));
        }
        return TargetResult.ok(matched.get(0));
    }

    /** 按完整 sourceKey 或冒号后的裸值（如绝对路径）匹配登记条目。 */
    private static List<KnowledgeBaseCatalog.DocumentEntry> matchBySource(
            List<KnowledgeBaseCatalog.DocumentEntry> documents, String... candidates) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                wanted.add(candidate.strip());
            }
        }
        List<KnowledgeBaseCatalog.DocumentEntry> matched = new ArrayList<>();
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            String key = documentKeyOf(document);
            if (key == null) {
                continue;
            }
            if (wanted.contains(key) || wanted.contains(bareSourceValue(key))) {
                matched.add(document);
            }
        }
        return matched;
    }

    /** 库名写错时给出真实候选；没有库时告诉模型该让用户先建库。 */
    private String candidatesHint() {
        List<String> ids = service.listKnowledgeBaseIds();
        if (ids == null || ids.isEmpty()) {
            return "；当前还没有任何知识库，请让用户先在知识库页新建一个";
        }
        int limit = Math.min(ids.size(), MAX_CANDIDATES);
        return "；可用知识库: " + String.join("、", ids.subList(0, limit))
                + (ids.size() > limit ? " 等 " + ids.size() + " 个" : "");
    }

    private static String describeCandidates(List<KnowledgeBaseCatalog.DocumentEntry> documents) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            if (count >= MAX_CANDIDATES) {
                sb.append(" …（另有 ").append(documents.size() - MAX_CANDIDATES).append(" 篇未列出）");
                break;
            }
            if (count > 0) {
                sb.append("；");
            }
            sb.append(document.title()).append("（").append(documentKeyOf(document)).append("）");
            count++;
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }

    private static String documentKeyOf(KnowledgeBaseCatalog.DocumentEntry document) {
        String sourceKey = document.sourceKey();
        return sourceKey == null || sourceKey.isBlank() ? document.title() : sourceKey;
    }

    private static String bareSourceValue(String sourceKey) {
        int separator = sourceKey.indexOf(':');
        return separator >= 0 ? sourceKey.substring(separator + 1) : sourceKey;
    }

    private static String resolveSourceKey(Map<String, String> metadata, String content) {
        if (metadata != null) {
            for (String key : SOURCE_KEY_METADATA_KEYS) {
                String value = metadata.get(key);
                if (value != null && !value.isBlank()) {
                    return key + ":" + value.strip();
                }
            }
        }
        return "sha256:" + sha256(content);
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static boolean hasAllowedExtension(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        for (String extension : ALLOWED_EXTENSIONS) {
            if (lower.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    private static String nonBlank(Object value) {
        if (!(value instanceof String string)) {
            return null;
        }
        String trimmed = string.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 相对路径统一基于执行 workspace 解析（与 WriteFileTool 一致）。 */
    private String resolveAgainstWorkspace(String path) {
        if (Paths.get(path).isAbsolute()) {
            return path;
        }
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) {
            return Paths.get(base, path).normalize().toString();
        }
        if (securityGuard == null) {
            return path;
        }
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }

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

    private record TargetResult(KnowledgeBaseCatalog.DocumentEntry document, String error) {
        static TargetResult ok(KnowledgeBaseCatalog.DocumentEntry document) {
            return new TargetResult(document, null);
        }

        static TargetResult error(String message) {
            return new TargetResult(null, message);
        }
    }
}
