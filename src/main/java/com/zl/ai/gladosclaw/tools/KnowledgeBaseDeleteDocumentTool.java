package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按来源标识（source）或唯一标题（title）删除一篇知识库文档的全部分段。
 *
 * <p>不可逆：descriptor 始终标记 {@code forceConfirmation(true)}，策略引擎会在
 * FULL_AUTO 快捷放行之前返回 ASK，因此任何审批模式都需要人工确认。这里不提供
 * "删除整个知识库" 的能力。</p>
 */
public class KnowledgeBaseDeleteDocumentTool implements Tool, SecurityApprovalAware {

    public static final String NAME = "knowledge_base_delete_document";

    private static final int MAX_CANDIDATES = 10;

    private final KnowledgeBaseService service;
    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();

    public KnowledgeBaseDeleteDocumentTool(KnowledgeBaseService service) {
        this(service, null);
    }

    public KnowledgeBaseDeleteDocumentTool(KnowledgeBaseService service, SecurityGuard securityGuard) {
        this.service = service;
        this.securityGuard = securityGuard;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "删除知识库中的一篇文档（按 source 来源标识或唯一 title），会删除该文档的全部分段；"
                + "不可逆，必须经人工确认。不能删除整个知识库";
    }

    @Override
    public Map<String, Object> parameters() {
        List<String> kbIds = service.listKnowledgeBaseIds();

        Map<String, Object> kbParam = new HashMap<>();
        kbParam.put("type", "string");
        kbParam.put("description", "目标知识库名称");
        if (!kbIds.isEmpty()) {
            kbParam.put("enum", kbIds.toArray(new String[0]));
        }

        Map<String, Object> sourceParam = new HashMap<>();
        sourceParam.put("type", "string");
        sourceParam.put("description", "文档来源标识 sourceKey，或冒号后的裸值（如绝对路径）");

        Map<String, Object> titleParam = new HashMap<>();
        titleParam.put("type", "string");
        titleParam.put("description", "文档标题（必须唯一；与 source 至少提供一个）");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("knowledge_base", kbParam);
        properties.put("source", sourceParam);
        properties.put("title", titleParam);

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
            return "错误: 知识库 '" + kbId + "' 不存在";
        }

        String source = nonBlank(values.get("source"));
        String title = nonBlank(values.get("title"));
        if (source == null && title == null) {
            return "错误: source 与 title 至少提供一个";
        }

        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents(kbId);
        if (documents == null) {
            documents = List.of();
        }
        TargetResult target = resolveTarget(documents, source, title);
        if (target.error() != null) {
            return target.error();
        }

        if (securityGuard != null) {
            OperationDescriptor operation = OperationDescriptor.builder(name(),
                            OperationDescriptor.OperationKind.NETWORK_REQUEST)
                    .read(true)
                    .delete(true)
                    .risk(OperationDescriptor.Risk.HIGH)
                    .networkTargets(service.networkEndpoints())
                    .withinWorkspace(true)
                    .forceConfirmation(true)
                    .authority(approvalExecutionContext.get(), approvalSessionKey.get())
                    .build();
            String policyError = OperationApproval.check(securityGuard, approvalService,
                    approvalSessionKey.get(), approvalExecutionContext.get(), operation,
                    "Agent 请求删除知识库 '" + kbId + "' 的文档："
                            + target.document().title() + "（" + documentKeyOf(target.document()) + "）",
                    name() + " " + kbId + " " + documentKeyOf(target.document()),
                    null);
            if (policyError != null) {
                throw new SecurityException(policyError);
            }
        }

        try {
            int deletedChunks = service.deleteDocument(kbId, documentKeyOf(target.document()));
            return "已删除知识库 '" + kbId + "' 的文档「" + target.document().title()
                    + "」（" + documentKeyOf(target.document()) + "），共 " + deletedChunks + " 个分段";
        } catch (KnowledgeBaseException e) {
            return "错误: " + e.getMessage();
        }
    }

    /**
     * 目标解析：source 先精确匹配 sourceKey，再匹配冒号后的裸值；没有 source 时按 title
     * 精确匹配且必须唯一。0 个/多个都返回最多 10 条候选（title + sourceKey）。
     */
    private static TargetResult resolveTarget(List<KnowledgeBaseCatalog.DocumentEntry> documents,
                                              String source, String title) {
        List<KnowledgeBaseCatalog.DocumentEntry> matched = new ArrayList<>();
        if (source != null) {
            matched = matchBySource(documents, source);
            if (matched.isEmpty()) {
                return TargetResult.error("错误: 未找到 source 为 '" + source + "' 的文档；候选: "
                        + describeCandidates(documents));
            }
        } else {
            for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
                if (title.equals(document.title())) {
                    matched.add(document);
                }
            }
            if (matched.isEmpty()) {
                return TargetResult.error("错误: 未找到标题为「" + title + "」的文档；候选: "
                        + describeCandidates(documents));
            }
        }

        if (matched.size() > 1) {
            return TargetResult.error("错误: 匹配到多篇文档（不唯一），无法安全删除，请用 sourceKey 精确指定；候选: "
                    + describeCandidates(matched));
        }
        return TargetResult.ok(matched.get(0));
    }

    /** 完整 sourceKey 或冒号后的裸值（如绝对路径）精确匹配。 */
    private static List<KnowledgeBaseCatalog.DocumentEntry> matchBySource(
            List<KnowledgeBaseCatalog.DocumentEntry> documents, String source) {
        String wanted = source.strip();
        List<KnowledgeBaseCatalog.DocumentEntry> matched = new ArrayList<>();
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            String key = documentKeyOf(document);
            if (key == null) {
                continue;
            }
            if (key.equals(wanted) || bareSourceValue(key).equals(wanted)) {
                matched.add(document);
            }
        }
        return matched;
    }

    private static String describeCandidates(List<KnowledgeBaseCatalog.DocumentEntry> documents) {
        if (documents == null || documents.isEmpty()) {
            return "（无已登记文档）";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            if (count >= MAX_CANDIDATES) {
                sb.append("；……（另有 ").append(documents.size() - MAX_CANDIDATES).append(" 篇未列出）");
                break;
            }
            if (count > 0) {
                sb.append("；");
            }
            sb.append(document.title()).append("（").append(documentKeyOf(document)).append("）");
            count++;
        }
        return sb.toString();
    }

    private static String documentKeyOf(KnowledgeBaseCatalog.DocumentEntry document) {
        String sourceKey = document.sourceKey();
        return sourceKey == null || sourceKey.isBlank() ? document.title() : sourceKey;
    }

    private static String bareSourceValue(String sourceKey) {
        int separator = sourceKey.indexOf(':');
        return separator >= 0 ? sourceKey.substring(separator + 1) : sourceKey;
    }

    private static String nonBlank(Object value) {
        if (!(value instanceof String string)) {
            return null;
        }
        String trimmed = string.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) approvalExecutionContext.remove(); else approvalExecutionContext.set(context);
    }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); approvalExecutionContext.remove(); }

    private record TargetResult(KnowledgeBaseCatalog.DocumentEntry document, String error) {
        static TargetResult ok(KnowledgeBaseCatalog.DocumentEntry document) {
            return new TargetResult(document, null);
        }

        static TargetResult error(String message) {
            return new TargetResult(null, message);
        }
    }
}
