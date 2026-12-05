package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorHit;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 检索用户配置的本地知识库（本地关键词索引或向量语义检索，取决于该知识库的存储方式）。
 *
 * <p>知识库功能是否启用由 {@link KnowledgeBaseService} 决定——3.0.x 起「本地索引」是默认
 * 实现，不需要向量库/embedding 配置，因此只要知识库启用本工具就会被注册（见
 * {@code CliCommand.registerTools}）；向量轨只是同一入口的另一种实现，不改变调用方式。
 * {@link #execute} 对未启用/知识库不存在等场景返回「错误: ...」前缀字符串而非抛出受检异常，
 * 让模型可以读到错误原因并自行决定是否重试或换一个知识库——与 {@code WebSearchTool}
 * 对配置缺失的处理方式一致。</p>
 */
public class KnowledgeBaseSearchTool implements Tool {

    /** 工具名常量，供就绪状态监听器动态 unregister 时引用，避免裸字符串散落各处。 */
    public static final String NAME = "knowledge_base_search";

    /**
     * 机器可读的来源 footer 前缀/后缀。footer 固定追加在工具输出最后一行，
     * 内容只来自工具自己的 {@link VectorHit#metadata()} 与真实 kbId，正文无法伪造
     * （正文里即使出现同形 marker，真正的 footer 也在其后且位于输出末尾）。
     */
    public static final String CITATION_FOOTER_PREFIX = "<!--glados-kb-citations:";
    static final String CITATION_FOOTER_SUFFIX = "-->";

    /** footer 中单条摘录的字符上限：防止一条长文档把机器可读负载撑爆。 */
    static final int MAX_FOOTER_TEXT_CHARS = 2000;

    /** 只匹配行首的编号标签，正文里同形的行内文本不受影响。 */
    private static final Pattern CITATION_LABEL_PATTERN =
            Pattern.compile("^\\[(\\d+)\\] 来源:", Pattern.MULTILINE);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 一条可被正文引用的摘录。{@code index} 是工具结果内的本地编号（从 1 开始），
     * {@code citation} 为<b>展示</b>文本，{@code excerpt} 为原文摘录。
     *
     * <p>{@code documentId}/{@code sourceKey}/{@code relativePath} 是 footer 携带的受控
     * 身份字段（FR-R02），旧 footer 缺省为空串。展示 citation 用相对路径区分同名文档
     * （{@code 知识库名 › 相对路径}），无相对路径时退回 {@code 知识库名 › 标题}；归组则用
     * {@link #identityKey()}，同一文档的多个分段因此共用一个编号，同名不同文档各占一个。</p>
     */
    public record CitationEntry(int index, String citation, String excerpt, String kbId,
                                String documentId, String sourceKey, String relativePath) {

        /** 兼容旧调用方：无身份字段时退回纯展示条目（identityKey 等于 citation）。 */
        public CitationEntry(int index, String citation, String excerpt) {
            this(index, citation, excerpt, "", "", "", "");
        }

        /**
         * 归组键（FR-R02）：有 documentId 时形如 {@code 知识库名 › documentId}，否则退回
         * 展示 citation。全局编号与来源合并都以此为准，保证同名不同文档不被合并。
         */
        public String identityKey() {
            if (documentId == null || documentId.isBlank()) {
                return citation;
            }
            // kbId 直接取自 footer 的受控字段，不从展示文本反解——展示文本将来改格式
            // 不能连带把编号归组改坏。
            return (kbId == null ? "" : kbId) + " › " + documentId;
        }
    }

    private final KnowledgeBaseService service;

    public KnowledgeBaseSearchTool(KnowledgeBaseService service) {
        this.service = service;
    }

    /** 供 {@code AgentRuntime} 捕获同一实例，使 WebConsoleServer 等组件可复用。 */
    public KnowledgeBaseService getService() {
        return service;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "在用户配置的本地知识库中检索相关内容，返回原文摘录与相关度"
                + "（按知识库配置走本地关键词索引或向量语义检索）";
    }

    @Override
    public Map<String, Object> parameters() {
        List<String> knowledgeBaseIds = service.listKnowledgeBaseIds();

        Map<String, Object> queryParam = new HashMap<>();
        queryParam.put("type", "string");
        queryParam.put("description", "检索查询词");

        Map<String, Object> kbParam = new HashMap<>();
        kbParam.put("type", "string");
        kbParam.put("description", knowledgeBaseIds.isEmpty()
                ? "要检索的知识库名称（当前没有已创建的知识库）"
                : "要检索的知识库名称");
        if (!knowledgeBaseIds.isEmpty()) {
            kbParam.put("enum", knowledgeBaseIds.toArray(new String[0]));
        }

        Map<String, Object> documentIdParam = new HashMap<>();
        documentIdParam.put("type", "string");
        documentIdParam.put("description",
                "可选：只在该文档内检索（documentId，来自知识库文档清单）。留空则检索整个知识库");

        Map<String, Object> properties = new HashMap<>();
        properties.put("query", queryParam);
        properties.put("knowledge_base", kbParam);
        properties.put("document_id", documentIdParam);

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", new String[]{"query", "knowledge_base"});
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        Object queryArg = args == null ? null : args.get("query");
        if (!(queryArg instanceof String query) || query.isBlank()) {
            throw new IllegalArgumentException("参数 'query' 不能为空");
        }

        Object kbArg = args.get("knowledge_base");
        String kbId = kbArg instanceof String s ? s.trim() : "";
        if (kbId.isEmpty()) {
            return "错误: 必须指定 'knowledge_base'";
        }
        if (!service.exists(kbId)) {
            return "错误: 知识库 '" + kbId + "' 不存在";
        }

        // 可选的按文档过滤（FR-R01）：只影响检索范围，不影响返回格式。空白视为未指定。
        Object documentIdArg = args.get("document_id");
        String documentId = documentIdArg instanceof String s && !s.isBlank() ? s.trim() : null;

        try {
            // 未指定文档时走原来的三参重载：两条重载在生产里完全等价（三参就是委托给四参），
            // 但保持调用点不变可以让已有调用方/测试桩（stub 的是三参）继续生效。
            List<VectorHit> hits = documentId == null
                    ? service.retrieve(kbId, query, 0)
                    : service.retrieve(kbId, query, 0, documentId);
            if (hits.isEmpty()) {
                return "未在知识库 '" + kbId + "' 中找到相关内容";
            }
            return formatHits(kbId, hits);
        } catch (KnowledgeBaseException e) {
            // 向量库不支持按文档过滤时必须显式报错：静默退回全库检索会让模型以为
            // "只在目标文档里找过了"，从而错误地引用别的文档内容。
            return "错误: " + e.getMessage();
        }
    }

    /**
     * 从工具输出的机器可读 footer 中提取展示来源条目（{@code 知识库名 › 文档标题}，
     * 新链路下同名文档显示相对路径）。
     *
     * <p>只读最后一个 {@value #CITATION_FOOTER_PREFIX} marker，且要求 marker 之后
     * 只有空白——正文里伪造的同形 marker 位于真正 footer 之前，不会被采纳。footer
     * 内容由 {@link #formatHits} 从可信的 {@link VectorHit#metadata()} 与真实 kbId
     * 编码而来，不做任何自由文本反解析。</p>
     *
     * <p>任何无法解析的输入都返回空列表而不是抛异常——兜底逻辑不能因为工具输出
     * 格式变化就把对话搞挂。</p>
     *
     * @param toolResult 工具返回的原始文本（必须在截断前调用），可为 null
     * @return 去重后的来源条目，按 footer 中的顺序；无法解析时返回空列表
     */
    public static List<String> extractCitations(String toolResult) {
        Set<String> citations = new LinkedHashSet<>();
        for (CitationEntry entry : extractCitationEntries(toolResult)) {
            citations.add(entry.citation());
        }
        return new ArrayList<>(citations);
    }

    /**
     * 从工具输出的机器可读 footer 中提取带本地编号与原文摘录的条目。
     *
     * <p>footer 定位与 Base64/JSON 解析规则和 {@link #extractCitations(String)} 完全一致：
     * 只认末尾合法 footer。条目按 footer 中的顺序返回；kbId/title 为空白的条目跳过，
     * index 缺失记 0，text 缺失记空串。身份字段（documentId/sourceKey/relativePath）
     * 缺失记空串——旧 footer 没有这些字段，退回纯展示条目。任何无法解析的输入都返回空列表。</p>
     *
     * @param toolResult 工具返回的原始文本（必须在截断前调用），可为 null
     * @return footer 顺序的条目；无法解析时返回空列表
     */
    public static List<CitationEntry> extractCitationEntries(String toolResult) {
        if (toolResult == null || toolResult.isBlank()) {
            return List.of();
        }
        int footerStart = findCitationFooter(toolResult);
        if (footerStart < 0) {
            return List.of();
        }
        int end = toolResult.length();
        while (end > 0 && Character.isWhitespace(toolResult.charAt(end - 1))) {
            end--;
        }
        int payloadStart = footerStart + CITATION_FOOTER_PREFIX.length();
        int payloadEnd = end - CITATION_FOOTER_SUFFIX.length();
        // findCitationFooter 已保证 suffix 结束于文本末尾（允许尾部空白），这里取中间 base64。
        String encoded = toolResult.substring(payloadStart, payloadEnd).strip();
        try {
            byte[] json = Base64.getDecoder().decode(encoded.getBytes(StandardCharsets.US_ASCII));
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<CitationEntry> entries = new ArrayList<>();
            for (JsonNode item : root) {
                String kbId = item.path("kbId").asText("").strip();
                String title = item.path("title").asText("").strip();
                if (kbId.isEmpty() || title.isEmpty()) {
                    continue;
                }
                int index = item.path("index").asInt(0);
                String text = item.path("text").asText("");
                // 身份字段只来自受控 footer，缺失记空串；绝不从正文自由文本反推 documentId。
                String documentId = item.path("documentId").asText("").strip();
                String sourceKey = item.path("sourceKey").asText("").strip();
                String relativePath = item.path("relativePath").asText("").strip();
                // 展示文本优先用相对路径，让两个 README.md 可辨认（FR-R02）；无路径退回标题。
                String citation = relativePath.isEmpty()
                        ? kbId + " › " + title
                        : kbId + " › " + relativePath;
                entries.add(new CitationEntry(index, citation, text, kbId,
                        documentId, sourceKey, relativePath));
            }
            return entries;
        } catch (RuntimeException | java.io.IOException e) {
            return List.of();
        }
    }

    /**
     * 把工具结果的行首本地编号标签替换为全局编号。
     *
     * <p>只处理 {@code ^[n] 来源:} 形式的标签行，正文里的行内文本与其它内容保持原样。
     * 映射中不存在的编号原样保留。</p>
     *
     * @param toolResult    工具结果，可为 null
     * @param localToGlobal 本地编号 -> 全局编号；null/空时原样返回
     * @return 重编号后的文本
     */
    public static String renumberCitationLabels(String toolResult, Map<Integer, Integer> localToGlobal) {
        if (toolResult == null || localToGlobal == null || localToGlobal.isEmpty()) {
            return toolResult;
        }
        Matcher matcher = CITATION_LABEL_PATTERN.matcher(toolResult);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            Integer global = localToGlobal.get(Integer.parseInt(matcher.group(1)));
            String replacement = global == null
                    ? matcher.group()
                    : "[" + global + "] 来源:";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * 移除工具输出末尾的机器可读来源 footer，给模型/历史只保留可读正文。
     *
     * @param toolResult 工具返回的原始文本，可为 null
     * @return 去掉 footer（及其前面的换行）后的文本；没有 footer 时原样返回
     */
    public static String stripCitationFooter(String toolResult) {
        if (toolResult == null) {
            return null;
        }
        int footerStart = findCitationFooter(toolResult);
        if (footerStart < 0) {
            return toolResult;
        }
        int end = footerStart;
        while (end > 0 && (toolResult.charAt(end - 1) == '\n' || toolResult.charAt(end - 1) == '\r')) {
            end--;
        }
        return toolResult.substring(0, end);
    }

    /**
     * 定位末尾合法 footer 的起始下标；不存在时返回 -1。
     *
     * <p>合法性要求：marker 位于行首、suffix 结束于（允许尾部空白的）文本末尾。
     * 这保证正文里伪造 marker 后还有正文时不会被误当作 footer。</p>
     */
    private static int findCitationFooter(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        if (end == 0) {
            return -1;
        }
        int start = text.lastIndexOf(CITATION_FOOTER_PREFIX, end - 1);
        if (start < 0) {
            return -1;
        }
        if (start > 0 && text.charAt(start - 1) != '\n') {
            return -1;
        }
        int suffixStart = end - CITATION_FOOTER_SUFFIX.length();
        if (suffixStart < start + CITATION_FOOTER_PREFIX.length()
                || !text.startsWith(CITATION_FOOTER_SUFFIX, suffixStart)) {
            return -1;
        }
        return start;
    }

    /**
     * 把可信的 kbId/标题/身份字段/摘录编码为 footer。
     *
     * <p>每个有标题的命中各自一条（同一文档的多次命中不合并，执行器按身份键把它们映射到
     * 同一个全局编号）；正文摘录单条截断到 {@value #MAX_FOOTER_TEXT_CHARS} 字符。</p>
     *
     * <p>除展示用的 {@code title} 外，还写入受控身份字段 {@code documentId}/
     * {@code sourceKey}/{@code relativePath}（FR-R02）：footer 是机器可读负载，即使展示
     * 标签不含路径也要把身份带出去。旧分段没有这些 metadata，写空串，解析方按旧行为处理。</p>
     */
    private static String buildCitationFooter(String kbId, List<VectorHit> hits) {
        List<Map<String, Object>> payload = new ArrayList<>();
        int index = 0;
        for (VectorHit hit : hits) {
            String title = hit == null || hit.metadata() == null ? null : hit.metadata().get("title");
            if (title == null || title.isBlank()) {
                continue;
            }
            String text = hit.text() == null ? "" : hit.text();
            if (text.length() > MAX_FOOTER_TEXT_CHARS) {
                text = text.substring(0, MAX_FOOTER_TEXT_CHARS);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", ++index);
            item.put("kbId", kbId);
            item.put("title", title);
            item.put("documentId", metaValue(hit, "documentId"));
            item.put("sourceKey", metaValue(hit, "sourceKey"));
            item.put("relativePath", metaValue(hit, "relativePath"));
            item.put("text", text);
            payload.add(item);
        }
        try {
            String json = MAPPER.writeValueAsString(payload);
            return CITATION_FOOTER_PREFIX
                    + Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8))
                    + CITATION_FOOTER_SUFFIX;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 序列化失败只意味着本轮不做结构化兜底，不能影响检索结果本身。
            return "";
        }
    }

    /** 读取命中 metadata 里的字符串字段；缺失/空白统一记空串，避免 footer 出现 null。 */
    private static String metaValue(VectorHit hit, String key) {
        if (hit == null || hit.metadata() == null) {
            return "";
        }
        String value = hit.metadata().get(key);
        return value == null ? "" : value;
    }

    private String formatHits(String kbId, List<VectorHit> hits) {
        StringBuilder sb = new StringBuilder();
        sb.append("知识库 '").append(kbId).append("' 检索结果（").append(hits.size())
                .append(" 条）——使用下列摘录内容时，请在相应内容后标注其编号（如 [1]）；")
                .append("多个来源写 [1][2]（引用时请标注）\n");
        int index = 0;
        for (VectorHit hit : hits) {
            String title = hit.metadata() == null ? null : hit.metadata().get("title");
            sb.append('\n');
            if (title != null && !title.isBlank()) {
                // 只有可引用的命中才占用数字编号；无标题命中用文字标签，避免与编号冲突。
                sb.append('[').append(++index).append("] 来源: ").append(title).append(" | ");
            } else {
                sb.append("[无标题] ");
            }
            sb.append(String.format("相似度: %.3f", hit.score())).append('\n');
            sb.append(hit.text());
            sb.append('\n');
        }
        String footer = buildCitationFooter(kbId, hits);
        if (!footer.isEmpty()) {
            sb.append(footer);
        }
        return sb.toString();
    }
}
