package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** FR-TM-R07：Git 协作署名（开关、去重、不伪造未知邮箱、非共享会话不注入）。 */
class TeamCoAuthorServiceTest {

    @TempDir Path tempDir;

    private TeamSessionStore storeWith(String sessionKey, String creator, String... prompters) {
        TeamSessionStore store = new TeamSessionStore(tempDir.toString());
        store.ensure(sessionKey, creator);
        for (String prompter : prompters) store.recordPrompter(sessionKey, prompter);
        return store;
    }

    private Config configWith(boolean enabled, String emailDomain) {
        Config config = new Config();
        config.getTeam().setEnabled(true);
        config.getTeam().getCoAuthor().setEnabled(enabled);
        config.getTeam().getCoAuthor().setEmailDomain(emailDomain);
        return config;
    }

    @Test
    void disabledSwitchKeepsGitBehaviourUntouched() {
        TeamSessionStore store = storeWith("web:s1", "alice@corp.com", "bob@corp.com");
        TeamCoAuthorService service = new TeamCoAuthorService(configWith(false, ""), store);
        TeamCoAuthorService.activate(service);
        try {
            assertNull(service.injectIntoGitCommit("web:s1", "git commit -m \"fix\""),
                    "开关关闭时不得注入（现有 Git 行为不变）");
            assertTrue(service.trailersFor("web:s1").isEmpty());
        } finally {
            TeamCoAuthorService.activate(null);
        }
    }

    @Test
    void sharedSessionCommitGetsDedupedTrailers() {
        TeamSessionStore store = storeWith("web:s1", "alice@corp.com", "bob@corp.com", "alice@corp.com");
        TeamCoAuthorService service = new TeamCoAuthorService(configWith(true, ""), store);
        String injected = service.injectIntoGitCommit("web:s1", "git commit -m \"fix\"");
        assertNotNull(injected);
        // owner（alice）为主作者不署名；bob 署名一次（去重）
        assertEquals(1, countOccurrences(injected, "Co-authored-by:"));
        assertTrue(injected.contains("Co-authored-by: bob <bob@corp.com>"));
        assertTrue(injected.startsWith("git commit -m \"fix\""));
    }

    @Test
    void unknownEmailsAreSkippedNotFabricated() {
        TeamSessionStore store = storeWith("web:s2", "alice", "bob");
        // 未配置 emailDomain：用户名不是邮箱 → 全部跳过
        TeamCoAuthorService noDomain = new TeamCoAuthorService(configWith(true, ""), store);
        assertTrue(noDomain.trailersFor("web:s2").isEmpty());
        assertNull(noDomain.injectIntoGitCommit("web:s2", "git commit -m x"));

        // 配置 emailDomain 后从用户名推导
        TeamCoAuthorService withDomain = new TeamCoAuthorService(configWith(true, "corp.com"), store);
        List<String> trailers = withDomain.trailersFor("web:s2");
        assertEquals(1, trailers.size());
        assertTrue(trailers.get(0).contains("<bob@corp.com>"));
    }

    @Test
    void soloSessionAndNonGitCommitAreUntouched() {
        TeamSessionStore store = storeWith("web:s3", "alice@corp.com");
        TeamCoAuthorService service = new TeamCoAuthorService(configWith(true, ""), store);
        TeamCoAuthorService.activate(service);
        try {
            assertNull(service.injectIntoGitCommit("web:s3", "git commit -m x"), "单人会话不注入");
            assertNull(service.injectIntoGitCommit("web:s3", "git status"), "非 git commit 不注入");
        } finally {
            TeamCoAuthorService.activate(null);
        }
    }

    @Test
    void prBacklinkContainsSessionKeyOnly() {
        TeamSessionStore store = storeWith("web:s4", "alice@corp.com", "bob@corp.com");
        TeamCoAuthorService service = new TeamCoAuthorService(configWith(true, ""), store);
        assertEquals("Session: web:s4", service.sessionLink("web:s4"));
    }

    private static long countOccurrences(String text, String needle) {
        long count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
