package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DR-02/05：梦境调度每次实时解析当前代 MemoryEvolver；写入真实结果，
 * 重排下一次不会用 "scheduled" 覆盖上次结果。
 */
class DreamingSchedulerAccessTest {

    @TempDir Path tempDir;

    private DreamingConfig enabledConfig() {
        DreamingConfig config = new DreamingConfig();
        config.setEnabled(true);
        return config;
    }

    private EvolutionRunAccess accessFor(MemoryEvolver evolver, AtomicInteger resolves) {
        return new EvolutionRunAccess() {
            @Override
            public <T> T withEvolutionRun(Function<EvolutionSnapshot, T> fn) {
                if (resolves != null) resolves.incrementAndGet();
                return fn.apply(new EvolutionSnapshot(evolver, null, null, "test-model"));
            }
        };
    }

    private EvolutionRunAccess noProviderAccess() {
        return new EvolutionRunAccess() {
            @Override
            public <T> T withEvolutionRun(Function<EvolutionSnapshot, T> fn) {
                return null;
            }
        };
    }

    /** 全为 UNTRUSTED 条目 → 无候选通过门槛。 */
    private MemoryEvolver noCandidatesEvolver() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        for (int i = 0; i < 6; i++) {
            store.addEntry("untrusted-" + i, 0.6, List.of("t"), "session_summary",
                    MemoryOrigin.UNTRUSTED, MemorySessionKind.UNKNOWN);
        }
        return new MemoryEvolver(store, new StubProvider(""), "test-model");
    }

    /** 有合格候选 + 模型返回主题 → SUCCESS。 */
    private MemoryEvolver successEvolver() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        for (int i = 0; i < 6; i++) {
            MemoryEntry entry = new MemoryEntry("deployment decision " + i, 0.8, List.of("deploy", "gateway"),
                    "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
            entry.setId("id-" + i);
            entry.setCreatedAt(Instant.now());
            entry.setRecallCount(5);
            entry.setRecallQueryKeys(Set.of("q1", "q2"));
            entry.setRelevanceScore(0.8);
            entry.setLastRecalledAt(Instant.now());
            store.appendEntries(List.of(entry));
        }
        return new MemoryEvolver(store, new StubProvider("TOPIC|deploy\n- gateway on loopback\nEND_TOPIC"),
                "test-model");
    }

    @Test
    void missingProviderReportsNoProviderInsteadOfCompleted() {
        DreamingScheduler scheduler = new DreamingScheduler(noProviderAccess(), enabledConfig(), tempDir.toString());
        try {
            scheduler.runSweepSafely();
            assertEquals("no_provider", scheduler.statusSnapshot().get("lastRunStatus"));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void realResultIsRecordedAndEachSweepResolvesCurrentGeneration() {
        AtomicInteger resolves = new AtomicInteger();
        DreamingScheduler scheduler = new DreamingScheduler(
                accessFor(noCandidatesEvolver(), resolves), enabledConfig(), tempDir.toString());
        try {
            scheduler.runSweepSafely();
            assertEquals("no_candidates", scheduler.statusSnapshot().get("lastRunStatus"),
                    "a degraded/zero-candidate sweep must not be reported as completed");

            scheduler.runSweepSafely();
            assertTrue(resolves.get() >= 2, "each sweep must resolve the current generation");
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void reschedulingDoesNotOverwriteLastRunResultWithScheduled() {        DreamingScheduler scheduler = new DreamingScheduler(
                accessFor(successEvolver(), null), enabledConfig(), tempDir.toString());
        try {
            scheduler.runSweepSafely();
            // runSweepSafely 的 finally 会 start() 重排下一次；上次结果必须保留
            assertEquals("success", scheduler.statusSnapshot().get("lastRunStatus"));

            DreamingState persisted = DreamingState.load(tempDir.toString());
            assertEquals("success", persisted.getLastRunStatus(),
                    "persisted state must keep the real result, not a 'scheduled' placeholder");
            assertEquals("scheduled", persisted.getSchedulingState(),
                    "scheduling state is tracked separately from the run result");
            assertTrue(persisted.getNextScheduledAtMs() > 0,
                    "next scheduled time must be the real registered task time");
        } finally {
            scheduler.stop();
        }
    }

    /**
     * 需求 §13.6：团队模式下自动日记按用户各生成一份，后台链路也必须走同一隔离策略。
     */
    @Test
    void automaticDiaryRunsOncePerTeamUserAndStaysIsolated() {
        java.util.List<String> generatedFor = new java.util.ArrayList<>();
        DreamingScheduler scheduler = new DreamingScheduler(
                accessFor(successEvolver(), null), enabledConfig(), tempDir.toString(),
                null,
                actor -> {
                    generatedFor.add(actor);
                    return diaryServiceFor(actor);
                },
                () -> List.of("alice", "bob"));
        try {
            scheduler.runSweepSafely();
        } finally {
            scheduler.stop();
        }

        assertEquals(List.of("alice", "bob"), generatedFor,
                "自动日记必须为每个团队用户各生成一份，而不是落到无主作用域");
        assertTrue(java.nio.file.Files.exists(tempDir.resolve("memory").resolve("diary")
                .resolve("users").resolve("alice").resolve("diaries.json")),
                "alice 的日记必须落到自己的用户目录");
        assertTrue(java.nio.file.Files.exists(tempDir.resolve("memory").resolve("diary")
                .resolve("users").resolve("bob").resolve("diaries.json")),
                "bob 的日记必须落到自己的用户目录");
    }

    /** 团队关闭时保持原有的单次生成（不区分用户）。 */
    @Test
    void automaticDiaryWithoutTeamUsersRunsOnce() {
        AtomicInteger calls = new AtomicInteger();
        DreamingScheduler scheduler = new DreamingScheduler(
                accessFor(successEvolver(), null), enabledConfig(), tempDir.toString(),
                () -> {
                    calls.incrementAndGet();
                    return null;
                },
                actor -> null,
                java.util.List::of);
        try {
            scheduler.runSweepSafely();
        } finally {
            scheduler.stop();
        }
        assertEquals(1, calls.get(), "没有团队用户时只生成一次");
    }

    /** 每个用户一份日记服务：会话归属与团队策略都指向该用户。 */
    private com.zl.ai.gladosclaw.memory.diary.DailyDiaryService diaryServiceFor(String actor) {
        com.zl.ai.gladosclaw.config.Config globalConfig = new com.zl.ai.gladosclaw.config.Config();
        com.zl.ai.gladosclaw.config.TeamConfig team = globalConfig.getTeam();
        team.setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser user =
                new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        user.setRole("owner");
        user.setEnabled(true);
        team.getUsers().put(actor, user);

        com.zl.ai.gladosclaw.team.TeamSessionStore store =
                new com.zl.ai.gladosclaw.team.TeamSessionStore(tempDir.toString());
        com.zl.ai.gladosclaw.session.SessionManager sessions =
                new com.zl.ai.gladosclaw.session.SessionManager(
                        tempDir.resolve("sessions").toString());
        String key = "web:" + actor + "-1";
        sessions.addFullMessage(key, Message.user(actor + " 的对话"));
        sessions.addFullMessage(key, Message.assistant("收到"));
        store.ensure(key, actor);

        return new com.zl.ai.gladosclaw.memory.diary.DailyDiaryService(
                new MemoryStore(tempDir.toString()), sessions, new StubProvider("TOPIC|主题|" + key + "|1"),
                "test-model", "", new DreamingConfig.Diary(), null, actor,
                com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy.of(globalConfig, store));
    }

    private static final class StubProvider implements LLMProvider {
        private final String reply;

        StubProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse(reply);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return "stub";
        }
    }
}
