package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.zl.ai.gladosclaw.collaboration.AgentRole;
import lombok.Getter;
import lombok.Setter;

import java.util.*;

/**
 * 持久化智能体定义
 * <p>
 * 定义独立智能体的完整配置，包括身份、LLM 配置、工具权限和工作空间。
 * 支持 JSON 序列化/反序列化，可持久化到文件系统。
 * </p>
 *
 * <p>推荐使用 Builder API 构建：
 * <pre>{@code
 * AgentDefinition agent = AgentDefinition.builder("agent-001", "Code Reviewer", "你是一名代码审查专家...")
 *         .description("负责代码审查和最佳实践检查")
 *         .model("gpt-4")
 *         .provider("openai")
 *         .build();
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentDefinition {

    /** 智能体唯一标识 */
    @Getter
    @JsonProperty("id")
    private String id;

    /** 显示名称 */
    @Getter
    @Setter
    @JsonProperty("name")
    private String name;

    /** 描述信息 */
    @Getter
    @Setter
    @JsonProperty("description")
    private String description;

    /** LLM 提供商标识（为空时使用全局默认） */
    @Getter
    @Setter
    @JsonProperty("provider")
    private String provider;

    /** LLM 模型标识（为空时使用全局默认） */
    @Getter
    @Setter
    @JsonProperty("model")
    private String model;

    /** 系统提示词（即 SOUL 内容） */
    @Getter
    @Setter
    @JsonProperty("systemPrompt")
    private String systemPrompt;

    /** 工作空间路径（为空时自动生成） */
    @Getter
    @Setter
    @JsonProperty("workspacePath")
    private String workspacePath;

    /** 智能体状态：active, idle, offline */
    @JsonProperty("status")
    private String status;

    /** 成员状态快照版本；每次状态切换递增，供双入口丢弃旧响应。 */
    @JsonProperty("statusVersion")
    private long statusVersion;

    /** 工具名称白名单（null = 全部工具可用，empty = 无工具） */
    @Getter
    @JsonProperty("allowedTools")
    private List<String> allowedTools;

    /** Default capability pack ids for expert conversations; no model/permission override. */
    @Getter
    @Setter
    @JsonProperty("defaultCapabilityPacks")
    private List<String> defaultCapabilityPacks = new ArrayList<>();

    /** 会话 Key（用于 SessionManager） */
    @Getter
    @Setter
    @JsonProperty("sessionKey")
    private String sessionKey;

    /** 创建时间戳 */
    @Getter
    @Setter
    @JsonProperty("createdAt")
    private long createdAt;

    /** 更新时间戳 */
    @Getter
    @Setter
    @JsonProperty("updatedAt")
    private long updatedAt;

    /** 扩展元数据 */
    @Getter
    @JsonProperty("metadata")
    private Map<String, String> metadata;

    public AgentDefinition() {
        this.allowedTools = new ArrayList<>();
        this.metadata = new HashMap<>();
        this.status = "idle";
        this.statusVersion = 1L;
        this.createdAt = System.currentTimeMillis();
        this.updatedAt = System.currentTimeMillis();
    }

    public AgentDefinition(String id, String name, String systemPrompt) {
        this();
        this.id = id;
        this.name = name;
        this.systemPrompt = systemPrompt;
        this.sessionKey = "agent:" + id;
    }

    // -------------------------------------------------------------------------
    // Builder API
    // -------------------------------------------------------------------------

    public static AgentDefinition builder(String id, String name, String systemPrompt) {
        return new AgentDefinition(id, name, systemPrompt);
    }

    public AgentDefinition description(String description) {
        this.description = description;
        return this;
    }

    public AgentDefinition provider(String provider) {
        this.provider = provider;
        return this;
    }

    public AgentDefinition model(String model) {
        this.model = model;
        return this;
    }

    public AgentDefinition workspacePath(String workspacePath) {
        this.workspacePath = workspacePath;
        return this;
    }

    public AgentDefinition status(String status) {
        this.status = status;
        return this;
    }

    public AgentDefinition allowedTools(List<String> tools) {
        this.allowedTools = tools != null ? new ArrayList<>(tools) : new ArrayList<>();
        return this;
    }

    public AgentDefinition addAllowedTool(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            this.allowedTools.add(toolName);
        }
        return this;
    }

    public AgentDefinition metadata(Map<String, String> metadata) {
        this.metadata = metadata != null ? new HashMap<>(metadata) : new HashMap<>();
        return this;
    }

    public AgentDefinition putMetadata(String key, String value) {
        this.metadata.put(key, value);
        return this;
    }

    public AgentDefinition build() {
        this.updatedAt = System.currentTimeMillis();
        return this;
    }

    // -------------------------------------------------------------------------
    // 桥接方法：与现有 collaboration/ 包互通
    // -------------------------------------------------------------------------

    /**
     * 将持久化智能体定义转换为 {@link AgentRole}，供 {@code collaboration} 包使用。
     *
     * @return 等价的 AgentRole 实例
     */
    public AgentRole toAgentRole() {
        AgentRole role = AgentRole.of(this.id, this.systemPrompt != null ? this.systemPrompt : "");
        if (this.name != null) {
            role.setRoleId(this.id);
        }
        if (this.model != null && !this.model.isEmpty()) {
            role.withModel(this.model);
        }
        if (this.description != null) {
            role.withDescription(this.description);
        }
        if (this.allowedTools != null && !this.allowedTools.isEmpty()) {
            this.allowedTools.forEach(role::addAllowedTool);
        }
        return role;
    }

    /**
     * 从 {@link AgentRole} 创建持久化智能体定义。
     *
     * @param role  现有角色定义
     * @param id    持久化 ID
     * @return AgentDefinition 实例
     */
    public static AgentDefinition fromAgentRole(AgentRole role, String id) {
        AgentDefinition def = new AgentDefinition(id,
                role.getRoleName() != null ? role.getRoleName() : id,
                role.getSystemPrompt() != null ? role.getSystemPrompt() : "");
        def.setDescription(role.getDescription());
        def.setModel(role.getModel());
        def.setAllowedTools(role.getAllowedTools());
        return def;
    }

    /**
     * 检查是否需要工具限制。
     */
    public boolean hasToolRestrictions() {
        return allowedTools != null && !allowedTools.isEmpty();
    }

    /** metadata 中存放专家标签的键（需求 §6.4 高级-标签）。 */
    public static final String METADATA_TAGS = "tags";
    /** 标签数量上限 */
    public static final int MAX_TAGS = 12;
    /** 单个标签长度上限 */
    public static final int MAX_TAG_LENGTH = 24;

    /**
     * 专家标签（用于选择器搜索与卡片展示），存于 {@code metadata.tags}。
     * 无标签时返回空列表，不返回 null。
     *
     * <p>{@code @JsonIgnore}：标签只走 metadata 持久化，避免在 JSON 中产生
     * 第二个顶层字段（保持既有 Agent 文件格式不变）。</p>
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public List<String> getTags() {
        String raw = metadata == null ? null : metadata.get(METADATA_TAGS);
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        List<String> tags = new ArrayList<>();
        for (String part : raw.split(",")) {
            String tag = part.trim();
            if (!tag.isEmpty()) tags.add(tag);
        }
        return tags;
    }

    /**
     * 设置专家标签：去空白、去重，单标签超长丢弃，最多 {@link #MAX_TAGS} 个。
     * 传入空列表等价于清空标签。
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setTags(List<String> tags) {
        if (metadata == null) metadata = new HashMap<>();
        List<String> normalized = new ArrayList<>();
        if (tags != null) {
            for (String tag : tags) {
                if (tag == null) continue;
                String trimmed = tag.trim();
                if (trimmed.isEmpty() || trimmed.length() > MAX_TAG_LENGTH) continue;
                if (!normalized.contains(trimmed)) normalized.add(trimmed);
                if (normalized.size() >= MAX_TAGS) break;
            }
        }
        if (normalized.isEmpty()) {
            metadata.remove(METADATA_TAGS);
        } else {
            metadata.put(METADATA_TAGS, String.join(",", normalized));
        }
    }

    /** 连续响应失败次数（用于自动离线检测，不持久化） */
    @Getter
    private transient int consecutiveFailures = 0;

    /**
     * 递增连续失败次数并返回新值。
     */
    public int incrementConsecutiveFailures() {
        return ++consecutiveFailures;
    }

    /**
     * 重置连续失败计数。
     */
    public void resetConsecutiveFailures() {
        this.consecutiveFailures = 0;
    }

    /**
     * 检查智能体配置是否有效（已配置模型和提供商）。
     * 配置无效的智能体在团队中不可用。
     */
    public boolean isConfigValid() {
        return model != null && !model.isBlank()
            && provider != null && !provider.isBlank();
    }

    // -------------------------------------------------------------------------
    // -------------------------------------------------------------------------

    public void setId(String id) {
        this.id = id;
        if (this.sessionKey == null || this.sessionKey.isEmpty()) {
            this.sessionKey = "agent:" + id;
        }
        if (this.statusVersion <= 0L) this.statusVersion = 1L;
    }

    public synchronized String getStatus() { return status; }
    public synchronized long getStatusVersion() { return statusVersion; }
    public synchronized void setStatus(String status) {
        if (!Objects.equals(this.status, status)) {
            this.status = status;
            this.statusVersion = Math.max(1L, this.statusVersion + 1L);
            this.updatedAt = System.currentTimeMillis();
        }
    }

    /**
     * Performs a guarded status transition.  Worker completion must not turn an
     * Agent that was taken offline concurrently back into idle.
     */
    public synchronized boolean transitionStatus(String expected, String next) {
        if (!Objects.equals(this.status, expected)) return false;
        setStatus(next);
        return true;
    }

    /** Restores a busy Agent after work, without overriding offline. */
    public boolean setIdleIfBusy() {
        return transitionStatus("busy", "idle");
    }

    public void setAllowedTools(List<String> allowedTools) {
        this.allowedTools = allowedTools != null ? allowedTools : new ArrayList<>();
    }

    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata != null ? metadata : new HashMap<>();
    }

    @Override
    public String toString() {
        return "AgentDefinition{id='" + id + "', name='" + name + "', status='" + status + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        AgentDefinition that = (AgentDefinition) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
