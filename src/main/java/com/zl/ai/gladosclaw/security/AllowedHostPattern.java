package com.zl.ai.gladosclaw.security;

import java.util.Locale;
import java.util.Optional;

/**
 * 受控的出站主机白名单匹配规则。
 *
 * <p>除精确主机名外，仅支持左侧单个 {@code *.} 前缀，例如
 * {@code *.aliyuncs.com}。通配规则只匹配该后缀下的子域名，不匹配后缀根域。</p>
 */
public final class AllowedHostPattern {

    private AllowedHostPattern() {
    }

    public static String normalize(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) normalized = normalized.substring(0, normalized.length() - 1);
        return normalized;
    }

    public static boolean isWildcard(String value) {
        return normalize(value).startsWith("*.");
    }

    /** 返回空表示合法；否则返回面向管理员的错误原因。 */
    public static Optional<String> validate(String value) {
        String pattern = normalize(value);
        if (pattern.isBlank()) return Optional.of("不得为空");
        if (pattern.indexOf('*') < 0) return Optional.empty();
        if (!pattern.startsWith("*.") || pattern.indexOf('*', 1) >= 0) {
            return Optional.of("通配符只允许作为最左侧的 *. 前缀");
        }
        String suffix = pattern.substring(2);
        String[] labels = suffix.split("\\.", -1);
        if (labels.length < 2 || !isDomain(suffix)) {
            return Optional.of("通配后缀必须是至少两段的域名，例如 *.aliyuncs.com");
        }
        return Optional.empty();
    }

    public static boolean matches(String host, String pattern) {
        String normalizedHost = normalize(host);
        String normalizedPattern = normalize(pattern);
        if (normalizedHost.isBlank() || normalizedPattern.isBlank()) return false;
        if (!normalizedPattern.startsWith("*.")) return normalizedHost.equals(normalizedPattern);
        String suffix = normalizedPattern.substring(2);
        return normalizedHost.length() > suffix.length()
                && normalizedHost.endsWith("." + suffix);
    }

    private static boolean isDomain(String value) {
        if (value.length() > 253 || value.startsWith(".") || value.endsWith(".")) return false;
        for (String label : value.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63
                    || !label.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
                return false;
            }
        }
        return true;
    }
}
