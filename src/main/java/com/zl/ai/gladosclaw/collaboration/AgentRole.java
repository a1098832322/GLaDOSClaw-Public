package com.zl.ai.gladosclaw.collaboration;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Agent 角色定义
 * 定义参与协同的 Agent 的角色信息和行为配置。
 *
 * <p>推荐使用链式 Builder API 构建：
 * <pre>{@code
 * AgentRole role = AgentRole.of("架构师", "你是一名资深架构师...")
 *         .withModel("qwen-max")
 *         .withAllowedTools("read_file", "search_file");
 * }</pre>
 */
public class AgentRole {

    /** 角色唯一标识 */
    @Getter
    @Setter
    private String roleId;

    /** 角色名称（如"正方辩手"、"测试工程师"） */
    @Getter
    @Setter
    private String roleName;

    /** 角色专属的系统提示词 */
    @Getter
    @Setter
    private String systemPrompt;

    /** 可选：指定该角色使用的模型（为空则使用默认模型） */
    @Getter
    @Setter
    private String model;

    /** Auditable source of the effective model binding, assigned during execution. */
    @Getter
    @Setter
    private String modelOverrideSource;

    /** 可选：角色描述 */
    @Getter
    @Setter
    private String description;

    /**
     * 工具名称白名单（可选）。
     * 非空时，该角色的 RoleAgent 只能使用列表中的工具；
     * 为空时不限制，使用全量工具集。
     */
    @Getter
    private List<String> allowedTools;

    public AgentRole() {
        this.allowedTools = new ArrayList<>();
    }

    public AgentRole(String roleId, String roleName, String systemPrompt) {
        this();
        this.roleId = roleId;
        this.roleName = roleName;
        this.systemPrompt = systemPrompt;
    }

    /**
     * 工厂方法：使用 roleName 同时作为 roleId
     */
    public static AgentRole of(String roleName, String systemPrompt) {
        return new AgentRole(roleName, roleName, systemPrompt);
    }

    // -------------------------------------------------------------------------
    // 链式 Builder API
    // -------------------------------------------------------------------------

    /**
     * 指定该角色使用的模型（不调用则使用编排器默认模型）
     */
    public AgentRole withModel(String modelName) {
        this.model = modelName;
        return this;
    }

    /**
     * 指定该角色的描述信息
     */
    public AgentRole withDescription(String roleDescription) {
        this.description = roleDescription;
        return this;
    }

    /**
     * 指定该角色允许使用的工具白名单（可变参数，方便内联调用）
     */
    public AgentRole withAllowedTools(String... toolNames) {
        this.allowedTools = new ArrayList<>(Arrays.asList(toolNames));
        return this;
    }

    /**
     * 追加单个允许使用的工具名称
     */
    public AgentRole addAllowedTool(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            this.allowedTools.add(toolName);
        }
        return this;
    }

    /**
     * 判断该角色是否有工具限制
     */
    public boolean hasToolRestrictions() {
        return allowedTools != null && !allowedTools.isEmpty();
    }

    // -------------------------------------------------------------------------
    // -------------------------------------------------------------------------

    public void setAllowedTools(List<String> allowedTools) {
        this.allowedTools = allowedTools != null ? allowedTools : new ArrayList<>();
    }

    @Override
    public String toString() {
        return "AgentRole{roleId='" + roleId + "', roleName='" + roleName + "'}";
    }
}
