package com.zl.ai.gladosclaw.execution;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionRouterTest {
    private static ExecutionEnvironmentSnapshot env(boolean wsl, boolean powershell, boolean cmd) {
        var distro = new ExecutionEnvironmentSnapshot.Distro("Ubuntu-22.04", 2, true, true, false,
                Map.of("bash", true, "grep", true, "python", true, "node", false));
        return new ExecutionEnvironmentSnapshot("Windows 11", "x86_64", "alice", "65001",
                new ExecutionEnvironmentSnapshot.Shell("cmd", cmd, "C:\\Windows\\System32\\cmd.exe", "", "", cmd ? "" : "CMD_UNAVAILABLE", 1),
                new ExecutionEnvironmentSnapshot.Shell("windows-powershell", powershell, "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "5.1", "Desktop", powershell ? "" : "POWERSHELL_UNAVAILABLE", 1),
                new ExecutionEnvironmentSnapshot.Shell("powershell", false, "", "", "Core", "POWERSHELL_UNAVAILABLE", 1),
                new ExecutionEnvironmentSnapshot.Wsl(wsl, "C:\\Windows\\System32\\wsl.exe", "2", wsl ? distro.name() : "", wsl ? "" : "WSL_UNAVAILABLE", 1),
                wsl ? List.of(distro) : List.of(), "D:\\Projects\\demo", "/mnt/d/Projects/demo", wsl, "", "UTF-8", Instant.now());
    }

    @Test void posixUsesWslAndWindowsNativeUsesPowerShell() {
        assertEquals(ExecBackend.WSL, ExecutionRouter.route("grep -R TODO .", ExecBackend.AUTO, ExecBackend.AUTO, env(true, true, true)).selectedBackend());
        assertEquals(ExecBackend.POWERSHELL, ExecutionRouter.route("Get-Process", ExecBackend.AUTO, ExecBackend.AUTO, env(true, true, true)).selectedBackend());
    }

    @Test void unavailableWslDoesNotFallBackToAnotherShell() {
        var route = ExecutionRouter.route("grep foo .", ExecBackend.AUTO, ExecBackend.AUTO, env(false, true, true));
        assertEquals("WSL_REQUIRED", route.errorCode());
        assertNull(route.selectedBackend());
    }

    @Test void explicitBackendWinsAndUnavailableExplicitBackendFails() {
        assertEquals(ExecBackend.CMD, ExecutionRouter.route("ls", ExecBackend.CMD, ExecBackend.AUTO, env(true, true, true)).selectedBackend());
        assertEquals("WSL_UNAVAILABLE", ExecutionRouter.route("ls", ExecBackend.WSL, ExecBackend.AUTO, env(false, true, true)).errorCode());
    }
}
