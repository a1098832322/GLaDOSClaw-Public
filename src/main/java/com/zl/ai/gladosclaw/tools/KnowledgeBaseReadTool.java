package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读取知识库中一篇文档的正文，支持按字符偏移续读。
 *
 * <p>与 {@code knowledge_base_search} 的分工：检索返回的是若干条摘录（BM25 或向量命中），
 * 适合"我大概知道要找什么"；读取返回的是<b>连续正文</b>，适合"我已经定位到这篇文档，要整段
 * 读一遍"。没有这一步，模型拿到分段摘录后常常只能引用零散片段，或者反复检索同一篇文档的不同
 * 片段——两者叠加才是完整的读取链路。</p>
 *
 * <p>只读本地分段存储，不触达向量库/embedding 服务，因此无需审批；错误以「错误: ...」前缀
 * 返回而不是抛异常，让模型能读到原因（例如文档正文未在本机留存）并自行改用检索。</p>
 */
public class KnowledgeBaseReadTool implements Tool {

    public static final String NAME = "knowledge_base_read";

    private final KnowledgeBaseService service;

    public KnowledgeBaseReadTool(KnowledgeBaseService service) {
        this.service = service;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "读取知识库中一篇文档的正文（按 documentId/title/source 定位），支持用 offset/length 续读长文档";
    }

    @Override
    public Map<String, Object> parameters() {
        List<String> kbIds = service.listKnowledgeBaseIds();

        Map<String, Object> kbParam = new LinkedHashMap<>();
        kbParam.put("type", "string");
        kbParam.put("description", kbIds.isEmpty()
                ? "文档所在的知识库名称（当前没有已创建的知识库）"
                : "文档所在的知识库名称");
        if (!kbIds.isEmpty()) {
            kbParam.put("enum", kbIds.toArray(new String[0]));
        }

        Map<String, Object> documentParam = new LinkedHashMap<>();
        documentParam.put("type", "string");
        documentParam.put("description",
                "目标文档：documentId（推荐，来自 knowledge_base_list）、sourceKey 或精确标题");

        Map<String, Object> offsetParam = new LinkedHashMap<>();
        offsetParam.put("type", "integer");
        offsetParam.put("description", "可选：起始字符偏移，默认 0；续读时填上次返回的 offset+length");

        Map<String, Object> lengthParam = new LinkedHashMap<>();
        lengthParam.put("type", "integer");
        lengthParam.put("description", "可选：本次最多返回的字符数，默认 4000，上限 12000");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("knowledge_base", kbParam);
        properties.put("document", documentParam);
        properties.put("offset", offsetParam);
        properties.put("length", lengthParam);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", new String[]{"knowledge_base", "document"});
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
        String document = nonBlank(values.get("document"));
        if (document == null) {
            return "错误: 必须指定 'document'（documentId / sourceKey / 标题）";
        }

        int offset = intArg(values.get("offset"), 0);
        int length = intArg(values.get("length"), 0);

        try {
            KnowledgeBaseService.DocumentContent content =
                    service.readDocument(kbId, document, offset, length);
            return format(content);
        } catch (KnowledgeBaseException e) {
            return "错误: " + e.getMessage();
        }
    }

    private static String format(KnowledgeBaseService.DocumentContent content) {
        String title = content.title() == null || content.title().isBlank()
                ? "（无标题）" : content.title();
        String documentId = content.documentId() == null || content.documentId().isBlank()
                ? "-" : content.documentId();
        int end = content.offset() + content.text().length();
        StringBuilder sb = new StringBuilder();
        sb.append("文档「").append(title).append("」（documentId: ").append(documentId).append("）\n");
        sb.append("字符范围: ").append(content.offset()).append('-').append(end)
                .append(" / 共 ").append(content.totalChars()).append(" 字");
        if (content.hasMore()) {
            sb.append("（未完，续读请传 offset=").append(end).append("）");
        } else {
            sb.append("（已到末尾）");
        }
        sb.append("\n\n");
        sb.append(content.text());
        return sb.toString();
    }

    private static String nonBlank(Object value) {
        if (!(value instanceof String string)) {
            return null;
        }
        String trimmed = string.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int intArg(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String string && !string.isBlank()) {
            try {
                return Integer.parseInt(string.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
        return fallback;
    }
}
