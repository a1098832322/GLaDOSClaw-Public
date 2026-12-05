package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts secrets from everything that leaves the process: audit records,
 * approval cards and the AI audit model input (§8.2 / §9.1 / A27).
 *
 * <p>Credentials never reach the audit model or ordinary logs. Redaction is
 * best-effort by design — when it destroys the evidence needed to judge risk,
 * callers must fall back to {@code REQUIRE_HUMAN} rather than send the secret.</p>
 */
public final class SecretRedactor {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.redact");

    /** Stable placeholder so repeated occurrences of one secret stay correlatable. */
    private static final String PLACEHOLDER_PREFIX = "<redacted:";

    private static final List<Pattern> PATTERNS = List.of(
            // HTTP headers / bearer tokens. 必须排在 key=value 规则之前：
            // "Authorization: Bearer <token>" 若先被 key=value 规则匹配，
            // 整段 "Authorization: Bearer" 会被当成"值"替换掉，真正的 token
            // 反而原样留下（Authorization 后面不再是 Bearer，第二条规则也匹配不到）。
            Pattern.compile("(?i)\\b(bearer|basic)\\s+([A-Za-z0-9._~+/=-]{8,})"),
            // key=value / key: value for credential-looking names.
            Pattern.compile("(?i)\\b(api[_-]?key|apikey|secret|token|password|passwd|pwd|credential|"
                    + "authorization|auth|bearer|access[_-]?key|private[_-]?key|client[_-]?secret)"
                    + "\\s*[=:]\\s*([\"']?)([^\\s\"',;]{4,})\\2"),
            // Common provider key shapes.
            Pattern.compile("\\b(sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|"
                    + "gho_[A-Za-z0-9]{8,}|AKIA[0-9A-Z]{12,}|xox[baprs]-[A-Za-z0-9-]{8,})\\b"),
            // Environment variable exports carrying secrets.
            Pattern.compile("(?i)\\bexport\\s+([A-Z0-9_]*(?:KEY|TOKEN|SECRET|PASSWORD|CREDENTIAL)[A-Z0-9_]*)"
                    + "\\s*=\\s*([\"']?)([^\\s\"';]{4,})\\2"));

    /** Argument names that commonly carry secret values (long-form CLI flags). */
    private static final Pattern LONG_FLAG_SECRET = Pattern.compile(
            "(?i)(--(?:api[_-]?key|token|password|secret|auth|credential)[=\\s]+)(\\S{4,})");

    private SecretRedactor() { }

    /** Redacts credentials in free text. Never returns {@code null}. */
    public static String redact(String value) {
        if (value == null || value.isEmpty()) return value == null ? "" : value;
        String result = value;
        for (Pattern pattern : PATTERNS) {
            result = replaceAll(pattern, result);
        }
        result = replaceLongFlags(result);
        return result;
    }

    /** Redacts credentials in a command line, preserving the command structure. */
    public static String redactCommand(String command) {
        return redact(command);
    }

    /** Redacts each element of an argument vector. */
    public static List<String> redactAll(List<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        List<String> result = new ArrayList<>(values.size());
        for (String value : values) result.add(redact(value));
        return List.copyOf(result);
    }

    /**
     * True when the text still looks like it carries a credential after
     * redaction failed to identify it. Callers must then use REQUIRE_HUMAN
     * instead of sending the value (§8.2).
     */
    public static boolean stillLooksSensitive(String value) {
        if (value == null || value.isBlank()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.contains("api_key") || lower.contains("apikey")
                || lower.contains("password") || lower.contains("secret")
                || lower.contains("token=") || lower.contains("authorization:")
                || lower.contains("-----begin");
    }

    /** Structured redaction report for the audit record. */
    public record Redaction(String text, List<String> redactedKinds) {
        public boolean changed() { return !redactedKinds.isEmpty(); }
    }

    /** Redacts and reports which credential kinds were removed. */
    public static Redaction redactWithReport(String value) {
        List<String> kinds = new ArrayList<>();
        String text = value == null ? "" : value;
        if (text.isEmpty()) return new Redaction("", List.of());
        for (Pattern pattern : PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                kinds.add(kindOf(pattern));
            }
            text = replaceAll(pattern, text);
        }
        if (LONG_FLAG_SECRET.matcher(text).find()) kinds.add("cli-flag");
        text = replaceLongFlags(text);
        return new Redaction(text, List.copyOf(kinds));
    }

    private static String kindOf(Pattern pattern) {
        String source = pattern.pattern();
        if (source.contains("(bearer|basic)")) return "authorization-header";
        if (source.contains("sk-")) return "provider-key";
        if (source.contains("export")) return "environment-variable";
        return "credential-assignment";
    }

    private static String replaceAll(Pattern pattern, String value) {
        Matcher matcher = pattern.matcher(value);
        StringBuilder builder = new StringBuilder();
        int index = 0;
        while (matcher.find()) {
            builder.append(value, index, matcher.start());
            String secret = matcher.group(matcher.groupCount());
            builder.append(placeholder(secret));
            index = matcher.end();
        }
        builder.append(value, index, value.length());
        return builder.toString();
    }

    private static String replaceLongFlags(String value) {
        Matcher matcher = LONG_FLAG_SECRET.matcher(value);
        StringBuilder builder = new StringBuilder();
        int index = 0;
        while (matcher.find()) {
            builder.append(value, index, matcher.start());
            builder.append(matcher.group(1)).append(placeholder(matcher.group(2)));
            index = matcher.end();
        }
        builder.append(value, index, value.length());
        return builder.toString();
    }

    /** Stable, non-reversible placeholder: the same secret maps to the same reference. */
    private static String placeholder(String secret) {
        if (secret == null || secret.isEmpty()) return PLACEHOLDER_PREFIX + "empty>";
        return PLACEHOLDER_PREFIX + Integer.toHexString(secret.hashCode()) + ">";
    }

    /**
     * 文本对应的稳定占位符，供调用方在"整段都不可落盘"时替换使用。
     *
     * <p>与 {@link #redact} 内部使用的是同一个占位符：同一个秘密在日志、审计与
     * 记忆预览里映射到同一个引用，便于跨记录关联而不暴露原文。</p>
     */
    public static String placeholderFor(String secret) {
        return placeholder(secret);
    }

    /** Redacts and logs a warning when a secret was found in a user-visible field. */
    public static String redactAndLog(String value, String context) {
        Redaction redaction = redactWithReport(value);
        if (redaction.changed()) {
            logger.warn("Credentials redacted before leaving the process", Map.of(
                    "context", context == null ? "" : context,
                    "kinds", String.join(",", redaction.redactedKinds())));
        }
        return redaction.text();
    }

    /** The audit-AI model input must never carry a raw credential (§8.2). */
    public static boolean auditInputSafe(String value) {
        return !stillLooksSensitive(redact(value));
    }
}
