package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-TM-R02：最后 owner 保护与 Provider 账号固化语义。 */
class TeamUsersHandlerLastOwnerTest {

    @Test
    void lastOwnerIsProtected() {
        TeamConfig team = new TeamConfig();
        team.getUsers().put("root", userWithRole("owner", true));
        assertTrue(TeamUsersHandler.isLastOwner(team, "root"));

        // 还有另一个 owner 时不再保护
        team.getUsers().put("root2", userWithRole("owner", true));
        assertFalse(TeamUsersHandler.isLastOwner(team, "root"));
    }

    @Test
    void disabledOwnerIsNotCountedAsOwner() {
        TeamConfig team = new TeamConfig();
        team.getUsers().put("root", userWithRole("owner", true));
        team.getUsers().put("root2", userWithRole("owner", false));
        // root2 已禁用，root 仍是最后一个可用 owner
        assertTrue(TeamUsersHandler.isLastOwner(team, "root"));
    }

    @Test
    void nonOwnerAndUnknownUsersAreNotProtected() {
        TeamConfig team = new TeamConfig();
        team.getUsers().put("alice", userWithRole("maintainer", true));
        assertFalse(TeamUsersHandler.isLastOwner(team, "alice"));
        assertFalse(TeamUsersHandler.isLastOwner(team, "missing"));
        assertFalse(TeamUsersHandler.isLastOwner(null, "root"));
    }

    private TeamConfig.TeamUser userWithRole(String role, boolean enabled) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(enabled);
        return user;
    }
}
