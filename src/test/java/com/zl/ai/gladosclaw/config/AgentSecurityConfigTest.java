package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.security.SandboxMode;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AgentSecurityConfigTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void defaultsAreRestrictedAndUseSafeFallback() {
        AgentConfig config = new AgentConfig();
        assertEquals(SandboxMode.WORKSPACE_WRITE, config.getSecurity().getSandboxMode());
        assertFalse(config.getSecurity().isAllowWorkspaceOutsideAccess());
        assertEquals(AgentSecurityConfig.SandboxBackend.AUTO, config.getSecurity().getSandboxBackend());
        assertEquals(AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC,
                config.getSecurity().getApplicationFallback());
        assertTrue(config.getSecurity().isRequireApprovalForDangerFullAccess());
        assertTrue(config.getSecurity().isRequireApprovalForSensitiveOperations());
        assertEquals(AgentSecurityConfig.ApprovalPreset.DEFAULT_APPROVAL,
                config.getSecurity().getApprovalPreset());
    }

    @Test
    void legacyFlatSettingsMapIntoUnifiedSecurity() throws Exception {
        AgentConfig config = mapper.readValue("{\"restrictToWorkspace\":false,\"commandBlacklistEnabled\":false}", AgentConfig.class);
        assertEquals(SandboxMode.DANGER_FULL_ACCESS, config.getSecurity().getSandboxMode());
        assertFalse(config.getSecurity().getApplicationGuard().isCommandBlacklistEnabled());
    }

    @Test
    void nestedSecurityWinsOverLegacyFields() throws Exception {
        AgentConfig config = mapper.readValue("{\"restrictToWorkspace\":false,\"security\":{\"sandboxMode\":\"WORKSPACE_WRITE\"}}", AgentConfig.class);
        assertEquals(SandboxMode.WORKSPACE_WRITE, config.getSecurity().getSandboxMode());
        assertTrue(config.isRestrictToWorkspace());
    }

    @Test
    void workspaceGuardAllowsWritesButRestrictsOutsidePaths() throws Exception {
        Path workspace = Files.createTempDirectory("glados-security-test");
        var guard = new com.zl.ai.gladosclaw.security.SecurityGuard(workspace.toString(), new AgentSecurityConfig());
        assertNull(guard.checkWritePath(workspace.resolve("file.txt").toString()));
        assertNotNull(guard.checkWritePath(workspace.getParent().resolve("file.txt").toString()));
    }
}
