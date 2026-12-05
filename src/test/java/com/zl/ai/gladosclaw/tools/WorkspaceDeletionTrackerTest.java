package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.StreamEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceDeletionTrackerTest {
    @TempDir Path workspace;

    @Test void detectsOnlyNetDeletionsAndSerializesThem() throws Exception {
        Files.createDirectories(workspace.resolve("nested"));
        Files.writeString(workspace.resolve("nested/old.txt"), "private content");
        Files.writeString(workspace.resolve("recreated.txt"), "old");
        var tracker = WorkspaceDeletionTracker.start(workspace.toString());
        Files.delete(workspace.resolve("nested/old.txt"));
        Files.delete(workspace.resolve("recreated.txt"));
        Files.writeString(workspace.resolve("recreated.txt"), "new");
        var result = tracker.finish();
        assertFalse(result.incomplete());
        assertEquals(List.of(Path.of("nested", "old.txt").toString()), result.deletedPaths());
        String json = StreamEvent.toolEnd("exec", "ok", true, "id", null, result).toJson();
        assertTrue(json.contains("workspaceDeletions"));
        assertFalse(json.contains("private content"));
    }

    @Test void missingWorkspaceIsReportedIncomplete() {
        var result = WorkspaceDeletionTracker.start(workspace.resolve("missing").toString()).finish();
        assertTrue(result.incomplete());
        assertTrue(result.deletedPaths().isEmpty());
    }

    @Test void doesNotTraverseSymlinksOutsideWorkspace() throws Exception {
        Path external = Files.createTempDirectory("glados-deletion-outside");
        try {
            Path outsideFile = Files.writeString(external.resolve("outside.txt"), "x");
            try { Files.createSymbolicLink(workspace.resolve("link"), external); }
            catch (UnsupportedOperationException | java.io.IOException | SecurityException unsupported) {
                org.junit.jupiter.api.Assumptions.abort("symbolic links unavailable");
            }
            var tracker = WorkspaceDeletionTracker.start(workspace.toString());
            Files.delete(outsideFile);
            assertTrue(tracker.finish().deletedPaths().isEmpty());
        } finally { Files.deleteIfExists(external.resolve("outside.txt")); Files.deleteIfExists(external); }
    }

    @Test void limitsReportedDeletions() throws Exception {
        for (int i = 0; i < 205; i++) Files.writeString(workspace.resolve("f" + i), "");
        var tracker = WorkspaceDeletionTracker.start(workspace.toString());
        try (var files = Files.list(workspace)) { for (Path file : files.toList()) Files.delete(file); }
        var result = tracker.finish();
        assertTrue(result.incomplete());
        assertEquals(200, result.deletedPaths().size());
    }

    @Test void commandRecordsDeletionEvenWhenCommandFails() throws Exception {
        Files.writeString(workspace.resolve("remove.txt"), "data");
        var sandbox = new com.zl.ai.gladosclaw.security.ProcessSandboxProvider() {
            public boolean isAvailable(com.zl.ai.gladosclaw.security.SandboxMode mode) { return true; }
            public ConfinedCommand confine(String[] argv, com.zl.ai.gladosclaw.security.SandboxInvocationPolicy policy) {
                return new ConfinedCommand(argv, Enforcement.FULL, "test");
            }
        };
        var config = new com.zl.ai.gladosclaw.config.AgentSecurityConfig();
        config.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.MANUAL);
        var approvals = new com.zl.ai.gladosclaw.security.SecurityApprovalService();
        approvals.setTimeoutMillis(5000);
        ExecTool tool = new ExecTool(workspace.toString(), new com.zl.ai.gladosclaw.security.SecurityGuard(workspace.toString(), config), 10, sandbox);
        tool.setApprovalService(approvals);
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        WorkspaceDeletionTracker.Result[] results = new WorkspaceDeletionTracker.Result[1];
        Thread worker = new Thread(() -> {
            tool.setExecutionWorkspace(workspace.toString());
            tool.setApprovalSessionKey("web:test");
            tool.execute(Map.of("command", windows ? "del remove.txt & exit /b 7" : "rm remove.txt; exit 7"));
            results[0] = tool.drainWorkspaceDeletions();
        });
        worker.start();
        com.zl.ai.gladosclaw.security.SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 300 && pending == null; i++) {
            pending = approvals.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(10000);
        assertFalse(worker.isAlive());
        var result = results[0];
        assertNotNull(result);
        assertEquals(List.of("remove.txt"), result.deletedPaths());
        assertFalse(result.incomplete());
    }
}
