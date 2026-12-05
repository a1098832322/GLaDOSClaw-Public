package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-CH-R04：管理面 scope 授权矩阵（REST/CLI/共享密钥语义一致）。 */
class OperatorAuthorizationTest {

    @Test
    void singleUserAndSharedSecretModesHaveFullScope() {
        Config config = new Config();
        // 未启用认证：本机单用户模式
        assertTrue(OperatorAuthorization.hasScope(config, "owner", OperatorScopes.CHANNELS));
        assertTrue(OperatorAuthorization.hasScope(config, "owner", OperatorScopes.APPROVALS));
        // 团队关闭 + 共享密钥 = 单 owner profile
        config.getGateway().setPassword("secret");
        assertTrue(OperatorAuthorization.hasScope(config, "owner", OperatorScopes.READ));
    }

    @Test
    void teamRolesResolveScopesPerMatrix() {
        Config config = new Config();
        config.getGateway().setPassword("secret");
        config.getTeam().setEnabled(true);
        config.getTeam().getUsers().put("alice", userWithRole("maintainer"));
        config.getTeam().getUsers().put("bob", userWithRole("guest"));
        config.getTeam().getUsers().put("root", userWithRole("owner"));

        // owner 拥有全部 scope
        assertTrue(OperatorAuthorization.hasScope(config, "root", OperatorScopes.CHANNELS));
        assertTrue(OperatorAuthorization.hasScope(config, "root", OperatorScopes.APPROVALS));
        // maintainer：可审批但无渠道管理
        assertTrue(OperatorAuthorization.hasScope(config, "alice", OperatorScopes.APPROVALS));
        assertTrue(OperatorAuthorization.hasScope(config, "alice", OperatorScopes.READ));
        assertFalse(OperatorAuthorization.hasScope(config, "alice", OperatorScopes.CHANNELS));
        // guest：只有读/写
        assertTrue(OperatorAuthorization.hasScope(config, "bob", OperatorScopes.READ));
        assertFalse(OperatorAuthorization.hasScope(config, "bob", OperatorScopes.APPROVALS));
        assertFalse(OperatorAuthorization.hasScope(config, "bob", OperatorScopes.CHANNELS));
    }

    @Test
    void unknownDisabledOrMissingUsersAreDenied() {
        Config config = new Config();
        config.getGateway().setPassword("secret");
        config.getTeam().setEnabled(true);
        config.getTeam().getUsers().put("alice", userWithRole("maintainer"));

        assertFalse(OperatorAuthorization.hasScope(config, "eve", OperatorScopes.READ));
        assertFalse(OperatorAuthorization.hasScope(config, null, OperatorScopes.READ));
        assertFalse(OperatorAuthorization.hasScope(config, "", OperatorScopes.READ));
        // 未知 scope 一律拒绝
        assertFalse(OperatorAuthorization.hasScope(config, "root", "operator.everything"));
    }

    private TeamConfig.TeamUser userWithRole(String role) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }
}
