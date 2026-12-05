package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.channels.ChannelHealth;
import com.zl.ai.gladosclaw.channels.PairingStore;
import com.zl.ai.gladosclaw.config.ChannelsConfig;
import com.zl.ai.gladosclaw.config.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 安全审计服务（FR-CH-R04 / FR-X-R05 汇总）。
 *
 * <p>CLI {@code glados security audit} 与 REST {@code GET /api/security/audit}
 * 共用本服务的同一套规则，避免规则漂移。输出分级
 * {@code info / warn / critical}，每条 finding 带稳定 ID 与修复提示；
 * 秘密、pairing code 原文与内部敏感路径绝不进入结果。</p>
 */
public final class SecurityAuditService {

    /** 审计发现：稳定 ID、级别、说明与修复提示。 */
    public record Finding(String id, String level, String message, String remediation) {
        public Finding(String id, String level, String message) {
            this(id, level, message, "");
        }
    }

    private SecurityAuditService() {}

    /**
     * 执行审计。
     *
     * @param config        网关配置
     * @param pairings      配对存储（可为 null，跳过配对统计）
     * @param runtimeHealth 渠道运行时健康（可传 Map.of() 跳过运行时检查）
     */
    public static List<Finding> audit(Config config, PairingStore pairings,
                                      Map<String, ChannelHealth> runtimeHealth) {
        List<Finding> findings = new ArrayList<>();
        auditGatewayBinding(config, findings);
        auditTeamIngress(config, findings);
        auditChannels(config, pairings, runtimeHealth, findings);
        return findings;
    }

    private static void auditGatewayBinding(Config config, List<Finding> findings) {
        String host = config.getGateway().getHost();
        boolean exposed = host != null && !isLoopback(host);
        if (exposed && !config.isAuthEnabled()) {
            findings.add(new Finding("GW-BIND-NOAUTH", "critical",
                    "网关监听在非回环地址但未启用认证",
                    "设置 gateway.auth 或把 gateway.host 改回 127.0.0.1"));
        } else if (exposed) {
            findings.add(new Finding("GW-BIND-EXPOSED", "info",
                    "网关监听在非回环地址，已启用认证",
                    "建议置于受信反向代理之后并启用身份感知 ingress"));
        }
    }

    private static void auditTeamIngress(Config config, List<Finding> findings) {
        var team = config.getTeam();
        if (team == null || !team.isEnabled()) return;
        int users = team.getUsers() == null ? 0 : team.getUsers().size();
        if (users <= 1) return;
        // 仅密码/共享密钥来源视为缺少身份感知 ingress
        boolean anyPasswordOnly = team.getUsers().values().stream()
                .anyMatch(user -> {
                    String source = user.getIdentitySource();
                    return source == null || source.isBlank()
                            || "password".equalsIgnoreCase(source.trim())
                            || "shared-secret".equalsIgnoreCase(source.trim());
                });
        if (anyPasswordOnly) {
            findings.add(new Finding("TM-INGRESS-SHARED-SECRET", "warn",
                    "多人共用网关但存在仅密码/共享密钥登录的用户，缺少受信代理身份 ingress",
                    "配置 Tailscale Serve / Cloudflare Access / 受信反代并注入身份头"));
        }
    }

    private static void auditChannels(Config config, PairingStore pairings,
                                      Map<String, ChannelHealth> runtimeHealth, List<Finding> findings) {
        Map<String, ChannelsConfig.ChannelState> entries = config.getChannels().getEntries();
        if (entries.isEmpty()) {
            findings.add(new Finding("CH-NONE", "info", "未配置任何消息通道，单用户模式保持不变"));
            return;
        }
        for (Map.Entry<String, ChannelsConfig.ChannelState> entry : entries.entrySet()) {
            String channel = entry.getKey();
            ChannelsConfig.ChannelState state = entry.getValue();
            Map<String, Object> settings = state.getSettings();
            String dmPolicy = text(settings, "dmPolicy", "pairing");
            String groupPolicy = text(settings, "groupPolicy", "allowlist");
            boolean requireMention = bool(settings, "requireMention", true);
            String visibility = text(settings, "contextVisibility", "minimal");

            switch (dmPolicy.toLowerCase()) {
                case "allow" -> findings.add(new Finding("CH-DM-ALLOW", "warn",
                        channel + ": dmPolicy=allow，陌生 DM 无需配对即可触发 Agent",
                        "仅在完全受信的私人渠道使用，建议改回 pairing"));
                case "deny" -> findings.add(new Finding("CH-DM-DENY", "info",
                        channel + ": dmPolicy=deny，DM 已关闭"));
                default -> findings.add(new Finding("CH-DM-PAIRING", "info",
                        channel + ": DM 使用 pairing 策略"));
            }

            if ("open".equalsIgnoreCase(groupPolicy)) {
                findings.add(new Finding("CH-GROUP-OPEN", "warn",
                        channel + ": groupPolicy=open，任意群可触发 Agent",
                        "配置群白名单 channels 或确认风控可控"));
            } else if (!requireMention) {
                findings.add(new Finding("CH-GROUP-NOMENTION", "warn",
                        channel + ": 群聊 allowlist 已启用但 requireMention=false",
                        "开启 requireMention 减少无关触发"));
            } else {
                findings.add(new Finding("CH-GROUP-OK", "info",
                        channel + ": 群聊使用 allowlist + mention gate"));
            }

            if ("full".equalsIgnoreCase(visibility)) {
                findings.add(new Finding("CH-VISIBILITY-FULL", "warn",
                        channel + ": contextVisibility=full，群消息身份数据将透传给模型",
                        "仅用于受信群；不确定时改回 minimal"));
            }

            if (!settings.containsKey("rateLimitPerMinute")) {
                findings.add(new Finding("CH-RATE-DEFAULT", "info",
                        channel + ": 未显式配置 rateLimitPerMinute，使用保守默认值"));
            }

            if (state.isEnabled() && settings.get("ownerIds") == null && settings.get("ownerId") == null) {
                findings.add(new Finding("CH-OWNER-MISSING", "info",
                        channel + ": 未配置 ownerIds，已配对非 owner 发送者将被硬性限制控制面工具",
                        "如需放开控制面，请把发送者 ID 加入 ownerIds 并评估风险"));
            }

            if (pairings != null) {
                long approved = pairings.list(channel).stream()
                        .filter(record -> "approved".equals(record.status)).count();
                findings.add(new Finding("CH-PAIRING-COUNT", "info",
                        channel + ": 已配对发送者 " + approved + " 个"));
            }

            ChannelHealth health = runtimeHealth == null ? null : runtimeHealth.get(channel);
            if (health != null && !health.healthy()) {
                findings.add(new Finding("CH-HEALTH-UNHEALTHY", health.lastError() == null ? "warn" : "critical",
                        channel + ": 渠道状态 " + health.state()
                                + (health.lastError() == null ? "" : "（" + health.lastError() + "）"),
                        "检查插件凭据与网络连通性后重载渠道"));
            }
        }
    }

    private static String text(Map<String, Object> settings, String key, String fallback) {
        Object value = settings.get(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> settings, String key, boolean fallback) {
        Object value = settings.get(key);
        return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host);
    }
}
