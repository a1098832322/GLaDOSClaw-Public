package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ChannelsConfig;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 按来源通道解析专用安全策略，产出一份不可变的执行快照（FR-BOT-S03）。
 *
 * <p>解析优先级（§6.1.1）：</p>
 * <pre>
 * 具体 accountId &gt; 具体 channelId &gt; channelType 默认 &gt; 全局安全策略
 * </pre>
 *
 * <p>策略默认绑定到<b>具体通道实例</b>而不是平台名称：同一平台配置两个机器人账号、
 * 同一插件提供多个通道类型、或同一平台分别配置私聊/群聊策略时，必须能够分别控制。
 * 因此本类不出现任何平台专有字段。</p>
 *
 * <p>安全前提：通道身份、配对状态与 owner 判定全部由服务端上下文给出，
 * 不接受模型工具参数、Prompt 或普通消息文本的覆盖。非 owner 未配对用户
 * 不能借 BOT 策略获得额外能力。</p>
 */
public final class ChannelSecurityPolicyResolver {

    private ChannelSecurityPolicyResolver() { }

    /**
     * 一次解析的完整输入。所有字段都来自服务端，{@code owner} 与 {@code paired}
     * 由通道 settings 与 {@link com.zl.ai.gladosclaw.channels.PairingStore} 判定。
     */
    public record Source(
            String channelId,
            String channelType,
            String accountId,
            String senderId,
            boolean owner,
            boolean paired) {

        public Source {
            channelId = blankToEmpty(channelId);
            channelType = blankToEmpty(channelType);
            accountId = blankToEmpty(accountId);
            senderId = blankToEmpty(senderId);
        }

        /** 是否具备远程身份（owner 或已配对）。 */
        public boolean trustedRemote() { return owner || paired; }
    }

    /** 解析结果：通道策略快照 + 生效的审批模式与文件范围 + 拒绝来源说明。 */
    public record Resolution(
            ChannelSecurityPolicy policy,
            AgentSecurityConfig.ApprovalMode approvalMode,
            AgentSecurityConfig.FileAccessScope fileAccess,
            Set<String> deniedTools,
            String sourceLevel,
            boolean remoteTrusted) {

        public Resolution {
            policy = policy == null ? new ChannelSecurityPolicy() : policy;
            deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
            sourceLevel = sourceLevel == null ? "global" : sourceLevel;
        }

        /** 是否应用了通道覆盖（即不是纯继承）。 */
        public boolean overridden() { return policy.isOverriding(); }
    }

    /**
     * 解析来源通道策略。
     *
     * @param config 全局配置；为 {@code null} 时退化为无覆盖
     * @param source 服务端绑定的来源信息
     */
    public static Resolution resolve(Config config, Source source) {
        AgentSecurityConfig global = config == null || config.getAgent() == null
                ? null : config.getAgent().getSecurity();
        AgentSecurityConfig.ApprovalMode globalMode = global == null
                ? AgentSecurityConfig.ApprovalMode.AUTO : global.getApprovalMode();
        AgentSecurityConfig.FileAccessScope globalScope = global == null
                ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY : global.getFileAccess();

        if (config == null || source == null) {
            return new Resolution(new ChannelSecurityPolicy(), globalMode, globalScope, Set.of(), "global", false);
        }

        ChannelSecurityPolicy policy = lookup(config, source);
        String level = lookupLevel(config, source);

        // 非受信远程来源（未配对且非 owner）不得获得任何远程放宽：
        // 仍按其策略判定，但强制退回继承语义，避免"配了 REMOTE_SAFE 就等于对所有人放开"。
        boolean trusted = source.trustedRemote();
        if (!trusted && policy.isOverriding()) {
            policy = new ChannelSecurityPolicy();
            level = "untrusted-fallback";
        }

        if (!policy.isOverriding()) {
            return new Resolution(policy, globalMode, globalScope, Set.of(), level, trusted);
        }

        AgentSecurityConfig.ApprovalMode mode = switch (policy.getMode()) {
            // E2：REMOTE_SAFE 映射到 AUTO（远程也获得"范围内自治"）。
            // 真正的差别在审批回退（DENY 不弹桌面窗口），而不是把模式调成 FULL_AUTO。
            // 远程专用约束（不可信来源退回继承、noUiFallback 拒绝、敏感路径照常）在
            // OperationApproval/ChannelPolicyGate 中照常生效。
            case REMOTE_SAFE, REMOTE_CUSTOM -> AgentSecurityConfig.ApprovalMode.AUTO;
            case INHERIT_NO_UI_WAIT -> globalMode;
            case INHERIT -> globalMode;
        };
        // 通道策略只允许收紧文件范围，绝不放大系统硬限制（§8.3-5）。
        AgentSecurityConfig.FileAccessScope scope = policy.getFileAccess() == AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE
                && globalScope == AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE
                ? AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE
                : AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY;

        Set<String> denied = new LinkedHashSet<>(policy.getDeniedTools());
        if (policy.getMode() == ChannelSecurityPolicy.Mode.REMOTE_SAFE
                || policy.getMode() == ChannelSecurityPolicy.Mode.REMOTE_CUSTOM) {
            // 控制面工具在远程模式下始终拒绝，即使用户把 deniedTools 清空。
            denied.addAll(ChannelSecurityPolicy.DEFAULT_DENIED_TOOLS);
        }
        return new Resolution(policy, mode, scope, denied, level, trusted);
    }

    /** 按 accountId &gt; channelId &gt; channelType 依次查找第一个声明的策略。 */
    static ChannelSecurityPolicy lookup(Config config, Source source) {
        ChannelsConfig channels = config.getChannels();
        if (channels == null) return new ChannelSecurityPolicy();
        // 1) 具体账号级：channels.<channelId>.settings.security.accounts.<accountId>
        // 2) 具体通道级：channels.<channelId>.settings.security
        // 3) 通道类型默认：channels.<channelType>.settings.security
        ChannelSecurityPolicy accountScoped = accountScoped(channels, source);
        if (accountScoped != null) return accountScoped;
        ChannelSecurityPolicy channelScoped = ChannelSecurityPolicy.fromSettings(
                channels.state(source.channelId()).getSettings());
        if (channelScoped.isOverriding()) return channelScoped;
        if (!source.channelType().equals(source.channelId())) {
            ChannelSecurityPolicy typeScoped = ChannelSecurityPolicy.fromSettings(
                    channels.state(source.channelType()).getSettings());
            if (typeScoped.isOverriding()) return typeScoped;
        }
        // 显式声明了 security 节点但模式为 INHERIT 时，仍要沿用其工具/媒体配置
        return channelScoped;
    }

    private static ChannelSecurityPolicy accountScoped(ChannelsConfig channels, Source source) {
        if (source.accountId().isBlank()) return null;
        Map<String, Object> settings = channels.state(source.channelId()).getSettings();
        Object security = settings.get("security");
        if (!(security instanceof Map<?, ?> securityMap)) return null;
        Object accounts = securityMap.get("accounts");
        if (!(accounts instanceof Map<?, ?> accountMap)) return null;
        Object scoped = accountMap.get(source.accountId());
        if (!(scoped instanceof Map<?, ?> scopedMap)) return null;
        return ChannelSecurityPolicy.fromMap(toKeyedMap(scopedMap));
    }

    /** 命中的层级名，供审计展示。 */
    private static String lookupLevel(Config config, Source source) {
        if (accountScoped(config.getChannels(), source) != null) return "account";
        ChannelSecurityPolicy channelScoped = ChannelSecurityPolicy.fromSettings(
                config.getChannels().state(source.channelId()).getSettings());
        if (channelScoped.isOverriding()) return "channel";
        if (!source.channelType().equals(source.channelId())
                && ChannelSecurityPolicy.fromSettings(
                        config.getChannels().state(source.channelType()).getSettings()).isOverriding()) {
            return "channelType";
        }
        return "global";
    }

    private static Map<String, Object> toKeyedMap(Map<?, ?> raw) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        raw.forEach((key, value) -> map.put(String.valueOf(key), value));
        return map;
    }

    private static String blankToEmpty(String value) { return value == null ? "" : value.trim(); }
}
