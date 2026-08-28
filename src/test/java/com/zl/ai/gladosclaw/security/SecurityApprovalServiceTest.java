package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SecurityApprovalServiceTest {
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
    void unknownApprovalCannotBeResolved() {
        assertFalse(new SecurityApprovalService().resolve("missing", true));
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
}
