package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Getter
@Setter
/**
 * 会话级扩展元数据（专家身份、来源与分组），随 {@link Session} 一起持久化。
 *
 * <p>兼容规则（需求 §9.3）：</p>
 * <ul>
 *   <li>老 Session JSON 没有 metadata 字段时反序列化为 {@code null}，按普通会话处理；</li>
 *   <li>不把完整 systemPrompt 复制进会话，只保存专家 ID 与展示用快照；</li>
 *   <li>{@code expertNameSnapshot} 仅用于历史展示，不用于权限判断。</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SessionMetadata {

    /** 会话分组：普通 Web 会话 */
    public static final String GROUP_NORMAL = "normal";
    /** 会话分组：用户绑定专家身份的主对话会话 */
    public static final String GROUP_EXPERT_TEAM = "expert_team";
    /** 会话分组：BOT 通道会话 */
    public static final String GROUP_BOT_CHANNEL = "bot_channel";

    /** 本会话绑定的工作空间绝对路径；为空表示使用全局默认工作空间。 */
    private String workspacePath;

    /** 来源：Web 主对话 */
    public static final String SOURCE_WEB = "web";
    /** 来源：外部通道（BOT） */
    public static final String SOURCE_CHANNEL = "channel";
    /** 来源：系统（cron/heartbeat 等） */
    public static final String SOURCE_SYSTEM = "system";

    /** 绑定来源：主对话角色选择器 */
    public static final String CREATED_FROM_ROLE_SELECTOR = "role_selector";
    /** 绑定来源：专家团卡片"与专家对话" */
    public static final String CREATED_FROM_EXPERT_CARD = "expert_card";
    /** 绑定来源：历史遗留/迁移补写 */
    public static final String CREATED_FROM_LEGACY = "legacy";

    /** 会话来源：web / channel / system */
    private String source;
    /** 会话归属分组：normal / expert_team / bot_channel */
    private String conversationGroup;
    /** 绑定的专家 ID（AgentDefinition.id），空表示未绑定专家身份 */
    private String expertId;
    /** 专家名称快照，仅用于历史侧栏展示，不用于权限判断 */
    private String expertNameSnapshot;
    /** 绑定时使用的专家配置版本（AgentDefinition.updatedAt） */
    private String expertConfigVersion;
    /** 身份绑定来源：role_selector / expert_card / legacy */
    private String createdFrom;
    /** 用户可见会话标题（如 "安全专家 · 沙箱审查"） */
    private String title;
    /** 原始通道：web 或外部通道 ID */
    private String originChannel;
    /** 外部通道会话标识，展示时需脱敏 */
    private String originChatId;
    /** Enabled pack snapshots; changes take effect on the next turn. */
    private List<CapabilityPackBinding> capabilityPacks = new ArrayList<>();
    /** Recommendations ignored in this session (not the permanent "never recommend" list). */
    private List<String> dismissedCapabilityPacks = new ArrayList<>();

    public List<CapabilityPackBinding> getCapabilityPacks() {
        return capabilityPacks == null ? List.of() : capabilityPacks.stream().map(CapabilityPackBinding::copy).toList();
    }

    public void setCapabilityPacks(List<CapabilityPackBinding> packs) {
        capabilityPacks = packs == null ? new ArrayList<>()
                : packs.stream().filter(java.util.Objects::nonNull).map(CapabilityPackBinding::copy)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    public List<String> getDismissedCapabilityPacks() {
        return dismissedCapabilityPacks == null ? List.of() : List.copyOf(dismissedCapabilityPacks);
    }

    public void setDismissedCapabilityPacks(List<String> ids) {
        dismissedCapabilityPacks = ids == null ? new ArrayList<>() : new ArrayList<>(ids);
    }

    @Getter
    @Setter
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CapabilityPackBinding {
        private String id;
        private String version;
        private String contentHash;
        private String enabledBy;
        private Instant enabledAt;
        /** Server-owned consent by MCP name; true is accepted only after a separate user action. */
        private Map<String, Boolean> mcpConsents = new java.util.LinkedHashMap<>();

        public CapabilityPackBinding() {}

        public CapabilityPackBinding(String id, String version, String contentHash, String enabledBy, Instant enabledAt) {
            this.id = id;
            this.version = version;
            this.contentHash = contentHash;
            this.enabledBy = enabledBy;
            this.enabledAt = enabledAt;
        }

        public CapabilityPackBinding copy() {
            CapabilityPackBinding copy = new CapabilityPackBinding(id, version, contentHash, enabledBy, enabledAt);
            copy.setMcpConsents(mcpConsents == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(mcpConsents));
            return copy;
        }

        public Map<String, Boolean> getMcpConsents() {
            return mcpConsents == null ? Map.of() : java.util.Collections.unmodifiableMap(mcpConsents);
        }

        public void setMcpConsents(Map<String, Boolean> values) {
            mcpConsents = new java.util.LinkedHashMap<>();
            if (values != null) values.forEach((name, allowed) -> {
                if (name != null && name.matches("[a-z0-9-]{2,32}") && Boolean.TRUE.equals(allowed)) {
                    mcpConsents.put(name, true);
                }
            });
        }
    }

    /** 是否绑定了专家身份（仅看 ID 字段，有效性由 ExpertIdentityResolver 判断） */
    public boolean hasExpertIdentity() {
        return expertId != null && !expertId.isBlank();
    }
}
