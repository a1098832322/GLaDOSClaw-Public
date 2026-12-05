package com.zl.ai.gladosclaw.channels;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * 群聊上下文可见性裁剪（FR-CH-R02）。
 *
 * <p>闭集取值：</p>
 * <ul>
 *   <li>{@code minimal}（默认）：只向模型提供完成本轮所需的渠道类型、群/会话标识的
 *       不可逆别名、发送者稳定别名和消息正文；裁掉显示名、手机号、邮箱、用户名、
 *       成员列表、原始插件 payload 等额外身份数据。</li>
 *   <li>{@code full}：显式配置才生效，仅用于受信群；仍不得透传 token、签名、内部路径。</li>
 * </ul>
 *
 * <p>裁剪必须发生在 Agent prompt、hook、记忆摄入和结构化日志之前，
 * 而不是仅在 UI 隐藏。</p>
 */
public final class ChannelContextRedactor {

    public static final String MINIMAL = "minimal";
    public static final String FULL = "full";
    public static final Set<String> VALID_VALUES = Set.of(MINIMAL, FULL);

    private static final String ALIAS_PREFIX = "id-";
    private static final int ALIAS_HEX_CHARS = 12;

    private ChannelContextRedactor() {}

    /**
     * 解析渠道设置里的 contextVisibility。
     * 闭集校验：非法值一律回落 {@code minimal}（保守默认），由配置层另行拒绝保存。
     */
    public static String resolve(Map<String, Object> settings) {
        Object value = settings == null ? null : settings.get("contextVisibility");
        if (value == null) return MINIMAL;
        String text = String.valueOf(value).trim().toLowerCase();
        return VALID_VALUES.contains(text) ? text : MINIMAL;
    }

    /** 是否需要按 minimal 裁剪（仅 full 显式放行原始标识）。 */
    public static boolean isMinimal(String visibility) {
        return !FULL.equalsIgnoreCase(visibility);
    }

    /**
     * 生成不可逆、稳定的标识别名：{@code id-<sha256 前 12 位>}。
     * 同一 (scope, raw) 永远映射到同一别名（会话归属稳定），无法反推原始 ID。
     *
     * @param scope 隔离域（渠道名），不同渠道的相同 ID 得到不同别名
     * @param raw   原始 chatId / senderId
     */
    public static String alias(String scope, String raw) {
        if (raw == null || raw.isBlank()) return ALIAS_PREFIX + "unknown";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((scope == null ? "" : scope).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '|');
            byte[] hashed = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            // 6 字节 = 12 个十六进制字符
            return ALIAS_PREFIX + HexFormat.of().formatHex(hashed, 0, ALIAS_HEX_CHARS / 2);
        } catch (Exception e) {
            // SHA-256 在标准 JDK 必然可用；兜底用哈希码保证稳定性
            return ALIAS_PREFIX + Integer.toHexString((scope + "|" + raw).hashCode());
        }
    }
}
