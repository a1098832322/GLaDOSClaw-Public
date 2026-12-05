package com.zl.ai.gladosclaw.execution;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionPlanFactoryTest {
    @Test void planContainsConcreteWslArgvAndSelectedDistro() throws Exception {
        var distro = new ExecutionEnvironmentSnapshot.Distro("Ubuntu", 2, true, true, false, java.util.Map.of());
        var env = new ExecutionEnvironmentSnapshot("Windows 11", "x64", "u", "65001",
                new ExecutionEnvironmentSnapshot.Shell("cmd", true, "cmd.exe", "", "", "", 0),
                new ExecutionEnvironmentSnapshot.Shell("powershell", true, "pwsh.exe", "7", "Core", "", 0),
                new ExecutionEnvironmentSnapshot.Shell("pwsh", true, "pwsh.exe", "7", "Core", "", 0),
                new ExecutionEnvironmentSnapshot.Wsl(true, "wsl.exe", "2", "Ubuntu", "", 0),
                java.util.List.of(distro), "C:\\workspace", "", true, "", "UTF-8", java.time.Instant.now());
        var plan = ExecutionPlanFactory.create("grep foo .", "C:\\workspace", "C:\\workspace",
                ExecBackend.AUTO, ExecBackend.AUTO, "", WslWorkingDirectoryMode.AUTO, env);
        assertEquals(ExecBackend.WSL, plan.selectedBackend());
        assertEquals(java.util.List.of("wsl.exe", "-d", "Ubuntu", "--cd", "/mnt/c/workspace", "--", "bash", "-lc", "grep foo ."), plan.execArgv());
        assertNotNull(plan.planId());
    }
}
