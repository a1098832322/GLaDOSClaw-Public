package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.config.Config;
import lombok.Getter;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Applies channel DM/group trust policy before an event reaches the Agent bus. */
public final class ChannelAdmissionService {
    private static final String DEFAULT_PAIRING_PROMPT =
            "此 Bot 尚未授权当前发送者。请让管理员使用 glados pairing approve <channel> <code> 完成配对。";
    private static final String DEFAULT_RATE_LIMIT_NOTICE =
            "消息过于频繁，请稍后再试。";
    private static final DateTimeFormatter PAIRING_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final Config config;
    @Getter
    private final PairingStore pairingStore;
    @Getter
    private final ChannelRateLimiter rateLimiter;

    public ChannelAdmissionService(Config config, PairingStore pairingStore) {
        this(config, pairingStore, new ChannelRateLimiter());
    }

    public ChannelAdmissionService(Config config, PairingStore pairingStore, ChannelRateLimiter rateLimiter) {
        this.config = config;
        this.pairingStore = pairingStore;
        this.rateLimiter = rateLimiter == null ? new ChannelRateLimiter() : rateLimiter;
    }

    /**
     * 渠道的上下文可见性（FR-CH-R02）：minimal 默认裁剪，full 显式放行。
     */
    public String contextVisibility(String channel) {
        return ChannelContextRedactor.resolve(config.getChannels().state(channel).getSettings());
    }

    /**
     * 渠道会话标识在 minimal 模式下的不可逆别名；full 模式返回原文。
     */
    public String sessionIdAlias(String channel, String rawId) {
        return ChannelContextRedactor.isMinimal(contextVisibility(channel))
                ? ChannelContextRedactor.alias(channel, rawId)
                : (rawId == null ? "" : rawId);
    }

    public Admission admit(String channel, String senderId, String chatId,
                           Map<String, String> metadata, String content) {
        if (channel == null || senderId == null || senderId.isBlank()
                || chatId == null || chatId.isBlank()) {
            return Admission.deny("missing_identity", false, null);
        }

        Map<String, Object> settings = config.getChannels().state(channel).getSettings();
        boolean group = isGroup(metadata);

        // FR-CH-R03：限流先于策略判定与 pairing code 签发，超限不进 Agent/模型/工具
        ChannelRateLimiter.Decision limited = checkRateLimit(channel, senderId, chatId, group, settings);
        if (!limited.allowed()) {
            long now = System.currentTimeMillis();
            int cooldown = rateLimitSetting(settings, "rateLimitCooldownSeconds",
                    ChannelRateLimiter.DEFAULT_COOLDOWN_SECONDS);
            String noticeKey = "notice|" + channel + "|sender:" + senderId;
            boolean shouldReply = rateLimiter.shouldSendNotice(noticeKey, cooldown, now);
            if (shouldReply) rateLimiter.markNoticeSent(noticeKey, now);
            return Admission.deny(limited.reason(), shouldReply,
                    stringSetting(settings, "rateLimitNotice", DEFAULT_RATE_LIMIT_NOTICE));
        }

        if (group) return admitGroup(channel, senderId, chatId, metadata, content, settings);

        String policy = stringSetting(settings, "dmPolicy", "pairing").toLowerCase();
        if ("deny".equals(policy)) return Admission.deny("dm_denied", true, null);
        if ("allow".equals(policy)) return Admission.allow();
        if (stringList(settings.get("allowFrom")).contains(senderId)) return Admission.allow();
        if (pairingStore.isApproved(channel, senderId)) return Admission.allow();

        int codeLength = intSetting(settings, "pairingCodeLength", 6, 4, 32);
        long ttlMinutes = intSetting(settings, "pairingTtlMinutes", 60, 1, 24 * 60);
        PairingStore.PairingChallenge challenge = pairingStore.issue(
                channel, senderId, codeLength, ttlMinutes * 60_000L);
        if (challenge.newlyIssued() && challenge.code() != null) {
            pairingStore.markNotificationSent(channel, senderId);
            String prompt = stringSetting(settings, "pairingPrompt", DEFAULT_PAIRING_PROMPT);
            return Admission.deny("pairing_required", true,
                    prompt + " 配对码: " + challenge.code()
                            + "（有效期至 " + formatPairingExpiry(challenge.expiresAt())
                            + "，本机时区：" + ZoneId.systemDefault().getId() + "）");
        }
        return Admission.deny("pairing_pending", false, null);
    }

    static String formatPairingExpiry(Instant expiry) {
        return expiry == null ? "未知" : PAIRING_TIME_FORMAT.format(expiry);
    }

    private Admission admitGroup(String channel, String senderId, String chatId,
                                 Map<String, String> metadata, String content,
                                 Map<String, Object> settings) {
        String policy = stringSetting(settings, "groupPolicy", "allowlist").toLowerCase();
        if (!"open".equals(policy) && !groupConfig(settings, chatId).present()) {
            return Admission.deny("group_not_allowlisted", false, null);
        }

        Map<String, Object> group = groupConfig(settings, chatId).settings();
        List<String> senderAllowlist = stringList(group.get("senderAllowlist"));
        if (!senderAllowlist.isEmpty() && !senderAllowlist.contains(senderId)) {
            return Admission.deny("group_sender_not_allowlisted", false, null);
        }

        boolean requireMention = booleanSetting(group, "requireMention",
                booleanSetting(settings, "requireMention", true));
        if (requireMention && !isMentioned(metadata, content, group, settings)) {
            return Admission.deny("mention_required", false, null);
        }
        return Admission.allow();
    }

    /**
     * FR-CH-R03：发送者与群聊双维度滑动窗口限流。
     * key 不信任 payload 中可伪造的显示名，只用稳定 ID。
     */
    private ChannelRateLimiter.Decision checkRateLimit(String channel, String senderId, String chatId,
                                                       boolean group, Map<String, Object> settings) {
        long now = System.currentTimeMillis();
        int senderPerMinute = rateLimitSetting(settings, "rateLimitPerMinute",
                ChannelRateLimiter.DEFAULT_SENDER_PER_MINUTE);
        ChannelRateLimiter.Limits senderLimits = new ChannelRateLimiter.Limits(
                senderPerMinute, Math.max(4, senderPerMinute / 3),
                rateLimitSetting(settings, "rateLimitCooldownSeconds",
                        ChannelRateLimiter.DEFAULT_COOLDOWN_SECONDS));
        ChannelRateLimiter.Decision decision = rateLimiter.check(
                "limit|" + channel + "|sender:" + senderId, senderLimits, now);
        if (!decision.allowed()) return decision;

        if (group) {
            int chatPerMinute = rateLimitSetting(settings, "groupChatRateLimitPerMinute",
                    ChannelRateLimiter.DEFAULT_GROUP_CHAT_PER_MINUTE);
            ChannelRateLimiter.Limits chatLimits = new ChannelRateLimiter.Limits(
                    chatPerMinute, Math.max(10, chatPerMinute / 3), 0);
            decision = rateLimiter.check("limit|" + channel + "|chat:" + chatId, chatLimits, now);
        }
        return decision;
    }

    /** 限流参数：正整数钳制，非法/缺省回退保守默认值。 */
    private static int rateLimitSetting(Map<String, Object> settings, String key, int fallback) {
        Object value = settings == null ? null : settings.get(key);
        if (value == null) return fallback;
        try {
            int parsed = Integer.parseInt(String.valueOf(value));
            return Math.max(1, parsed);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private boolean isGroup(Map<String, String> metadata) {
        String chatType = metadata == null ? "" : metadata.getOrDefault("chatType", "");
        return "group".equalsIgnoreCase(chatType)
                || "supergroup".equalsIgnoreCase(chatType)
                || "channel".equalsIgnoreCase(chatType)
                || "room".equalsIgnoreCase(chatType);
    }

    private boolean isMentioned(Map<String, String> metadata, String content,
                                Map<String, Object> group, Map<String, Object> settings) {
        if (metadata != null && Boolean.parseBoolean(metadata.getOrDefault("mentioned", "false"))) return true;
        String botMention = stringSetting(group, "botMention", stringSetting(settings, "botMention", ""));
        return !botMention.isBlank() && content != null && content.contains(botMention);
    }

    @SuppressWarnings("unchecked")
    private GroupSettings groupConfig(Map<String, Object> settings, String chatId) {
        Object configured = settings.get("channels");
        if (!(configured instanceof Map<?, ?> map)) return new GroupSettings(false, Map.of());
        Object value = map.get(chatId);
        if (!(value instanceof Map<?, ?> raw)) return new GroupSettings(false, Map.of());
        java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
        raw.forEach((key, item) -> result.put(String.valueOf(key), item));
        return new GroupSettings(true, result);
    }

    private static String stringSetting(Map<String, Object> settings, String key, String fallback) {
        Object value = settings == null ? null : settings.get(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private static boolean booleanSetting(Map<String, Object> settings, String key, boolean fallback) {
        Object value = settings == null ? null : settings.get(key);
        return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    private static int intSetting(Map<String, Object> settings, String key, int fallback, int min, int max) {
        Object value = settings == null ? null : settings.get(key);
        if (value == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(String.valueOf(value))));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Collection<?> collection)) return List.of();
        return collection.stream().filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(String::valueOf).toList();
    }

    public record Admission(boolean allowed, String reason, boolean shouldReply, String reply) {
        static Admission allow() { return new Admission(true, "allowed", false, null); }
        static Admission deny(String reason, boolean shouldReply, String reply) {
            return new Admission(false, reason, shouldReply, reply);
        }
    }

    private record GroupSettings(boolean present, Map<String, Object> settings) {}
}
