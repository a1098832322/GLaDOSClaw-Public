package com.zl.ai.gladosclaw.share;

import com.zl.ai.gladosclaw.config.ProvidersConfig;

import java.util.Set;

/**
 * 配置加密分享的常量池与校验工具（设计 §3.4 / 附录 A）。
 *
 * <p>所有上限与白名单集中在这里，导出、解析、导入共用一份判定，
 * 避免三处各写一套导致"导出侧放行、导入侧拒绝"的漂移。</p>
 */
public final class ShareValidation {

    private ShareValidation() {
    }

    // ==================== 常量 ====================

    public static final String MAGIC = "GLADOS-SHARE";
    public static final int FORMAT_V1 = 1;
    public static final String KDF_ALG = "PBKDF2-HMAC-SHA256";
    public static final String CIPHER_ALG = "AES-256-GCM";

    public static final int DEFAULT_ITERATIONS = 600_000;
    public static final int MIN_ITERATIONS = 100_000;
    public static final int MAX_ITERATIONS = 5_000_000;

    public static final int SALT_BYTES = 16;
    public static final int IV_BYTES = 12;
    public static final int DEK_BYTES = 32;
    public static final int PAYLOAD_ID_BYTES = 16;

    /** 分享文本总大小上限（含明文 payload 判定共用）。 */
    public static final int MAX_SHARE_TEXT_CHARS = 512 * 1024;

    public static final int MAX_PROVIDERS = 50;
    public static final int MAX_MODELS = 500;
    public static final int MAX_STRING_LENGTH = 8192;
    public static final int MAX_API_KEY_LENGTH = 4096;
    public static final int MAX_LABEL_CHARS = 200;

    /** 自定义口令最低长度。生成口令固定 26 字符，不受此限制。 */
    public static final int MIN_PASSWORD_CHARS = 16;
    /** 自定义口令上限：PBKDF2 的输入长度不应无限放大。 */
    public static final int MAX_PASSWORD_CHARS = 1024;

    /** 明文 payload 顶层白名单（设计 §3.2）。 */
    public static final Set<String> BUNDLE_KEYS = Set.of(
            "schema", "createdAt", "label", "includesSecrets", "producers",
            "providers", "models", "knowledgeBase", "environment");

    /** knowledgeBase 下允许的 key。 */
    public static final Set<String> KNOWLEDGE_BASE_KEYS = Set.of("store", "embedding");

    /** 决策 key 前缀。 */
    public static final String DECISION_PROVIDER = "provider:";
    public static final String DECISION_MODEL = "model:";
    public static final String DECISION_KB_STORE = "kb.store";
    public static final String DECISION_KB_EMBEDDING = "kb.embedding";
    public static final String DECISION_ENVIRONMENT = "environment";

    // ==================== 错误码 ====================

    public static final String ERR_NOT_LOOPBACK = "SHARE_NOT_LOOPBACK";
    public static final String ERR_FORBIDDEN = "SHARE_FORBIDDEN";
    public static final String ERR_MALFORMED = "SHARE_MALFORMED";
    public static final String ERR_VERSION_UNSUPPORTED = "SHARE_VERSION_UNSUPPORTED";
    public static final String ERR_PASSWORD_WRONG = "SHARE_PASSWORD_WRONG";
    public static final String ERR_UNKNOWN_SECTION = "SHARE_UNKNOWN_SECTION";
    public static final String ERR_INVALID_VALUE = "SHARE_INVALID_VALUE";
    public static final String ERR_SIZE_EXCEEDED = "SHARE_SIZE_EXCEEDED";
    public static final String ERR_REVISION_CONFLICT = "SHARE_REVISION_CONFLICT";
    public static final String ERR_WRITE_FAILED = "SHARE_WRITE_FAILED";

    // ==================== 异常 ====================

    /**
     * 分享解析/校验失败。错误码对 REST 层是契约（附录 A），
     * 用户消息固定且不含任何密钥材料与原文内容。
     */
    public static final class ShareException extends RuntimeException {
        private final String code;

        public ShareException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    // ==================== 校验 ====================

    /** 分享文本大小与空值检查（入口第一道）。 */
    public static void checkShareText(String shareText) {
        if (shareText == null || shareText.isBlank()) {
            throw new ShareException(ERR_MALFORMED, "分享文件格式不正确");
        }
        if (shareText.length() > MAX_SHARE_TEXT_CHARS) {
            throw new ShareException(ERR_SIZE_EXCEEDED, "分享文件超过大小限制");
        }
    }

    /** provider 名复用主配置的正则（ProvidersConfig.validateEntry）。 */
    public static void checkProviderName(String name, String field) {
        if (name == null || !name.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：" + field);
        }
    }

    /** 与 provider 名同一字符集，用于 rename 目标。 */
    public static boolean isValidProviderName(String name) {
        return name != null && name.matches("[A-Za-z0-9._-]{1,64}");
    }

    /** 通用字符串长度检查。field 仅用于错误消息，不回传原值。 */
    public static void checkStringLength(String value, int max, String field) {
        if (value != null && value.length() > max) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：" + field);
        }
    }

    /** 条目数上限检查。 */
    public static void checkCount(int count, int max, String field) {
        if (count > max) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：" + field);
        }
    }

    /** 迭代次数区间（设计 §3.4：防超大迭代 DoS）。 */
    public static void checkIterations(int iterations) {
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：kdf.iterations");
        }
    }

    /** 自定义口令长度；空口令由调用方决定是否生成。 */
    public static void checkCustomPassword(char[] password) {
        if (password == null || password.length == 0) return;
        if (password.length < MIN_PASSWORD_CHARS) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "自定义口令至少需要 " + MIN_PASSWORD_CHARS + " 个字符");
        }
        if (password.length > MAX_PASSWORD_CHARS) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "自定义口令不能超过 " + MAX_PASSWORD_CHARS + " 个字符");
        }
    }

    /**
     * 口令归一化（设计 §4.3）：UI 与 CLI 展示的是每 5 位一组的
     * {@code XXXXX-XXXXX-...} 形式，用户复制的通常也是这种形式。
     *
     * <p>先把每 6 位位置上的分组连字符去掉（保留自定义口令里自带的连字符），
     * 再退一步去掉所有连字符——生成的口令没有连字符，两步等价；自定义口令
     * 原样命中时根本不会走到这里（调用方按原样优先尝试）。</p>
     *
     * <p>归一化是候选序列而不是单个结果：分组位置会把口令自带的连字符
     * 误当分隔符，因此还要提供"原始口令"这一候选。调用方按顺序逐个尝试，
     * 任一命中即可。</p>
     */
    public static java.util.List<char[]> passwordCandidates(char[] password) {
        java.util.List<char[]> candidates = new java.util.ArrayList<>(2);
        if (password == null) return candidates;
        char[] degrouped = degroupPassword(password);
        if (!java.util.Arrays.equals(degrouped, password)) {
            candidates.add(degrouped);
        } else {
            java.util.Arrays.fill(degrouped, '\0');
        }
        char[] stripped = stripSeparators(password);
        boolean duplicate = candidates.stream().anyMatch(c -> java.util.Arrays.equals(c, stripped));
        if (duplicate) {
            java.util.Arrays.fill(stripped, '\0');
        } else {
            candidates.add(stripped);
        }
        return candidates;
    }

    private static char[] stripSeparators(char[] password) {
        int length = 0;
        for (char c : password) if (!isSeparator(c)) length++;
        if (length == password.length) return password.clone();
        char[] stripped = new char[length];
        int index = 0;
        for (char c : password) if (!isSeparator(c)) stripped[index++] = c;
        return stripped;
    }

    /** 只去掉分组位置（自 0 起每第 6 个字符）上的连字符，保留口令本身的连字符。 */
    public static char[] degroupPassword(char[] password) {
        if (password == null) return null;
        int start = 0;
        int end = password.length;
        while (start < end && Character.isWhitespace(password[start])) start++;
        while (end > start && Character.isWhitespace(password[end - 1])) end--;
        StringBuilder sb = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
            char c = password[i];
            // 分组展示在第 5、11、17… 位（0 起）插入分隔符
            if ((i - start) % 6 == 5 && isSeparator(c)) continue;
            sb.append(c);
        }
        char[] result = new char[sb.length()];
        sb.getChars(0, sb.length(), result, 0);
        return result;
    }

    private static boolean isSeparator(char c) {
        return c == '-' || c == '‐' || c == '‑' || c == '–' || c == '—';
    }

    /** label 截断而非拒绝（非安全字段，设计 §3.4）。 */
    public static String truncateLabel(String label) {
        if (label == null) return null;
        String trimmed = label.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= MAX_LABEL_CHARS ? trimmed : trimmed.substring(0, MAX_LABEL_CHARS);
    }

    /** 模型 ID 的宽松校验：非空且长度受限即可（沿用模型管理现有语义，不额外收紧字符集）。 */
    public static void checkModelId(String id) {
        if (id == null || id.isBlank() || id.length() > MAX_STRING_LENGTH) {
            throw new ShareException(ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：model.id");
        }
    }
}
