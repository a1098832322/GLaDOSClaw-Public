package com.zl.ai.gladosclaw.providers.imagetask;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轮询地址模板（需求 §6.2 / §9.1.6）：只允许固定占位符白名单
 * {@code {task_id} / {poll_url} / {model} / {request_id}}，不允许任意表达式。
 *
 * <p>{@code task_id} 来自供应商响应，是不可信输入：渲染时按单个 path segment
 * 做 percent-encoding，防止 {@code ../} 或 {@code ?x=} 之类的路径/查询注入。
 * {@code poll_url} 占位符整段替换为提交响应返回的完整轮询地址（CCTQ 场景），
 * 由调用方先完成 SSRF 校验。</p>
 */
public final class PollUrlTemplate {

    /** 占位符白名单：新增占位符必须先在需求/评审中确认语义与编码方式。 */
    public static final Set<String> ALLOWED_PLACEHOLDERS =
            Set.of("task_id", "poll_url", "model", "request_id");

    /** 任意花括号组；非白名单名字（含带连字符、空名、嵌套等）一律拒绝，不当作字面量放过。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");

    private final String template;

    private PollUrlTemplate(String template) {
        this.template = template;
    }

    /** 解析并校验模板；出现未知占位符时抛 {@code IllegalArgumentException}。 */
    public static PollUrlTemplate parse(String template) {
        Objects.requireNonNull(template, "template");
        String trimmed = template.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("轮询地址模板不能为空");
        }
        // 只允许白名单变量：任何其它花括号组（{job-id}、{ }、{a}{b} 之外的写法）都拒绝，
        // 避免把拼错的占位符当成字面量发到供应商端（fail closed）。
        Matcher matcher = PLACEHOLDER.matcher(trimmed);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!ALLOWED_PLACEHOLDERS.contains(name)) {
                throw new IllegalArgumentException(
                        "模板占位符只允许 " + ALLOWED_PLACEHOLDERS + "，发现：{" + name + "}");
            }
        }
        return new PollUrlTemplate(trimmed);
    }

    /**
     * 渲染模板。
     *
     * @param vars 变量值；{@code task_id} 会被 percent-encode 成单个 path segment，
     *             {@code poll_url} 整段原样替换（由调用方先完成安全校验）
     * @throws IllegalStateException 缺少模板所需变量时（配置与响应不匹配）
     */
    public String render(Map<String, String> vars) {
        Objects.requireNonNull(vars, "vars");
        Map<String, String> safeVars = new LinkedHashMap<>();
        vars.forEach((key, value) -> {
            if (value == null) return;
            // task_id 是外部输入：编码为单个 path segment，杜绝路径穿越与查询注入
            safeVars.put(key, "task_id".equals(key) ? urlEncodeSegment(value) : value);
        });
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = safeVars.get(name);
            if (value == null) {
                throw new IllegalStateException("轮询地址模板缺少变量 {" + name + "}");
            }
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }

    /** 模板里实际引用的占位符集合（校验 poll_url 模板不要求 task_id 等场景用）。 */
    public Set<String> referencedPlaceholders() {
        Set<String> names = new java.util.LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    private static String urlEncodeSegment(String value) {
        String encoded = java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
        // URLEncoder 是表单编码：空格变 +；path segment 里 + 会被当作字面加号，统一替换为 %20
        return encoded.replace("+", "%20");
    }

    @Override
    public String toString() {
        return template;
    }
}
