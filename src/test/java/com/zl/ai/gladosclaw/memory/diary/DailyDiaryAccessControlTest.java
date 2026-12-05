package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验收 §3 P0：对话日记的用户级访问控制与数据隔离。
 *
 * <p>覆盖：来源收集按 canView 过滤、无归属记录 fail closed、排除/恢复需要写权限、
 * 日记索引与排除列表按用户分文件、DREAMS.md 分区按用户标记且不跨用户暴露。</p>
 */
class DailyDiaryAccessControlTest {

    @TempDir
    Path workspace;

    // ==================== 夹具 ====================

    /** 团队模式：alice 为 owner（可看他人会话），bob 完全隔离。 */
    private static Config teamConfig() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        return config;
    }

    /** 团队模式：两个用户都不能查看他人会话（默认安全策略下的常见配置）。 */
    private static Config isolatedTeamConfig() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("isolated"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        return config;
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser teamUser = new TeamConfig.TeamUser();
        teamUser.setRole(role);
        teamUser.setEnabled(true);
        return teamUser;
    }

    private SessionManager sessions() {
        return new SessionManager(workspace.resolve("sessions").toString());
    }

    private static void seed(SessionManager sessions, String key, String text) {
        sessions.addFullMessage(key, Message.user(text));
        sessions.addFullMessage(key, Message.assistant("收到：" + text));
    }

    private DailyDiaryService service(SessionManager sessions, TeamSessionStore store,
                                      Config config, String actor) {
        return new DailyDiaryService(new MemoryStore(workspace.toString()), sessions, null,
                "test-model", "", new DreamingConfig.Diary(), null, actor,
                TeamDiaryAccessPolicy.of(config, store));
    }

    // ==================== 来源收集 ====================

    @Test
    void sourceCollectionOnlyIncludesSessionsTheActorMayView() {
        Config config = isolatedTeamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:alice-1", "alice 的部署讨论");
        seed(sessions, "web:bob-1", "bob 的私密讨论");
        store.ensure("web:alice-1", "alice");
        store.ensure("web:bob-1", "bob");

        String today = new DailyDiaryService(new MemoryStore(workspace.toString()), sessions, null,
                "test-model", "", new DreamingConfig.Diary()).today();

        List<DiarySourceSession> aliceSources = service(sessions, store, config, "alice")
                .collectSourceSessions(today, "alice");
        List<DiarySourceSession> bobSources = service(sessions, store, config, "bob")
                .collectSourceSessions(today, "bob");

        assertEquals(List.of("web:alice-1"), aliceSources.stream()
                .map(DiarySourceSession::getSessionKey).toList(),
                "alice 只能看到自己的会话：" + aliceSources);
        assertEquals(List.of("web:bob-1"), bobSources.stream()
                .map(DiarySourceSession::getSessionKey).toList(),
                "bob 只能看到自己的会话：" + bobSources);
    }

    @Test
    void teamRoleWithViewOthersSeesSharedSessionsAndDeniesWrite() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("viewer", user("guest")); // guest 默认 sessionsOthers=view
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read"), "inherit"));
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:bob-1", "bob 的会话");
        store.ensure("web:bob-1", "bob");

        var policy = TeamDiaryAccessPolicy.of(config, store);

        assertTrue(policy.canView("web:bob-1", "viewer"),
                "view 权限允许查看他人会话，与 /api/sessions 的既有语义一致");
        assertFalse(policy.canWrite("web:bob-1", "viewer"),
                "查看他人会话不等于可以改他人的日记排除状态");
        assertTrue(policy.canView("web:bob-1", "bob"));
        assertTrue(policy.canWrite("web:bob-1", "bob"));
    }

    @Test
    void sessionsWithoutOwnershipAreNotVisibleToAnyoneInTeamMode() {
        Config config = teamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        // 无归属记录的 Web 会话：不能解释为"所有人可见"，只能不纳入
        seed(sessions, "web:orphan", "没有归属记录的会话");
        seed(sessions, "web:bob-1", "bob 的会话");
        store.ensure("web:bob-1", "bob");

        String today = new DailyDiaryService(new MemoryStore(workspace.toString()), sessions, null,
                "test-model", "", new DreamingConfig.Diary()).today();

        for (String actor : List.of("alice", "bob")) {
            List<String> keys = service(sessions, store, config, actor)
                    .collectSourceSessions(today, actor).stream()
                    .map(DiarySourceSession::getSessionKey).toList();
            assertFalse(keys.contains("web:orphan"),
                    "无 ownership 记录的会话必须 fail closed，不得纳入 " + actor + " 的日记");
        }
    }

    @Test
    void unknownActorGetsNothingWhenIsolationIsEnforced() {
        Config config = teamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:bob-1", "bob 的会话");
        store.ensure("web:bob-1", "bob");

        var policy = TeamDiaryAccessPolicy.of(config, store);
        assertTrue(policy.enforcesIsolation());
        assertFalse(policy.canView("web:bob-1", ""));
        assertFalse(policy.canView("web:bob-1", null));
        assertFalse(policy.canView("web:bob-1", "   "));
    }

    @Test
    void singleUserDeploymentKeepsTheOldBehaviour() {
        Config config = new Config();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        var policy = TeamDiaryAccessPolicy.of(config, store);

        assertFalse(policy.enforcesIsolation(), "未启用团队时不应启用隔离");
        assertTrue(policy.canView("web:anything", ""));
        assertTrue(policy.canWrite("web:anything", null));
        assertTrue(TeamDiaryAccessPolicy.of(config, null).canView("web:anything", null));
    }

    // ==================== 排除 / 恢复 ====================

    @Test
    void exclusionRequiresWritePermissionAndStaysPerUser() {
        Config config = teamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:alice-1", "alice 的会话");
        store.ensure("web:alice-1", "alice");

        DailyDiaryService bob = service(sessions, store, config, "bob");
        assertFalse(bob.exclude("web:alice-1", "user_excluded", "bob"), "bob 不得修改他人会话的排除状态");
        assertFalse(bob.canWrite("web:alice-1"));

        DailyDiaryService alice = service(sessions, store, config, "alice");
        assertTrue(alice.exclude("web:alice-1", "user_excluded", "alice"));
        assertTrue(alice.exclusions().containsKey("web:alice-1"));

        // 排除列表按用户分文件：bob 看不到 alice 的排除记录
        assertFalse(bob.exclusions().containsKey("web:alice-1"),
                "一个用户的排除列表不得出现在另一个用户的视图里");
        assertNotEquals(alice.exclusions(), bob.exclusions());
    }

    @Test
    void diaryIndexIsStoredPerActor() {
        Config config = teamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:alice-1", "alice 的会话");
        store.ensure("web:alice-1", "alice");

        service(sessions, store, config, "alice").exclude("web:alice-1", "user_excluded", "alice");

        Path scoped = workspace.resolve("memory").resolve("diary").resolve("users")
                .resolve("alice").resolve("exclusions.json");
        assertTrue(Files.exists(scoped), "启用隔离时排除列表必须落到用户目录：" + scoped);
        assertFalse(Files.exists(workspace.resolve("memory").resolve("diary")
                .resolve("exclusions.json")), "隔离模式下不得再写共享的排除文件");
    }

    @Test
    void actorCannotEscapeTheUserDirectory() {
        Config config = teamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:a", "内容");
        store.ensure("web:a", "alice");

        // 含路径分隔符的用户名在任何真实配置里都不该存在：直接 fail closed，既不写入
        // 共享文件，也不写入任何用户目录（没有"降级到共享路径"的兜底）
        DailyDiaryService escaping = service(sessions, store, config, "../../etc");
        assertFalse(escaping.exclude("web:a", "user_excluded", "../../etc"),
                "不可解析的身份不得写入任何排除记录");

        Path diaryDir = workspace.resolve("memory").resolve("diary");
        assertFalse(Files.exists(diaryDir.resolve("exclusions.json")),
                "不得因为穿越写法落到共享文件：" + diaryDir.resolve("exclusions.json"));
        assertFalse(Files.exists(diaryDir.resolve("users")),
                "被拒绝的写入不应留下任何用户目录");
    }

    @Test
    void actorThatNormalizesToNothingIsRejected() {
        // 含分隔符或只剩点号的值必须判为不可用，而不是被"替换成下划线"后当作用户
        assertNull(com.zl.ai.gladosclaw.util.ActorScopes.normalize("../.."));
        assertNull(com.zl.ai.gladosclaw.util.ActorScopes.normalize("a/b"));
        assertNull(com.zl.ai.gladosclaw.util.ActorScopes.normalize("///"));
        // 标识折叠大小写：Alice 与 alice 会落到同一目录。这是大小写不敏感文件系统
        // 上无法回避的结果，因此这类配置必须在配置层被拒绝（验收 §1 P0）
        assertEquals("alice", com.zl.ai.gladosclaw.util.ActorScopes.normalize(" Alice "));
        assertEquals("alice", com.zl.ai.gladosclaw.util.ActorScopes.normalize("Alice"));
        assertEquals(com.zl.ai.gladosclaw.util.ActorScopes.normalize("Alice"),
                com.zl.ai.gladosclaw.util.ActorScopes.normalize("alice"));
        assertEquals("a_b", com.zl.ai.gladosclaw.util.ActorScopes.normalize("a:b"));
    }

    /**
     * 验收 §1 P0：仅大小写不同的两个账号必然会共用同一份隔离数据，
     * 因此配置层面必须把它判定为冲突（fail closed），而不是静默合并私有数据。
     */
    @Test
    void caseVariantAccountsAreDetectedAsCollisions() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("Alice", user("owner"));
        team.getUsers().put("alice", user("owner"));

        // 标识折叠大小写 → 两个身份落到同一个目录，这正是必须报冲突的原因
        assertEquals(com.zl.ai.gladosclaw.util.ActorScopes.normalize("Alice"),
                com.zl.ai.gladosclaw.util.ActorScopes.normalize("alice"));
        assertNotNull(team.userIdentityCollision(), "大小写变体必须在配置层面被判定为冲突");
        assertTrue(team.userIdentityCollision().contains("Alice"));
        assertTrue(team.userIdentityCollision().contains("alice"));
    }

    @Test
    void unrelatedCaseVariantsAndNormalNamesDoNotCollide() {
        Config config = new Config();
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("owner"));
        team.getUsers().put("Carol", user("guest"));

        assertNull(team.userIdentityCollision(), "正常用户名之间不应判定为冲突");
    }

    // ==================== 来源可用性 ====================

    @Test
    void sourceAvailabilityRequiresViewPermissionNotJustExistence() {
        Config config = isolatedTeamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "web:bob-1", "bob 的会话");
        store.ensure("web:bob-1", "bob");

        DailyDiary aliceDiary = new DailyDiary();
        aliceDiary.setDate("2026-09-25");
        aliceDiary.getTopics().add(new DiaryItem("摘要", "web:bob-1", "bob 的会话", 1));

        DailyDiaryService alice = service(sessions, store, config, "alice");
        DailyDiaryService bob = service(sessions, store, config, "bob");

        assertFalse(alice.sourceAvailability(aliceDiary, "alice").get("web:bob-1"),
                "会话存在但无权查看时必须标记为不可用，不得渲染成可跳转的来源");
        assertTrue(bob.sourceAvailability(aliceDiary, "bob").get("web:bob-1"));
    }

    @Test
    void nonWebSessionReferencedByDiaryIsNotAvailable() {
        Config config = isolatedTeamConfig();
        TeamSessionStore store = new TeamSessionStore(workspace.toString());
        SessionManager sessions = sessions();
        seed(sessions, "cron-daily", "定时任务内容");
        seed(sessions, "web:bob-1", "bob 的会话");
        store.ensure("web:bob-1", "bob");

        DailyDiary diary = new DailyDiary();
        diary.setDate("2026-09-25");
        diary.getTopics().add(new DiaryItem("摘要", "cron-daily", "定时任务", 1));

        DailyDiaryService bob = service(sessions, store, config, "bob");
        assertFalse(bob.sourceAvailability(diary, "bob").get("cron-daily"),
                "非 Web 主对话的来源不得渲染成可跳转链接");
    }
}
