package com.zl.ai.gladosclaw.capability.evaluation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackAbEvaluatorTest {

    private final PackAbEvaluator evaluator = new PackAbEvaluator();

    @Test
    void rejectsUnapprovedExperimentBeforeRunningCallbacks() {
        PackAbEvaluator.Experiment experiment = experiment(List.of(task("one")), false, 0.05);
        AtomicInteger calls = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> evaluator.run(experiment,
                task -> {
                    calls.incrementAndGet();
                    return "baseline";
                }, task -> {
                    calls.incrementAndGet();
                    return "treatment";
                }, (task, baseline, treatment) -> new PackAbEvaluator.Score(0.5, 0.6, "")));
        assertEquals(0, calls.get());
    }

    @Test
    void allowsAtMostTwoTasks() {
        List<PackAbEvaluator.TaskSpec> three = List.of(task("one"), task("two"), task("three"));

        assertThrows(IllegalArgumentException.class,
                () -> new PackAbEvaluator.Experiment("test-pack", three, true, 0.05));
    }

    @Test
    void emptyTasksProduceInsufficientDataReport() {
        PackAbEvaluator.Report report = evaluator.run(
                experiment(List.of(), true, 0.05),
                task -> "baseline", task -> "treatment",
                (task, baseline, treatment) -> new PackAbEvaluator.Score(0.5, 0.6, ""));

        assertTrue(report.results().isEmpty());
        assertEquals(PackAbEvaluator.Verdict.INSUFFICIENT_DATA, report.verdict());
        assertFalse(report.passed());
    }

    @Test
    void appliesImprovementThresholdAtPassAndFailBoundaries() {
        PackAbEvaluator.Report passing = runWithScore(0.40, 0.45, 0.05);
        PackAbEvaluator.Report failing = runWithScore(0.40, 0.449, 0.05);

        assertEquals(PackAbEvaluator.Verdict.PASS, passing.verdict());
        assertTrue(passing.passed());
        assertEquals(0.05, passing.results().get(0).score(), 0.000001);
        assertEquals(PackAbEvaluator.Verdict.FAIL, failing.verdict());
        assertFalse(failing.passed());
    }

    @Test
    void reportResultsAreImmutable() {
        PackAbEvaluator.Report report = runWithScore(0.2, 0.4, 0.1);

        assertThrows(UnsupportedOperationException.class,
                () -> report.results().add(report.results().get(0)));
        assertThrows(UnsupportedOperationException.class, report.results()::clear);
    }

    @Test
    void preservesConfiguredResponsePathForBothArms() {
        PackAbEvaluator.Report report = evaluator.run(
                experiment(List.of(task("artifact")), true, 0.05),
                task -> "baseline response", task -> "treatment response",
                (task, baseline, treatment) -> new PackAbEvaluator.Score(0.2, 0.5, "artifact comparison"),
                task -> "build/reports/artifact.md");

        PackAbEvaluator.TaskResult result = report.results().get(0);
        assertEquals("baseline response", result.baseline().response());
        assertEquals("treatment response", result.treatment().response());
        assertEquals("build/reports/artifact.md", result.baseline().responsePath());
        assertEquals("build/reports/artifact.md", result.treatment().responsePath());
    }

    @Test
    void runsBaselineAndTreatmentInParallelWithAtMostTwoWorkers() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        java.util.function.Function<PackAbEvaluator.TaskSpec, String> arm = task -> {
            int current = active.incrementAndGet();
            maximum.accumulateAndGet(current, Math::max);
            entered.countDown();
            try {
                if (!entered.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("baseline and treatment did not run concurrently");
                }
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("test did not release experiment arms");
                }
                return task.id() + "-" + Thread.currentThread().getName();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(exception);
            } finally {
                active.decrementAndGet();
            }
        };

        var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> evaluator.run(
                experiment(List.of(task("parallel")), true, 0.05), arm, arm,
                (task, baseline, treatment) -> new PackAbEvaluator.Score(0.5, 0.6, "parallel")));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        PackAbEvaluator.Report report = running.get(5, TimeUnit.SECONDS);

        assertEquals(2, maximum.get());
        assertEquals(PackAbEvaluator.Verdict.PASS, report.verdict());
        assertTrue(report.results().get(0).baseline().response().contains("capability-pack-ab"));
        assertTrue(report.results().get(0).treatment().response().contains("capability-pack-ab"));
    }

    @Test
    void missingScoreMeansInsufficientData() {
        PackAbEvaluator.Report report = runWithScore(0.4, Double.NaN, 0.05);

        PackAbEvaluator.TaskResult result = report.results().get(0);
        assertEquals(PackAbEvaluator.Verdict.INSUFFICIENT_DATA, result.verdict());
        assertEquals(PackAbEvaluator.Verdict.INSUFFICIENT_DATA, report.verdict());
        assertNull(result.score());
        assertEquals(0.4, result.baselineScore());
        assertTrue(Double.isNaN(result.treatmentScore()));
    }

    private PackAbEvaluator.Report runWithScore(double baseline, double treatment, double threshold) {
        return evaluator.run(experiment(List.of(task("score")), true, threshold),
                task -> "baseline", task -> "treatment",
                (task, baselineResponse, treatmentResponse) ->
                        new PackAbEvaluator.Score(baseline, treatment, "comparison"));
    }

    private static PackAbEvaluator.Experiment experiment(List<PackAbEvaluator.TaskSpec> tasks,
                                                           boolean approved, double threshold) {
        return new PackAbEvaluator.Experiment("test-pack", tasks, approved, threshold);
    }

    private static PackAbEvaluator.TaskSpec task(String id) {
        return new PackAbEvaluator.TaskSpec(id, "task " + id, 100);
    }
}
