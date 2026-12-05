package com.zl.ai.gladosclaw.capability.evaluation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * Explicit, isolated baseline/treatment experiment runner. It has no access to the real
 * session executor: the host must provide separate callbacks and approve the experiment.
 */
public final class PackAbEvaluator {
    public static final int MAX_TASKS = 2;
    private static final double DEFAULT_MIN_IMPROVEMENT = 0.05d;

    public record TaskSpec(String id, String task, int maxTokens) {
        public TaskSpec {
            if (id == null || id.isBlank() || id.length() > 64) {
                throw new IllegalArgumentException("task id must be 1..64 characters");
            }
            if (task == null || task.isBlank()) throw new IllegalArgumentException("task must not be blank");
            if (maxTokens <= 0) throw new IllegalArgumentException("maxTokens must be positive");
        }
    }

    public record Experiment(String packId, List<TaskSpec> tasks, boolean userApproved,
                             Double minimumImprovement) {
        public Experiment(String packId, List<TaskSpec> tasks) {
            this(packId, tasks, false, DEFAULT_MIN_IMPROVEMENT);
        }

        public Experiment {
            if (packId == null || !packId.matches("[a-z0-9-]{2,32}")
                    || packId.startsWith("-") || packId.endsWith("-")) {
                throw new IllegalArgumentException("invalid pack id");
            }
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            if (tasks.size() > MAX_TASKS) throw new IllegalArgumentException("an experiment allows at most two tasks");
            if (tasks.stream().map(TaskSpec::id).distinct().count() != tasks.size()) {
                throw new IllegalArgumentException("task ids must be unique");
            }
            if (minimumImprovement == null) minimumImprovement = DEFAULT_MIN_IMPROVEMENT;
            if (!Double.isFinite(minimumImprovement) || minimumImprovement < 0 || minimumImprovement > 1) {
                throw new IllegalArgumentException("minimumImprovement must be within 0..1");
            }
        }
    }

    public record ArmResponse(String response, String responsePath) {
        public ArmResponse {
            response = response == null ? "" : response;
            responsePath = responsePath == null ? "" : responsePath;
        }
    }

    /** A numeric score is evidence only; a null/NaN score means insufficient data. */
    public record Score(double baseline, double treatment, String comparison) {
        public Score {
            comparison = comparison == null ? "" : comparison;
        }
        /** Constructs an explicitly unavailable score for an evidence-free comparison. */
        public static Score unavailable(String comparison) {
            return new Score(Double.NaN, Double.NaN, comparison);
        }
    }

    @FunctionalInterface
    public interface Scorer {
        Score score(TaskSpec task, ArmResponse baseline, ArmResponse treatment) throws Exception;
    }

    public enum Verdict { PASS, FAIL, INSUFFICIENT_DATA, ERROR }

    public record TaskResult(String taskId, Verdict verdict, Double score, double baselineScore,
                             double treatmentScore, String comparison, ArmResponse baseline,
                             ArmResponse treatment, String error) {
        public TaskResult {
            comparison = comparison == null ? "" : comparison;
            error = error == null ? "" : error;
        }
    }

    /** PASS means the configured threshold was met, not general pack superiority. */
    public record Report(String packId, double minimumImprovement, List<TaskResult> results) {
        public Report {
            results = results == null ? List.of() : List.copyOf(results);
        }
        public Verdict verdict() {
            if (results.isEmpty() || results.stream().anyMatch(r -> r.verdict() == Verdict.INSUFFICIENT_DATA)) {
                return Verdict.INSUFFICIENT_DATA;
            }
            if (results.stream().anyMatch(r -> r.verdict() == Verdict.ERROR)) return Verdict.ERROR;
            return results.stream().allMatch(r -> r.verdict() == Verdict.PASS) ? Verdict.PASS : Verdict.FAIL;
        }
        public boolean passed() { return verdict() == Verdict.PASS; }
    }

    public Report run(Experiment experiment, Function<TaskSpec, String> baseline,
                      Function<TaskSpec, String> treatment, Scorer scorer) {
        return run(experiment, baseline, treatment, scorer, task -> "");
    }

    /** responsePaths supplies optional artifact paths; callback strings remain the actual responses. */
    public Report run(Experiment experiment, Function<TaskSpec, String> baseline,
                      Function<TaskSpec, String> treatment, Scorer scorer,
                      Function<TaskSpec, String> responsePaths) {
        Objects.requireNonNull(experiment, "experiment");
        Objects.requireNonNull(baseline, "baseline");
        Objects.requireNonNull(treatment, "treatment");
        Objects.requireNonNull(scorer, "scorer");
        Objects.requireNonNull(responsePaths, "responsePaths");
        if (!experiment.userApproved()) {
            throw new IllegalStateException("A/B experiment requires explicit user approval");
        }
        if (experiment.tasks().isEmpty()) return new Report(experiment.packId(), experiment.minimumImprovement(), List.of());

        // At most one pair runs at once, hence at most two independent task callbacks.
        ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "capability-pack-ab");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<TaskResult> results = new ArrayList<>();
            for (TaskSpec task : experiment.tasks()) {
                Future<ArmResponse> baselineFuture = executor.submit(call(baseline, task));
                Future<ArmResponse> treatmentFuture = executor.submit(call(treatment, task));
                ArmResponse base = await(baselineFuture);
                ArmResponse treat = await(treatmentFuture);
                String path = responsePaths.apply(task);
                base = new ArmResponse(base.response(), path);
                treat = new ArmResponse(treat.response(), path);
                results.add(score(task, base, treat, scorer, experiment.minimumImprovement()));
            }
            return new Report(experiment.packId(), experiment.minimumImprovement(), results);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Callable<ArmResponse> call(Function<TaskSpec, String> callback, TaskSpec task) {
        return () -> new ArmResponse(Objects.requireNonNull(callback.apply(task), "arm response must not be null"), "");
    }

    private static ArmResponse await(Future<ArmResponse> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("A/B experiment interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("A/B task callback failed", e.getCause());
        }
    }

    private static TaskResult score(TaskSpec task, ArmResponse baseline, ArmResponse treatment,
                                    Scorer scorer, double threshold) {
        try {
            Score score = Objects.requireNonNull(scorer.score(task, baseline, treatment), "score must not be null");
            double difference = score.treatment() - score.baseline();
            if (!Double.isFinite(score.baseline()) || !Double.isFinite(score.treatment())
                    || score.baseline() < 0 || score.baseline() > 1 || score.treatment() < 0 || score.treatment() > 1) {
                return new TaskResult(task.id(), Verdict.INSUFFICIENT_DATA, null,
                        score.baseline(), score.treatment(), score.comparison(), baseline, treatment,
                        "scores must be finite values within 0..1");
            }
            // Decimal thresholds such as 0.45-0.40=0.05 must not fail solely because
            // of binary floating-point representation.
            double tolerance = 1e-12 * Math.max(1d, Math.abs(threshold));
            Verdict verdict = difference + tolerance >= threshold ? Verdict.PASS : Verdict.FAIL;
            return new TaskResult(task.id(), verdict, difference, score.baseline(), score.treatment(),
                    score.comparison(), baseline, treatment, "");
        } catch (Exception e) {
            return new TaskResult(task.id(), Verdict.ERROR, null, Double.NaN, Double.NaN,
                    "", baseline, treatment, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }
}
