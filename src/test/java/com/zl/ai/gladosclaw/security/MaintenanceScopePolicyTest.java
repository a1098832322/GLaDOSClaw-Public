package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** DR-11：系统维护范围内的自动执行与越界自动拒绝、伪造身份无效。 */
class MaintenanceScopePolicyTest {

    private static final LLMProvider TEST_PROVIDER = new LLMProvider() {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return "test";
        }
    };

    @TempDir Path tempDir;

    private SecurityApprovalService serviceWithHeartbeatScope(String rootExecutionId) {
        SecurityApprovalService service = new SecurityApprovalService();
        MaintenanceScope scope = MaintenanceScope.systemMaintenance("heartbeat", tempDir.toString());
        service.getMaintenanceRegistry().registerTask("heartbeat", scope);
        service.getMaintenanceRegistry().registerRoot(rootExecutionId, scope);
        return service;
    }

    private AgentExecutionContext context(String rootExecutionId) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 2, 1024,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null, HookDispatcher.noop(), 1,
                new CancellationToken(), ToolInvocationPolicy.permissive(), rootExecutionId, "",
                rootExecutionId);
    }

    private OperationDescriptor read(String toolId, String path, boolean withinWorkspace) {
        return OperationDescriptor.builder(toolId, OperationDescriptor.OperationKind.FILE_READ)
                .path(path).read(true).withinWorkspace(withinWorkspace)
                .authority(context("maint-1"), "heartbeat:default").build();
    }

    @Test
    void inScopeReadIsAutoAllowedWithoutUserCard() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        OperationDescriptor op = read("read_file", tempDir.resolve("memory/MEMORIES.json").toString(), true);

        SecurityApprovalService.ApprovalDecision decision = service.requestOperation(
                "heartbeat:default", context("maint-1"), op, "read memory", "cat", tempDir.toString());

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision);
        assertTrue(service.getPending().isEmpty(), "in-scope maintenance must not open an approval card");
    }

    @Test
    void inScopeWriteWithinAllowedPrefixIsAutoAllowed() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        OperationDescriptor op = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("memory/DREAMS.md").toString()).write(true)
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();

        SecurityApprovalService.ApprovalDecision decision = service.requestOperation(
                "heartbeat:default", context("maint-1"), op, "write diary", "write", tempDir.toString());

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision);
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void operationApprovalCannotLetFullAutoEscapeMaintenanceScope() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        AgentSecurityConfig config = new AgentSecurityConfig();
        config.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        SecurityGuard guard = new SecurityGuard(tempDir.toString(), config);
        AgentExecutionContext execution = context("maint-1");

        OperationDescriptor allowed = read("read_file",
                tempDir.resolve("memory/MEMORIES.json").toString(), true);
        assertNull(OperationApproval.check(guard, service, "heartbeat:default", execution,
                allowed, "read", "cat", tempDir.toString()));

        OperationDescriptor denied = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("rm", "-rf", "/")).cwd(tempDir.toString())
                .withinWorkspace(true).authority(execution, "heartbeat:default").build();
        assertTrue(OperationApproval.check(guard, service, "heartbeat:default", execution,
                denied, "run", "rm -rf /", tempDir.toString()).contains("MAINTENANCE"));
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void similarPathNamesAndUnlistedToolsAreRejected() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        OperationDescriptor similarDirectory = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("memory-other/notes.md").toString()).write(true)
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), similarDirectory,
                "write", "write", tempDir.toString()));

        OperationDescriptor backupFile = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("DREAMS.md.backup").toString()).write(true)
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), backupFile,
                "write", "write", tempDir.toString()));

        OperationDescriptor unknownTool = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.UNKNOWN)
                .path(tempDir.resolve("memory/state.json").toString()).read(true)
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), unknownTool,
                "read", "exec", tempDir.toString()));
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void processExecutionIsBlockedWithoutCard() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        OperationDescriptor op = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("rm", "-rf", "/")).cwd(tempDir.toString())
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();

        SecurityApprovalService.ApprovalDecision decision = service.requestOperation(
                "heartbeat:default", context("maint-1"), op, "run", "rm -rf /", tempDir.toString());

        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision);
        assertTrue(service.getPending().isEmpty(), "out-of-scope maintenance must not open a card");
    }

    @Test
    void outsideWorkspaceAndNetworkAreBlocked() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");

        OperationDescriptor external = read("read_file", "/etc/passwd", false);
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), external, "read", "cat", "/etc"));

        OperationDescriptor network = OperationDescriptor.builder("web_fetch",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .networkTargets(List.of("https://example.com")).withinWorkspace(true)
                .authority(context("maint-1"), "heartbeat:default").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), network, "fetch", "curl", tempDir.toString()));

        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void writeOutsideAllowedPrefixIsBlocked() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        OperationDescriptor op = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("secrets.env").toString()).write(true)
                .withinWorkspace(true).authority(context("maint-1"), "heartbeat:default").build();

        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, service.requestOperation(
                "heartbeat:default", context("maint-1"), op, "write", "write", tempDir.toString()));
    }

    @Test
    void sandboxPermissionRequestIsDeniedUnderMaintenance() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        SecurityApprovalService.ApprovalDecision decision = service.requestDecision(
                "heartbeat:default", context("maint-1"), "SANDBOX_FULL_ACCESS",
                "run command", "rm -rf", tempDir.toString(), false);
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision);
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void forgedSessionKeyWithoutRegisteredRootStillNeedsApproval() throws Exception {
        // 请求体/会话键自称 heartbeat，但 root 未注册 → 不享受维护范围，仍走普通审批
        SecurityApprovalService service = new SecurityApprovalService();
        service.getMaintenanceRegistry().registerTask("heartbeat",
                MaintenanceScope.systemMaintenance("heartbeat", tempDir.toString()));

        AgentExecutionContext context = context("turn-forged");
        OperationDescriptor op = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path(tempDir.resolve("memory/MEMORIES.json").toString()).read(true)
                .withinWorkspace(true).authority(context, "heartbeat:default").build();

        Thread worker = new Thread(() -> service.requestOperation(
                "heartbeat:default", context, op, "read", "cat", tempDir.toString()));
        worker.setDaemon(true);
        worker.start();

        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 100 && pending == null; i++) {
            pending = service.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending, "forged maintenance identity must still require a real approval card");
        service.resolve(pending.id, false);
        worker.join(TimeUnit.SECONDS.toMillis(2));
    }

    @Test
    void unregisteredRootLosesMaintenanceScope() {
        SecurityApprovalService service = serviceWithHeartbeatScope("maint-1");
        assertNotNull(service.getMaintenanceRegistry().lookupRoot("maint-1"));

        service.getMaintenanceRegistry().unregisterRoot("maint-1");
        assertNull(service.getMaintenanceRegistry().lookupRoot("maint-1"),
                "unregistered root must no longer be treated as maintenance");
    }
}
