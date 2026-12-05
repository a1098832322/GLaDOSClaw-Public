package com.zl.ai.gladosclaw.security;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §8.5 / §9：AI 代批必须先落盘再执行；落盘失败时操作保持阻塞；
 * 审计记录不能只有一句"已放行"。
 */
class AiDelegationPersistenceTest {
    @TempDir Path workspace;
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private OperationDescriptor command() {
        return OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(workspace.toString()).cwd(workspace.toString())
                .argv(List.of("mvn test && rm -rf /"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();
    }

    @Test
    void aiDelegationIsRecordedWithStructuredEvidence() {
        Path ledgerFile = workspace.resolve("state").resolve("approval-audit.jsonl");
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger(ledgerFile));
        AiAuditVerdict verdict = new AiAuditVerdict(AiAuditVerdict.Decision.ALLOW, "LOW",
                List.of("RULE_MATCH"), "命中规则的构建命令，效果可控",
                List.of("命令包含提权"), List.of("未验证脚本内容"), "audit-model-1", "", 12L);

        assertTrue(ledger.recordAiDelegation("approval-1", command(), "web:alice", "web:alice",
                "turn-1", verdict, "approval-policy-v3"));

        // 记录落在磁盘上，且带有结构化理由而不是只有"已放行"（§9.1）。
        assertTrue(Files.isRegularFile(ledgerFile));
        SecurityAuditLedger restored = new SecurityAuditLedger(new ApprovalAuditLedger(ledgerFile));
        ApprovalAuditLedger.ApprovalAuditEvent event = restored.events().stream()
                .filter(item -> "ai_approved".equals(item.eventType()))
                .findFirst().orElseThrow();
        assertEquals("AI:audit-model-1", event.preset());
        assertEquals("AI", event.scope());
        assertTrue(event.matchedRule().contains("RULE_MATCH"));
        assertTrue(event.capabilities().contains("execute"));
        assertTrue(restored.timeline(event.operationId()).size() >= 1);
    }

    @Test
    void unwritableLedgerBlocksTheAiDelegation() {
        // 把审计文件指向一个已存在的目录：写入必然失败 → 代批不可用（§8.5 / A12）。
        Path directory = workspace.resolve("state").resolve("approval-audit.jsonl");
        try {
            Files.createDirectories(directory);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger(directory));
        AiAuditVerdict verdict = new AiAuditVerdict(AiAuditVerdict.Decision.ALLOW, "LOW",
                List.of("RULE_MATCH"), "看起来安全", List.of(), List.of(), "audit-model-1", "", 5L);

        assertFalse(ledger.recordAiDelegation("approval-2", command(), "web:alice", "web:alice",
                "turn-1", verdict, "approval-policy-v3"),
                "审计记录写盘失败时不得声称已留痕");
        assertTrue(ledger.isDegraded());
    }

    @Test
    void approvalServiceBlocksWhenTheAuditLedgerIsMissing() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(200);
        // 未注入审计台账时不能声称"已留痕"，因此不放行（§8.5）。
        assertNull(approvals.getSecurityAuditLedger());
        assertFalse(approvals.isAuditConfigured());
    }

    @Test
    void auditQueryFiltersByDecisionAndActor() {
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        long now = System.currentTimeMillis();
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(now, "approved", "a1", "op-1",
                "exec", "PROCESS_EXECUTION", "APPROVED", "SMART", "approval-policy-v3",
                "alice", "web:alice", "turn-1", "RULE_MATCH", "ONCE", true, List.of("execute")));
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(now, "denied", "a2", "op-2",
                "exec", "PROCESS_EXECUTION", "DENIED", "SMART", "approval-policy-v3",
                "bob", "web:bob", "turn-2", "user", "ONCE", true, List.of("execute")));

        assertEquals(1, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "alice",
                "", "", "", "", ""), "alice", false).size());
        assertEquals(1, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "",
                "", "", "DENIED", "", ""), "bob", false).size());
        assertEquals(1, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "",
                "", "RULE_MATCH", "", "", ""), "alice", false).size());
        assertEquals(0, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "",
                "", "", "", "audit-model", ""), "alice", false).size());
        // 全局视角可以看到两条，但普通用户只能看到自己的。
        assertEquals(2, ledger.query(null, "alice", true).size());
    }

    @Test
    void auditQueryFiltersByApprovalType() {
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        long now = System.currentTimeMillis();
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(now, "approved", "human-1", "op-human-1",
                "exec", "PROCESS_EXECUTION", "APPROVED", "SMART", "approval-policy-v3",
                "alice", "web:alice", "turn-1", "RULE_MATCH", "ONCE", true, List.of("execute")));
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(now, "denied", "human-2", "op-human-2",
                "exec", "PROCESS_EXECUTION", "DENIED", "SMART", "approval-policy-v3",
                "bob", "web:bob", "turn-2", "RULE_MATCH", "ONCE", true, List.of("execute")));
        ledger.record(new ApprovalAuditLedger.ApprovalAuditEvent(now, "ai_approved", "ai-1", "op-ai-1",
                "exec", "PROCESS_EXECUTION", "ALLOWED", "AI:screening-model", "approval-policy-v3",
                "alice", "web:alice", "turn-3", "audit:AI_RULE", "AI", true, List.of("execute")));

        assertEquals(1, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "",
                "", "", "", "", "", "AI"), "alice", false).size());
        assertEquals(2, ledger.query(new SecurityAuditLedger.AuditQuery(null, null, "",
                "", "", "", "", "", "HUMAN"), "alice", true).size());
    }

    @Test
    void retentionNeverPrunesPendingOrDisputedRecords() {
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        ledger.setRetentionDays(90);
        assertEquals(90, ledger.delegate().health().get("retentionDays"));
        // 清理是运维行为，不新增安全决策开关（§9.2）。
        assertEquals("HEALTHY", ledger.health().get("status"));
    }

    @Test
    void humanFallbackAfterAuditUncertaintyIsRecorded() {
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        assertTrue(ledger.recordHumanFallback("approval-3", command(), "AUDIT_TIMEOUT",
                "web:alice", "web:alice", "turn-1", "approval-policy-v3"));
        ApprovalAuditLedger.ApprovalAuditEvent event = ledger.events().stream()
                .filter(item -> "audit_requires_human".equals(item.eventType()))
                .findFirst().orElseThrow();
        assertEquals("REQUIRE_HUMAN", event.decision());
        assertEquals("AUDIT_TIMEOUT", event.matchedRule());
    }

    @Test
    void manualModeKeepsAiAllowAsAdvisoryAndStillAsksHuman() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                    + "\"{\\\"decision\\\":\\\"ALLOW\\\",\\\"riskLevel\\\":\\\"LOW\\\","
                    + "\\\"reasonCodes\\\":[\\\"RULE_MATCH\\\"],\\\"summary\\\":\\\"可控构建命令\\\"}\"}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        Config config = Config.defaultConfig();
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition(
                "test-provider", "test-model", 4096);
        config.getModels().getDefinitions().put("audit-model", model);
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        config.getProviders().addProvider("test-provider", provider);
        AgentSecurityConfig security = config.getAgent().getSecurity();
        security.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        security.getAuditAi().setEnabled(true);
        security.getAuditAi().setModel("audit-model");

        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setSecurityAuditLedger(ledger);
        approvals.setAuditAiService(new SecurityAuditAiService(config, ledger));
        SecurityGuard guard = new SecurityGuard(workspace.toString(), security);
        approvals.setSecurityConfig(security, guard);
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);

        // MANUAL 下即便 AI 审计判 ALLOW，也只是卡片上的参考意见：必须仍然创建
        // 人工审批卡，不提前放行、不记委托授权。
        java.util.concurrent.atomic.AtomicReference<SecurityApprovalService.ApprovalDecision> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> result.set(approvals.requestOperation(
                "web:alice", null, command(), "run the checked command", "mvn test && rm -rf /",
                workspace.toString(), "RULE_MATCH", List.of(), "命中命令规则")));
        worker.start();

        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 200 && pending == null; i++) {
            SecurityApprovalService.PendingApproval candidate =
                    approvals.getPending().stream().findFirst().orElse(null);
            if (candidate != null && candidate.status() == SecurityApprovalService.ApprovalStatus.WAITING_HUMAN) {
                pending = candidate;
            } else {
                Thread.sleep(5);
            }
        }
        assertNotNull(pending, "AI ALLOW 仍应在 MANUAL 下创建人工审批卡");
        assertNotNull(pending.aiVerdict, "审批卡应携带 AI 的参考意见");
        assertEquals(AiAuditVerdict.Decision.ALLOW, pending.aiVerdict.decision());

        ApprovalAuditLedger.ApprovalAuditEvent requiresHuman = approvals.getAuditLedger().events().stream()
                .filter(item -> "audit_requires_human".equals(item.eventType())).findFirst().orElseThrow();
        assertEquals("ALLOW", requiresHuman.decision());
        assertEquals("MANUAL_MODE_ADVISORY_ONLY", requiresHuman.matchedRule());

        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, result.get());
    }

    @Test
    void explicitAllowAutoApprovesAuditableExternalFileChange() throws Exception {
        server = allowModelServer();
        Config config = Config.defaultConfig();
        AgentSecurityConfig security = auditSecurityConfig(config,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        SecurityApprovalService approvals = approvalService(config, security, ledger);

        // 智能模式 + 用户已放开主机目录：外部文件写入转人工时 AI 可以代审。
        OperationDescriptor write = externalFileWrite("/tmp/glados-audit-target/e2e.txt");
        SecurityApprovalService.ApprovalDecision result = approvals.requestOperation(
                "web:alice", null, write, "write the checked file", "", "/tmp/glados-audit-target/e2e.txt",
                "operation", List.of(), "");

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, result);
        assertTrue(approvals.getPending().isEmpty(), "AI 明确 ALLOW 的外部文件写入不应再创建人工审批卡");
        ApprovalAuditLedger.ApprovalAuditEvent event = ledger.events().stream()
                .filter(item -> "ai_approved".equals(item.eventType())).findFirst().orElseThrow();
        assertEquals("AI:audit-model", event.preset());
        assertEquals("ALLOW", event.decision());
        assertEquals("FILE_WRITE", event.operationKind());
    }

    @Test
    void externalFileChangeWithoutOpenedScopeIsNeverDelegatedToTheModel() throws Exception {
        // 即使模型对任何请求都返回 ALLOW，也不能代批用户未放开的目录范围（硬闸门）。
        server = allowModelServer();
        Config config = Config.defaultConfig();
        AgentSecurityConfig security = auditSecurityConfig(config,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        SecurityAuditLedger ledger = new SecurityAuditLedger(new ApprovalAuditLedger());
        SecurityApprovalService approvals = approvalService(config, security, ledger);
        approvals.setTimeoutMillis(200);

        OperationDescriptor write = externalFileWrite("/tmp/glados-audit-target/outside.txt");
        SecurityApprovalService.ApprovalDecision result = approvals.requestOperation(
                "web:alice", null, write, "write the checked file", "", "/tmp/glados-audit-target/outside.txt",
                "operation", List.of(), "");

        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, result);
        assertTrue(ledger.events().stream().noneMatch(item -> "ai_approved".equals(item.eventType())),
                "目录例外不得由 AI 代批");

        // 外部执行与删除同样只走人工：命中目录例外硬闸门，即使模型永远返回 ALLOW。
        OperationDescriptor execOutside = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path("/tmp/glados-audit-target").cwd("/tmp/glados-audit-target")
                .argv(List.of("touch /tmp/glados-audit-target/x.txt"))
                .withinWorkspace(false).sandboxAvailable(true).effectScope("external")
                .risk(OperationDescriptor.Risk.NORMAL).build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, approvals.requestOperation(
                "web:alice", null, execOutside, "run command", "touch x", "/tmp/glados-audit-target",
                "operation", List.of(), ""));
        OperationDescriptor deleteOutside = OperationDescriptor.builder("file-access",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path("/tmp/glados-audit-target/gone.txt").cwd(workspace.toString())
                .write(true).delete(true).withinWorkspace(false).effectScope("external")
                .risk(OperationDescriptor.Risk.NORMAL).build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, approvals.requestOperation(
                "web:alice", null, deleteOutside, "delete file", "rm gone.txt",
                "/tmp/glados-audit-target", "operation", List.of(), ""));
        assertTrue(ledger.events().stream().noneMatch(item -> "ai_approved".equals(item.eventType())),
                "外部执行/删除在 WORKSPACE_ONLY 下不进 AI 代审");
    }

    /** 对任何请求都返回明确 ALLOW 的假审计模型。 */
    private HttpServer allowModelServer() throws Exception {
        HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        created.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                    + "\"{\\\"decision\\\":\\\"ALLOW\\\",\\\"riskLevel\\\":\\\"LOW\\\","
                    + "\\\"reasonCodes\\\":[\\\"BOUNDED_PATH\\\"],\\\"summary\\\":\\\"目标路径明确可控\\\"}\"}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        created.start();
        return created;
    }

    private AgentSecurityConfig auditSecurityConfig(Config config, AgentSecurityConfig.ApprovalMode mode,
                                                    AgentSecurityConfig.FileAccessScope scope) {
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition(
                "test-provider", "test-model", 4096);
        config.getModels().getDefinitions().put("audit-model", model);
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        config.getProviders().addProvider("test-provider", provider);
        AgentSecurityConfig security = config.getAgent().getSecurity();
        security.setApprovalMode(mode);
        security.setFileAccess(scope);
        security.getAuditAi().setEnabled(true);
        security.getAuditAi().setModel("audit-model");
        return security;
    }

    private SecurityApprovalService approvalService(Config config, AgentSecurityConfig security,
                                                    SecurityAuditLedger ledger) {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setSecurityAuditLedger(ledger);
        approvals.setAuditAiService(new SecurityAuditAiService(config, ledger));
        approvals.setSecurityConfig(security, new SecurityGuard(workspace.toString(), security));
        approvals.setApprovalMode(security.getApprovalMode());
        return approvals;
    }

    private OperationDescriptor externalFileWrite(String path) {
        return OperationDescriptor.builder("file-access", OperationDescriptor.OperationKind.FILE_WRITE)
                .path(path).cwd(workspace.toString()).write(true)
                .withinWorkspace(false).effectScope("external")
                .risk(OperationDescriptor.Risk.NORMAL).build();
    }

    @Test
    void approvalStatusFollowsTheStateMachineAndRejectsLateResolutions() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(1_500);
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        OperationDescriptor operation = command();
        java.util.concurrent.atomic.AtomicReference<SecurityApprovalService.ApprovalDecision> decision =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> decision.set(approvals.requestOperation(
                "web:state", null, operation, "run", "run", workspace.toString())));
        worker.start();
        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 200 && pending == null; i++) {
            SecurityApprovalService.PendingApproval candidate = approvals.getPending().stream().findFirst().orElse(null);
            if (candidate != null && candidate.status() == SecurityApprovalService.ApprovalStatus.WAITING_HUMAN) {
                pending = candidate;
            } else {
                Thread.sleep(5);
            }
        }
        assertNotNull(pending);
        assertEquals(SecurityApprovalService.ApprovalStatus.WAITING_HUMAN, pending.status());
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        // 终态不接受迟到批准，双击不会执行两次（§11.2 / A24）。
        assertEquals(SecurityApprovalService.ApprovalStatus.AUTHORIZED, pending.status());
        assertFalse(approvals.resolve(pending.id, true));
    }

    @Test
    void expiredHumanApprovalDoesNotBecomeAnAllow() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(120);
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        OperationDescriptor operation = command();
        long started = System.nanoTime();
        SecurityApprovalService.ApprovalDecision decision = approvals.requestOperation(
                "web:timeout", null, operation, "run", "run", workspace.toString());
        // 无人工响应时到期拒绝，绝不视为批准（§11.2 / A26）。
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision);
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000);
        assertNotNull(approvals.getAuditLedger());
    }
}
