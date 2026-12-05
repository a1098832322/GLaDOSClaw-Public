package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;

/**
 * 管理面授权判定（FR-CH-R04 / FR-TM-R02）。
 *
 * <p>语义：</p>
 * <ul>
 *   <li>未启用认证（本机 loopback 单用户模式）：全部 scope 放行——保持单用户行为；</li>
 *   <li>认证启用但未配置人类团队（共享密钥单 owner profile）：全部 scope 放行；</li>
 *   <li>团队模式：按 {@code TeamRole.scopes} 判定，用户不存在/禁用/角色缺失一律拒绝。</li>
 * </ul>
 */
public final class OperatorAuthorization {

    private OperatorAuthorization() {}

    /**
     * 判定请求者是否拥有指定 scope。
     *
     * @param config   网关配置
     * @param username 经认证的用户名（共享密钥/未启用认证时由调用方传 owner）
     * @param scope    要求的 scope（见 {@link OperatorScopes}）
     */
    public static boolean hasScope(Config config, String username, String scope) {
        if (!OperatorScopes.isKnown(scope)) return false;
        if (config == null || !config.isAuthEnabled()) return true;

        TeamConfig team = config.getTeam();
        if (team == null || !team.isEnabled() || team.getUsers() == null || team.getUsers().isEmpty()) {
            // 共享密钥单 owner 模式
            return true;
        }
        if (username == null || username.isBlank()) return false;
        TeamConfig.TeamUser user = team.getUser(username);
        if (user == null || !user.isEnabled()) return false;
        TeamConfig.TeamRole role = team.roleFor(username);
        if (role == null) return false;
        return role.getScopes() != null && role.getScopes().contains(scope);
    }

    /**
     * FR-TM-R02：用户可用的 Agent 范围。
     *
     * @return 空列表 = 不受限（团队未启用 / 角色 agents 为空采用保守默认——
     *         角色未显式配置 agents 时按"仅当前默认 Agent"过于复杂，
     *         这里采用"空 = 全部可用"并已在 Profile API 中明示语义）；
     *         非空 = 只允许列表内的 Agent。
     */
    public static java.util.List<String> allowedAgents(Config config, String username) {
        if (config == null || !config.isAuthEnabled()) return java.util.List.of();
        TeamConfig team = config.getTeam();
        if (team == null || !team.isEnabled() || team.getUsers() == null || team.getUsers().isEmpty()) {
            return java.util.List.of();
        }
        if (username == null || username.isBlank()) return java.util.List.of();
        TeamConfig.TeamUser user = team.getUser(username);
        if (user == null || !user.isEnabled()) return java.util.List.of();
        TeamConfig.TeamRole role = team.roleFor(username);
        if (role == null || role.getAgents() == null) return java.util.List.of();
        return role.getAgents();
    }

    /** 用户是否可查看/调用指定 Agent（空范围 = 不受限）。 */
    public static boolean canUseAgent(Config config, String username, String agentId) {
        java.util.List<String> allowed = allowedAgents(config, username);
        return allowed.isEmpty() || (agentId != null && allowed.contains(agentId));
    }
}
