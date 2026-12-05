package com.zl.ai.gladosclaw.evolution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** DR-06：周期热更新重排、启停、重启有界补偿（可控时钟，不真实等待）。 */
class EvolutionSchedulerRescheduleTest {

    @TempDir Path tempDir;

    private final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    @Test
    void longerIntervalReschedulesTheRunningSchedulerImmediately() {
        EvolutionScheduler scheduler = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        scheduler.start();
        try {
            long firstNext = scheduler.getNextRunAtMs();
            assertEquals(clock.get() + 60 * 60_000L, firstNext);

            clock.addAndGet(1_000);
            scheduler.setIntervalMinutes(120);
            long secondNext = scheduler.getNextRunAtMs();
            assertEquals(clock.get() + 120 * 60_000L, secondNext,
                    "interval change must reschedule the unique future, not wait for a restart");
            assertTrue(secondNext > firstNext);
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void shorterIntervalShortensTheNextRun() {
        EvolutionScheduler scheduler = new EvolutionScheduler(
                () -> { }, 180, true, tempDir.toString(), clock::get);
        scheduler.start();
        try {
            clock.addAndGet(1_000);
            scheduler.setIntervalMinutes(60);
            assertEquals(clock.get() + 60 * 60_000L, scheduler.getNextRunAtMs());
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void missedWindowOnRestartCatchesUpOnceSoonWithoutBackfilling() {
        long now = clock.get();
        EvolutionSchedulerState state = new EvolutionSchedulerState();
        state.setLastRunAtMs(now - 10 * 60 * 60 * 1000L); // 10h ago, 1h interval → long missed
        state.setNextRunAtMs(now - 9 * 60 * 60 * 1000L);
        state.save(tempDir.toString());

        EvolutionScheduler scheduler = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        scheduler.start();
        try {
            long delay = scheduler.getNextRunAtMs() - clock.get();
            assertTrue(delay <= EvolutionScheduler.CATCH_UP_DELAY_MS,
                    "missed run must catch up promptly, was " + delay + "ms");
            assertTrue(delay > 0);
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void futureRunOnRestartWaitsForTheRemainingDelay() {
        long now = clock.get();
        EvolutionSchedulerState state = new EvolutionSchedulerState();
        state.setLastRunAtMs(now - 60_000L);          // last run 1 min ago
        state.save(tempDir.toString());

        EvolutionScheduler scheduler = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        scheduler.start();
        try {
            long delay = scheduler.getNextRunAtMs() - clock.get();
            assertTrue(delay > EvolutionScheduler.CATCH_UP_DELAY_MS,
                    "not-yet-due run should wait the remaining interval, was " + delay);
            assertTrue(delay <= 60 * 60_000L);
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void disableStopsAndEnableResumes() {
        EvolutionScheduler scheduler = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        scheduler.start();
        assertTrue(scheduler.isRunning());

        scheduler.disable();
        assertFalse(scheduler.isRunning());
        assertFalse(scheduler.isEnabled());
        assertEquals(0L, scheduler.getNextRunAtMs(), "stopped scheduler must not advertise a next run");

        scheduler.enable();
        assertTrue(scheduler.isRunning());
        assertTrue(scheduler.isEnabled());
        scheduler.stop();
    }

    @Test
    void statePersistsAcrossSchedulerInstances() {
        EvolutionScheduler first = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        first.start();
        long next = first.getNextRunAtMs();
        first.stop();

        EvolutionScheduler second = new EvolutionScheduler(
                () -> { }, 60, true, tempDir.toString(), clock::get);
        assertEquals(0L, second.getNextRunAtMs(), "stopped state has no registered run");
        assertEquals("never_run", second.getLastStatus());
        assertTrue(next > 0);
    }
}
