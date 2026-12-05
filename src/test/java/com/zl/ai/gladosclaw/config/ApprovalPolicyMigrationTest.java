package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * v3 起旧配置不再做字段映射：加载旧配置直接采用新策略默认值
 * （SMART · 仅工作空间 · 默认命令规则 · AI 审计关闭），旧字段不再参与运行判定。
 */
class ApprovalPolicyMigrationTest {
    @TempDir
    Path tempDir;

    @Test
    void oldSecurityConfigLoadsWithNewDefaultsActive() throws Exception {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, "{\"agent\":{\"security\":{\"sandboxMode\":\"WORKSPACE_WRITE\"}}}");

        Config config = ConfigLoader.load(configFile.toString());

        AgentSecurityConfig security = config.getAgent().getSecurity();
        assertFalse(security.isApprovalMigrationRequired());
        assertEquals(AgentSecurityConfig.CURRENT_APPROVAL_POLICY_VERSION,
                security.getApprovalPolicyVersion());
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, security.getApprovalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, security.getFileAccess());
        assertFalse(security.getAuditAi().isEnabled());
        // 默认命令规则可见且可编辑（§7.4）。
        assertFalse(security.getCommandRules().isEmpty());
    }

    @Test
    void newConfigRoundTripsV3Fields() throws Exception {
        Config config = Config.defaultConfig();
        AgentSecurityConfig security = config.getAgent().getSecurity();
        security.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        security.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        security.getAuditAi().setEnabled(true);
        security.getAuditAi().setModel("audit-model-1");

        Path configFile = tempDir.resolve("config.json");
        ConfigLoader.save(configFile.toString(), config);

        Config reloaded = ConfigLoader.load(configFile.toString());
        AgentSecurityConfig reloadedSecurity = reloaded.getAgent().getSecurity();
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO, reloadedSecurity.getApprovalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE, reloadedSecurity.getFileAccess());
        assertEquals(true, reloadedSecurity.getAuditAi().isEnabled());
        assertEquals("audit-model-1", reloadedSecurity.getAuditAi().getModel());
        assertEquals(AgentSecurityConfig.CURRENT_APPROVAL_POLICY_VERSION,
                reloadedSecurity.getApprovalPolicyVersion());
    }
}
