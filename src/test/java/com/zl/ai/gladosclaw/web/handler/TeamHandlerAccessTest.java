package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cross-user/cross-team visibility contract for the team execution projection. */
class TeamHandlerAccessTest {

    @Test
    void restrictedUsersCanOnlySeeTeamsContainingAnAllowedAgent() {
        Config config = restrictedConfig();
        TeamDefinition alpha = TeamDefinition.builder("team-alpha", "Alpha")
                .memberIds(List.of("agent-a")).build();
        TeamDefinition beta = TeamDefinition.builder("team-beta", "Beta")
                .memberIds(List.of("agent-b")).build();

        assertTrue(TeamHandler.canAccessTeam(alpha, "alice", config));
        assertFalse(TeamHandler.canAccessTeam(beta, "alice", config));
        assertTrue(TeamHandler.canAccessTeam(beta, "bob", config));
        assertFalse(TeamHandler.canAccessTeam(alpha, "eve", config));
    }

    @Test
    void unrestrictedRoleCanSeeBothTeamsButUnknownUserCannot() {
        Config config = restrictedConfig();
        TeamConfig.TeamRole unrestricted = new TeamConfig.TeamRole();
        unrestricted.setScopes(List.of("operator.read", "operator.write"));
        config.getTeam().getRoles().put("unrestricted", unrestricted);
        config.getTeam().getUsers().put("root", user("unrestricted"));

        TeamDefinition team = TeamDefinition.builder("team-any", "Any")
                .memberIds(List.of("agent-neither")).build();
        assertTrue(TeamHandler.canAccessTeam(team, "root", config));
        assertFalse(TeamHandler.canAccessTeam(team, "missing", config));
    }

    private static Config restrictedConfig() {
        Config config = new Config();
        config.getGateway().setPassword("secret");
        config.getTeam().setEnabled(true);
        TeamConfig.TeamRole restricted = new TeamConfig.TeamRole();
        restricted.setScopes(List.of("operator.read", "operator.write"));
        restricted.setAgents(List.of("agent-a"));
        config.getTeam().getRoles().put("restricted", restricted);
        config.getTeam().getUsers().put("alice", user("restricted"));

        TeamConfig.TeamRole bobRole = new TeamConfig.TeamRole();
        bobRole.setScopes(List.of("operator.read", "operator.write"));
        bobRole.setAgents(List.of("agent-b"));
        config.getTeam().getRoles().put("bob-role", bobRole);
        config.getTeam().getUsers().put("bob", user("bob-role"));
        return config;
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }
}
