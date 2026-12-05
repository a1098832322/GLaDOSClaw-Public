package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FairTaskDispatcherTest {
    @Test
    void rotatesReadyActorsWhileKeepingEachActorFifo() throws Exception {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        FairTaskDispatcher dispatcher = new FairTaskDispatcher(executor, 1);
        try {
            List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            CountDownLatch releaseFirst = new CountDownLatch(1);
            dispatcher.enqueue("a1", "alice", () -> {
                order.add("a1");
                try { releaseFirst.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            dispatcher.enqueue("a2", "alice", () -> order.add("a2"));
            dispatcher.enqueue("b1", "bob", () -> order.add("b1"));
            releaseFirst.countDown();
            long deadline = System.currentTimeMillis() + 3000;
            while (order.size() < 3 && System.currentTimeMillis() < deadline) Thread.sleep(10);
            executor.shutdown();
            assertEquals(true, executor.awaitTermination(3, TimeUnit.SECONDS));
            assertEquals(List.of("a1", "b1", "a2"), order);
        } finally {
            dispatcher.shutdown();
            executor.shutdownNow();
        }
    }

    @Test
    void cancellingDispatchedButNotStartedTaskReleasesFairSlot() throws Exception {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        FairTaskDispatcher dispatcher = new FairTaskDispatcher(executor, 2, true);
        try {
            CountDownLatch releaseFirst = new CountDownLatch(1);
            dispatcher.enqueue("a1", "alice", () -> {
                try { releaseFirst.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            dispatcher.enqueue("b1", "bob", () -> { throw new AssertionError("cancelled task ran"); });
            assertTrue(dispatcher.cancel("b1"));
            releaseFirst.countDown();

            List<String> completed = new ArrayList<>();
            dispatcher.enqueue("b1", "bob", () -> completed.add("b1"));
            long deadline = System.currentTimeMillis() + 3000;
            while (completed.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals(List.of("b1"), completed);
        } finally {
            dispatcher.shutdown();
            executor.shutdownNow();
        }
    }

    @Test
    void oneActorCannotRunTwoTasksConcurrently() throws Exception {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        FairTaskDispatcher dispatcher = new FairTaskDispatcher(executor, 2, true);
        try {
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            AtomicInteger secondStarted = new AtomicInteger();
            dispatcher.enqueue("a1", "alice", () -> {
                firstStarted.countDown();
                try { releaseFirst.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            dispatcher.enqueue("a2", "alice", secondStarted::incrementAndGet);
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            Thread.sleep(50);
            assertEquals(0, secondStarted.get());
            releaseFirst.countDown();
            long deadline = System.currentTimeMillis() + 3000;
            while (secondStarted.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals(1, secondStarted.get());
        } finally {
            dispatcher.shutdown();
            executor.shutdownNow();
        }
    }

    @Test
    void globalInFlightLimitQueuesTasksEvenWhenExecutorHasCapacity() throws Exception {
        ThreadPoolExecutor executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        FairTaskDispatcher dispatcher = new FairTaskDispatcher(executor, 1);
        try {
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            AtomicInteger secondStarted = new AtomicInteger();
            dispatcher.enqueue("a1", "alice", () -> {
                firstStarted.countDown();
                try { releaseFirst.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            dispatcher.enqueue("a2", "alice", secondStarted::incrementAndGet);

            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            Thread.sleep(50);
            assertEquals(0, secondStarted.get());
            releaseFirst.countDown();
            long deadline = System.currentTimeMillis() + 3000;
            while (secondStarted.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals(1, secondStarted.get());
        } finally {
            dispatcher.shutdown();
            executor.shutdownNow();
        }
    }
}
