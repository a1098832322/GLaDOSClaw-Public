package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 列出知识库与其中的文档清单，返回可被 {@code knowledge_base_read} 直接消费的 documentId。
 *
 * <p>为什么不复用系统提示里的目录：那段目录为了控制长度只列标题、且不带 documentId，
 * 模型看得到"有这篇文档"却没法把它变成一次读取操作。本工具是那条链路的补全——先 list
 * 拿到 documentId，再 read 读正文，都不依赖向量库。</p>
 *
 * <p>只读本地 Catalog（纯内存、无 IO、不触达向量库或 embedding 服务），因此本地索引轨和
 * 向量轨行为完全一致，也不需要审批。</p>
 */
public class KnowledgeBaseListTool implements Tool {

    public static final String NAME = "knowledge_base_list";

    /** 单次列出的文档上限：超出时提示用 search 或缩小范围，避免把上下文撑爆。 */
    static final int MAX_DOCUMENTS = 200;

    private final KnowledgeBaseService service;

    public KnowledgeBaseListTool(KnowledgeBaseService service) {
        this.service = service;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "列出知识库及其中的文档（含 documentId）。不带参数时列出全部知识库；"
                + "指定知识库时列出该库的文档清单。documentId 可直接传给 knowledge_base_read 读正文";
    }

    @Override
    public Map<String, Object> parameters() {
        List<String> kbIds = service.listKnowledgeBaseIds();

        Map<String, Object> kbParam = new LinkedHashMap<>();
        kbParam.put("type", "string");
        kbParam.put("description", kbIds.isEmpty()
                ? "可选：要列出的知识库名称（当前没有已创建的知识库）"
                : "可选：要列出的知识库名称；留空则列出全部知识库");
        if (!kbIds.isEmpty()) {
            kbParam.put("enum", kbIds.toArray(new String[0]));
        }

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("knowledge_base", kbParam);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        // 全部参数可选：无参调用就是"看看有哪些知识库"。
        schema.put("required", new String[0]);
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        Object kbArg = args == null ? null : args.get("knowledge_base");
        String kbId = kbArg instanceof String s && !s.isBlank() ? s.trim() : null;

        if (kbId == null) {
            return listAll();
        }
        if (!service.exists(kbId)) {
            return "错误: 知识库 '" + kbId + "' 不存在；当前知识库: "
                    + (service.listKnowledgeBaseIds().isEmpty()
                            ? "（无）" : String.join("、", service.listKnowledgeBaseIds()));
        }
        return listDocuments(kbId);
    }

    private String listAll() {
        List<String> kbIds = service.listKnowledgeBaseIds();
        if (kbIds.isEmpty()) {
            return "当前没有已创建的知识库";
        }
        StringBuilder sb = new StringBuilder("共 " + kbIds.size() + " 个知识库：\n");
        for (String kbId : kbIds) {
            sb.append("- 「").append(kbId).append("」（")
                    .append(service.isLocal(kbId) ? "本地索引" : "向量库")
                    .append("，").append(service.documentCount(kbId)).append(" 篇文档）\n");
        }
        sb.append("\n要查看某个库的文档清单（含 documentId），用 knowledge_base_list 指定 knowledge_base；")
                .append("要找具体内容，用 knowledge_base_search。");
        return sb.toString();
    }

    private String listDocuments(String kbId) {
        List<KnowledgeBaseCatalog.DocumentEntry> documents = service.documents(kbId);
        if (documents == null || documents.isEmpty()) {
            return "知识库 '" + kbId + "' 中还没有已登记的文档";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("知识库 '").append(kbId).append("' 共 ").append(documents.size()).append(" 篇文档");
        if (documents.size() > MAX_DOCUMENTS) {
            sb.append("，以下列出前 ").append(MAX_DOCUMENTS).append(" 篇");
        }
        sb.append("（用 knowledge_base_read 按 documentId 读正文）：\n");

        int listed = 0;
        for (KnowledgeBaseCatalog.DocumentEntry document : documents) {
            if (document == null) continue;
            if (listed >= MAX_DOCUMENTS) break;
            sb.append('\n').append(++listed).append(". ");
            sb.append(displayTitle(document)).append('\n');
            sb.append("   documentId: ").append(blankToDash(document.documentId())).append('\n');
            String path = document.relativePath() == null || document.relativePath().isBlank()
                    ? "" : document.relativePath();
            if (!path.isEmpty()) {
                sb.append("   路径: ").append(path).append('\n');
            }
            sb.append("   分段: ").append(document.chunkCount()).append('\n');
        }
        return sb.toString();
    }

    /** 标题为空时退回 sourceKey/relativePath，保证清单里每一条都能被指认。 */
    private static String displayTitle(KnowledgeBaseCatalog.DocumentEntry document) {
        if (document.title() != null && !document.title().isBlank()) {
            return document.title();
        }
        if (document.relativePath() != null && !document.relativePath().isBlank()) {
            return document.relativePath();
        }
        if (document.sourceKey() != null && !document.sourceKey().isBlank()) {
            return document.sourceKey();
        }
        return "（无标题）";
    }

    private static String blankToDash(String value) {
        return value == null || value.isBlank() ? "（旧版登记，无 documentId）" : value;
    }
}
