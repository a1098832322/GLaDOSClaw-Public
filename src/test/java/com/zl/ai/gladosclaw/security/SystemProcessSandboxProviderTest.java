package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemProcessSandboxProviderTest {
    @Test
    void unsupportedWindowsBackendIsReportedUnavailable() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Windows 11");
        assertFalse(provider.isAvailable(SandboxMode.READ_ONLY));
        assertThrows(SandboxUnavailableException.class, () -> provider.confine(
                new String[]{"cmd", "/c", "echo ok"},
                new SandboxInvocationPolicy(SandboxMode.READ_ONLY, Path.of("."), false, "test", false)));
    }

    @Test
    void windowsCapabilityMatrixReportsOpenReadAndNetwork() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Windows 11");
        SandboxCapabilities caps = provider.capabilities(SandboxMode.WORKSPACE_WRITE);
        // Windows 未实现受限令牌后端时如实上报 NONE；读/网络开放必须如实声明（R-S6）。
        assertEquals(ProcessSandboxProvider.Enforcement.NONE, caps.enforcement());
        assertFalse(caps.fileWriteConfined());
        assertEquals(SandboxCapabilities.ReadConfined.NONE, caps.fileReadConfined());
        assertFalse(caps.networkConfined());
    }

    @Test
    void macCapabilityMatrixReportsPartialReadIsolation() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Mac OS X");
        SandboxCapabilities caps = provider.capabilities(SandboxMode.WORKSPACE_WRITE);
        if (provider.isAvailable(SandboxMode.WORKSPACE_WRITE)) {
            // R-S3：读隔离是 PARTIAL（只遮蔽敏感路径），不是 FULL；进程隔离未做。
            assertEquals(ProcessSandboxProvider.Enforcement.PARTIAL, caps.enforcement());
            assertTrue(caps.fileWriteConfined());
            assertEquals(SandboxCapabilities.ReadConfined.PARTIAL, caps.fileReadConfined());
            assertTrue(caps.networkConfined());
            assertFalse(caps.processConfined());
        }
    }

    @Test
    void linuxCapabilityMatrixReportsPartialReadIsolation() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Linux");
        SandboxCapabilities caps = provider.capabilities(SandboxMode.WORKSPACE_WRITE);
        if (provider.isAvailable(SandboxMode.WORKSPACE_WRITE)) {
            assertEquals(ProcessSandboxProvider.Enforcement.PARTIAL, caps.enforcement());
            assertTrue(caps.fileWriteConfined());
            assertEquals(SandboxCapabilities.ReadConfined.PARTIAL, caps.fileReadConfined());
        }
    }

    @Test
    void dangerFullAccessHasNoBoundary() {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Mac OS X");
        SandboxCapabilities caps = provider.capabilities(SandboxMode.DANGER_FULL_ACCESS);
        assertEquals(ProcessSandboxProvider.Enforcement.NONE, caps.enforcement());
        assertFalse(caps.fileWriteConfined());
    }

    @Test
    void sensitivePathMarkersAreSharedWithApprovalEngine() {
        // E5：沙箱与审批层共用同一份敏感路径清单，不得各写一份。
        assertEquals(ApprovalPolicyEngine.SENSITIVE_PATH_MARKERS, SensitivePathMarkers.MARKERS);
    }

    @Test
    void macReadIsolationProfileContainsSensitiveDenyAndTmpFix() throws SandboxUnavailableException {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Mac OS X");
        if (!provider.isAvailable(SandboxMode.WORKSPACE_WRITE)) return;
        SandboxInvocationPolicy policy = new SandboxInvocationPolicy(SandboxMode.WORKSPACE_WRITE,
                Path.of("/tmp/ws"), false, "s", false, false);
        String[] argv = provider.confine(new String[]{"/bin/cat", "x"}, policy).argv();
        // 找到 -p 之后的 profile 字符串
        String profile = null;
        for (int i = 0; i < argv.length; i++) {
            if ("-p".equals(argv[i]) && i + 1 < argv.length) { profile = argv[i + 1]; break; }
        }
        assertTrue(profile != null, "expected a seatbelt profile");
        // R-S3：读白名单 + 敏感路径 deny。
        assertTrue(profile.contains("(allow file-read*"), profile);
        // R-S4：/tmp 与 /private/tmp 同时授权。
        assertTrue(profile.contains("(subpath \"/tmp\")"), profile);
        assertTrue(profile.contains("(subpath \"/private/tmp\")"), profile);
    }

    @Test
    void macEscapeHatchAllowsAllReads() throws SandboxUnavailableException {
        SystemProcessSandboxProvider provider = new SystemProcessSandboxProvider("Mac OS X");
        if (!provider.isAvailable(SandboxMode.WORKSPACE_WRITE)) return;
        SandboxInvocationPolicy policy = new SandboxInvocationPolicy(SandboxMode.WORKSPACE_WRITE,
                Path.of("/tmp/ws"), false, "s", false, true);
        String[] argv = provider.confine(new String[]{"/bin/cat", "x"}, policy).argv();
        String profile = null;
        for (int i = 0; i < argv.length; i++) {
            if ("-p".equals(argv[i]) && i + 1 < argv.length) { profile = argv[i + 1]; break; }
        }
        assertTrue(profile != null && profile.contains("(allow file-read*)"), profile);
    }
}
