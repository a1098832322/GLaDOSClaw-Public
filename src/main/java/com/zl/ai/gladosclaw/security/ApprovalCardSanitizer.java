package com.zl.ai.gladosclaw.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** Presentation-only redaction for approval cards; execution receives the original descriptor. */
public final class ApprovalCardSanitizer {
    private static final int COMMAND_LIMIT = 8 * 1024;
    public static final int JUSTIFICATION_LIMIT = 200;
    public static final int INLINE_DIFF_LIMIT = 64 * 1024;
    public static final int INLINE_DIFF_LINE_LIMIT = 1000;

    private ApprovalCardSanitizer() {}

    public static String command(String value) {
        if (value == null || value.isBlank()) return "";
        return truncate(redactSecrets(value), COMMAND_LIMIT);
    }

    /**
     * Produces the user-facing reason shown on an approval card. The model's
     * text is untrusted presentation input: code walls, control characters,
     * and a reason that merely repeats the command are replaced with a
     * conservative description derived from the authoritative operation.
     */
    public static String justification(String value, String permission,
                                       OperationDescriptor operation, String command) {
        String cleaned = plainText(value);
        String comparable = comparable(cleaned);
        String commandComparable = comparable(plainText(command));
        if (cleaned.isBlank() || isCodeLike(cleaned) || (!commandComparable.isBlank()
                && commandComparable.equals(comparable))) {
            return fallbackJustification(permission, operation);
        }
        return truncate(cleaned, JUSTIFICATION_LIMIT);
    }

    public static String redactSecrets(String value) {
        if (value == null) return "";
        return value.replaceAll(
                "(?i)([A-Z0-9_]*(?:KEY|SECRET|TOKEN|PASSWORD|AUTH|COOKIE|CREDENTIAL)[A-Z0-9_]*)\\s*(=|:)\\s*([^\\s,;]+)",
                "$1$2[REDACTED]");
    }

    public static String text(String value, int limit) {
        return truncate(plainText(value), limit);
    }

    private static String plainText(String value) {
        if (value == null || value.isBlank()) return "";
        StringBuilder safe = new StringBuilder(value.length());
        value.codePoints().forEach(codePoint -> {
            int type = Character.getType(codePoint);
            if ((Character.isISOControl(codePoint) && !Character.isWhitespace(codePoint))
                    || type == Character.FORMAT) return;
            safe.appendCodePoint(codePoint);
        });
        return redactSecrets(safe.toString()).replaceAll("\\s+", " ").trim();
    }

    private static String comparable(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private static boolean isCodeLike(String value) {
        if (value.contains("```") || value.contains("<script") || value.contains("</script>")) return true;
        if (value.matches("(?s).*\\b(diff --git|@@ |#!/|function\\s+\\w+|import\\s+.+\\s+from)\\b.*")) return true;
        int syntax = 0;
        for (int i = 0; i < value.length(); i++) {
            if ("{}[]=;<>".indexOf(value.charAt(i)) >= 0) syntax++;
        }
        return syntax >= 4 && syntax * 3 >= value.length();
    }

    private static String fallbackJustification(String permission, OperationDescriptor operation) {
        String action;
        if (operation != null && (operation.write() || operation.delete())) action = "修改项目资源";
        else if (operation != null && operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION) action = "运行项目命令";
        else if (operation != null && operation.operationKind() == OperationDescriptor.OperationKind.NETWORK_REQUEST) action = "访问网络资源";
        else if (operation != null && operation.read()) action = "读取项目资源";
        else if (WorkspaceAccessApproval.PERMISSION.equals(permission)) action = "访问工作空间外资源";
        else action = "执行受限操作";
        return action + "；AI未提供清晰的用途说明，请查看变更详情。";
    }

    /** Builds a bounded presentation diff. The complete text is retained only in memory. */
    public static DiffSummary diff(String path, String before, String after) {
        String oldValue = before == null ? "" : before;
        String newValue = after == null ? "" : after;
        boolean binary = oldValue.indexOf('\0') >= 0 || newValue.indexOf('\0') >= 0;
        String full = binary ? "" : unified(path, oldValue, newValue);
        int added = binary ? 0 : countLinesStartingWith(full, "+", "+++");
        int removed = binary ? 0 : countLinesStartingWith(full, "-", "---");
        int lines = full.isEmpty() ? 0 : full.split("\\R", -1).length;
        boolean bounded = !binary && full.getBytes(StandardCharsets.UTF_8).length <= INLINE_DIFF_LIMIT
                && lines <= INLINE_DIFF_LINE_LIMIT;
        String safeFull = binary ? "" : redactSecrets(full);
        String inline = bounded ? safeFull : (binary ? "" : boundedExcerpt(safeFull));
        return new DiffSummary(inline, safeFull, 1, added, removed, sha256(binary
                ? newValue.getBytes(StandardCharsets.ISO_8859_1)
                : newValue.getBytes(StandardCharsets.UTF_8)), binary,
                binary ? "application/octet-stream" : "text/plain",
                newValue.getBytes(StandardCharsets.UTF_8).length, bounded);
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String unified(String path, String before, String after) {
        StringBuilder result = new StringBuilder("--- ").append(path).append("\n+++ ").append(path).append("\n");
        for (String line : before.split("\\R", -1)) result.append('-').append(line).append('\n');
        for (String line : after.split("\\R", -1)) result.append('+').append(line).append('\n');
        return result.toString();
    }

    private static int countLinesStartingWith(String value, String prefix, String header) {
        int count = 0;
        for (String line : value.split("\\R")) {
            if (line.length() > 1 && line.startsWith(prefix) && !line.startsWith(header)) count++;
        }
        return count;
    }

    private static String boundedExcerpt(String full) {
        List<String> lines = List.of(full.split("\\R", -1));
        if (lines.size() <= 400) return truncate(full, INLINE_DIFF_LIMIT);
        StringBuilder result = new StringBuilder();
        lines.subList(0, Math.min(200, lines.size())).forEach(line -> result.append(line).append('\n'));
        result.append("... [diff truncated; showing first/last 200 lines] ...\n");
        lines.subList(Math.max(0, lines.size() - 200), lines.size()).forEach(line -> result.append(line).append('\n'));
        return result.toString();
    }

    private static String truncate(String value, int limit) {
        if (value.length() <= limit) return value;
        String suffix = "\n... [truncated; sha256 unavailable in card] ...";
        if (limit <= suffix.length()) return suffix.substring(0, limit);
        return value.substring(0, limit - suffix.length()) + suffix;
    }

    public record DiffSummary(String inlineDiff, String fullDiff, int fileCount,
                              int addedLines, int removedLines, String sha256,
                              boolean binary, String binaryType, long bytes,
                              boolean inline) {
    }
}
