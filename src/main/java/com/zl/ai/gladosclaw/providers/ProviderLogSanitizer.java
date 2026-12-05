package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.security.SecretRedactor;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Provider 层日志的安全摘要工具。
 *
 * <p>背景：LLM 请求日志此前把请求体前 500 字符、模型输出尾部 200 字符与原始 SSE
 * 错误载荷按原文写进 {@code ~/.glados/logs/gladosclaw.log}，而 {@link SecretRedactor}
 * 只接在审计/记忆/日记/审批路径上，provider 层从未使用。诊断确实需要能串联一次请求，
 * 但不需要请求体与用户内容本身。</p>
 *
 * <p>本类只做三件事：给出可串联的请求关联 ID、把错误文本压成有限类别、把任何要落盘的
 * 文本先脱敏再限长。策略是 <b>fail-closed</b>：脱敏后仍像凭据的文本整体替换为占位符，
 * 宁可少一条诊断细节，也不让凭据落盘。</p>
 */
public final class ProviderLogSanitizer {

    /** 默认的错误摘录上限，与既有的错误响应长度上限保持同一量级。 */
    public static final int DEFAULT_EXCERPT_CHARS = 200;

    /** 工具名称摘要里最多列出的名字个数。 */
    private static final int MAX_TOOL_NAMES = 24;

    /** 工具目录摘要的总长度上限，避免超长工具名把日志行撑爆。 */
    private static final int MAX_DIGEST_CHARS = 400;

    /** 脱敏后仍像凭据时的整体替换值。 */
    static final String UNPRINTABLE = "<redacted:unprintable>";

    /** 错误类别：上游上下文超限。 */
    public static final String CATEGORY_CONTEXT_LENGTH = "context_length_exceeded";
    /** 错误类别：限流或配额。 */
    public static final String CATEGORY_RATE_LIMIT = "rate_limit";
    /** 错误类别：鉴权失败。 */
    public static final String CATEGORY_AUTH = "auth";
    /** 错误类别：请求本身不合法。 */
    public static final String CATEGORY_INVALID_REQUEST = "invalid_request";
    /** 错误类别：上游故障或无法归类的上游错误。 */
    public static final String CATEGORY_UPSTREAM = "upstream_error";
    /** 错误类别：没有可判断的错误文本。 */
    public static final String CATEGORY_NONE = "none";

    /** Error payloads can contain local paths; keep them out of diagnostic summaries. */
    private static final Pattern ABSOLUTE_PATH = Pattern.compile(
            "(?<![\\w:/\\\\])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)[^\\s\"'<>|,;()\\[\\]{}]+");

    private ProviderLogSanitizer() {
    }

    /**
     * 本次 LLM 请求的关联 ID。
     *
     * <p>复用执行层已经透传的 {@code execution_run_id}（{@code HTTPProvider.runId}
     * 用同一个键做取消登记），缺失时生成一个短随机 ID。日志不再记录请求体之后，
     * 关联 ID 是唯一能把一次请求的多条日志串起来的线索。</p>
     */
    public static String correlationId(Map<String, Object> options) {
        Object value = options == null ? null : options.get("execution_run_id");
        if (value != null) {
            String text = String.valueOf(value).trim();
            if (!text.isEmpty()) return text;
        }
        return "llm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    /**
     * 把上游错误文本归入有限类别，供日志与告警按类别聚合。
     *
     * <p>无法归类但确实来自上游流的错误统一记为 {@link #CATEGORY_UPSTREAM}——
     * 这是诚实的结果：类别说明"是上游的错误"，具体内容靠关联 ID 串起的其他日志判断。</p>
     */
    public static String errorCategory(String raw) {
        if (raw == null || raw.isBlank()) return CATEGORY_NONE;
        String text = raw.toLowerCase(Locale.ROOT);
        if (containsAny(text, "context_length", "context length", "maximum context",
                "too many tokens", "max_tokens", "reduce the length")) {
            return CATEGORY_CONTEXT_LENGTH;
        }
        if (containsAny(text, "rate limit", "rate_limit", "too many requests", "quota",
                "429")) {
            return CATEGORY_RATE_LIMIT;
        }
        if (containsAny(text, "unauthorized", "invalid api key", "invalid_api_key",
                "authentication", "permission denied", "401", "403")) {
            return CATEGORY_AUTH;
        }
        if (containsAny(text, "invalid_request", "invalid request", "bad request",
                "missing required", "400", "422")) {
            return CATEGORY_INVALID_REQUEST;
        }
        return CATEGORY_UPSTREAM;
    }

    /**
     * 可安全落盘的文本摘录：先脱敏，仍像凭据则整体替换，最后限长。
     *
     * <p>绝不返回原文。{@code null} 返回空串，便于直接放进日志字段。</p>
     */
    public static String safeExcerpt(String raw, int maxChars) {
        if (raw == null || raw.isEmpty()) return "";
        int limit = maxChars > 0 ? maxChars : DEFAULT_EXCERPT_CHARS;
        String redacted = SecretRedactor.redact(raw);
        if (SecretRedactor.stillLooksSensitive(redacted)) {
            return UNPRINTABLE;
        }
        return redacted.length() <= limit ? redacted : redacted.substring(0, limit) + "…";
    }

    /** 使用默认上限的 {@link #safeExcerpt(String, int)}。 */
    public static String safeExcerpt(String raw) {
        return safeExcerpt(raw, DEFAULT_EXCERPT_CHARS);
    }

    /**
     * 上游错误详情：复用凭据脱敏，额外隐藏绝对路径，含省略号总长不超过 200 字符。
     * safeExcerpt 的限长不含省略号，因此这里为它预留一个字符。
     */
    public static String safeErrorSummary(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String withoutPaths = ABSOLUTE_PATH.matcher(raw).replaceAll("<redacted:path>");
        return safeExcerpt(withoutPaths, DEFAULT_EXCERPT_CHARS - 1);
    }

    /**
     * 工具目录摘要：数量 + 去重排序后的名称列表。
     *
     * <p>取代工具定义正文——诊断"客户端声明了哪些工具"只需要名字，不需要参数 schema
     * 与描述文本。前缀数字是<b>声明的定义条数</b>（与请求日志里的 {@code tools_count}
     * 同口径），名字列表去重排序；正常情况下两者一致。</p>
     */
    public static String toolCatalogDigest(List<ToolDefinition> tools) {
        if (tools == null || tools.isEmpty()) return "0";
        TreeSet<String> names = new TreeSet<>();
        for (ToolDefinition tool : tools) {
            String name = toolName(tool);
            if (name != null && !name.isBlank()) names.add(name.trim());
        }
        StringBuilder digest = new StringBuilder();
        digest.append(tools.size()).append(":[");
        int listed = 0;
        for (String name : names) {
            if (listed >= MAX_TOOL_NAMES) {
                digest.append(", …(+").append(names.size() - listed).append(")");
                break;
            }
            if (listed > 0) digest.append(", ");
            digest.append(name);
            listed++;
        }
        digest.append("]");
        return bound(digest.toString(), MAX_DIGEST_CHARS);
    }

    private static String toolName(ToolDefinition tool) {
        if (tool == null || tool.getFunction() == null) return null;
        return tool.getFunction().getName();
    }

    private static boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) return true;
        }
        return false;
    }

    private static String bound(String value, int maxChars) {
        return value.length() <= maxChars ? value : value.substring(0, maxChars) + "…";
    }
}
