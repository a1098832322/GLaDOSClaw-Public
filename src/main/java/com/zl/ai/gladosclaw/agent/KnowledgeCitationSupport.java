package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库来源标注的服务端兜底（需求文档 §16 S-1）。
 *
 * <p>新协议：{@code knowledge_base_search} 为每条摘录分配编号，正文用行内数字标记
 * {@code [n]} 引用；回答末尾统一追加编号来源列表。本类负责三件事：</p>
 * <ol>
 *   <li>把旧式文本标注 {@code [来源：知识库 › 标题]} 转成数字 {@code [n]}；</li>
 *   <li>保守地从原文引述兜底注入 {@code [n]}（只在引述片段能唯一归属到一个来源时）；</li>
 *   <li>即使模型全部标注过，也追加编号来源列表作为图例。</li>
 * </ol>
 *
 * <p>兜底失败绝不影响回答本身：任何 {@link RuntimeException} 都只记录日志并原样返回。</p>
 */
public final class KnowledgeCitationSupport {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent");

    /** 单个来源摘录合并后的字符上限。 */
    static final int MAX_EXCERPT_CHARS = 8000;

    /** 来源列表标题：正文已包含它时不再重复追加。 */
    static final String SECTION_TITLE = "**参考来源**";

    /** 编号需要图例说明，避免读者把上标当成 Markdown 脚注语法。 */
    private static final String SECTION_NOTE =
            "> 编号对应正文中的上标引用；以下为本轮检索命中的来源，回答未必逐条使用。\n\n";

    /** 旧式文本标注：[来源：A] / [来源:A；B]。 */
    private static final Pattern LEGACY_SOURCE_MARKER =
            Pattern.compile("\\[来源\\s*[：:]\\s*([^\\]]*?)\\]");

    /** 正文中已经出现数字编号标记（任何段落都要跳过兜底注入）。 */
    private static final Pattern EXISTING_NUMBER_MARKER = Pattern.compile("\\[\\d+]");

    /** 段落分隔：一个或多个空行。 */
    private static final Pattern PARAGRAPH_SEPARATOR =
            Pattern.compile("(?:\\r?\\n[ \\t]*)+\\r?\\n");

    private static final Pattern QUOTE_CURLY = Pattern.compile("“([^”]+)”");
    private static final Pattern QUOTE_CORNER = Pattern.compile("「([^」]+)」");
    private static final Pattern QUOTE_WHITE_CORNER = Pattern.compile("『([^』]+)』");
    private static final Pattern QUOTE_ASCII = Pattern.compile("\"([^\"\\r\\n]+)\"");
    private static final Pattern QUOTE_BACKTICK = Pattern.compile("`([^`\\r\\n]+)`");
    private static final Pattern QUOTE_LINE = Pattern.compile("(?m)^[ \\t]*>[ \\t]?(.+)$");

    private static final Pattern HORIZONTAL_RULE =
            Pattern.compile("^(?:-{3,}|\\*{3,}|_{3,})$");

    private KnowledgeCitationSupport() {
    }

    /**
     * 一条可引用的来源。{@code number} 为正文中使用的编号，{@code citation} 为<b>展示</b>
     * 文本（{@code 知识库名 › 文档标题}，新链路下同名文档改显相对路径），{@code excerpt}
     * 为本轮检索到的原文摘录。
     *
     * <p>{@code identityKey} 是<b>归组</b>键（FR-R02）：同一份文档的多个分段共用一个编号，
     * 同名不同文档各占一个编号。它来自机器可读 footer 的受控字段，绝不从正文自由文本推断。
     * 旧 footer 无身份时退回展示 citation，行为与改造前一致。</p>
     */
    public record Source(int number, String citation, String excerpt, String identityKey) {

        /** 兼容旧调用方：无独立身份键时退回展示 citation（等价于改造前的按 citation 归组）。 */
        public Source(int number, String citation, String excerpt) {
            this(number, citation, excerpt, citation);
        }
    }

    /**
     * 兼容旧 API：把纯字符串来源转成编号 1..N、excerpt 为空的 {@link Source} 后委托。
     *
     * @param answer        模型产出的最终回答，可为 null
     * @param citations     旧式来源条目，元素形如 {@code 知识库名 › 文档标题}
     * @param streamEmitter 流式补发回调；非流式传 null
     * @return 可能已追加来源列表的回答
     */
    public static String ensureCitations(String answer, Collection<String> citations,
                                         Consumer<String> streamEmitter) {
        if (citations == null) {
            return answer;
        }
        try {
            List<Source> sources = new ArrayList<>();
            int number = 1;
            for (String citation : citations) {
                if (citation == null || citation.isBlank()) {
                    continue;
                }
                sources.add(new Source(number++, citation, ""));
            }
            return ensureCitations(answer, sources, streamEmitter);
        } catch (RuntimeException e) {
            // 兜底失败不能影响回答本身：宁可没有来源，也不能让这轮对话报错。
            logger.warn("知识库来源兜底追加失败，已跳过", Map.of(
                    "error", e.getMessage() == null ? "" : e.getMessage()));
            return answer;
        }
    }

    /**
     * 确保最终回答使用编号引用并附带编号来源列表。
     *
     * <p>处理顺序：规范化来源 → 旧式文本标注转数字 → 原文引述兜底注入 → 追加来源列表。
     * 正文已包含 {@value #SECTION_TITLE} 时不重复追加。</p>
     *
     * @param answer        模型产出的最终回答，可为 null
     * @param sources       本轮检索命中的来源，可为 null
     * @param streamEmitter 流式补发回调；非流式传 null。只补发追加的来源列表，
     *                      不会重复已流式输出过的正文
     * @return 可能已处理的回答；无需处理时原样返回
     */
    public static String ensureCitations(String answer, List<Source> sources,
                                         Consumer<String> streamEmitter) {
        if (answer == null || answer.isEmpty() || sources == null) {
            return answer;
        }
        try {
            if (sources.isEmpty()) {
                return answer;
            }
            List<Source> normalized = normalizeSources(sources);
            if (normalized.isEmpty()) {
                return answer;
            }
            String result = convertLegacyMarkers(answer, normalized);
            result = injectQuoteCitations(result, normalized);
            if (!result.contains(SECTION_TITLE)) {
                String block = renderBlock(normalized);
                if (streamEmitter != null) {
                    // 流式模式下正文已逐块发出，这里只补发来源列表，避免正文重复。
                    streamEmitter.accept(block);
                }
                result = result + block;
            }
            return result;
        } catch (RuntimeException e) {
            logger.warn("知识库来源兜底追加失败，已跳过", Map.of(
                    "error", e.getMessage() == null ? "" : e.getMessage()));
            return answer;
        }
    }

    /**
     * 过滤空白来源、按 {@code identityKey} 去重保序、重新连续编号并合并摘录（换行连接，
     * 最多 {@value #MAX_EXCERPT_CHARS} 字符），渲染时仍用展示 citation。
     *
     * <p>按身份键而不是展示键归组，是为了让同名不同文档各自成为一个来源条目
     * （FR-R02）；旧调用方（3 参 {@link Source}）的 identityKey 等于 citation，
     * 归组行为与改造前完全一致。</p>
     */
    private static List<Source> normalizeSources(List<Source> sources) {
        Map<String, StringBuilder> merged = new LinkedHashMap<>();
        Map<String, String> citations = new LinkedHashMap<>();
        for (Source source : sources) {
            if (source == null || source.citation() == null || source.citation().isBlank()) {
                continue;
            }
            String citation = source.citation().strip();
            String rawKey = source.identityKey();
            // 旧 footer 无身份时 identityKey == citation；统一 strip 以保持旧的"首尾空白等价"去重语义。
            String identityKey = rawKey == null || rawKey.isBlank() ? citation : rawKey.strip();
            citations.putIfAbsent(identityKey, citation);
            StringBuilder excerpt = merged.computeIfAbsent(identityKey, key -> new StringBuilder());
            appendExcerpt(excerpt, source.excerpt());
        }
        List<Source> result = new ArrayList<>(merged.size());
        int number = 1;
        for (Map.Entry<String, StringBuilder> entry : merged.entrySet()) {
            result.add(new Source(number++, citations.get(entry.getKey()),
                    entry.getValue().toString(), entry.getKey()));
        }
        return result;
    }

    private static void appendExcerpt(StringBuilder target, String excerpt) {
        if (excerpt == null || excerpt.isEmpty() || target.length() >= MAX_EXCERPT_CHARS) {
            return;
        }
        if (target.length() > 0) {
            target.append('\n');
        }
        int remaining = MAX_EXCERPT_CHARS - target.length();
        if (remaining > 0) {
            target.append(excerpt, 0, Math.min(excerpt.length(), remaining));
        }
    }

    /**
     * 步骤 A：旧式文本标注 {@code [来源：A；B]} → {@code [1][2]}。
     *
     * <p>只有括号内每一段都能精确匹配某个 source.citation 时才转换；否则整个 marker
     * 原样保留，避免把未知来源误映射成某个编号。</p>
     */
    private static String convertLegacyMarkers(String answer, List<Source> sources) {
        Matcher matcher = LEGACY_SOURCE_MARKER.matcher(answer);
        StringBuilder sb = new StringBuilder(answer.length());
        while (matcher.find()) {
            String[] parts = matcher.group(1).split("[；;]", -1);
            List<Integer> numbers = new ArrayList<>(parts.length);
            boolean allKnown = true;
            for (String part : parts) {
                Integer number = numberForCitation(part.strip(), sources);
                if (number == null) {
                    allKnown = false;
                    break;
                }
                numbers.add(number);
            }
            String replacement;
            if (!allKnown || numbers.isEmpty()) {
                replacement = matcher.group();
            } else {
                StringBuilder markers = new StringBuilder();
                for (int number : numbers) {
                    markers.append('[').append(number).append(']');
                }
                replacement = markers.toString();
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static Integer numberForCitation(String citation, List<Source> sources) {
        for (Source source : sources) {
            if (source.citation().equals(citation)) {
                return source.number();
            }
        }
        return null;
    }

    /**
     * 步骤 B：保守的原文引述兜底注入。
     *
     * <p>只处理能明确识别的引述片段（中文/英文引号、反引号、{@code >} 引用行），并且
     * 只有片段在唯一一个来源摘录中出现时才注入对应编号；多个来源都包含时放弃归属。</p>
     */
    private static String injectQuoteCitations(String text, List<Source> sources) {
        StringBuilder out = new StringBuilder(text.length() + 32);
        boolean[] inCodeFence = {false};
        int start = 0;
        Matcher separator = PARAGRAPH_SEPARATOR.matcher(text);
        while (separator.find()) {
            out.append(processParagraph(text.substring(start, separator.start()), sources, inCodeFence));
            out.append(separator.group());
            start = separator.end();
        }
        out.append(processParagraph(text.substring(start), sources, inCodeFence));
        return out.toString();
    }

    private static String processParagraph(String paragraph, List<Source> sources,
                                           boolean[] inCodeFence) {
        if (paragraph.isEmpty()) {
            return paragraph;
        }
        int fenceLines = countFenceLines(paragraph);
        if (fenceLines > 0) {
            if (fenceLines % 2 == 1) {
                inCodeFence[0] = !inCodeFence[0];
            }
            // 含围栏的段落（无论开/闭）一律不注入，避免污染代码内容。
            return paragraph;
        }
        if (inCodeFence[0]) {
            return paragraph;
        }
        String trimmed = paragraph.strip();
        if (trimmed.isEmpty()
                || trimmed.startsWith("#")
                || trimmed.startsWith("|")
                || HORIZONTAL_RULE.matcher(trimmed).matches()) {
            return paragraph;
        }
        if (EXISTING_NUMBER_MARKER.matcher(paragraph).find()) {
            return paragraph;
        }
        List<String> fragments = extractQuotedFragments(paragraph);
        if (fragments.isEmpty()) {
            return paragraph;
        }
        LinkedHashSet<Integer> numbers = new LinkedHashSet<>();
        for (String fragment : fragments) {
            Integer number = matchUniqueSource(fragment, sources);
            if (number != null) {
                numbers.add(number);
            }
        }
        if (numbers.isEmpty()) {
            return paragraph;
        }
        StringBuilder markers = new StringBuilder();
        for (int number : numbers) {
            markers.append('[').append(number).append(']');
        }
        int insertAt = paragraph.length();
        while (insertAt > 0 && Character.isWhitespace(paragraph.charAt(insertAt - 1))) {
            insertAt--;
        }
        return paragraph.substring(0, insertAt) + markers + paragraph.substring(insertAt);
    }

    private static int countFenceLines(String paragraph) {
        int count = 0;
        for (String line : paragraph.split("\\R", -1)) {
            if (line.strip().startsWith("```")) {
                count++;
            }
        }
        return count;
    }

    private static List<String> extractQuotedFragments(String paragraph) {
        List<QuoteFragment> fragments = new ArrayList<>();
        collectQuotes(QUOTE_CURLY, paragraph, fragments);
        collectQuotes(QUOTE_CORNER, paragraph, fragments);
        collectQuotes(QUOTE_WHITE_CORNER, paragraph, fragments);
        collectQuotes(QUOTE_ASCII, paragraph, fragments);
        collectQuotes(QUOTE_BACKTICK, paragraph, fragments);
        collectQuotes(QUOTE_LINE, paragraph, fragments);
        fragments.sort(Comparator.comparingInt(QuoteFragment::start));
        List<String> result = new ArrayList<>(fragments.size());
        for (QuoteFragment fragment : fragments) {
            if (isUsableQuote(fragment.text())) {
                result.add(fragment.text());
            }
        }
        return result;
    }

    private static void collectQuotes(Pattern pattern, String paragraph, List<QuoteFragment> out) {
        Matcher matcher = pattern.matcher(paragraph);
        while (matcher.find()) {
            out.add(new QuoteFragment(matcher.start(1), matcher.group(1)));
        }
    }

    /**
     * 归一化后：含 CJK 至少 8 字符，纯 ASCII 至少 24 字符；其它字符集保守忽略。
     */
    private static boolean isUsableQuote(String fragment) {
        String normalized = normalizeWhitespace(fragment);
        if (normalized.isEmpty()) {
            return false;
        }
        if (containsCjk(normalized)) {
            return normalized.length() >= 8;
        }
        return isAscii(normalized) && normalized.length() >= 24;
    }

    private static String normalizeWhitespace(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (!Character.isWhitespace(codePoint)) {
                sb.appendCodePoint(codePoint);
            }
            i += Character.charCount(codePoint);
        }
        return sb.toString();
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }

    private static boolean isAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }

    /**
     * 只有恰好一个来源的摘录包含该引述时才返回编号；零个或多个都返回 null。
     */
    private static Integer matchUniqueSource(String quote, List<Source> sources) {
        String normalized = normalizeWhitespace(quote);
        if (normalized.isEmpty()) {
            return null;
        }
        Integer matched = null;
        for (Source source : sources) {
            String excerpt = normalizeWhitespace(source.excerpt());
            if (excerpt.isEmpty() || !excerpt.contains(normalized)) {
                continue;
            }
            if (matched != null) {
                // 多个来源都包含同一引述：无法可靠归属，放弃。
                return null;
            }
            matched = source.number();
        }
        return matched;
    }

    private static String renderBlock(List<Source> sources) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n---\n\n").append(SECTION_TITLE).append("\n\n").append(SECTION_NOTE);
        for (Source source : sources) {
            sb.append(source.number()).append(". ").append(source.citation()).append('\n');
        }
        return sb.toString();
    }

    private record QuoteFragment(int start, String text) {
    }
}
