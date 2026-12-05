package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ShellEnvironmentDetectorTest {
    @Test
    void discoveryIsCachedAndDeclaresPlatformBackends() {
        var first = ShellEnvironmentDetector.backends();
        assertSame(first, ShellEnvironmentDetector.backends());
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            assertTrue(first.stream().anyMatch(b -> b.id().equals("windows-powershell")));
            assertTrue(first.stream().anyMatch(b -> b.id().equals("git-bash")));
            assertTrue(first.stream().anyMatch(b -> b.id().equals("wsl")));
        } else {
            assertTrue(first.stream().anyMatch(b -> b.id().equals("native-sh")));
        }
    }

    @Test
    void wslParsesDefaultAndVersionsWithoutDependingOnLocalizedHeaders() {
        var backend = ShellEnvironmentDetector.probeWsl("wsl", command -> command.contains("--quiet")
                ? result(RuntimeProbe.Status.SUCCESS, "Ubuntu 22.04\nDebian")
                : result(RuntimeProbe.Status.SUCCESS, "  NAME  STATE  VERSION\n* Ubuntu 22.04   Running   2\n  Debian         Stopped   1"));
        assertTrue(backend.available());
        assertEquals("Ubuntu 22.04", backend.defaultDistro());
        assertEquals(Map.of("Ubuntu 22.04", 2, "Debian", 1), backend.distroVersions());
        assertEquals(20, backend.probeDurationMs());
    }

    @Test
    void wslDoesNotInventDefaultsOnFailureOrMalformedOutput() {
        var partial = ShellEnvironmentDetector.probeWsl("wsl", command -> command.contains("--quiet")
                ? result(RuntimeProbe.Status.SUCCESS, "Ubuntu") : result(RuntimeProbe.Status.TIMEOUT, ""));
        assertTrue(partial.available());
        assertEquals("", partial.defaultDistro());
        assertTrue(partial.distroVersions().isEmpty());
        var failed = ShellEnvironmentDetector.probeWsl("wsl", command -> result(RuntimeProbe.Status.TIMEOUT, ""));
        assertFalse(failed.available());
        assertEquals("TIMEOUT", failed.missingReason());
        var empty = ShellEnvironmentDetector.probeWsl("wsl", command -> result(RuntimeProbe.Status.SUCCESS, ""));
        assertEquals("NO_DISTRO", empty.missingReason());
        assertEquals(List.of(), empty.distros());
    }

    @Test
    void manualRefreshReplacesCachedResult() {
        var before = ShellEnvironmentDetector.backends();
        var after = ShellEnvironmentDetector.refresh();
        assertNotSame(before, after);
        assertSame(after, ShellEnvironmentDetector.backends());
    }

    private static RuntimeProbe.Result result(RuntimeProbe.Status status, String output) {
        return new RuntimeProbe.Result(status, output, 10);
    }
}
