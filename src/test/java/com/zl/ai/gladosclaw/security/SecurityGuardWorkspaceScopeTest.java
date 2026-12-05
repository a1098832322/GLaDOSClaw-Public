package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * desktop 会话中途切换工作区后，命令执行的沙箱判定应同时认默认工作空间与
 * 会话当前选择的工作空间（双根），而不是只认进程启动时的默认根。
 */
class SecurityGuardWorkspaceScopeTest {

    @TempDir
    Path defaultWorkspace;

    @TempDir
    Path sessionWorkspace;

    @Test
    void pathInsideSessionWorkspaceIsNotOutsideScope() throws Exception {
        Path file = Files.createFile(sessionWorkspace.resolve("notes.md"));
        SecurityGuard guard = new SecurityGuard(defaultWorkspace.toString(), true);

        // 旧的单根重载应当判越界（会话工作区不在默认工作区之下）。
        assertTrue(guard.isPathOutsideWorkspace(file.toString()));
        // 新的双根重载应当认这个会话工作区，不判越界。
        assertFalse(guard.isPathOutsideWorkspace(file.toString(), sessionWorkspace.toString()));
    }

    @Test
    void commandStaysWithinWorkspaceAcceptsSessionWorkspaceRoot() {
        String command = "rm -f '" + sessionWorkspace.resolve("notes.md") + "'";
        SecurityGuard guard = new SecurityGuard(defaultWorkspace.toString(), true);

        assertFalse(guard.commandStaysWithinWorkspace(command));
        assertTrue(guard.commandStaysWithinWorkspace(command, sessionWorkspace.toString()));
    }

    @Test
    void pathOutsideBothRootsStillOutsideScope() throws Exception {
        Path outsideDir = Files.createTempDirectory("glados-outside-");
        Path file = Files.createFile(outsideDir.resolve("secret.txt"));
        SecurityGuard guard = new SecurityGuard(defaultWorkspace.toString(), true);

        assertTrue(guard.isPathOutsideWorkspace(file.toString(), sessionWorkspace.toString()));
    }

    @Test
    void blankSessionWorkspaceFallsBackToDefaultOnly() {
        String command = "rm -f '" + sessionWorkspace.resolve("notes.md") + "'";
        SecurityGuard guard = new SecurityGuard(defaultWorkspace.toString(), true);

        assertFalse(guard.commandStaysWithinWorkspace(command, ""));
        assertFalse(guard.commandStaysWithinWorkspace(command, null));
    }
}
