package com.zl.ai.gladosclaw.runtime;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovalBudgetTest {
    private static ApprovalCallback.ApprovalContext context() {
        return new ApprovalCallback.ApprovalContext("node-1", "approve", "payload", null);
    }

    @Test
    void callbackTimeoutIsRejectedAndRecorded() {
        ExecutionStageBudget budget = new ExecutionStageBudget(
                new ExecutionStageBudget.Limits(0, 0, 0, 0, 0, 20, 20, 100));
        ApprovalCallback.ApprovalResult result = ApprovalBudget.request(
                ignored -> {
                    try { Thread.sleep(200); } catch (InterruptedException ignoredInterrupt) {
                        Thread.currentThread().interrupt();
                    }
                    return ApprovalCallback.ApprovalResult.approve("late");
                }, context(), budget, new CancellationToken());

        assertFalse(result.isApproved());
        assertTrue((long) budget.snapshot().get("approvalTimeMs") >= 10);
    }

    @Test
    void callbackFailureAndCancellationAreRejected() throws Exception {
        ExecutionStageBudget budget = new ExecutionStageBudget(
                new ExecutionStageBudget.Limits(0, 0, 0, 0, 0, 0, 1000, 1000));
        assertFalse(ApprovalBudget.request(ignored -> { throw new IllegalStateException("boom"); },
                context(), budget, new CancellationToken()).isApproved());

        CancellationToken token = new CancellationToken();
        CountDownLatch entered = new CountDownLatch(1);
        Thread canceller = new Thread(() -> {
            try { assertTrue(entered.await(2, TimeUnit.SECONDS)); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            token.cancel();
        });
        canceller.start();
        ApprovalCallback.ApprovalResult result = ApprovalBudget.request(ignored -> {
            entered.countDown();
            try { Thread.sleep(5000); } catch (InterruptedException ignoredInterrupt) {
                Thread.currentThread().interrupt();
            }
            return ApprovalCallback.ApprovalResult.approve("late");
        }, context(), budget, token);
        canceller.join(2000);
        assertFalse(result.isApproved());
    }
}
