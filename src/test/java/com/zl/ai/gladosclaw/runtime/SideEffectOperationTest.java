package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SideEffectOperationTest {
    @Test
    void idempotencyKeyIsStableForTheSameOperationIdentity() {
        String first = SideEffectOperation.stableIdempotencyKey(
                "exec", "actor-a", "root-1", "remote-api", "POST /items");
        String second = SideEffectOperation.stableIdempotencyKey(
                "exec", "actor-a", "root-1", "remote-api", "POST /items");

        assertEquals(first, second);
        assertNotEquals(first, SideEffectOperation.stableIdempotencyKey(
                "exec", "actor-b", "root-1", "remote-api", "POST /items"));
    }

    @Test
    void cancellationBeforeStartDoesNotClaimAnExternalEffect() {
        SideEffectOperation operation = SideEffectOperation.create(
                "tool", "actor", "root", "local", "write", true);

        assertTrue(operation.requestCancel());
        assertEquals(SideEffectOperation.State.CANCELLED_BEFORE_COMMIT, operation.state());
        assertTrue(operation.confirmCancellation());
        assertEquals(SideEffectOperation.State.CANCELLED_BEFORE_COMMIT, operation.state());
    }

    @Test
    void unconfirmedCancellationAfterCommitBoundaryRequiresCompensation() {
        SideEffectOperation operation = SideEffectOperation.create(
                "http", "actor", "root", "remote-api", "POST /items", false);

        assertTrue(operation.start());
        assertTrue(operation.beginCommit());
        assertTrue(operation.requestCancel());
        assertTrue(operation.markCancellationUnconfirmed());
        assertEquals(SideEffectOperation.State.ROLLBACK_REQUIRED, operation.state());
    }

    @Test
    void confirmedRemoteCancellationIsTheOnlyPathToRolledBack() {
        SideEffectOperation operation = SideEffectOperation.create(
                "http", "actor", "root", "remote-api", "POST /items", true);

        operation.start();
        operation.beginCommit();
        operation.requestCancel();
        assertTrue(operation.confirmCancellation());
        assertEquals(SideEffectOperation.State.ROLLED_BACK, operation.state());
    }

    @Test
    void registryReusesAnOperationForAnIdempotentRetry() {
        SideEffectOperationRegistry registry = new SideEffectOperationRegistry();
        SideEffectOperation first = SideEffectOperation.create(
                "mcp", "actor", "root", "server", "write {}", false);
        SideEffectOperation retry = SideEffectOperation.create(
                "mcp", "actor", "root", "server", "write {}", false);

        assertEquals(first, registry.registerOrReuse(first));
        assertEquals(first, registry.registerOrReuse(retry));
        assertEquals(first.operationId(), registry.getByIdempotencyKey(first.idempotencyKey()).operationId());
    }
}
