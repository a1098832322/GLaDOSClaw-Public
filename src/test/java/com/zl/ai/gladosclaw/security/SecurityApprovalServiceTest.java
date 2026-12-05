package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SecurityApprovalServiceTest {
    private static final LLMProvider TEST_PROVIDER = new LLMProvider() {
        @Override
        public com.zl.ai.gladosclaw.providers.LLMResponse chat(
                java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, java.util.Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public com.zl.ai.gladosclaw.providers.LLMResponse chatStream(
                java.util.List<com.zl.ai.gladosclaw.providers.Message> messages,
                java.util.List<com.zl.ai.gladosclaw.providers.ToolDefinition> tools,
                String model, java.util.Map<String, Object> options, StreamCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override public String getDefaultModel() { return "test-model"; }
        @Override public String getName() { return "test"; }
    };

    @TempDir
    Path tempDir;

    @Test
    void pendingApprovalIsVisibleAndResolvesTheBlockedCall() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        CountDownLatch started = new CountDownLatch(1);
        boolean[] result = new boolean[1];
        Thread worker = new Thread(() -> {
            started.countDown();
            result[0] = service.request("web:default", "WORKSPACE_WRITE", "need to edit file",
                    "echo test > output.txt", "C:/workspace");
        });
        worker.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));
        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 100 && pending == null; i++) {
            pending = service.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertEquals("web:default", pending.sessionKey);
        assertTrue(service.resolve(pending.id, true));
        worker.join(1000);
        assertTrue(result[0]);
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void pendingApprovalSurvivesServiceRecreationWithoutRestoringAGrant() throws Exception {
        Path state = tempDir.resolve("state").resolve("pending-approvals.json");
        SecurityApprovalService first = new SecurityApprovalService();
        first.setTimeoutMillis(60_000);
        first.setPendingPersistencePath(state);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .build();

        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> waiting =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> first.requestOperation(
                        "web:restart", null, operation, "run tests", "mvn test", tempDir.toString()));
        SecurityApprovalService.PendingApproval original = awaitPending(first);
        assertTrue(Files.isRegularFile(state));

        SecurityApprovalService restarted = new SecurityApprovalService();
        restarted.setPendingPersistencePath(state);
        SecurityApprovalService.PendingApproval restored = restarted.getPending().stream()
                .filter(item -> item.id.equals(original.id)).findFirst().orElse(null);
        assertNotNull(restored);
        assertEquals(original.operationId, restored.operationId);
        assertEquals(original.operation.fingerprint(), restored.operation.fingerprint());
        assertTrue(restarted.getGrants().isEmpty(), "restart must not restore authorization grants");

        assertTrue(first.resolveAs(original.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", first.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, waiting.get(2, TimeUnit.SECONDS));
    }

    @Test
    void fullAutoApprovalEntryDoesNotCreateExternalPathApprovalCard() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE,
                service.requestExternalPath("web:full-auto", null,
                        tempDir.resolveSibling("outside").toString(), false,
                        "read external file", "read outside"));
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void forceConfirmationOperationIsNotAutoApprovedInFullAuto() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        service.setTimeoutMillis(5_000);
        OperationDescriptor operation = OperationDescriptor.builder(
                        "knowledge_base_delete_document",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .read(true).delete(true).risk(OperationDescriptor.Risk.HIGH)
                .withinWorkspace(true).forceConfirmation(true).build();

        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> waiting =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:kb", null, operation, "delete doc",
                        "knowledge_base_delete_document", null));
        SecurityApprovalService.PendingApproval card = awaitPending(service);
        assertNotNull(card);
        assertFalse(waiting.isDone(), "forceConfirmation 操作不得在 FULL_AUTO 下自动放行");

        assertTrue(service.resolveAs(card.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, waiting.get(2, TimeUnit.SECONDS));
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void fullAutoStillApprovesWithoutForceConfirmation() {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        OperationDescriptor operation = OperationDescriptor.builder(
                        "knowledge_base_delete_document",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .read(true).delete(true).risk(OperationDescriptor.Risk.HIGH)
                .withinWorkspace(true).build();

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE,
                service.requestOperation("web:kb", null, operation, "delete doc",
                        "knowledge_base_delete_document", null));
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void sessionExternalGrantStopsRepeatedExternalFileCards() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(5_000);
        OperationDescriptor first = externalFileOp("/tmp/ext-grant/first.txt", true, false);

        // 第一张卡承担风险揭示：批准为会话级「允许工作空间外访问」。
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> waiting =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ext", null, first, "write file", "write", "/tmp/ext-grant/first.txt"));
        SecurityApprovalService.PendingApproval card = awaitPending(service);
        assertTrue(service.resolveAs(card.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, waiting.get(5, TimeUnit.SECONDS));

        // 之后同会话的不同外部路径、不同操作不再弹卡（旧路径既有语义）。
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("web:ext", null,
                        externalFileOp("/tmp/ext-grant/second.txt", true, false),
                        "write file", "write", "/tmp/ext-grant/second.txt"));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("web:ext", null,
                        externalFileOp("/tmp/ext-grant/third.txt", false, false),
                        "read file", "read", "/tmp/ext-grant/third.txt"));
        assertTrue(service.getPending().isEmpty(), "会话授权覆盖范围内不得再弹卡");
    }

    @Test
    void sessionExternalGrantDoesNotCoverDeletesHighRiskOrReadOnlyGrants() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(5_000);
        // 只批了读取的会话授权。
        OperationDescriptor read = externalFileOp("/tmp/ext-grant/ro.txt", false, false);
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> readWait =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ro", null, read, "read file", "read", "/tmp/ext-grant/ro.txt"));
        SecurityApprovalService.PendingApproval readCard = awaitPending(service);
        assertTrue(service.resolveAs(readCard.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, readWait.get(5, TimeUnit.SECONDS));

        // 只读授权不覆盖写入 → 仍弹卡。
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> writeWait =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ro", null, externalFileOp("/tmp/ext-grant/w.txt", true, false),
                        "write file", "write", "/tmp/ext-grant/w.txt"));
        SecurityApprovalService.PendingApproval writeCard = awaitPending(service);
        assertTrue(service.resolveAs(writeCard.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, writeWait.get(5, TimeUnit.SECONDS));

        // 补批写入授权后，删除与高风险写入仍逐次弹卡。
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> writeGrant =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ro", null, externalFileOp("/tmp/ext-grant/w2.txt", true, false),
                        "write file", "write", "/tmp/ext-grant/w2.txt"));
        SecurityApprovalService.PendingApproval writeCard2 = awaitPending(service);
        assertTrue(service.resolveAs(writeCard2.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, writeGrant.get(5, TimeUnit.SECONDS));

        OperationDescriptor delete = externalFileOp("/tmp/ext-grant/doomed.txt", true, true);
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> deleteWait =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ro", null, delete, "delete file", "delete", "/tmp/ext-grant/doomed.txt"));
        SecurityApprovalService.PendingApproval deleteCard = awaitPending(service);
        assertTrue(service.resolveAs(deleteCard.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, deleteWait.get(5, TimeUnit.SECONDS));

        OperationDescriptor highRisk = OperationDescriptor.builder(
                        "file-access", OperationDescriptor.OperationKind.FILE_WRITE)
                .path("/tmp/ext-grant/high.txt").cwd(tempDir.toString()).write(true)
                .withinWorkspace(false).effectScope("external")
                .risk(OperationDescriptor.Risk.HIGH).build();
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> highWait =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:ro", null, highRisk, "write file", "write", "/tmp/ext-grant/high.txt"));
        SecurityApprovalService.PendingApproval highCard = awaitPending(service);
        assertTrue(service.resolveAs(highCard.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, highWait.get(5, TimeUnit.SECONDS));
    }

    private OperationDescriptor externalFileOp(String path, boolean write, boolean delete) {
        return OperationDescriptor.builder("file-access",
                        write ? OperationDescriptor.OperationKind.FILE_WRITE
                                : OperationDescriptor.OperationKind.FILE_READ)
                .path(path).cwd(tempDir.toString()).read(!write).write(write).delete(delete)
                .withinWorkspace(false).effectScope("external")
                .risk(OperationDescriptor.Risk.NORMAL).build();
    }

    @Test
    void subagentInheritsSessionExternalGrantThroughRootExecution() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(5_000);
        AgentExecutionContext rootContext = execution("root-exec-1", "", "root-exec-1");

        // 主对话批准会话级外部访问授权。
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> mainWait =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "web:main", rootContext, externalFileOp("/tmp/ext-root/first.txt", true, false),
                        "write file", "write", "/tmp/ext-root/first.txt"));
        SecurityApprovalService.PendingApproval card = awaitPending(service);
        assertTrue(service.resolveAs(card.id, true, SecurityApprovalService.ApprovalScope.SESSION,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, mainWait.get(5, TimeUnit.SECONDS));

        // 子代理：sessionKey 不同，但同一根执行 → 复用会话授权，不再弹卡。
        AgentExecutionContext childContext = execution("subagent-exec-1", "root-exec-1", "root-exec-1");
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("subagent:task-1", childContext,
                        externalFileOp("/tmp/ext-root/second.txt", true, false),
                        "write file", "write", "/tmp/ext-root/second.txt"));
        assertTrue(service.getPending().isEmpty(), "会话授权覆盖执行树内的子代理操作");

        // 撤销所属会话后继承立即失效，子代理重新弹卡。
        service.revokeSession("web:main");
        java.util.concurrent.CompletableFuture<SecurityApprovalService.ApprovalDecision> afterRevoke =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.requestOperation(
                        "subagent:task-2", childContext,
                        externalFileOp("/tmp/ext-root/third.txt", true, false),
                        "write file", "write", "/tmp/ext-root/third.txt"));
        SecurityApprovalService.PendingApproval again = awaitPending(service);
        assertTrue(service.resolveAs(again.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "operator", service.getPolicyVersion()));
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, afterRevoke.get(5, TimeUnit.SECONDS));
    }

    @Test
    void executionAuditUsesOperationIdentityAndRecordsOneTerminalResult() {
        SecurityApprovalService service = new SecurityApprovalService();
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .build();

        service.recordExecutionStarted(operation, "call-1", "web:operator", null);
        service.recordExecutionFinished(operation, "call-1", "web:operator", null,
                false, 1, "Error: failed", 42L);
        service.recordExecutionFinished(operation, "call-1", "web:operator", null,
                true, 0, "late callback", 99L);

        List<ApprovalAuditLedger.ApprovalAuditEvent> timeline =
                service.getAuditLedger().events().stream()
                        .filter(event -> operation.fingerprint().equals(event.operationId())).toList();
        assertEquals(2, timeline.size());
        ApprovalAuditLedger.ApprovalAuditEvent finished = timeline.stream()
                .filter(event -> "execution_finished".equals(event.eventType())).findFirst().orElseThrow();
        assertEquals("FAILED", finished.decision());
        assertEquals(1, finished.exitCode());
        assertEquals(42L, finished.durationMs());
    }

    @Test
    void unknownApprovalCannotBeResolved() {
        assertFalse(new SecurityApprovalService().resolve("missing", true));
    }

    @Test
    void rejectedApprovalReturnsDenied() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestDecision(
                "web:default", "WORKSPACE_WRITE", "need to edit file", "write", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);

        assertTrue(service.resolve(pending.id, false));
        worker.join(1000);
        assertFalse(worker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision[0]);
    }

    @Test
    void approvalWaitTimeoutIsIndependentAndConfigurable() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(40);
        long started = System.nanoTime();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED,
                service.requestDecision("web:timeout", "WORKSPACE_WRITE", "test timeout", "write", tempDir.toString()));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs < 1000, "approval should use its own short timeout");
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void sessionApprovalIsReusedForTheSameOrLowerPermissionOnly() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        CountDownLatch started = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            started.countDown();
            assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                    service.requestDecision("web:default", "DANGER_FULL_ACCESS", "run deployment",
                            "deploy", "C:/workspace"));
        });
        worker.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));
        SecurityApprovalService.PendingApproval pending = null;
        for (int i = 0; i < 100 && pending == null; i++) {
            pending = service.getPending().stream().findFirst().orElse(null);
            if (pending == null) Thread.sleep(10);
        }
        assertNotNull(pending);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        worker.join(1000);

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestDecision("web:default", "WORKSPACE_WRITE", "write files", "write", "C:/workspace"));
        service.revokeSession("web:default");
        assertTrue(service.getPending().isEmpty());
        CountDownLatch otherStarted = new CountDownLatch(1);
        Thread otherWorker = new Thread(() -> {
            otherStarted.countDown();
            assertEquals(SecurityApprovalService.ApprovalDecision.DENIED,
                    service.requestDecision("web:other", "DANGER_FULL_ACCESS", "run deployment", "deploy", "C:/workspace"));
        });
        otherWorker.start();
        assertTrue(otherStarted.await(1, TimeUnit.SECONDS));
        SecurityApprovalService.PendingApproval otherPending = null;
        for (int i = 0; i < 100 && otherPending == null; i++) {
            otherPending = service.getPending().stream()
                    .filter(p -> "web:other".equals(p.sessionKey)).findFirst().orElse(null);
            if (otherPending == null) Thread.sleep(10);
        }
        assertNotNull(otherPending);
        assertTrue(service.resolve(otherPending.id, false));
        otherWorker.join(1000);
    }

    @Test
    void delegatedTurnGrantIsReusableWithinTheExecutionTreeAndApprovedDirectory() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-root", "", "turn-root");
        SecurityApprovalService.ApprovalDecision[] rootDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread rootWorker = new Thread(() -> rootDecision[0] = service.requestDecision(
                "web:default", root, WorkspaceAccessApproval.PERMISSION, "inspect generated files",
                "write " + tempDir, tempDir.toString(), true));
        rootWorker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertEquals("turn-root", pending.rootExecutionId);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        rootWorker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, rootDecision[0]);

        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, service.requestDecision(
                "web:default", root, WorkspaceAccessApproval.PERMISSION, "write another generated file",
                "write " + tempDir.resolve("root-result.txt"), tempDir.resolve("root-result.txt").toString(), true));
        assertTrue(service.getPending().isEmpty());

        AgentExecutionContext child = root.child("subagent-child");
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, service.requestDecision(
                "subagent:1", child, WorkspaceAccessApproval.PERMISSION, "write generated file",
                "write " + tempDir.resolve("result.txt"), tempDir.resolve("result.txt").toString(), true));
        assertTrue(service.getPending().isEmpty());

        SecurityApprovalService.ApprovalDecision[] outsideDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread outsideWorker = new Thread(() -> outsideDecision[0] = service.requestDecision(
                "subagent:1", child, WorkspaceAccessApproval.PERMISSION, "write unrelated file",
                "write unrelated", tempDir.resolveSibling("unrelated").toString(), true));
        outsideWorker.start();
        SecurityApprovalService.PendingApproval outside = awaitPending(service);
        assertEquals("subagent-child", outside.requestExecutionId);
        assertTrue(service.resolve(outside.id, false));
        outsideWorker.join(1000);
        assertFalse(outsideWorker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, outsideDecision[0]);
    }

    @Test
    void sessionGrantDoesNotFlowToChildAndTurnGrantIsRevokedWithRoot() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-root", "", "turn-root");
        AgentExecutionContext child = root.child("subagent-child");

        Thread sessionWorker = new Thread(() -> service.requestDecision("web:default",
                WorkspaceAccessApproval.PERMISSION, "read external files", "read " + tempDir, tempDir.toString()));
        sessionWorker.start();
        SecurityApprovalService.PendingApproval sessionPending = awaitPending(service);
        assertTrue(service.resolve(sessionPending.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        sessionWorker.join(1000);

        SecurityApprovalService.ApprovalDecision[] childDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread childWorker = new Thread(() -> childDecision[0] = service.requestDecision("subagent:1", child,
                WorkspaceAccessApproval.PERMISSION, "read external file", "read " + tempDir,
                tempDir.toString(), false));
        childWorker.start();
        SecurityApprovalService.PendingApproval childPending = awaitPending(service);
        assertEquals("subagent-child", childPending.requestExecutionId);
        assertTrue(service.resolve(childPending.id, false));
        childWorker.join(1000);
        assertFalse(childWorker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, childDecision[0]);

        service.revokeSession("web:default");
        Thread turnWorker = new Thread(() -> service.requestDecision("web:default", root,
                WorkspaceAccessApproval.PERMISSION, "write generated files", "write " + tempDir,
                tempDir.toString(), true));
        turnWorker.start();
        SecurityApprovalService.PendingApproval turnPending = awaitPending(service);
        assertTrue(service.resolve(turnPending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        turnWorker.join(1000);
        service.revokeExecutionTree("turn-root");

        SecurityApprovalService.ApprovalDecision[] revokedDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread revokedChildWorker = new Thread(() -> revokedDecision[0] = service.requestDecision("subagent:1", child,
                WorkspaceAccessApproval.PERMISSION, "write external file", "write again",
                tempDir.toString(), true));
        revokedChildWorker.start();
        SecurityApprovalService.PendingApproval revoked = awaitPending(service);
        assertTrue(service.resolve(revoked.id, false));
        revokedChildWorker.join(1000);
        assertFalse(revokedChildWorker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, revokedDecision[0]);
    }

    @Test
    void turnDirectoryGrantIsSharedAcrossChildSessionsButCannotWidenToWrite() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-directory", "", "turn-directory");
        OperationDescriptor first = OperationDescriptor.builder("read_file", OperationDescriptor.OperationKind.FILE_READ)
                .path(tempDir.toString()).read(true).withinWorkspace(false).risk(OperationDescriptor.Risk.SAFE)
                .authority(root, "web:root").build();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation("web:root", root, first,
                "inspect the review directory", "read", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, decision[0]);
        assertEquals("DIRECTORY", service.getGrants().stream().findFirst().orElseThrow().grantType);

        AgentExecutionContext child = root.child("directory-child");
        OperationDescriptor childRead = OperationDescriptor.builder("read_file", OperationDescriptor.OperationKind.FILE_READ)
                .path(tempDir.resolve("nested.txt").toString()).read(true).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.SAFE).authority(child, "subagent:child").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("subagent:child", child, childRead,
                        "inspect another file", "read", childRead.canonicalPaths().get(0)));

        OperationDescriptor childWrite = OperationDescriptor.builder("write_file", OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("nested.txt").toString()).read(true).write(true).withinWorkspace(false)
                .risk(OperationDescriptor.Risk.NORMAL).authority(child, "subagent:child").build();
        Thread writeWorker = new Thread(() -> service.requestOperation("subagent:child", child, childWrite,
                "write the review directory", "write", childWrite.canonicalPaths().get(0)));
        writeWorker.start();
        SecurityApprovalService.PendingApproval writePending = awaitPending(service);
        assertTrue(service.resolve(writePending.id, false));
        writeWorker.join(1000);
        assertTrue(service.getAuditLedger().events().stream().anyMatch(event -> "denied".equals(event.eventType())));
    }

    @Test
    void pendingApprovalLimitPausesAStormWithoutCancellingExistingCards() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-pause", "", "turn-pause");
        List<Thread> workers = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int index = i;
            OperationDescriptor operation = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                    .path(tempDir.resolve("command-" + index).toString()).cwd(tempDir.toString())
                    .argv(List.of("test-" + index)).withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL)
                    .authority(root, "web:root").build();
            Thread worker = new Thread(() -> service.requestOperation("web:root", root, operation,
                    "run a command", "test-" + index, tempDir.toString()));
            workers.add(worker);
            worker.start();
        }
        for (int i = 0; i < 100 && service.pendingCountForRoot(root.rootExecutionId()) < 3; i++) Thread.sleep(10);
        assertEquals(3, service.pendingCountForRoot(root.rootExecutionId()));
        OperationDescriptor fourth = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.resolve("command-4").toString()).cwd(tempDir.toString()).argv(List.of("test-4"))
                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).authority(root, "web:root").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED,
                service.requestOperation("web:root", root, fourth, "run another command", "test-4", tempDir.toString()));
        assertTrue(service.isApprovalPaused(root.rootExecutionId()));

        for (SecurityApprovalService.PendingApproval pending : List.copyOf(service.getPending())) {
            assertTrue(service.resolve(pending.id, false));
        }
        for (Thread worker : workers) worker.join(1000);
        assertTrue(service.getAuditLedger().events().stream().anyMatch(event -> "approval_paused".equals(event.eventType())));
    }

    @Test
    void turnCommandGrantIsSeparateFromDirectoryAndBoundToSandboxedCommandClass() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-command", "", "turn-command");
        OperationDescriptor command = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .executableIdentity("mvn").scriptHash("script:test").withinWorkspace(true)
                .sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).authority(root, "web:root").build();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation("web:root", root, command,
                "run project tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, decision[0]);
        assertEquals("COMMAND", service.getGrants().stream().findFirst().orElseThrow().grantType);

        AgentExecutionContext child = root.child("command-child");
        OperationDescriptor sameCommand = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .executableIdentity("mvn").scriptHash("script:test").withinWorkspace(true)
                .sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).authority(child, "subagent:child").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("subagent:child", child, sameCommand,
                        "run project tests again", "mvn test", tempDir.toString()));

        OperationDescriptor changedCommand = OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn clean"))
                .executableIdentity("mvn").scriptHash("script:clean").withinWorkspace(true)
                .sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).authority(child, "subagent:child").build();
        Thread changedWorker = new Thread(() -> service.requestOperation("subagent:child", child, changedCommand,
                "run another command", "mvn clean", tempDir.toString()));
        changedWorker.start();
        SecurityApprovalService.PendingApproval changedPending = awaitPending(service);
        assertNotNull(changedPending);
        assertTrue(service.resolve(changedPending.id, false));
        changedWorker.join(1000);
    }

    @Test
    void turnDelegatedScopeCannotUpgradeDangerousCommandPermissions() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-root", "", "turn-root");
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestDecision("web:default", root,
                "DANGER_FULL_ACCESS", "run deployment", "deploy", tempDir.toString(), false));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);

        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(1000);
        assertFalse(worker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision[0]);

        SecurityApprovalService.ApprovalDecision[] nextDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread nextWorker = new Thread(() -> nextDecision[0] = service.requestDecision("web:default", root,
                "DANGER_FULL_ACCESS", "run another deployment", "deploy", tempDir.toString(), false));
        nextWorker.start();
        SecurityApprovalService.PendingApproval next = awaitPending(service);
        assertTrue(service.resolve(next.id, false));
        nextWorker.join(1000);
        assertFalse(nextWorker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, nextDecision[0]);
    }

    @Test
    void cancellingExecutionRejectsOutstandingApproval() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-root", "", "turn-root");
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestDecision("web:default", root,
                WorkspaceAccessApproval.PERMISSION, "read external files", "read " + tempDir,
                tempDir.toString(), false));
        worker.start();
        awaitPending(service);

        root.cancellationToken().cancel();
        worker.join(1000);
        assertFalse(worker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED, decision[0]);
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void sessionGrantIsAuditableAndCanBeRevokedImmediately() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestDecision(
                "web:grant", "WORKSPACE_WRITE", "edit project", "write", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        worker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, decision[0]);
        assertTrue(service.getAuditLedger().events().stream()
                .filter(event -> "approved".equals(event.eventType()))
                .allMatch(event -> "AUTO".equals(event.preset())));

        SecurityApprovalService.AuthorizationGrant grant = service.getGrants().stream().findFirst().orElseThrow();
        assertEquals("web:grant", grant.actor);
        assertTrue(grant.actions.contains("write"));
        assertTrue(service.revokeGrant(grant.grantId));
        assertTrue(grant.isRevoked());
        assertFalse(service.revokeGrant(grant.grantId));
    }

    @Test
    void operationGrantTtlUsesTheConfiguredScopeDuration() throws Exception {
        long now = 1_000_000L;
        MutableClock clock = new MutableClock(now);
        SecurityApprovalService service = new SecurityApprovalService(clock);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(java.util.List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation(
                "web:ttl", null, operation, "run tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        worker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, decision[0]);
        SecurityApprovalService.AuthorizationGrant grant = service.getGrants().stream().findFirst().orElseThrow();
        assertEquals(TimeUnit.HOURS.toMillis(8), grant.expiresAt - grant.createdAt);

        clock.advance(TimeUnit.HOURS.toMillis(8));
        Thread expiredWorker = new Thread(() -> service.requestOperation(
                "web:ttl", null, operation, "run tests after expiry", "mvn test", tempDir.toString()));
        expiredWorker.start();
        SecurityApprovalService.PendingApproval expired = awaitPending(service);
        assertNotNull(expired);
        assertTrue(service.resolve(expired.id, false));
        expiredWorker.join(1000);
    }

    @Test
    void oneShotOperationGrantMustPassTheFinalExecutionRevalidation() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        // 手动模式下命令需要审批，一次性授权才能被消费（§4.3）。
        service.setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .scriptHash("project-before").withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        Thread worker = new Thread(() -> service.requestOperation(
                "web:once", null, operation, "run tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.ONCE));
        worker.join(1000);

        ApprovalPolicyEngine.PolicyDecision policy = new ApprovalPolicyEngine(null)
                .evaluate(operation, AgentSecurityConfig.ApprovalMode.MANUAL);
        assertTrue(service.revalidateOperation("web:once", null, operation, policy));
        assertFalse(service.revalidateOperation("web:once", null, operation, policy));
        OperationDescriptor changed = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn test"))
                .scriptHash("project-after").withinWorkspace(true).sandboxAvailable(true)
                .risk(OperationDescriptor.Risk.SAFE).build();
        assertFalse(service.revalidateOperation("web:once", null, changed, policy));
    }

    @Test
    void diffDownloadIsBoundToActorAndSurvivesApprovalResolution() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(2_000);
        OperationDescriptor operation = OperationDescriptor.builder("write_file",
                        OperationDescriptor.OperationKind.FILE_WRITE)
                .path(tempDir.resolve("project.txt").toString()).read(true).write(true)
                .risk(OperationDescriptor.Risk.NORMAL).build();
        service.registerPreview(operation, ApprovalCardSanitizer.diff("project.txt", "old", "new"));
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation(
                "alice:session", null, operation, "edit", "write project.txt", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        String token = service.createDiffDownload(pending.id, "alice");
        assertNotNull(token);
        assertNull(service.consumeDiffDownload(token, "bob"));
        assertTrue(service.consumeDiffDownload(token, "alice").contains("project.txt"));
        assertTrue(service.resolve(pending.id, true));
        worker.join(2_000);
        assertFalse(worker.isAlive());
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision[0]);
    }

    @Test
    void concurrentResolutionHasOneWinnerAndOldPolicyReplayIsRejected() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        service.setTimeoutMillis(2_000);
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).argv(List.of("mvn test"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true).build();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation(
                "alice:race", null, operation, "run", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        java.util.concurrent.atomic.AtomicInteger winners = new java.util.concurrent.atomic.AtomicInteger();
        Thread first = new Thread(() -> { if (service.resolveAs(pending.id, true,
                SecurityApprovalService.ApprovalScope.ONCE, "alice", service.getPolicyVersion())) winners.incrementAndGet(); });
        Thread second = new Thread(() -> { if (service.resolveAs(pending.id, true,
                SecurityApprovalService.ApprovalScope.ONCE, "alice", service.getPolicyVersion())) winners.incrementAndGet(); });
        first.start(); second.start(); first.join(1_000); second.join(1_000);
        worker.join(2_000);
        assertEquals(1, winners.get());
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision[0]);

        Thread replayWorker = new Thread(() -> service.requestOperation(
                "alice:replay", null, operation, "run", "mvn test", tempDir.toString()));
        replayWorker.start();
        SecurityApprovalService.PendingApproval replay = awaitPending(service);
        String oldVersion = service.getPolicyVersion();
        service.setPolicyVersion("approval-policy-new");
        assertFalse(service.resolveAs(replay.id, true, SecurityApprovalService.ApprovalScope.ONCE,
                "alice", oldVersion));
        assertTrue(service.resolveAs(replay.id, false, SecurityApprovalService.ApprovalScope.ONCE,
                "alice", service.getPolicyVersion()));
        replayWorker.join(2_000);
    }

    @Test
    void sessionOperationGrantSurvivesTurnRotationWithoutWideningCapability() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        OperationDescriptor firstTurn = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn", "test"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true)
                .actorId("alice").tenantId("tenant-a").projectId("project-a").sessionId("session-a")
                .rootExecutionId("turn-1").build();
        Thread worker = new Thread(() -> service.requestOperation(
                "web:alice", null, firstTurn, "run tests", "mvn test", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        worker.join(1_000);

        OperationDescriptor secondTurn = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(List.of("mvn", "test"))
                .risk(OperationDescriptor.Risk.SAFE).sandboxAvailable(true)
                .actorId("alice").tenantId("tenant-a").projectId("project-a").sessionId("session-a")
                .rootExecutionId("turn-2").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("web:alice", null, secondTurn,
                        "run tests again", "mvn test", tempDir.toString()));
        assertTrue(service.getPending().isEmpty());
        assertNotEquals(firstTurn.fingerprint(), secondTurn.fingerprint());
        assertEquals(firstTurn.authorizationFingerprint(), secondTurn.authorizationFingerprint());
    }

    @Test
    void turnGrantTtlIsTwoHoursAndOnceGrantIsNotReusable() throws Exception {
        long now = 2_000_000L;
        SecurityApprovalService service = new SecurityApprovalService(
                Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC));
        AgentExecutionContext root = execution("turn-ttl", "", "turn-ttl");
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString()).argv(java.util.List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE).build();

        SecurityApprovalService.ApprovalDecision[] turnDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread turnWorker = new Thread(() -> turnDecision[0] = service.requestOperation(
                "web:ttl", root, operation, "run tests", "mvn test", tempDir.toString()));
        turnWorker.start();
        SecurityApprovalService.PendingApproval turnPending = awaitPending(service);
        assertTrue(service.resolve(turnPending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        turnWorker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, turnDecision[0]);
        SecurityApprovalService.AuthorizationGrant turnGrant = service.getGrants().stream()
                .filter(grant -> "TURN_DELEGATED".equals(grant.scope)).findFirst().orElseThrow();
        assertEquals(TimeUnit.HOURS.toMillis(2), turnGrant.expiresAt - turnGrant.createdAt);

        SecurityApprovalService serviceOnce = new SecurityApprovalService(
                Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC));
        SecurityApprovalService.ApprovalDecision[] onceDecision = new SecurityApprovalService.ApprovalDecision[1];
        Thread onceWorker = new Thread(() -> onceDecision[0] = serviceOnce.requestOperation(
                "web:once", null, operation, "run tests", "mvn test", tempDir.toString()));
        onceWorker.start();
        SecurityApprovalService.PendingApproval oncePending = awaitPending(serviceOnce);
        assertTrue(serviceOnce.resolve(oncePending.id, true, SecurityApprovalService.ApprovalScope.ONCE));
        onceWorker.join(1000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, onceDecision[0]);

        Thread secondWorker = new Thread(() -> serviceOnce.requestOperation(
                "web:once", null, operation, "run tests", "mvn test", tempDir.toString()));
        secondWorker.start();
        SecurityApprovalService.PendingApproval second = awaitPending(serviceOnce);
        assertNotNull(second);
        assertTrue(serviceOnce.resolve(second.id, false));
        secondWorker.join(1000);
    }

    @Test
    void readOnlyAuditCommandsCanBeDelegatedWithoutAnAvailableSandbox() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-audit", "", "turn-audit");
        OperationDescriptor first = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString())
                .argv(List.of("rg -n 'Approval' src | head -40"))
                .executableIdentity("rg").withinWorkspace(true).sandboxAvailable(false)
                .risk(OperationDescriptor.Risk.UNKNOWN).authority(root, "web:audit").build();

        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation(
                "web:audit", root, first, "inspect source", first.argv().get(0), tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertTrue(service.isTurnDelegationAllowed(pending));
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(1_000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION, decision[0]);

        AgentExecutionContext child = root.child("subagent-audit");
        OperationDescriptor second = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString())
                .argv(List.of("sed -n '1,80p' src/main/App.java"))
                .executableIdentity("sed").withinWorkspace(true).sandboxAvailable(false)
                .risk(OperationDescriptor.Risk.UNKNOWN).authority(child, "subagent:audit").build();
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_SESSION,
                service.requestOperation("subagent:audit", child, second,
                        "inspect source", second.argv().get(0), tempDir.toString()));
        assertEquals("COMMAND", service.getGrants().stream()
                .filter(grant -> "TURN_DELEGATED".equals(grant.scope)).findFirst().orElseThrow().grantType);
        assertTrue(service.getPending().isEmpty());
    }

    @Test
    void dangerousCommandCannotBeTurnDelegatedEvenWhenTheClientRequestsIt() throws Exception {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext root = execution("turn-dangerous", "", "turn-dangerous");
        OperationDescriptor operation = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).cwd(tempDir.toString())
                .argv(List.of("rm -rf build"))
                .executableIdentity("rm").withinWorkspace(true).sandboxAvailable(false)
                .risk(OperationDescriptor.Risk.HIGH).authority(root, "web:danger").build();
        SecurityApprovalService.ApprovalDecision[] decision = new SecurityApprovalService.ApprovalDecision[1];
        Thread worker = new Thread(() -> decision[0] = service.requestOperation(
                "web:danger", root, operation, "clean build", "rm -rf build", tempDir.toString()));
        worker.start();
        SecurityApprovalService.PendingApproval pending = awaitPending(service);
        assertFalse(service.isTurnDelegationAllowed(pending));
        assertTrue(service.resolve(pending.id, true, SecurityApprovalService.ApprovalScope.TURN_DELEGATED));
        worker.join(1_000);
        assertEquals(SecurityApprovalService.ApprovalDecision.APPROVED_ONCE, decision[0]);
        assertTrue(service.getGrants().stream().noneMatch(grant ->
                "TURN_DELEGATED".equals(grant.scope)));
    }

    @Test
    void childContextsKeepRootIdentityAndCancellationToken() {
        AgentExecutionContext root = execution("turn-root", "", "turn-root");
        AgentExecutionContext child = root.child("child");
        AgentExecutionContext grandchild = child.child("grandchild");

        assertEquals("turn-root", child.rootExecutionId());
        assertEquals("turn-root", grandchild.rootExecutionId());
        assertEquals("turn-root", child.parentExecutionId());
        assertEquals("child", grandchild.parentExecutionId());
        assertSame(root.cancellationToken(), grandchild.cancellationToken());
    }

    @Test
    void operationWithForgedAuthorityIsRejectedAgainstServerContext() {
        SecurityApprovalService service = new SecurityApprovalService();
        AgentExecutionContext context = execution("turn-authority", "", "turn-authority");
        OperationDescriptor forged = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .path(tempDir.toString()).argv(List.of("mvn test"))
                .withinWorkspace(true).sandboxAvailable(true).risk(OperationDescriptor.Risk.SAFE)
                .actorId("attacker").tenantId("tenant-a").projectId("project-a")
                .build();

        assertEquals(SecurityApprovalService.ApprovalDecision.DENIED,
                service.requestOperation("web:default", context, forged,
                        "run tests", "mvn test", tempDir.toString()));
        assertTrue(service.getPending().isEmpty());
    }

    private SecurityApprovalService.PendingApproval awaitPending(SecurityApprovalService service) throws Exception {
        for (int i = 0; i < 100; i++) {
            SecurityApprovalService.PendingApproval pending = service.getPending().stream().findFirst().orElse(null);
            if (pending != null) return pending;
            Thread.sleep(10);
        }
        fail("approval was not created");
        return null;
    }

    private AgentExecutionContext execution(String executionId, String parentExecutionId, String rootExecutionId) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 1, 1024, 4096,
                false, 0.0, 1, null, null, 1, new CancellationToken(),
                ToolInvocationPolicy.permissive(), executionId, parentExecutionId, rootExecutionId);
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        private void advance(long durationMillis) {
            millis.addAndGet(durationMillis);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
