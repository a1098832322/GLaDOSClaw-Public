package com.zl.ai.gladosclaw.knowledge;

/**
 * 文档标题解析与提示词清洗工具。
 *
 * <p>知识库入库时用它把「用户显式标题 / 正文首行 / 未命名文档」统一成可注入系统提示的
 * 单行标题；{@link #sanitizeForPrompt} 同时负责剥离换行、控制字符与 Markdown 行首前缀，
 * 避免标题里的结构字符破坏知识库目录段的排版。</p>
 */
public final class DocumentTitles {

    /** 显式标题的最大字符数（超出截断并追加省略号）。 */
    public static final int MAX_TITLE_CHARS = 60;
    /** 无显式标题时，正文首行回退标题的最大字符数。 */
    public static final int MAX_FALLBACK_TITLE_CHARS = 40;
    /** 既无显式标题、正文也没有可用首行时的兜底标题。 */
    public static final String UNTITLED = "未命名文档";

    private DocumentTitles() {
    }

    /**
     * 解析文档的展示标题：优先使用清洗后的显式标题，否则取正文第一个非空行，
     * 仍然为空时返回 {@link #UNTITLED}。
     */
    public static String resolve(String title, String text) {
        String sanitizedTitle = sanitizeForPrompt(title, MAX_TITLE_CHARS);
        if (!sanitizedTitle.isEmpty()) {
            return sanitizedTitle;
        }
        if (text != null) {
            for (String line : text.split("\\R")) {
                String candidate = sanitizeForPrompt(line, MAX_FALLBACK_TITLE_CHARS);
                if (!candidate.isEmpty()) {
                    return candidate;
                }
            }
        }
        return UNTITLED;
    }

    /**
     * 清洗一段可能来自用户输入的标题，使其可安全嵌入系统提示的单行文本。
     *
     * <p>处理顺序：换行/回车/制表符替换为空格 → 删除其余 ISO 控制字符（含 DEL）→
     * 反复剥离开头空白后的 Markdown 前缀（{@code #}、{@code >}、{@code -}）→
     * 折叠连续空白 → 按 {@code maxChars} 截断并追加省略号。</p>
     *
     * @param raw      原始文本，{@code null} 视为空串
     * @param maxChars 最大字符数；超出时截取前 {@code maxChars} 个字符并追加 {@code …}
     * @return 清洗后的单行文本，绝不返回 {@code null}
     */
    public static String sanitizeForPrompt(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }

        StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') {
                cleaned.append(' ');
            } else if (!Character.isISOControl(c)) {
                cleaned.append(c);
            }
        }

        String value = cleaned.toString();
        while (true) {
            int start = 0;
            while (start < value.length() && Character.isWhitespace(value.charAt(start))) {
                start++;
            }
            if (start < value.length()) {
                char first = value.charAt(start);
                if (first == '#' || first == '>' || first == '-') {
                    value = value.substring(start + 1);
                    continue;
                }
            }
            value = value.substring(start);
            break;
        }

        value = value.replaceAll("\\s+", " ").trim();
        if (maxChars <= 0) {
            return "";
        }
        if (value.length() > maxChars) {
            return value.substring(0, maxChars) + "…";
        }
        return value;
    }
}
