package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionExecutionSchedulerTest {

    @Test
    void sameSessionRunsInSubmissionOrder() throws Exception {
        try (SessionExecutionScheduler scheduler = new SessionExecutionScheduler()) {
            List<Integer> completed = new ArrayList<>();
            scheduler.submit("web:one", () -> {
                completed.add(1);
                return null;
            });
            scheduler.submit("web:one", () -> {
                completed.add(2);
                return null;
            }).get(5, TimeUnit.SECONDS);

            assertEquals(List.of(1, 2), completed);
        }
    }

    @Test
    void differentSessionsCanRunConcurrently() throws Exception {
        try (SessionExecutionScheduler scheduler = new SessionExecutionScheduler()) {
            CountDownLatch bothStarted = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            var first = scheduler.submit("web:one", () -> {
                bothStarted.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return null;
            });
            var second = scheduler.submit("web:two", () -> {
                bothStarted.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return null;
            });

            assertTrue(bothStarted.await(5, TimeUnit.SECONDS));
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void failedTurnDoesNotBlockFollowingTurnInSameSession() throws Exception {
        try (SessionExecutionScheduler scheduler = new SessionExecutionScheduler()) {
            var failed = scheduler.submit("web:one", () -> {
                throw new IllegalStateException("expected");
            });
            var following = scheduler.submit("web:one", () -> "next");

            assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
            assertEquals("next", following.get(5, TimeUnit.SECONDS));
        }
    }
}
