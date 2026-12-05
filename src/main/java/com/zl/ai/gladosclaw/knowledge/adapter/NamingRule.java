package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.regex.Pattern;

/**
 * 物理集合/命名空间名的合法性规则（§4.4）。{@link #normalize} 把 Service 拼好的
 * 候选名（{@code prefix + "kb_" + hex8(sha256(kbId))}，纯 ASCII 字母数字下划线）
 * 按各家规则调整大小写/长度，调用方不需要再关心具体某家库的命名限制。
 *
 * <p>候选名本身已经是 ASCII 安全字符集，{@code normalize} 目前只需处理大小写与
 * 长度截断两类差异；未来若某家库需要更复杂的变换（如字符替换），在各自
 * {@link VectorStoreCapabilities#naming()} 构造处用 lambda 覆盖即可，不改这里的签名。</p>
 */
public record NamingRule(Pattern allowedPattern, int maxLength, boolean upperFirst) {

    private static final Pattern DEFAULT_PATTERN = Pattern.compile("^[A-Za-z0-9_]+$");

    public static NamingRule lenient() {
        return new NamingRule(DEFAULT_PATTERN, 255, false);
    }

    public static NamingRule of(Pattern allowedPattern, int maxLength, boolean upperFirst) {
        return new NamingRule(allowedPattern, maxLength, upperFirst);
    }

    /** 把候选名调整为该库认可的物理名：可选首字母大写 + 长度截断。 */
    public String normalize(String candidate) {
        String result = candidate;
        if (upperFirst && !result.isEmpty()) {
            result = Character.toUpperCase(result.charAt(0)) + result.substring(1);
        }
        if (result.length() > maxLength) {
            result = result.substring(0, maxLength);
        }
        return result;
    }

    /** 候选名（变换前）是否已经满足字符集要求；供契约测试断言用。 */
    public boolean matchesCharset(String candidate) {
        return allowedPattern.matcher(candidate).matches();
    }
}
