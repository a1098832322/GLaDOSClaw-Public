package com.zl.ai.gladosclaw.web;

import java.security.SecureRandom;

/**
 * 一次性密码恢复码：生成、归一化与校验。
 *
 * <p>恢复码只在生成时展示一次，服务端仅保存 PBKDF2 哈希（复用
 * {@link PasswordHashing}）。字符表刻意排除了容易看错的 {@code I}、{@code O}、
 * {@code 0}、{@code 1}，避免用户手抄或口述时出错。</p>
 *
 * <p>归一化只做「大写 + 去掉分隔符」，不做易混字符替换：生成侧从不产生易混字符，
 * 所以任何替换都会把用户的错误输入悄悄变成另一个码，反而更难排查。</p>
 */
public final class RecoveryCodes {

    /** 32 个无歧义字符。 */
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    /** 4 组 × 4 位 = 16 字符，约 80 bit 熵。 */
    private static final int GROUP_SIZE = 4;
    private static final int GROUPS = 4;
    private static final int LENGTH = GROUP_SIZE * GROUPS;

    private static final SecureRandom RANDOM = new SecureRandom();

    private RecoveryCodes() {}

    /** 生成一个形如 {@code XXXX-XXXX-XXXX-XXXX} 的恢复码（明文，仅返回一次）。 */
    public static String generate() {
        StringBuilder raw = new StringBuilder(LENGTH);
        for (int i = 0; i < LENGTH; i++) {
            raw.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        }
        StringBuilder out = new StringBuilder(LENGTH + GROUPS - 1);
        for (int i = 0; i < raw.length(); i++) {
            if (i > 0 && i % GROUP_SIZE == 0) out.append('-');
            out.append(raw.charAt(i));
        }
        return out.toString();
    }

    /** 归一化用户输入：大写并去掉所有分隔符与空白；空值返回空串。 */
    public static String normalize(String code) {
        if (code == null) return "";
        StringBuilder out = new StringBuilder(code.length());
        for (char c : code.toCharArray()) {
            if (c >= 'a' && c <= 'z') out.append((char) (c - 32));
            else if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) out.append(c);
        }
        return out.toString();
    }

    /** 输入是否具备恢复码的完整长度（用于提前给出可行动的错误，不泄露账号是否存在）。 */
    public static boolean isWellFormed(String code) {
        return normalize(code).length() == LENGTH;
    }

    /** 计算恢复码哈希（存配置用）。 */
    public static String hash(String code) {
        String normalized = normalize(code);
        if (normalized.isEmpty()) throw new IllegalArgumentException("恢复码不能为空");
        return PasswordHashing.hash(normalized);
    }

    /** 常量时间比较校验；任一参数缺失都按失败处理。 */
    public static boolean verify(String code, String encodedHash) {
        String normalized = normalize(code);
        if (normalized.isEmpty() || encodedHash == null || encodedHash.isBlank()) return false;
        return PasswordHashing.verify(normalized, encodedHash);
    }
}
