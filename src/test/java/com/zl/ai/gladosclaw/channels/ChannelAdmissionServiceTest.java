package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChannelAdmissionServiceTest {
    @TempDir Path tempDir;

    @Test
    void unpairedDmIsDeniedAndApprovedDmIsAllowed() {
        Config config = config();
        PairingStore store = new PairingStore(tempDir.toString());
        ChannelAdmissionService service = new ChannelAdmissionService(config, store);

        ChannelAdmissionService.Admission denied = service.admit(
                "telegram", "u-1", "chat-1", Map.of("chatType", "private"), "hello");
        assertFalse(denied.allowed());
        assertTrue(denied.shouldReply());
        assertNotNull(denied.reply());

        PairingStore.PairingRecord record = store.list("telegram").get(0);
        PairingStore.PairingChallenge challenge = store.issue("telegram", "u-1");
        assertFalse(challenge.newlyIssued());
        assertTrue(store.approve("telegram", extractCode(denied.reply()), "operator").approved());
        assertTrue(service.admit("telegram", "u-1", "chat-1", Map.of("chatType", "private"), "hello").allowed());
    }

    @Test
    void pairingExpiryUsesReadableSystemLocalTime() {
        Instant expiry = Instant.parse("2026-09-11T10:38:12.868311Z");
        String expected = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault()).format(expiry);

        String formatted = ChannelAdmissionService.formatPairingExpiry(expiry);

        assertEquals(expected, formatted);
        assertFalse(formatted.contains("T"));
        assertFalse(formatted.endsWith("Z"));
    }

    @Test
    void groupRequiresAllowlistAndExplicitMention() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of(
                "groupPolicy", "allowlist",
                "channels", Map.of("room-1", Map.of(
                        "senderAllowlist", List.of("u-1"), "requireMention", true))));
        ChannelAdmissionService service = new ChannelAdmissionService(config, new PairingStore(tempDir.toString()));

        assertFalse(service.admit("telegram", "u-1", "room-unknown",
                Map.of("chatType", "group", "mentioned", "true"), "@bot hi").allowed());
        assertFalse(service.admit("telegram", "u-2", "room-1",
                Map.of("chatType", "group", "mentioned", "true"), "@bot hi").allowed());
        assertFalse(service.admit("telegram", "u-1", "room-1",
                Map.of("chatType", "group"), "hello").allowed());
        assertTrue(service.admit("telegram", "u-1", "room-1",
                Map.of("chatType", "group", "mentioned", "true"), "hello").allowed());
    }

    @Test
    void emptyBotMentionDoesNotBypassMentionRequirement() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of(
                "groupPolicy", "open", "requireMention", true));
        ChannelAdmissionService service = new ChannelAdmissionService(config, new PairingStore(tempDir.toString()));

        assertFalse(service.admit("telegram", "u-1", "room-1",
                Map.of("chatType", "group"), "hello").allowed());
    }

    @Test
    void denyDmPolicyDoesNotCreatePairing() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of("dmPolicy", "deny"));
        PairingStore store = new PairingStore(tempDir.toString());
        ChannelAdmissionService.Admission admission = new ChannelAdmissionService(config, store)
                .admit("telegram", "u-1", "chat-1", Map.of("chatType", "private"), "hello");

        assertFalse(admission.allowed());
        assertEquals("dm_denied", admission.reason());
        assertTrue(store.list("telegram").isEmpty());
    }

    @Test
    void rateLimitIsCheckedBeforePairingCodeIssuance() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of("rateLimitPerMinute", 2));
        PairingStore store = new PairingStore(tempDir.toString());
        ChannelAdmissionService service = new ChannelAdmissionService(config, store);

        Map<String, String> dm = Map.of("chatType", "private");
        // 前两条超限消息各自签发一次配对提示（正常未配对流程）
        assertTrue(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
        ChannelAdmissionService.Admission second = service.admit("telegram", "u-1", "chat-1", dm, "hi");
        assertFalse(second.allowed());
        // 第三条触发限流：不再签发配对码，仅返回固定节流提示
        ChannelAdmissionService.Admission limited = service.admit("telegram", "u-1", "chat-1", dm, "hi");
        assertEquals("rate_limited_per_minute", limited.reason());
        assertFalse(store.list("telegram").size() > 1, "限流不得反复签发配对记录");
    }

    @Test
    void rateLimitedNoticeIsThrottledPerCooldown() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of("rateLimitPerMinute", 1));
        ChannelRateLimiter limiter = new ChannelRateLimiter();
        ChannelAdmissionService service =
                new ChannelAdmissionService(config, new PairingStore(tempDir.toString()), limiter);
        Map<String, String> dm = Map.of("chatType", "private");

        assertTrue(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
        // 首次超限：允许一次固定提示
        assertTrue(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
        // 冷却期内的后续超限：静默拒绝，避免反射放大
        assertFalse(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
        assertFalse(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
    }

    @Test
    void senderLimitationDoesNotAffectOtherSenders() {
        Config config = config();
        config.getChannels().updateSettings("telegram", Map.of("rateLimitPerMinute", 1));
        ChannelAdmissionService service =
                new ChannelAdmissionService(config, new PairingStore(tempDir.toString()));
        Map<String, String> dm = Map.of("chatType", "private");

        assertTrue(service.admit("telegram", "u-1", "chat-1", dm, "hi").shouldReply());
        assertTrue(service.admit("telegram", "u-1", "chat-1", dm, "hi").reason().startsWith("rate_limited"));
        // 其他发送者不受 u-1 超限影响（首次进入正常未配对流程）
        ChannelAdmissionService.Admission other = service.admit("telegram", "u-2", "chat-2", dm, "hi");
        assertTrue(other.allowed() || "pairing_required".equals(other.reason()));
    }

    @Test
    void contextVisibilityDefaultsToMinimalAndIsExposed() {
        Config config = config();
        ChannelAdmissionService service =
                new ChannelAdmissionService(config, new PairingStore(tempDir.toString()));
        assertEquals(ChannelContextRedactor.MINIMAL, service.contextVisibility("telegram"));
        // minimal 模式输出不可逆别名
        String alias = service.sessionIdAlias("telegram", "chat-9");
        assertTrue(alias.startsWith("id-"));
        assertFalse(alias.contains("chat-9"));

        config.getChannels().updateSettings("telegram", Map.of("contextVisibility", "full"));
        assertEquals(ChannelContextRedactor.FULL, service.contextVisibility("telegram"));
        // full 模式保留原始标识
        assertEquals("chat-9", service.sessionIdAlias("telegram", "chat-9"));
    }

    private Config config() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        return config;
    }

    private static String extractCode(String reply) {
        return reply.substring(reply.indexOf("配对码: ") + "配对码: ".length())
                .split("（", 2)[0].trim();
    }
}
