package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Team-specific admission gate for persisted and newly routed messages.
 *
 * <p>This is deliberately separate from the generic execution cancellation
 * model. It protects the team message topology: after a restart, an old
 * agent-to-agent conversation must not become a new run accidentally.</p>
 */
public final class TeamRunCoordinator {
    private static final int MAX_PRIVATE_MESSAGES_PER_MINUTE = 30;
    private static final int MAX_MESSAGES_PER_ROOT_REQUEST = 60;
    private static final int MAX_MESSAGES_PER_TASK = 20;
    private static final int MAX_CONSECUTIVE_NON_PROGRESS_EVENTS = 12;
    private static final long DUPLICATE_WINDOW_MS = 10_000L;
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent.run");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum Status { RUNNING, RECOVERY_REQUIRED, PAUSED, CANCELLED }

    public static final class Snapshot {
        public String teamId;
        public Status status = Status.RUNNING;
        public long generation = 1;
        public long updatedAt;

        public Snapshot() {}

        Snapshot(String teamId, Status status, long generation, long updatedAt) {
            this.teamId = teamId;
            this.status = status;
            this.generation = generation;
            this.updatedAt = updatedAt;
        }
    }

    private final Path stateDir;
    private final ConcurrentHashMap<String, Snapshot> states = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Window> privateMessageWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> recentPrivateFingerprints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Window> rootMessageWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Window> taskMessageWindows = new ConcurrentHashMap<>();

    private static final class Window {
        long startedAt;
        int count;
        int consecutiveNonProgress;
    }

    public TeamRunCoordinator(String stateDir) {
        this.stateDir = Path.of(stateDir);
    }

    /** Mark unfinished work as requiring an explicit recovery decision. */
    public synchronized Snapshot initialize(String teamId, boolean hasPersistedWork) {
        Snapshot current = load(teamId);
        if (current == null) {
            current = new Snapshot(teamId,
                    hasPersistedWork ? Status.RECOVERY_REQUIRED : Status.RUNNING,
                    1, System.currentTimeMillis());
        } else if (hasPersistedWork && current.status == Status.RUNNING) {
            current.status = Status.RECOVERY_REQUIRED;
            current.updatedAt = System.currentTimeMillis();
        }
        states.put(teamId, current);
        save(current);
        return copy(current);
    }

    public Snapshot get(String teamId) {
        if (teamId == null || teamId.isBlank()) return null;
        Snapshot value = states.get(teamId);
        return value == null ? load(teamId) : copy(value);
    }

    public synchronized Snapshot resume(String teamId) {
        Snapshot state = getOrCreate(teamId);
        if (state.status == Status.RUNNING) return copy(state);
        long previousGeneration = state.generation;
        state.generation++;
        state.status = Status.RUNNING;
        state.updatedAt = System.currentTimeMillis();
        states.put(teamId, state);
        save(state);
        clearGenerationState(teamId, previousGeneration);
        return copy(state);
    }

    public synchronized Snapshot pause(String teamId) {
        return transition(teamId, Status.PAUSED);
    }

    public synchronized Snapshot cancel(String teamId) {
        Snapshot state = getOrCreate(teamId);
        if (state.status == Status.CANCELLED) return copy(state);
        long previousGeneration = state.generation;
        state.generation++;
        state.status = Status.CANCELLED;
        state.updatedAt = System.currentTimeMillis();
        states.put(teamId, state);
        save(state);
        clearGenerationState(teamId, previousGeneration);
        return copy(state);
    }

    /** A fresh user request may intentionally start a recovered team. */
    public synchronized boolean admit(String teamId, String messageKind, Map<String, String> metadata) {
        if (teamId == null || teamId.isBlank()) return true;
        Snapshot state = getOrCreate(teamId);
        boolean userInitiated = "USER_TASK".equals(messageKind);
        String kind = messageKind == null ? "INTERNAL" : messageKind;
        if (state.status != Status.RUNNING) {
            if (!userInitiated) return false;
            long previousGeneration = state.generation;
            state.generation++;
            state.status = Status.RUNNING;
            state.updatedAt = System.currentTimeMillis();
            states.put(teamId, state);
            save(state);
            clearGenerationState(teamId, previousGeneration);
        }
        if (!withinRootBudget(teamId, state, metadata)) {
            logger.warn("Rejected team message because root request budget is exhausted", Map.of(
                    "teamId", teamId, "generation", state.generation));
            return false;
        }
        if (!withinTaskBudget(teamId, state, metadata)) {
            logger.warn("Rejected team message because task message budget is exhausted", Map.of(
                    "teamId", teamId, "generation", state.generation,
                    "taskId", String.valueOf(metadata.get("taskId"))));
            return false;
        }
        if ("AGENT_PRIVATE".equals(kind) && !withinPrivateBudget(teamId, state, metadata)) {
            logger.warn("Rejected excessive team private-message traffic", Map.of(
                    "teamId", teamId, "generation", state.generation));
            return false;
        }
        metadata.put("teamRunGeneration", String.valueOf(state.generation));
        metadata.put("messageKind", kind);
        return true;
    }

    private boolean withinPrivateBudget(String teamId, Snapshot state, Map<String, String> metadata) {
        long now = System.currentTimeMillis();
        recentPrivateFingerprints.entrySet().removeIf(entry -> now - entry.getValue() >= DUPLICATE_WINDOW_MS);
        String windowKey = teamId + ":" + state.generation;
        Window window = privateMessageWindows.computeIfAbsent(windowKey, ignored -> new Window());
        synchronized (window) {
            if (window.startedAt == 0 || now - window.startedAt >= 60_000L) {
                window.startedAt = now;
                window.count = 0;
            }
            if (window.count >= MAX_PRIVATE_MESSAGES_PER_MINUTE) return false;
            String fingerprint = metadata.get("routingFingerprint");
            if (fingerprint != null) {
                String duplicateKey = windowKey + ":" + fingerprint;
                Long previous = recentPrivateFingerprints.putIfAbsent(duplicateKey, now);
                if (previous != null && now - previous < DUPLICATE_WINDOW_MS) return false;
                recentPrivateFingerprints.put(duplicateKey, now);
            }
            window.count++;
            return true;
        }
    }

    private boolean withinRootBudget(String teamId, Snapshot state, Map<String, String> metadata) {
        String rootRequestId = metadata.get("rootRequestId");
        if (rootRequestId == null || rootRequestId.isBlank()) return true;
        String key = teamId + ":" + state.generation + ":" + rootRequestId;
        Window window = rootMessageWindows.computeIfAbsent(key, ignored -> new Window());
        synchronized (window) {
            if (window.count >= MAX_MESSAGES_PER_ROOT_REQUEST) return false;
            String eventType = metadata.get("eventType");
            boolean progress = "USER_REQUEST".equals(eventType) || "TASK_DISPATCH".equals(eventType)
                    || "TASK_RESULT".equals(eventType) || "ANSWER".equals(eventType);
            if (progress) {
                window.consecutiveNonProgress = 0;
            } else if (++window.consecutiveNonProgress > MAX_CONSECUTIVE_NON_PROGRESS_EVENTS) {
                metadata.put("admissionReason", "no-progress circuit breaker");
                return false;
            }
            window.count++;
            return true;
        }
    }

    private boolean withinTaskBudget(String teamId, Snapshot state, Map<String, String> metadata) {
        String taskId = metadata.get("taskId");
        if (taskId == null || taskId.isBlank()) return true;
        String key = teamId + ":" + state.generation + ":" + taskId;
        Window window = taskMessageWindows.computeIfAbsent(key, ignored -> new Window());
        synchronized (window) {
            if (window.count >= MAX_MESSAGES_PER_TASK) return false;
            window.count++;
            return true;
        }
    }

    private void clearGenerationState(String teamId, long generation) {
        String prefix = teamId + ":" + generation + ":";
        rootMessageWindows.keySet().removeIf(key -> key.startsWith(prefix));
        taskMessageWindows.keySet().removeIf(key -> key.startsWith(prefix));
        privateMessageWindows.remove(teamId + ":" + generation);
        recentPrivateFingerprints.keySet().removeIf(key -> key.startsWith(teamId + ":" + generation + ":"));
    }

    public boolean isProcessable(String teamId, Map<String, String> metadata) {
        if (teamId == null || teamId.isBlank()) return true;
        Snapshot state = states.get(teamId);
        if (state == null || state.status != Status.RUNNING) return false;
        return String.valueOf(state.generation).equals(metadata.get("teamRunGeneration"));
    }

    public boolean isRunning(String teamId) {
        Snapshot state = states.get(teamId);
        return state != null && state.status == Status.RUNNING;
    }

    private Snapshot transition(String teamId, Status status) {
        Snapshot state = getOrCreate(teamId);
        state.status = status;
        state.updatedAt = System.currentTimeMillis();
        states.put(teamId, state);
        save(state);
        return copy(state);
    }

    private Snapshot getOrCreate(String teamId) {
        Snapshot state = states.get(teamId);
        if (state != null) return state;
        state = load(teamId);
        if (state == null) state = new Snapshot(teamId, Status.RUNNING, 1, System.currentTimeMillis());
        states.put(teamId, state);
        return state;
    }

    private Snapshot load(String teamId) {
        try {
            Snapshot value = AtomicJsonStore.readJsonOrNull(path(teamId), MAPPER, Snapshot.class);
            if (value != null) {
                if (value.teamId == null) value.teamId = teamId;
                if (value.status == null) value.status = Status.RUNNING;
                if (value.generation < 1) value.generation = 1;
            }
            return value;
        } catch (Exception e) {
            logger.warn("Failed to load team run state", Map.of("teamId", teamId, "error", String.valueOf(e.getMessage())));
            return null;
        }
    }

    private void save(Snapshot state) {
        try {
            AtomicJsonStore.write(path(state.teamId), MAPPER.writeValueAsString(state));
        } catch (Exception e) {
            logger.warn("Failed to save team run state", Map.of("teamId", state.teamId, "error", String.valueOf(e.getMessage())));
        }
    }

    private Path path(String teamId) {
        return stateDir.resolve(teamId + "-run-state.json");
    }

    private static Snapshot copy(Snapshot s) {
        return new Snapshot(s.teamId, s.status, s.generation, s.updatedAt);
    }
}
