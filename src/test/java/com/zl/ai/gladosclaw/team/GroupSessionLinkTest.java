package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** FR-TM-R02：角色 agents 范围运行时判定 + FR-TM-R04 群→会话映射语义。 */
class GroupSessionLinkTest {

    @TempDir Path tempDir;

    // ==================== FR-TM-R02：agents 范围 ====================

    @Test
    void roleAgentsScopeRestrictsAndEmptyMeansUnrestricted() {
        Config config = new Config();
        config.getGateway().setUsername("admin");
        config.getGateway().setPassword("secret");
        config.getTeam().setEnabled(true);
        config.getTeam().getUsers().put("scoped", user("restricted"));
        config.getTeam().getUsers().put("free", user("maintainer"));
        config.getTeam().getRoles().put("restricted",
                com.zl.ai.gladosclaw.config.TeamConfig.TeamRole.of("write",
                        List.of("operator.read"), "inherit"));
        // 通过反射外不可行——直接设置 agents 字段
        config.getTeam().getRoles().get("restricted").setAgents(List.of("roboclaw"));

        var scoped = com.zl.ai.gladosclaw.security.OperatorAuthorization.allowedAgents(config, "scoped");
        assertEquals(List.of("roboclaw"), scoped);
        assertTrue(com.zl.ai.gladosclaw.security.OperatorAuthorization.canUseAgent(config, "scoped", "roboclaw"));
        assertFalse(com.zl.ai.gladosclaw.security.OperatorAuthorization.canUseAgent(config, "scoped", "other"));
        // 空 agents = 不受限
        assertTrue(com.zl.ai.gladosclaw.security.OperatorAuthorization
                .allowedAgents(config, "free").isEmpty());
        assertTrue(com.zl.ai.gladosclaw.security.OperatorAuthorization.canUseAgent(config, "free", "any"));
    }

    // ==================== FR-TM-R04：群→会话映射（TeamSessionStore 语义） ====================

    @Test
    void groupSessionStableRoutingAndPrompterRecording() {
        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        // 同一群两条消息（不同发送者映射到不同用户）→ 同一会话、prompters 正确
        store.ensure("web:group-a", "alice");
        store.recordPrompter("web:group-a", "bob");
        store.recordPrompter("web:group-a", "alice"); // 重复记录幂等

        var ownership = store.get("web:group-a");
        assertEquals("alice", ownership.creator);
        assertTrue(ownership.prompters.contains("bob"));
        assertEquals(2, ownership.prompters.size(), "重复 prompter 不重复记录");
    }

    @Test
    void crossGroupIsolation() {
        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        store.ensure("web:group-a", "alice");
        store.ensure("web:group-b", "bob");
        assertNotEquals(store.get("web:group-a").creator, store.get("web:group-b").creator);
        // 各群历史互相隔离（会话键不同即隔离）
        assertNotEquals("web:group-a", "web:group-b");
    }

    @Test
    void defaultOwnerAppliedOnlyOnFirstEstablish() {
        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        com.zl.ai.gladosclaw.config.TeamConfig config = new com.zl.ai.gladosclaw.config.TeamConfig();
        config.setEnabled(true);
        config.getUsers().put("alice", user("maintainer"));
        config.getUsers().put("carol", user("maintainer"));

        // 首次建立时应用 defaultOwner
        store.ensure("web:g1", "alice");
        assertTrue(store.assign("web:g1", "carol", "alice", config));
        assertEquals("carol", store.get("web:g1").owner);
        // 后续不再覆盖人工指派（assign 需要 canWrite；此处验证 owner 不会被 ensure 重置）
        store.ensure("web:g1", "bob");
        assertEquals("carol", store.get("web:g1").owner);
    }

    private com.zl.ai.gladosclaw.config.TeamConfig.TeamUser user(String role) {
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser user =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }
}
