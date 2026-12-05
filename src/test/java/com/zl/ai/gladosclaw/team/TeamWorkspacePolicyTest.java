package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** FR-TM-R06：guest 私有工作区策略（应用层 fail-closed，不伪装强隔离）。 */
class TeamWorkspacePolicyTest {

    @TempDir Path tempDir;

    private Config teamConfig() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getTeam().setEnabled(true);
        return config;
    }

    private TeamConfig.TeamUser user(String role, boolean enabled) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(enabled);
        return user;
    }

    @Test
    void singleUserModeIsUnrestricted() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        TeamWorkspacePolicy.Policy policy = TeamWorkspacePolicy.resolve(config, "anyone");
        assertTrue(policy.allowSharedWorkspace());
        assertTrue(policy.deniedTools().isEmpty());
    }

    @Test
    void guestRoleGetsPrivateWorkspaceAndHighRiskToolsDenied() {
        Config config = teamConfig();
        config.getTeam().getUsers().put("guest-user", user("guest", true));

        TeamWorkspacePolicy.Policy policy = TeamWorkspacePolicy.resolve(config, "guest-user");
        assertFalse(policy.allowSharedWorkspace());
        assertTrue(policy.privateWorkspace().contains("guests"));
        assertTrue(policy.privateWorkspace().endsWith("guest-user"));
        assertTrue(policy.deniedTools().containsAll(java.util.List.of("exec", "write_file", "edit_file")));
        // 明确的能力限制说明（不得伪装成已隔离）
        assertEquals(TeamWorkspacePolicy.LIMITATION_NOTICE, policy.limitationNotice());
    }

    @Test
    void maintainerKeepsSharedWorkspace() {
        Config config = teamConfig();
        config.getTeam().getUsers().put("maint", user("maintainer", true));
        TeamWorkspacePolicy.Policy policy = TeamWorkspacePolicy.resolve(config, "maint");
        assertTrue(policy.allowSharedWorkspace());
        assertTrue(policy.deniedTools().isEmpty());
    }

    @Test
    void unknownOrDisabledUsersFailClosed() {
        Config config = teamConfig();
        config.getTeam().getUsers().put("disabled", user("maintainer", false));

        assertFalse(TeamWorkspacePolicy.resolve(config, "stranger").allowSharedWorkspace());
        assertFalse(TeamWorkspacePolicy.resolve(config, "disabled").allowSharedWorkspace());
        assertFalse(TeamWorkspacePolicy.resolve(config, null).allowSharedWorkspace());
    }

    @Test
    void usernameCannotEscapePrivateWorkspaceRoot() {
        String segment = TeamWorkspacePolicy.safeSegment("../../etc/passwd");
        assertFalse(segment.contains(".."));
        assertFalse(segment.contains("/"));
        assertFalse(segment.contains("\\"));

        Config config = teamConfig();
        TeamWorkspacePolicy.Policy policy = TeamWorkspacePolicy.resolve(config, "../../etc/passwd");
        Path root = Path.of(tempDir.toString(), "guests").toAbsolutePath().normalize();
        Path resolved = Path.of(policy.privateWorkspace()).toAbsolutePath().normalize();
        assertTrue(resolved.startsWith(root), resolved + " must stay under " + root);
    }

    @Test
    void privateWorkspaceDirectoryIsCreatedIdempotently() throws IOException {
        Path created = TeamWorkspacePolicy.ensurePrivateWorkspace(
                tempDir.resolve("guests/alice").toString());
        assertTrue(Files.isDirectory(created));
        // 幂等
        assertEquals(created, TeamWorkspacePolicy.ensurePrivateWorkspace(created.toString()));
    }

    @Test
    void childSessionsInheritParentPolicy() {
        Config config = teamConfig();
        config.getTeam().getUsers().put("guest-user", user("guest", true));
        TeamWorkspacePolicy.Policy parent = TeamWorkspacePolicy.resolve(config, "guest-user");
        TeamWorkspacePolicy.Policy child = TeamWorkspacePolicy.inherit(parent);
        assertFalse(child.allowSharedWorkspace(), "子会话不得降级父会话的沙箱/工作区策略");
        assertEquals(parent.deniedTools(), child.deniedTools());
    }
}
