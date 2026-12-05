package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.knowledge.adapter.NamingRule;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 物理集合名的唯一事实来源（§4.4 可读性改造）：预览与创建共用同一份解析逻辑。
 *
 * <p>背景：改名之前物理名只用 {@code prefix + "kb_" + hex8} 生成，纯哈希对用户完全
 * 不可读——在向量库控制台里看到 {@code kb_1a2b3c4d} 无法判断这是哪个知识库。本类在保留
 * 哈希后缀（唯一性、防碰撞、不暴露业务语义）的前提下，尽量插入一段"可读段"：优先用用户
 * 显式填写的别名，否则从 kbId 里抽取 ASCII 字母数字。</p>
 *
 * <p>可读段是<b>尽力而为</b>的：任何导致物理名超长或字符集不合法的情形都会退回到纯
 * {@code prefix + systemName} 形式，绝不为了可读性产出非法物理名。预览接口与真正创建
 * 走同一个 {@link #resolve}，避免"预览看到的名字和最终创建的名字不一致"。</p>
 */
public final class PhysicalNamePolicy {

    /** 别名白名单：只允许向量库普遍接受的 ASCII 安全字符集，长度 1-64。 */
    private static final Pattern ALIAS_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private static final String ALIAS_HINT = "别名只能包含英文字母、数字、下划线或连字符，长度 1-64";
    private static final String NO_READABLE_WARNING =
            "库名不含可读的英文/数字部分，将使用系统标识作为物理集合名；可填写英文/数字别名使其可读。";
    private static final String TRUNCATED_WARNING = "别名/可读段过长，已截断";

    /** 从 kbId 抽取可读段时的截断上限：够用即可，过长会把物理名挤爆。 */
    private static final int READABLE_MAX_LENGTH = 32;
    /** 截断后留给可读段的最小长度：少于这个数可读段没有意义，直接退回系统标识。 */
    private static final int MIN_AVAILABLE_LENGTH = 4;
    private static final String SYSTEM_PREFIX = "kb_";
    /** {@link KnowledgeBaseCatalog#hex8} 固定返回 8 位十六进制。 */
    private static final int HEX8_LENGTH = 8;

    private PhysicalNamePolicy() {}

    /**
     * 解析结果：{@code physicalName} 是最终写入向量库的名字；{@code readableSlug} 是实际
     * 使用的可读段（退回系统标识时为 {@code null}）；{@code warnings} 是可直接展示给用户的
     * 中文提示（例如"名字不可读"或"已截断"）。
     */
    public record ResolvedName(String physicalName, String readableSlug, String systemName,
                               String alias, List<String> warnings) {
        public boolean readable() {
            return readableSlug != null && !readableSlug.isBlank();
        }
    }

    /**
     * 解析最终的物理集合名。
     *
     * @param prefix 向量库配置的集合名前缀（可为 {@code null}，等价于空串）
     * @param kbId   知识库标识（业务侧稳定标识，参与哈希后缀）
     * @param alias  用户填写的可读别名（可为 {@code null}/空白，表示未填）
     * @param naming 目标向量库的命名规则（长度上限 + 字符集）
     * @throws IllegalArgumentException 当 kbId 为空、alias 非法，或最终物理名仍不合法时
     */
    public static ResolvedName resolve(String prefix, String kbId, String alias, NamingRule naming) {
        if (kbId == null || kbId.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        String aliasError = validateAlias(alias);
        if (aliasError != null) {
            throw new IllegalArgumentException(aliasError);
        }

        String safePrefix = prefix == null ? "" : prefix;
        String normalizedAlias = (alias == null || alias.isBlank()) ? null : alias.toLowerCase();
        String hex8 = KnowledgeBaseCatalog.hex8(kbId);
        String systemName = SYSTEM_PREFIX + hex8;

        List<String> warnings = new ArrayList<>();
        String readable = normalizedAlias != null ? normalizedAlias : slugFrom(kbId);
        String candidate = build(safePrefix, readable, hex8, systemName);

        if (candidate.length() > naming.maxLength()) {
            // 固定开销：前缀 + "kb_" + 分隔符 "_" + 8 位哈希——这部分永远不能截，只能截可读段。
            int fixed = safePrefix.length() + SYSTEM_PREFIX.length() + 1 + HEX8_LENGTH;
            int available = naming.maxLength() - fixed;
            if (available < MIN_AVAILABLE_LENGTH) {
                readable = null;
                candidate = safePrefix + systemName;
            } else {
                String truncated = trimTrailingUnderscore(readable.substring(0, available));
                if (truncated.isEmpty()) {
                    // 截断后只剩分隔符：同样退回系统标识，避免产出 "kb__<hex8>" 这种怪名字。
                    readable = null;
                    candidate = safePrefix + systemName;
                } else {
                    readable = truncated;
                    candidate = build(safePrefix, readable, hex8, systemName);
                    warnings.add(TRUNCATED_WARNING);
                }
            }
        }

        if (readable == null) {
            warnings.add(NO_READABLE_WARNING);
        }

        if (candidate.length() > naming.maxLength() || !naming.matchesCharset(candidate)) {
            throw new IllegalArgumentException("物理集合名不合法: " + candidate);
        }
        return new ResolvedName(candidate, readable, systemName, normalizedAlias, List.copyOf(warnings));
    }

    /**
     * 校验用户填写的别名。
     *
     * @return {@code null} 表示合法（含"未填写"）；否则返回可直接展示给用户的中文错误信息
     */
    public static String validateAlias(String alias) {
        if (alias == null || alias.isBlank()) {
            return null;
        }
        // 不做 trim：含空白的别名必须被拒绝，而不是被静默改写后接受。
        return ALIAS_PATTERN.matcher(alias).matches() ? null : ALIAS_HINT;
    }

    /** 拼装候选名：有可读段时插在 {@code kb_} 与哈希之间，否则退回纯系统标识。 */
    private static String build(String prefix, String readable, String hex8, String systemName) {
        return readable == null
                ? prefix + systemName
                : prefix + SYSTEM_PREFIX + readable + "_" + hex8;
    }

    /**
     * 从 kbId 抽取可读段：保留 ASCII 字母数字（转小写），其余字符一律当分隔符；
     * 连续分隔符折叠为一个 {@code _}，去掉首尾 {@code _} 后截断到 32 字符，再修一次尾部。
     * 完全抽不出可读部分时返回 {@code null}（调用方退回系统标识）。
     */
    private static String slugFrom(String kbId) {
        StringBuilder slug = new StringBuilder();
        boolean pendingSeparator = false;
        for (int i = 0; i < kbId.length(); i++) {
            char c = kbId.charAt(i);
            if (isAsciiLetterOrDigit(c)) {
                if (pendingSeparator && slug.length() > 0) {
                    slug.append('_');
                }
                pendingSeparator = false;
                slug.append(Character.toLowerCase(c));
            } else {
                pendingSeparator = true;
            }
        }
        String result = slug.toString();
        if (result.length() > READABLE_MAX_LENGTH) {
            result = result.substring(0, READABLE_MAX_LENGTH);
        }
        result = trimTrailingUnderscore(result);
        return result.isEmpty() ? null : result;
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static String trimTrailingUnderscore(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '_') {
            end--;
        }
        return value.substring(0, end);
    }
}
