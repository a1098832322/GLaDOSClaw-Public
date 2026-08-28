package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Provider/model concurrency and RPM limiter. Team overrides are isolated by team. */
public final class TeamConcurrencyManager {
    private static final long RPM_WINDOW_MS = 60_000L;
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent.concurrency");
    private static volatile TeamConcurrencyManager active;
    private static final InheritableThreadLocal<String> CURRENT_TEAM = new InheritableThreadLocal<>();

    private final TeamRegistry teamRegistry;
    private final ModelsConfig modelsConfig;
    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    public TeamConcurrencyManager(TeamRegistry teamRegistry, ModelsConfig modelsConfig) {
        this.teamRegistry = teamRegistry;
        this.modelsConfig = modelsConfig;
        active = this;
    }

    public static TeamConcurrencyManager active() { return active; }
    public static String currentTeamId() { return CURRENT_TEAM.get(); }
    public static void setCurrentTeamId(String teamId) { CURRENT_TEAM.set(teamId); }
    public static void clearCurrentTeamId() { CURRENT_TEAM.remove(); }

    public static String key(String provider, String model) {
        return (provider == null ? "" : provider.trim()) + ":" + (model == null ? "" : model.trim());
    }

    public Permit acquire(String provider, String model) throws InterruptedException {
        Limits limits = findLimits(provider, model);
        if (!limits.enabled()) return Permit.unlimited();

        State state = states.computeIfAbsent(limits.stateKey, ignored -> new State());
        boolean queued = false;
        String queueReason = null;
        synchronized (state) {
            while (true) {
                long now = System.currentTimeMillis();
                state.removeExpiredStarts(now);
                limits = findLimits(provider, model);
                if (!limits.enabled()) return Permit.unlimited();

                boolean concurrencyBlocked = limits.concurrency > 0 && state.active >= limits.concurrency;
                boolean rpmBlocked = limits.rpm > 0 && state.requestStarts.size() >= limits.rpm;
                if (!concurrencyBlocked && !rpmBlocked) {
                    state.active++;
                    if (limits.rpm > 0) state.requestStarts.addLast(now);
                    return new Permit(state, queued, queueReason);
                }

                queued = true;
                queueReason = concurrencyBlocked && rpmBlocked ? "并发数和 RPM"
                        : (rpmBlocked ? "RPM" : "并发数");
                state.waiting++;
                try {
                    logger.info("Model request queued", Map.of(
                            "model", limits.stateKey,
                            "teamId", currentTeamId() == null ? "main" : currentTeamId(),
                            "concurrencyLimit", limits.concurrency,
                            "rpmLimit", limits.rpm,
                            "reason", queueReason));
                    long waitMs = 1000L;
                    if (rpmBlocked && !state.requestStarts.isEmpty()) {
                        waitMs = Math.min(waitMs, Math.max(1L,
                                state.requestStarts.peekFirst() + RPM_WINDOW_MS - now));
                    }
                    state.wait(waitMs);
                } finally {
                    state.waiting--;
                }
            }
        }
    }

    /** Returns active limiter state for the caller's team scope. */
    public Map<String, Integer> snapshot(String teamId) {
        Map<String, Integer> result = new LinkedHashMap<>();
        states.forEach((modelKey, state) -> {
            synchronized (state) {
                result.put(modelKey + ".active", state.active);
                result.put(modelKey + ".waiting", state.waiting);
            }
        });
        return result;
    }

    public Map<String, Object> effectiveLimits(String teamId, String provider, String model) {
        String previous = currentTeamId();
        try {
            if (teamId == null || teamId.isBlank()) clearCurrentTeamId(); else setCurrentTeamId(teamId);
            Limits limits = findLimits(provider, model);
            State state = states.get(limits.stateKey);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("concurrency", limits.concurrency);
            result.put("rpm", limits.rpm);
            result.put("source", limits.source);
            result.put("stateKey", limits.stateKey);
            if (state != null) {
                synchronized (state) {
                    result.put("active", state.active);
                    result.put("waiting", state.waiting);
                }
            } else {
                result.put("active", 0);
                result.put("waiting", 0);
            }
            return result;
        } finally {
            if (previous == null) clearCurrentTeamId(); else setCurrentTeamId(previous);
        }
    }

    private Limits findLimits(String provider, String model) {
        String providerValue = provider == null ? "" : provider.trim();
        String modelValue = model == null ? "" : model.trim();
        String modelKey = key(providerValue, modelValue);
        String teamId = currentTeamId();
        TeamDefinition team = teamRegistry == null || teamId == null ? null : teamRegistry.get(teamId);
        if (team != null) {
            Map<String, Integer> concurrency = team.getModelConcurrencyLimits();
            Map<String, Integer> rpm = team.getModelRpmLimits();
            if (concurrency.containsKey(modelKey) || rpm.containsKey(modelKey)) {
                return new Limits(concurrency.getOrDefault(modelKey, 0), rpm.getOrDefault(modelKey, 0),
                        "team", teamId + ":" + modelKey);
            }
        }
        if (modelsConfig == null || modelsConfig.getDefinitions() == null) {
            return new Limits(0, 0, "unlimited", modelKey);
        }
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : modelsConfig.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (definition == null || definition.getProvider() == null
                    || !providerValue.equalsIgnoreCase(definition.getProvider().trim())) continue;
            String actualModel = definition.getModel() == null ? "" : definition.getModel().trim();
            if (modelValue.equals(actualModel) || modelValue.equals(entry.getKey())) {
                return new Limits(definition.getMaxConcurrency(), definition.getRpmLimit(), "global", modelKey);
            }
        }
        return new Limits(0, 0, "unlimited", modelKey);
    }

    private static final class Limits {
        final int concurrency;
        final int rpm;
        final String source;
        final String stateKey;

        Limits(int concurrency, int rpm, String source, String stateKey) {
            this.concurrency = Math.max(0, concurrency);
            this.rpm = Math.max(0, rpm);
            this.source = source;
            this.stateKey = stateKey;
        }

        boolean enabled() { return concurrency > 0 || rpm > 0; }
    }

    public static final class Permit implements AutoCloseable {
        private final State state;
        private final boolean queued;
        private final String queueReason;
        private boolean closed;

        private Permit(State state, boolean queued, String queueReason) {
            this.state = state;
            this.queued = queued;
            this.queueReason = queueReason;
        }

        private static Permit unlimited() { return null; }
        public boolean wasQueued() { return queued; }
        public String getQueueReason() { return queueReason; }

        @Override public void close() {
            if (closed || state == null) return;
            closed = true;
            synchronized (state) {
                state.active = Math.max(0, state.active - 1);
                state.notifyAll();
            }
        }
    }

    private static final class State {
        int active;
        int waiting;
        final Deque<Long> requestStarts = new ArrayDeque<>();

        void removeExpiredStarts(long now) {
            while (!requestStarts.isEmpty() && requestStarts.peekFirst() + RPM_WINDOW_MS <= now) {
                requestStarts.removeFirst();
            }
        }
    }
}
