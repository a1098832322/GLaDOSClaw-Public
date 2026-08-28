package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.*;

/**
 * 持久化团队定义
 * <p>
 * 定义智能体团队，包含成员列表和可选队长。
 * 支持 JSON 序列化/反序列化，可持久化到文件系统。
 * </p>
 *
 * <p>推荐使用 Builder API 构建：
 * <pre>{@code
 * TeamDefinition team = TeamDefinition.builder("team-001", "开发团队")
 *         .description("负责核心功能开发")
 *         .addMember("agent-coder")
 *         .addMember("agent-reviewer")
 *         .leaderId("agent-coder")
 *         .build();
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TeamDefinition {

    /** 团队唯一标识 */
    @JsonProperty("id")
    private String id;

    /** 团队显示名称 */
    @JsonProperty("name")
    private String name;

    /** 团队描述 */
    @JsonProperty("description")
    private String description;

    /** 成员智能体 ID 列表 */
    @JsonProperty("memberIds")
    private List<String> memberIds;

    /** 队长智能体 ID（可选） */
    @JsonProperty("leaderId")
    private String leaderId;

    /** Harness 协作模式；FOLLOW_SYSTEM 表示沿用环境配置。 */
    @JsonProperty("harnessMode")
    private String harnessMode = "FOLLOW_SYSTEM";

    /** provider:model -> 最大并发数，0 表示不限制。 */
    @JsonProperty("modelConcurrencyLimits")
    private Map<String, Integer> modelConcurrencyLimits = new HashMap<>();

    /** provider:model -> 每分钟最大请求数，0 表示不限制。 */
    @JsonProperty("modelRpmLimits")
    private Map<String, Integer> modelRpmLimits = new HashMap<>();

    /** 微内核 worker 数量覆盖值，0 表示跟随环境配置。 */
    @JsonProperty("microkernelWorkerPoolSize")
    private int microkernelWorkerPoolSize = 0;

    /** 微内核 token 预算覆盖值，0 表示跟随环境配置。 */
    @JsonProperty("microkernelBudgetTokens")
    private long microkernelBudgetTokens = 0;

    /** 创建时间戳 */
    @JsonProperty("createdAt")
    private long createdAt;

    /** 更新时间戳 */
    @JsonProperty("updatedAt")
    private long updatedAt;

    /** 扩展元数据 */
    @JsonProperty("metadata")
    private Map<String, String> metadata;

    public TeamDefinition() {
        this.memberIds = new ArrayList<>();
        this.metadata = new HashMap<>();
        this.createdAt = System.currentTimeMillis();
        this.updatedAt = System.currentTimeMillis();
    }

    public TeamDefinition(String id, String name) {
        this();
        this.id = id;
        this.name = name;
    }

    // -------------------------------------------------------------------------
    // Builder API
    // -------------------------------------------------------------------------

    public static TeamDefinition builder(String id, String name) {
        return new TeamDefinition(id, name);
    }

    public TeamDefinition description(String description) {
        this.description = description;
        return this;
    }

    public TeamDefinition memberIds(List<String> memberIds) {
        this.memberIds = memberIds != null ? new ArrayList<>(memberIds) : new ArrayList<>();
        return this;
    }

    public TeamDefinition addMember(String agentId) {
        if (agentId != null && !agentId.isBlank() && !this.memberIds.contains(agentId)) {
            this.memberIds.add(agentId);
        }
        return this;
    }

    public TeamDefinition removeMember(String agentId) {
        this.memberIds.remove(agentId);
        return this;
    }

    public TeamDefinition leaderId(String leaderId) {
        this.leaderId = leaderId;
        return this;
    }

    public TeamDefinition harnessMode(String harnessMode) {
        this.harnessMode = harnessMode;
        return this;
    }

    public TeamDefinition modelConcurrencyLimits(Map<String, Integer> limits) {
        this.modelConcurrencyLimits = limits != null ? new HashMap<>(limits) : new HashMap<>();
        return this;
    }

    public TeamDefinition metadata(Map<String, String> metadata) {
        this.metadata = metadata != null ? new HashMap<>(metadata) : new HashMap<>();
        return this;
    }

    public TeamDefinition putMetadata(String key, String value) {
        this.metadata.put(key, value);
        return this;
    }

    public TeamDefinition build() {
        this.updatedAt = System.currentTimeMillis();
        return this;
    }

    // -------------------------------------------------------------------------
    // 查询方法
    // -------------------------------------------------------------------------

    /**
     * 检查指定智能体是否是该团队成员。
     */
    public boolean hasMember(String agentId) {
        return memberIds != null && memberIds.contains(agentId);
    }

    /**
     * 获取成员数量。
     */
    public int getMemberCount() {
        return memberIds != null ? memberIds.size() : 0;
    }

    /**
     * 检查指定智能体是否是队长。
     */
    public boolean isLeader(String agentId) {
        return leaderId != null && leaderId.equals(agentId);
    }

    // -------------------------------------------------------------------------
    // Getters and Setters
    // -------------------------------------------------------------------------

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public List<String> getMemberIds() { return memberIds; }
    public void setMemberIds(List<String> memberIds) {
        this.memberIds = memberIds != null ? memberIds : new ArrayList<>();
    }

    public String getLeaderId() { return leaderId; }
    public void setLeaderId(String leaderId) { this.leaderId = leaderId; }

    public String getHarnessMode() {
        return harnessMode == null || harnessMode.isBlank() ? "FOLLOW_SYSTEM" : harnessMode;
    }
    public void setHarnessMode(String harnessMode) {
        this.harnessMode = harnessMode == null || harnessMode.isBlank() ? "FOLLOW_SYSTEM" : harnessMode;
    }

    public Map<String, Integer> getModelConcurrencyLimits() {
        if (modelConcurrencyLimits == null) modelConcurrencyLimits = new HashMap<>();
        return modelConcurrencyLimits;
    }
    public void setModelConcurrencyLimits(Map<String, Integer> limits) {
        this.modelConcurrencyLimits = limits != null ? new HashMap<>(limits) : new HashMap<>();
    }

    public Map<String, Integer> getModelRpmLimits() {
        if (modelRpmLimits == null) modelRpmLimits = new HashMap<>();
        return modelRpmLimits;
    }
    public void setModelRpmLimits(Map<String, Integer> limits) {
        this.modelRpmLimits = limits != null ? new HashMap<>(limits) : new HashMap<>();
    }

    public int getMicrokernelWorkerPoolSize() { return Math.max(0, microkernelWorkerPoolSize); }
    public void setMicrokernelWorkerPoolSize(int value) { this.microkernelWorkerPoolSize = Math.max(0, value); }

    public long getMicrokernelBudgetTokens() { return Math.max(0, microkernelBudgetTokens); }
    public void setMicrokernelBudgetTokens(long value) { this.microkernelBudgetTokens = Math.max(0, value); }

    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }

    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }

    public Map<String, String> getMetadata() { return metadata; }
    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata != null ? metadata : new HashMap<>();
    }

    @Override
    public String toString() {
        return "TeamDefinition{id='" + id + "', name='" + name + "', members=" + getMemberCount() + "}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        TeamDefinition that = (TeamDefinition) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
