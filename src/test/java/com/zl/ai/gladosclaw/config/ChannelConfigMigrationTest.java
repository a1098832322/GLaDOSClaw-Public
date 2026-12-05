package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-S01 / §11.2-10：旧 channels 配置无 {@code security} 字段时按 INHERIT 兼容读取，
 * 不产生半更新状态，也不改变既有通道设置。
 */
class ChannelConfigMigrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void legacyChannelConfigWithoutSecurityFieldInherits() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("dmPolicy", "pairing");
        settings.put("ownerId", "alice");

        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromSettings(settings);
        assertEquals(ChannelSecurityPolicy.Mode.INHERIT, policy.getMode());
        assertFalse(policy.isOverriding(), "旧配置必须按兼容模式读取，行为与扩展前一致");
    }

    @Test
    void nullOrMissingSettingsNeverThrow() {
        assertNotNull(ChannelSecurityPolicy.fromSettings(null));
        assertNotNull(ChannelSecurityPolicy.fromSettings(Map.of()));
        assertNotNull(ChannelSecurityPolicy.fromMap(null));
        assertEquals(ChannelSecurityPolicy.Mode.INHERIT, ChannelSecurityPolicy.fromMap(Map.of()).getMode());
    }

    @Test
    void securityNodeSurvivesChannelsConfigRoundTrip() {
        ChannelsConfig channels = new ChannelsConfig();
        channels.updateSettings("qqbot", Map.of("ownerId", "alice"));

        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        channels.updateSettings("qqbot", Map.of("security", policy.toMap()));

        // 既有设置不被覆盖，新节点与旧字段共存
        Map<String, Object> settings = channels.state("qqbot").getSettings();
        assertEquals("alice", settings.get("ownerId"));
        assertTrue(settings.get("security") instanceof Map<?, ?>);

        ChannelSecurityPolicy restored = ChannelSecurityPolicy.fromSettings(settings);
        assertEquals(ChannelSecurityPolicy.Mode.REMOTE_SAFE, restored.getMode());
        assertEquals(ChannelSecurityPolicy.ApprovalFallback.DENY, restored.getApprovalFallback());
        assertEquals(policy.getDeniedTools(), restored.getDeniedTools());
        assertEquals(policy.getMediaOutbound(), restored.getMediaOutbound());
    }

    @Test
    void jsonRoundTripThroughChannelsConfigKeepsSecurityPolicy() throws Exception {
        ChannelsConfig channels = new ChannelsConfig();
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setMaxExecutionSeconds(600);
        policy.setAllowedExecutables(java.util.List.of("mvn", "git status"));
        channels.setEnabled("qqbot", true);
        channels.updateSettings("qqbot", Map.of("security", policy.toMap()));

        // 模拟 config.json 落盘再读回（ChannelsConfig 用 @JsonAnyGetter/@JsonAnySetter）
        String json = MAPPER.writeValueAsString(channels);
        ChannelsConfig reloaded = MAPPER.readValue(json, ChannelsConfig.class);

        assertTrue(reloaded.isEnabled("qqbot"), "enabled 开关必须随配置持久化");
        ChannelSecurityPolicy restored = ChannelSecurityPolicy.fromSettings(
                reloaded.state("qqbot").getSettings());
        assertEquals(ChannelSecurityPolicy.Mode.REMOTE_SAFE, restored.getMode());
        assertEquals(600, restored.getMaxExecutionSeconds());
        assertEquals(java.util.List.of("mvn", "git status"), restored.getAllowedExecutables());
    }

    @Test
    void partialSecurityNodeFallsBackPerFieldNotWholesale() {
        // 只写了 mode 的中间版本配置：其余字段必须落到安全默认值，而不是变成"全放行"
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromMap(Map.of("mode", "REMOTE_CUSTOM"));
        assertEquals(ChannelSecurityPolicy.Mode.REMOTE_CUSTOM, policy.getMode());
        assertEquals(ChannelSecurityPolicy.ApprovalFallback.DENY, policy.getApprovalFallback());
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, policy.getFileAccess());
        assertEquals(ChannelSecurityPolicy.ProcessPolicy.ALLOWLIST, policy.getProcessPolicy());
        assertEquals(com.zl.ai.gladosclaw.security.OutboundMediaPolicy.MediaScope.IMAGES_ONLY,
                policy.getMediaOutbound());
        assertTrue(policy.getDeniedTools().containsAll(ChannelSecurityPolicy.DEFAULT_DENIED_TOOLS));
        assertEquals(0, policy.getMaxPendingApprovals());
    }

    @Test
    void defaultDeniedToolsAreAppliedWhenFieldAbsent() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromMap(Map.of("mode", "REMOTE_SAFE"));
        for (String tool : ChannelSecurityPolicy.DEFAULT_DENIED_TOOLS) {
            assertTrue(policy.getDeniedTools().contains(tool),
                    "缺省必须拒绝控制面工具: " + tool);
        }
        // 缺省配置能直接通过校验（不会因为默认值本身非法而无法保存）
        policy.validate();
    }

    @Test
    void outOfRangeValuesAreClampedToFiniteBounds() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.fromMap(Map.of(
                "maxExecutionSeconds", 999_999,
                "maxPendingApprovals", 10_000));
        assertEquals(ChannelSecurityPolicy.MAX_EXECUTION_SECONDS, policy.getMaxExecutionSeconds());
        assertEquals(ChannelSecurityPolicy.MAX_PENDING_APPROVALS, policy.getMaxPendingApprovals());

        ChannelSecurityPolicy tooSmall = ChannelSecurityPolicy.fromMap(Map.of("maxExecutionSeconds", 1));
        assertEquals(ChannelSecurityPolicy.MIN_EXECUTION_SECONDS, tooSmall.getMaxExecutionSeconds());
    }
}
