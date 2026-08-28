package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SystemProcessSandboxProviderTest {
    @Test
    void unsupportedWindowsBackendIsReportedUnavailable() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Windows 11");
        assertFalse(provider.isAvailable(SandboxMode.READ_ONLY));
        assertThrows(SandboxUnavailableException.class, () -> provider.confine(
                new String[]{"cmd", "/c", "echo ok"},
                new SandboxInvocationPolicy(SandboxMode.READ_ONLY, Path.of("."), false, "test", false)));
    }
}
