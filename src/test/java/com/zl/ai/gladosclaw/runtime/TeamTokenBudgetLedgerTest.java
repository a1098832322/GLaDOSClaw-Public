package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

class TeamTokenBudgetLedgerTest {
    @Test
    void sharesOneGenerationBudgetAcrossConcurrentCallers() throws Exception {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        Thread a = new Thread(() -> { await(start); first.set(ledger.tryConsume("team", 3, 60)); });
        Thread b = new Thread(() -> { await(start); second.set(ledger.tryConsume("team", 3, 60)); });
        a.start(); b.start(); start.countDown(); a.join(); b.join();
        assertEquals(1, (first.get() ? 1 : 0) + (second.get() ? 1 : 0));
        assertEquals(60, ledger.getUsage("team", 3));
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Test
    void reservationsAreReturnedAndSurviveRecovery() throws Exception {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        TeamTokenBudgetLedger.Reservation reservation = ledger.tryReserve("team", 1, 80);
        assertTrue(reservation.accepted());
        assertFalse(ledger.tryReserve("team", 1, 30).accepted());
        assertTrue(ledger.settle(reservation, 40));
        assertEquals(40, ledger.getUsage("team", 1));
        assertEquals(0, ledger.getReserved("team", 1));

        var file = Files.createTempFile("ledger", ".json");
        ledger.persist(file);
        TeamTokenBudgetLedger restored = TeamTokenBudgetLedger.restore(file, 100);
        assertEquals(40, restored.getUsage("team", 1));
        Files.deleteIfExists(file);
    }

    @Test
    void settlementAndReleaseAreIdempotentByRequestId() {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        TeamTokenBudgetLedger.Reservation reservation = ledger.tryReserve("team", 1, 80, "request-1");

        assertTrue(ledger.settle(reservation, 40));
        assertTrue(ledger.settle(reservation, 90), "duplicate callback must not charge again");
        ledger.release(reservation);

        assertEquals(40, ledger.getUsage("team", 1));
        assertEquals(0, ledger.getReserved("team", 1));
        assertEquals(40, ledger.snapshot().get("team:1").get("used"));
        assertEquals(40, ledger.snapshot().get("team:1").get("released"));
    }

    @Test
    void missingUsageUsesEstimateAndCorruptRecoveryBlocksReservations() throws Exception {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        TeamTokenBudgetLedger.Reservation reservation = ledger.tryReserve("team", 1, 30, "request-unknown");
        assertTrue(ledger.settle(reservation, 30, false));
        assertEquals(30, ledger.snapshot().get("team:1").get("estimated"));
        assertEquals(1, ledger.snapshot().get("team:1").get("unknown"));

        var file = Files.createTempFile("corrupt-ledger", ".json");
        Files.writeString(file, "{not-json");
        TeamTokenBudgetLedger restored = TeamTokenBudgetLedger.restore(file, 100);
        assertEquals(TeamTokenBudgetLedger.RecoveryState.CORRUPT, restored.getRecoveryState());
        assertFalse(restored.tryReserve("team", 1, 1, "blocked").accepted());
        Files.deleteIfExists(file);
    }

    @Test
    void hundredConcurrentReservationsNeverExceedBudget() throws Exception {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(1_000);
        CountDownLatch start = new CountDownLatch(1);
        Thread[] workers = new Thread[100];
        AtomicInteger accepted = new AtomicInteger();
        for (int i = 0; i < workers.length; i++) {
            final int index = i;
            workers[i] = new Thread(() -> {
                await(start);
                TeamTokenBudgetLedger.Reservation reservation = ledger.tryReserve("team", 4, 15, "r-" + index);
                if (reservation.accepted()) {
                    accepted.incrementAndGet();
                    ledger.settle(reservation, 15);
                }
            });
            workers[i].start();
        }
        start.countDown();
        for (Thread worker : workers) worker.join();
        assertEquals(66, accepted.get());
        var snapshot = ledger.snapshot().get("team:4");
        assertTrue(snapshot.get("used") + snapshot.get("reserved") <= 1_000);
    }

    @Test
    void restartMarksReservationForExplicitRecoveryAndLateOldGenerationIsIsolated() throws Exception {
        var file = Files.createTempFile("ledger-recovery", ".json");
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        var old = ledger.tryReserve("team", 1, 40, "same-request", "provider-old", System.currentTimeMillis() + 10_000);
        assertTrue(old.accepted());
        ledger.persist(file);

        TeamTokenBudgetLedger restored = TeamTokenBudgetLedger.restore(file, 100);
        assertTrue(restored.hasRecoveryRequired());
        assertFalse(restored.settle(old, 20), "ordinary callback cannot settle a recovered request");
        assertEquals(1, restored.recoverPending(id ->
                "provider-old".equals(id)
                        ? TeamTokenBudgetLedger.RemoteRequestState.NOT_SUBMITTED
                        : TeamTokenBudgetLedger.RemoteRequestState.UNKNOWN,
                System.currentTimeMillis()));
        assertEquals(0, restored.getReserved("team", 1));
        var next = restored.tryReserve("team", 2, 40, "new-generation");
        assertTrue(next.accepted());
        assertFalse(restored.settle(new TeamTokenBudgetLedger.Reservation("same-request", "team", 2, 40, true), 20));
        assertEquals(0, restored.getUsage("team", 2));
        Files.deleteIfExists(file);
    }

    @Test
    void conflictingRequestIdentityCannotSettleOrReserve() {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(100);
        var reservation = ledger.tryReserve("team-a", 1, 20, "request");
        assertTrue(reservation.accepted());
        assertFalse(ledger.tryReserve("team-b", 1, 20, "request").accepted());
        assertFalse(ledger.tryReserve("team-a", 2, 20, "request").accepted());
        assertFalse(ledger.tryReserve("team-a", 1, 30, "request").accepted());
        assertFalse(ledger.settle(new TeamTokenBudgetLedger.Reservation("request", "team-b", 1, 20, true), 10));
        assertEquals(20, ledger.getReserved("team-a", 1));
    }
}
