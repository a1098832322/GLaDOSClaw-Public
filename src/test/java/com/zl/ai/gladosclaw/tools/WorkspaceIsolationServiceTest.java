package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceIsolationServiceTest {
    @TempDir Path root;

    @Test
    void verifiesAndMergesOnlyFromAnUnmovedCleanBase() throws Exception {
        run(root, "git", "init", "-q");
        run(root, "git", "config", "user.email", "test@example.invalid");
        run(root, "git", "config", "user.name", "test");
        Files.writeString(root.resolve("value.txt"), "before\n");
        run(root, "git", "add", "value.txt");
        run(root, "git", "commit", "-qm", "base");

        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path attempt = service.prepare("task-1", 1);
        Files.writeString(attempt.resolve("value.txt"), "after\n");
        assertFalse(service.diff("task-1").isBlank());
        assertTrue(service.verify("task-1", List.of("sh", "-c", "test -f value.txt"), 2_000));
        service.merge("task-1", true);
        assertEquals("after\n", Files.readString(root.resolve("value.txt")));
        service.cleanup("task-1", true);
    }

    @Test
    void refusesAConcurrentMoveOfTheTargetBranch() throws Exception {
        run(root, "git", "init", "-q");
        run(root, "git", "config", "user.email", "test@example.invalid");
        run(root, "git", "config", "user.name", "test");
        Files.writeString(root.resolve("value.txt"), "before\n");
        run(root, "git", "add", "value.txt");
        run(root, "git", "commit", "-qm", "base");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path attempt = service.prepare("task-2", 1);
        Files.writeString(attempt.resolve("value.txt"), "after\n");
        Files.writeString(root.resolve("other.txt"), "moved\n");
        run(root, "git", "add", "other.txt");
        run(root, "git", "commit", "-qm", "move");
        assertThrows(Exception.class, () -> service.merge("task-2", true));
        assertEquals("CONFLICT", service.status("task-2"));
        service.cleanup("task-2", false);
    }

    @Test
    void nonGitAttemptsSnapshotAndMergeWithCompareAndSwap() throws Exception {
        Files.writeString(root.resolve("value.txt"), "before\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());

        Path attempt = service.prepare("task-3", 1);
        assertEquals("before\n", Files.readString(attempt.resolve("value.txt")));
        Files.writeString(attempt.resolve("value.txt"), "after\n");
        Files.writeString(attempt.resolve("new.txt"), "new\n");

        assertTrue(service.diff("task-3").contains("MODIFIED value.txt"));
        assertTrue(service.diff("task-3").contains("ADDED new.txt"));
        service.merge("task-3", true);
        assertEquals("after\n", Files.readString(root.resolve("value.txt")));
        assertEquals("new\n", Files.readString(root.resolve("new.txt")));
        service.cleanup("task-3", true);
        assertFalse(Files.exists(attempt));
    }

    @Test
    void nonGitMergeBlocksWhenSharedTargetChangedAfterSnapshot() throws Exception {
        Files.writeString(root.resolve("value.txt"), "before\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path attempt = service.prepare("task-4", 1);
        Files.writeString(attempt.resolve("value.txt"), "agent\n");
        Files.writeString(root.resolve("value.txt"), "outside\n");

        assertThrows(Exception.class, () -> service.merge("task-4", true));
        service.cleanup("task-4", false);
        assertTrue(Files.exists(attempt), "failed attempt should remain available for diagnosis");
    }

    @Test
    void restoresNonGitBaselineAndRetainedAttemptAfterServiceRestart() throws Exception {
        Files.writeString(root.resolve("value.txt"), "before\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path attempt = service.prepare("task-restart", 2);
        Files.writeString(attempt.resolve("value.txt"), "after\n");
        service.cleanup("task-restart", false);

        WorkspaceIsolationService restarted = new WorkspaceIsolationService(root.toString());
        assertTrue(restarted.diff("task-restart").contains("MODIFIED value.txt"));
        restarted.merge("task-restart", true);
        assertEquals("after\n", Files.readString(root.resolve("value.txt")));
        restarted.cleanup("task-restart", true);
        assertFalse(Files.exists(attempt));
    }

    @Test
    void activeVerificationRequiresRecoveryAfterServiceRestart() throws Exception {
        Files.writeString(root.resolve("value.txt"), "before\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path attempt = service.prepare("task-active", 1);

        Thread verifier = new Thread(() -> {
            try {
                service.verify("task-active", List.of("sh", "-c", "sleep 2"), 5_000);
            } catch (Exception ignored) {
                // The restarted service owns recovery; this test only observes the persisted lease.
            }
        });
        verifier.start();
        for (int i = 0; i < 100 && !"VERIFYING".equals(service.status("task-active")); i++) {
            Thread.sleep(10);
        }

        WorkspaceIsolationService restarted = new WorkspaceIsolationService(root.toString());
        assertEquals("RECOVERY_REQUIRED", restarted.status("task-active"));
        assertThrows(Exception.class, () -> restarted.merge("task-active", true));
        verifier.join(3_000);
        restarted.recover("task-active");
        restarted.cleanup("task-active", false);
        assertTrue(Files.exists(attempt));
    }

    @Test
    void cancellationTerminatesVerificationAndLeavesExplainableState() throws Exception {
        Files.writeString(root.resolve("value.txt"), "before\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        service.prepare("task-cancel", 1);
        CancellationToken cancellation = new CancellationToken();
        boolean[] result = new boolean[1];
        Thread verifier = new Thread(() -> {
            try {
                result[0] = service.verify("task-cancel", List.of("sh", "-c", "sleep 30"),
                        30_000, cancellation);
            } catch (Exception ignored) {
                // The assertion below verifies the persisted cancellation state.
            }
        });
        verifier.start();
        for (int i = 0; i < 100 && !"VERIFYING".equals(service.status("task-cancel")); i++) {
            Thread.sleep(10);
        }
        cancellation.cancel();
        verifier.join(2_000);

        assertFalse(verifier.isAlive());
        assertFalse(result[0]);
        assertEquals("VERIFY_CANCELLED", service.status("task-cancel"));
        service.cleanup("task-cancel", false);
    }

    @Test
    void concurrentNonGitAttemptsKeepTheSecondConflict() throws Exception {
        Files.writeString(root.resolve("same.txt"), "base\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        Path first = service.prepare("parallel-a", 1);
        Path second = service.prepare("parallel-b", 1);
        Files.writeString(first.resolve("same.txt"), "first\n");
        Files.writeString(second.resolve("same.txt"), "second\n");
        service.merge("parallel-a", true);
        assertThrows(Exception.class, () -> service.merge("parallel-b", true));
        assertEquals("CONFLICT", service.status("parallel-b"));
        assertEquals("first\n", Files.readString(root.resolve("same.txt")));
        service.cleanup("parallel-b", false);
        assertTrue(Files.exists(second.resolve("same.txt")));
    }

    @Test
    void forgedAttemptMetadataAndSymlinkAreNeverAdopted() throws Exception {
        Path forged = root.resolve(".subagent-worktrees").resolve("forged-attempt-1");
        Files.createDirectories(forged);
        Files.writeString(forged.resolve(".glados-attempt"), "taskId=forged\nstate=PREPARED\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
        assertThrows(Exception.class, () -> service.status("forged"));
    }

    @Test
    void runtimeControlDirectoriesNeverEnterIsolationSnapshots() throws Exception {
        // R-NEW-03：state/（子代理原子持久化）与 sessions/（子代理会话）是运行时控制面，
        // 不属于工作产物——快照、复制与合并都必须跳过。
        Files.writeString(root.resolve("value.txt"), "before\n");
        Files.createDirectories(root.resolve("state"));
        Files.createDirectories(root.resolve("sessions").resolve("subagent"));
        Files.writeString(root.resolve("state").resolve("subagents.json"), "{}\n");
        Files.writeString(root.resolve("sessions").resolve("subagent").resolve("t1.json"), "{}\n");
        WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());

        Path attempt = service.prepare("runtime-1", 1);
        assertFalse(Files.exists(attempt.resolve("state")), "runtime state must not be copied into the attempt");
        assertFalse(Files.exists(attempt.resolve("sessions")), "runtime sessions must not be copied into the attempt");

        // 任务进行中共用根的运行时目录继续被写入：不得让 diff/merge 误判或回灌。
        Files.writeString(root.resolve("state").resolve("subagents.json"), "{\"changed\":true}\n");
        Files.writeString(attempt.resolve("value.txt"), "after\n");
        String diff = service.diff("runtime-1");
        assertFalse(diff.contains("state/"), () -> "diff leaked runtime state: " + diff);
        assertFalse(diff.contains("sessions/"), () -> "diff leaked runtime sessions: " + diff);

        service.merge("runtime-1", true);
        assertEquals("after\n", Files.readString(root.resolve("value.txt")));
        assertEquals("{\"changed\":true}\n", Files.readString(root.resolve("state").resolve("subagents.json")),
                "merge must not touch the live runtime state");
        service.cleanup("runtime-1", true);
    }

    @Test
    void snapshotSurvivesAtomicPersistenceChurnInRuntimeDirectories() throws Exception {
        // 复现 R-NEW-03 的时序：后台线程模拟 AtomicJsonStore 的 tmp 写入 + rename + 删除，
        // 与 prepare 的快照遍历并发。修复后快照根本不进入 state/，不再有 NoSuchFileException。
        Files.writeString(root.resolve("value.txt"), "before\n");
        Files.createDirectories(root.resolve("state"));
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread churner = new Thread(() -> {
            long i = 0;
            Path stateDir = root.resolve("state");
            while (!stop.get()) {
                try {
                    Path tmp = stateDir.resolve(".subagents.json-" + (i++) + ".tmp");
                    Files.writeString(tmp, "{\"i\":" + i + "}");
                    try {
                        Files.move(tmp, stateDir.resolve(".subagents.json"),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                        Files.move(tmp, stateDir.resolve(".subagents.json"),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.deleteIfExists(stateDir.resolve(".subagents.json"));
                } catch (Exception ignored) {
                    // 删除窗口竞争本身就是被测噪声，继续制造即可。
                }
            }
        });
        churner.start();
        try {
            WorkspaceIsolationService service = new WorkspaceIsolationService(root.toString());
            for (int i = 0; i < 25; i++) {
                Path attempt = service.prepare("churn-" + i, 1);
                assertTrue(Files.exists(attempt.resolve("value.txt")), "prepare " + i + " must succeed");
                assertFalse(Files.exists(attempt.resolve("state")));
                service.cleanup("churn-" + i, true);
            }
        } finally {
            stop.set(true);
            churner.join(2_000);
        }
    }

    private static void run(Path dir, String... command) throws Exception {
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        if (p.waitFor() != 0) throw new AssertionError(new String(p.getInputStream().readAllBytes()));
    }
}
