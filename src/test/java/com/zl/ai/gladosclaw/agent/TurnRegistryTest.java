package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话轮次归属的契约测试：状态栏依赖这些语义判断“本轮任务”。
 */
class TurnRegistryTest {

    @TempDir Path workspace;

    private TurnRegistry registry() {
        return new TurnRegistry(workspace.resolve("state").resolve("active-turns.json"));
    }

    @Test
    void beginsRunningTurnAndExposesItAsCurrent() {
        TurnRegistry registry = registry();
        TurnRegistry.TurnSnapshot turn = registry.begin("web:1", "turn-root-a");

        assertEquals(TurnRegistry.STATE_RUNNING, registry.current("web:1").state());
        assertTrue(turn.turnId().startsWith("t-"));
        assertEquals("turn-root-a", turn.rootExecutionId());
        assertFalse(turn.terminal());
        assertNull(registry.current("web:other"));
    }

    @Test
    void newTurnReplacesPreviousTurnForTheSession() {
        TurnRegistry registry = registry();
        registry.begin("web:1", "turn-root-a");
        TurnRegistry.TurnSnapshot second = registry.begin("web:1", "turn-root-b");

        TurnRegistry.TurnSnapshot current = registry.current("web:1");
        assertEquals("turn-root-b", current.rootExecutionId());
        assertEquals(second.turnId(), current.turnId());
        assertEquals(1, registry.trackedSessionCount());
    }

    @Test
    void terminalStateIsFinalAndCannotBeReopened() {
        TurnRegistry registry = registry();
        registry.begin("web:1", "turn-root-a");
        registry.complete("web:1", "turn-root-a", TurnRegistry.STATE_CANCELLED);

        // 终态一旦产生，后续刷新/重放不得改回运行中，也不得被新的终态覆盖。
        registry.complete("web:1", "turn-root-a", TurnRegistry.STATE_COMPLETED);
        TurnRegistry.TurnSnapshot current = registry.current("web:1");
        assertEquals(TurnRegistry.STATE_CANCELLED, current.state());
        assertTrue(current.terminal());
        assertTrue(current.endedAt() >= current.startedAt());
    }

    @Test
    void completeIgnoresMismatchedRootExecution() {
        TurnRegistry registry = registry();
        registry.begin("web:1", "turn-root-a");
        registry.complete("web:1", "turn-root-other", TurnRegistry.STATE_FAILED);

        // 旧轮次的结束回调不能把新轮次标记为终态。
        assertEquals(TurnRegistry.STATE_RUNNING, registry.current("web:1").state());
    }

    @Test
    void restoresTurnsAfterRestartWithoutClaimingTheyAreStillRunning() {
        Path path = workspace.resolve("state").resolve("active-turns.json");
        TurnRegistry first = new TurnRegistry(path);
        first.begin("web:1", "turn-root-a");

        TurnRegistry restored = new TurnRegistry(path);
        TurnRegistry.TurnSnapshot turn = restored.current("web:1");
        assertEquals("turn-root-a", turn.rootExecutionId());
        // 进程重启后无法确认运行中的轮次，必须按“恢复待确认”落定，不能显示为运行中。
        assertEquals(TurnRegistry.STATE_RECOVERY_REQUIRED, turn.state());
        assertTrue(turn.terminal());
    }

    @Test
    void persistsTerminalStateAcrossRestart() throws Exception {
        Path path = workspace.resolve("state").resolve("active-turns.json");
        TurnRegistry first = new TurnRegistry(path);
        TurnRegistry.TurnSnapshot turn = first.begin("web:1", "turn-root-a");
        first.complete("web:1", "turn-root-a", TurnRegistry.STATE_COMPLETED);

        TurnRegistry restored = new TurnRegistry(path);
        assertEquals(TurnRegistry.STATE_COMPLETED, restored.current("web:1").state());
        assertEquals(turn.turnId(), restored.current("web:1").turnId());
        assertTrue(Files.exists(path));
    }

    @Test
    void ignoresPersistedDocumentFromNewerSchema() throws Exception {
        Path path = workspace.resolve("state").resolve("active-turns.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "{\"schemaVersion\":99,\"sessions\":{\"web:1\":{"
                + "\"turnId\":\"t-future\",\"rootExecutionId\":\"turn-root-a\",\"state\":\"RUNNING\","
                + "\"startedAt\":1,\"updatedAt\":2,\"endedAt\":0}}}");

        TurnRegistry registry = new TurnRegistry(path);
        // 未来版本的文档不能被静默按当前 schema 解读。
        assertNull(registry.current("web:1"));
    }

    @Test
    void blankSessionAndRootFallBackToStableDefaults() {
        TurnRegistry registry = registry();
        registry.begin("  ", "turn-root-a");
        TurnRegistry.TurnSnapshot current = registry.current(null);
        assertEquals("default", current.sessionId());
        assertNotEquals("", current.turnId());
    }
}
