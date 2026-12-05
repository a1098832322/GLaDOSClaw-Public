package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** FR-TM-R03（裁剪版）：会话创建时固化创建者个人 Provider 账号，共享会话不漂移。 */
class TeamSessionStoreProviderPinTest {

    @TempDir Path tempDir;

    @Test
    void creatorAccountIsPinnedAtCreationAndDoesNotDrift() {
        TeamConfig config = new TeamConfig();
        config.getUsers().put("alice", userWithAccount("acct-alice"));
        config.getUsers().put("bob", userWithAccount("acct-bob"));

        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        store.ensure("web:s1", "alice");
        store.pinProviderAccount("web:s1", "alice", config);

        assertEquals("acct-alice", store.get("web:s1").providerAccountId);

        // Bob 接管/参与后账号不得漂移
        store.recordPrompter("web:s1", "bob");
        store.assign("web:s1", "bob", "alice", config);
        store.pinProviderAccount("web:s1", "bob", config);
        assertEquals("acct-alice", store.get("web:s1").providerAccountId);
    }

    @Test
    void creatorWithoutAccountLeavesMetadataEmpty() {
        TeamConfig config = new TeamConfig();
        config.getUsers().put("carol", userWithAccount(null));

        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        store.ensure("web:s2", "carol");
        store.pinProviderAccount("web:s2", "carol", config);
        assertNull(store.get("web:s2").providerAccountId);

        // 无人绑定过账号时后续参与者也不得写入（保持创建时语义）
        config.getUsers().put("dave", userWithAccount("acct-dave"));
        store.pinProviderAccount("web:s2", "dave", config);
        assertNull(store.get("web:s2").providerAccountId);
    }

    private TeamConfig.TeamUser userWithAccount(String accountId) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setProviderAccountId(accountId);
        user.setEnabled(true);
        return user;
    }
}
