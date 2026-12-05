package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.session.SessionMetadata;

import java.util.Locale;
import java.util.Set;

/**
 * 对话日记的来源范围（需求 §5.1 / §13.1）。
 *
 * <p>日记只复盘 <b>Web 主对话</b>。该范围是服务端固定策略：即使前端传入
 * {@code {"scope":"ALL_CHANNELS"}} 也必须被忽略，不得把 BOT、团队、Agent 私聊、
 * 定时任务、AI 主动检查、子代理或系统测试会话混入今日日记。</p>
 *
 * <p>判定顺序：先看会话键前缀，再看 {@link SessionMetadata}。两者任一命中排除规则
 * 即排除——元数据缺失（老会话）时以会话键为准，不放宽范围。</p>
 */
public final class WebMainChatScope {

    /** 服务端固定来源范围标识。 */
    public static final String SCOPE_WEB_MAIN_CHAT_ONLY = "WEB_MAIN_CHAT_ONLY";

    /** 来源类型：Web 主对话。其他来源一律不得写入该字段（需求 §11.2）。 */
    public static final String SOURCE_TYPE_WEB_MAIN_CHAT = "WEB_MAIN_CHAT";

    /** Web 主对话的会话键前缀。 */
    private static final String WEB_PREFIX = "web:";

    /**
     * 明确不属于 Web 主对话的会话键前缀。
     *
     * <p>与 {@code MemorySessionKind} / {@code AgentDefinition} / {@code SubagentManager}
     * 中实际的会话键构造保持一致：{@code agent:} 是 Agent↔Agent 私聊，
     * {@code team:} 是团队群聊，{@code subagent:} 是子代理独立会话，
     * {@code cron-} 是定时任务，{@code heartbeat:} 是 AI 主动检查。</p>
     */
    private static final Set<String> EXCLUDED_PREFIXES = Set.of(
            "cron-", "cron:", "heartbeat:", "heartbeat-", "subagent:", "subagent-",
            "agent:", "team:", "collab:", "demo:", "channel:", "telegram:", "discord:",
            "system:", "bot:");

    /** Web 主对话中属于系统测试/内部冒烟会话的标识片段（大小写不敏感）。 */
    private static final Set<String> EXCLUDED_WEB_MARKERS = Set.of(
            "system-test", "system_test", "smoke-test", "smoke_test", "playwright");

    /**
     * 团队群聊的共享会话按约定使用 {@code web:team-*} 键（
     * {@code MessageRouter.groupSessionMap}）。它们属于团队协作，不属于 Web 主对话。
     */
    private static final String WEB_TEAM_GROUP_PREFIX = "web:team-";

    private WebMainChatScope() {
    }

    /**
     * 会话是否属于可复盘的 Web 主对话。
     *
     * @param sessionKey 会话键
     * @param metadata   会话元数据；老会话可能为 null
     */
    public static boolean isWebMainChat(String sessionKey, SessionMetadata metadata) {
        if (sessionKey == null || sessionKey.isBlank()) return false;
        String lower = sessionKey.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(WEB_PREFIX)) return false;
        if (lower.startsWith(WEB_TEAM_GROUP_PREFIX)) return false;
        for (String prefix : EXCLUDED_PREFIXES) {
            if (lower.startsWith(prefix)) return false;
        }
        String local = lower.substring(WEB_PREFIX.length());
        for (String marker : EXCLUDED_WEB_MARKERS) {
            if (local.contains(marker)) return false;
        }
        // web:test-* 是控制台冒烟/回归用例使用的会话键形态
        if (local.startsWith("test-") || local.startsWith("test_")) return false;
        return metadataAllows(metadata);
    }

    /**
     * 元数据判定：显式标记为外部通道或系统来源的会话一律排除。
     *
     * <p>元数据缺失按普通 Web 主对话处理（老会话兼容），因为会话键已经确认是
     * {@code web:} 前缀。但只要元数据明确说了"这不是 Web 主对话"，就以元数据为准。</p>
     */
    private static boolean metadataAllows(SessionMetadata metadata) {
        if (metadata == null) return true;
        String source = metadata.getSource();
        if (source != null && !source.isBlank()) {
            String normalized = source.toLowerCase(Locale.ROOT);
            if (!SessionMetadata.SOURCE_WEB.equals(normalized)) return false;
        }
        String group = metadata.getConversationGroup();
        if (group != null && !group.isBlank()
                && SessionMetadata.GROUP_BOT_CHANNEL.equalsIgnoreCase(group)) {
            return false;
        }
        return true;
    }

    /**
     * 归一化前端传入的 scope。
     *
     * <p>服务端固定策略：无论前端传什么，都只使用 {@link #SCOPE_WEB_MAIN_CHAT_ONLY}。
     * 返回前端请求的原始值仅供审计日志使用，不参与范围决策。</p>
     */
    public static String requestedScopeForAudit(String requested) {
        return requested == null || requested.isBlank() ? SCOPE_WEB_MAIN_CHAT_ONLY : requested.trim();
    }
}
