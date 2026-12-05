package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.channels.PairingStore;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.security.SecurityAuditService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SecurityCommandTest {
    @TempDir Path tempDir;

    @Test
    void auditReportsOpenPoliciesAndExposedUnauthenticatedGateway() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getGateway().setHost("0.0.0.0");
        config.getChannels().updateSettings("telegram", Map.of(
                "dmPolicy", "allow", "groupPolicy", "open"));
        var findings = SecurityAuditService.audit(config, new PairingStore(tempDir.toString()), Map.of());

        assertTrue(findings.stream().anyMatch(f -> "critical".equals(f.level()) && "GW-BIND-NOAUTH".equals(f.id())));
        assertTrue(findings.stream().anyMatch(f -> "CH-DM-ALLOW".equals(f.id())));
        assertTrue(findings.stream().anyMatch(f -> "CH-GROUP-OPEN".equals(f.id())));
    }

    @Test
    void auditWarnsOnFullVisibilityAndSharedSecretIngress() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getChannels().updateSettings("telegram", Map.of("contextVisibility", "full"));
        config.getTeam().setEnabled(true);
        config.getTeam().getUsers().put("alice", new TeamConfig.TeamUser());
        config.getTeam().getUsers().put("bob", new TeamConfig.TeamUser());

        var findings = SecurityAuditService.audit(config, new PairingStore(tempDir.toString()), Map.of());
        assertTrue(findings.stream().anyMatch(f -> "CH-VISIBILITY-FULL".equals(f.id())));
        assertTrue(findings.stream().anyMatch(f -> "TM-INGRESS-SHARED-SECRET".equals(f.id())));
    }

    @Test
    void statusPrintsTheFourV3SecurityGroups() throws Exception {
        Path configPath = tempDir.resolve("config.json");
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(tempDir.toString());
        var security = config.getAgent().getSecurity();
        security.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.AUTO);
        security.setFileAccess(
                com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        security.getAuditAi().setEnabled(true);
        security.getAuditAi().setModel("audit-model-1");
        com.zl.ai.gladosclaw.config.ConfigLoader.save(configPath.toString(), config);

        SecurityCommand command = new SecurityCommand();
        command.setConfigPath(configPath.toString());
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        var original = System.out;
        try {
            System.setOut(new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(0, command.execute(new String[]{"status"}));
        } finally {
            System.setOut(original);
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        // CLI 与设置页共享同一份四组语义（§18）。
        assertTrue(text.contains("自动"), text);
        assertTrue(text.contains("允许工作空间外访问"), text);
        assertTrue(text.contains("命令审批规则"), text);
        assertTrue(text.contains("audit-model-1"), text);
    }

    @Test
    void healthySetupYieldsNoCriticalFindings() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        var findings = SecurityAuditService.audit(config, new PairingStore(tempDir.toString()), Map.of());
        assertTrue(findings.stream().noneMatch(f -> "critical".equals(f.level())));
        assertTrue(findings.stream().anyMatch(f -> "CH-NONE".equals(f.id())));
    }
}
