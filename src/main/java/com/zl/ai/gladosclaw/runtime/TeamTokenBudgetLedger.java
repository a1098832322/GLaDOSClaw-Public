package com.zl.ai.gladosclaw.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** Shared team/generation token ledger with atomic reservation and recovery. */
public final class TeamTokenBudgetLedger {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Counter {
        final AtomicLong used = new AtomicLong();
        final AtomicLong reserved = new AtomicLong();
        final AtomicLong released = new AtomicLong();
        final AtomicLong estimated = new AtomicLong();
        final AtomicLong unknown = new AtomicLong();
    }

    public enum RequestState { RESERVED, RECOVERY_REQUIRED, SETTLED, RELEASED }

    /** Provider-side state used to close a reservation after a process restart. */
    public enum RemoteRequestState { COMPLETED, NOT_SUBMITTED, PENDING, UNKNOWN }

    public record RecoveryRecord(String requestId, String teamId, long generation, long estimate,
                                 long actual, String remoteRequestId, long recoveryDeadlineAt,
                                 RequestState state) {}

    private static final class RequestRecord {
        public String requestId;
        public String teamId;
        public long generation;
        public long estimate;
        public long actual;
        public String remoteRequestId = "";
        public long recoveryDeadlineAt;
        public RequestState state = RequestState.RESERVED;

        RequestRecord() { }

        RequestRecord(String requestId, String teamId, long generation, long estimate) {
            this.requestId = requestId;
            this.teamId = teamId;
            this.generation = generation;
            this.estimate = estimate;
        }
    }

    public enum RecoveryState { HEALTHY, CORRUPT, INCOMPATIBLE, PERSISTENCE_FAILED }

    private static final int CURRENT_SCHEMA_VERSION = 3;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, RequestRecord> requests = new ConcurrentHashMap<>();
    @Getter
    private volatile long budgetTokens;
    private volatile Path persistencePath;
    @Getter
    private volatile RecoveryState recoveryState = RecoveryState.HEALTHY;
    private volatile boolean persistenceHealthy = true;

    public record Reservation(String requestId, String teamId, long generation, long estimate, boolean accepted) {
        /** Compatibility constructor for callers that only carried ledger coordinates. */
        public Reservation(String teamId, long generation, long estimate, boolean accepted) {
            this(UUID.randomUUID().toString(), teamId, generation, estimate, accepted);
        }

        public static Reservation rejected(String teamId, long generation, long estimate) {
            return new Reservation(UUID.randomUUID().toString(), teamId, generation, estimate, false);
        }
    }

    public TeamTokenBudgetLedger() { this(0); }
    public TeamTokenBudgetLedger(long budgetTokens) { setBudgetTokens(budgetTokens); }
    public void setBudgetTokens(long budgetTokens) { this.budgetTokens = Math.max(0, budgetTokens); }

    public void setPersistencePath(Path path) { this.persistencePath = path == null ? null : path.toAbsolutePath().normalize(); }

    public boolean isRecoveryBlocked() {
        return recoveryState != RecoveryState.HEALTHY || !persistenceHealthy;
    }

    public long getUsage(String teamId, long generation) {
        Counter counter = counters.get(key(teamId, generation));
        return counter == null ? 0 : counter.used.get();
    }

    public long getReserved(String teamId, long generation) {
        Counter counter = counters.get(key(teamId, generation));
        return counter == null ? 0 : counter.reserved.get();
    }

    /** Atomically reserves estimated request cost before a provider call. */
    public Reservation tryReserve(String teamId, long generation, long estimate) {
        return tryReserve(teamId, generation, estimate, UUID.randomUUID().toString());
    }

    /** Atomically reserves estimated request cost for a stable provider request id. */
    public Reservation tryReserve(String teamId, long generation, long estimate, String requestId) {
        long amount = Math.max(0, estimate);
        String id = requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
        if (teamId == null || teamId.isBlank() || amount == 0) {
            return new Reservation(id, teamId, generation, amount, true);
        }
        if (isRecoveryBlocked()) return new Reservation(id, teamId, generation, amount, false);
        Counter counter = counters.computeIfAbsent(key(teamId, generation), ignored -> new Counter());
        synchronized (requests) {
            RequestRecord previous = requests.get(id);
            if (previous != null) {
                if (!teamId.equals(previous.teamId) || generation != previous.generation || amount != previous.estimate) {
                    return new Reservation(id, teamId, generation, amount, false);
                }
                return new Reservation(id, teamId, generation, amount, true);
            }
            synchronized (counter) {
                long used = counter.used.get();
                long reserved = counter.reserved.get();
                if (budgetTokens > 0 && (used > budgetTokens || reserved > budgetTokens - used
                        || amount > budgetTokens - used - reserved)) {
                    return new Reservation(id, teamId, generation, amount, false);
                }
                counter.reserved.addAndGet(amount);
                requests.put(id, new RequestRecord(id, teamId, generation, amount));
                if (!persistQuietly()) {
                    requests.remove(id);
                    counter.reserved.addAndGet(-amount);
                    return new Reservation(id, teamId, generation, amount, false);
                }
                return new Reservation(id, teamId, generation, amount, true);
            }
        }
    }

    /** Reserves a request while retaining the provider correlation id and recovery deadline. */
    public Reservation tryReserve(String teamId, long generation, long estimate, String requestId,
                                  String remoteRequestId, long recoveryDeadlineAt) {
        Reservation reservation = tryReserve(teamId, generation, estimate, requestId);
        if (reservation.accepted() && reservation.estimate() > 0) {
            synchronized (requests) {
                RequestRecord record = requests.get(reservation.requestId());
                if (record != null) {
                    record.remoteRequestId = remoteRequestId == null ? "" : remoteRequestId;
                    record.recoveryDeadlineAt = Math.max(0, recoveryDeadlineAt);
                    persistQuietly();
                }
            }
        }
        return reservation;
    }

    public void updateRemoteRequest(Reservation reservation, String remoteRequestId, long recoveryDeadlineAt) {
        if (reservation == null || !reservation.accepted()) return;
        synchronized (requests) {
            RequestRecord record = requests.get(reservation.requestId());
            if (record == null || record.state != RequestState.RESERVED) return;
            if (!sameReservation(record, reservation)) return;
            record.remoteRequestId = remoteRequestId == null ? "" : remoteRequestId;
            record.recoveryDeadlineAt = Math.max(0, recoveryDeadlineAt);
            persistQuietly();
        }
    }

    /** Returns reservations that require an explicit provider query or operator decision. */
    public java.util.List<RecoveryRecord> recoveryRequired() {
        synchronized (requests) {
            return requests.values().stream()
                    .filter(record -> record.state == RequestState.RECOVERY_REQUIRED)
                    .map(TeamTokenBudgetLedger::recoveryRecord)
                    .toList();
        }
    }

    public boolean hasRecoveryRequired() { return !recoveryRequired().isEmpty(); }

    /** Returns a sanitized request snapshot for the admin recovery endpoint. */
    public Optional<RecoveryRecord> request(String requestId) {
        if (requestId == null || requestId.isBlank()) return Optional.empty();
        synchronized (requests) {
            RequestRecord record = requests.get(requestId);
            return record == null ? Optional.empty() : Optional.of(recoveryRecord(record));
        }
    }

    /** Resolves recovered reservations using a trusted provider-status lookup. */
    public int recoverPending(Function<String, RemoteRequestState> statusLookup, long now) {
        int resolved = 0;
        for (RecoveryRecord record : recoveryRequired()) {
            RemoteRequestState state = statusLookup == null || record.remoteRequestId().isBlank()
                    ? RemoteRequestState.UNKNOWN : statusLookup.apply(record.remoteRequestId());
            if (state == RemoteRequestState.COMPLETED) {
                if (adminSettle(record.requestId(), record.estimate(), true)) resolved++;
            } else if (state == RemoteRequestState.NOT_SUBMITTED) {
                if (adminRelease(record.requestId())) resolved++;
            } else if (record.recoveryDeadlineAt() > 0 && now >= record.recoveryDeadlineAt()) {
                // A timeout never guesses the provider outcome. It remains visible for an operator.
                continue;
            }
        }
        return resolved;
    }

    public boolean adminSettle(String requestId, long actualTokens, boolean usageKnown) {
        return resolveRecovered(requestId, true, actualTokens, usageKnown);
    }

    public boolean adminRelease(String requestId) {
        return resolveRecovered(requestId, false, 0, true);
    }

    /** Settles a reservation, returning unused estimate and charging actual usage. */
    public boolean settle(Reservation reservation, long actualTokens) {
        if (reservation == null || !reservation.accepted() || reservation.teamId() == null
                || reservation.teamId().isBlank() || reservation.estimate() <= 0) return true;
        return settle(reservation, actualTokens, true);
    }

    /** Settles with a conservative estimate when the provider omitted usage. */
    public boolean settle(Reservation reservation, long actualTokens, boolean usageKnown) {
        if (reservation == null || !reservation.accepted() || reservation.teamId() == null
                || reservation.teamId().isBlank() || reservation.estimate() <= 0) return true;
        Counter counter = counters.computeIfAbsent(key(reservation.teamId(), reservation.generation()), ignored -> new Counter());
        synchronized (requests) {
            RequestRecord request = requests.get(reservation.requestId());
            if (request == null) return false;
            if (!sameReservation(request, reservation)) return false;
            if (request.state != RequestState.RESERVED) {
                return request.state == RequestState.SETTLED
                        && (budgetTokens <= 0 || counter.used.get() <= budgetTokens);
            }
            synchronized (counter) {
                counter.reserved.addAndGet(-Math.min(request.estimate, counter.reserved.get()));
                long actual = Math.max(0, actualTokens);
                if (budgetTokens > 0 && actual > budgetTokens - counter.used.get()) {
                    request.state = RequestState.RECOVERY_REQUIRED;
                    persistQuietly();
                    return false;
                }
                counter.used.addAndGet(actual);
                counter.released.addAndGet(Math.max(0, request.estimate - actual));
                if (!usageKnown) {
                    counter.estimated.addAndGet(actual);
                    counter.unknown.incrementAndGet();
                }
                request.actual = actual;
                request.state = RequestState.SETTLED;
                persistQuietly();
                return budgetTokens <= 0 || counter.used.get() <= budgetTokens;
            }
        }
    }

    public void release(Reservation reservation) {
        if (reservation == null || !reservation.accepted() || reservation.teamId() == null
                || reservation.teamId().isBlank() || reservation.estimate() <= 0) return;
        Counter counter = counters.get(key(reservation.teamId(), reservation.generation()));
        if (counter == null) return;
        synchronized (requests) {
            RequestRecord request = requests.get(reservation.requestId());
            if (request == null || !sameReservation(request, reservation)
                    || request.state != RequestState.RESERVED) return;
            synchronized (counter) {
                long returned = Math.min(request.estimate, counter.reserved.get());
                counter.reserved.addAndGet(-returned);
                counter.released.addAndGet(returned);
                request.state = RequestState.RELEASED;
                persistQuietly();
            }
        }
    }

    /** Backwards-compatible actual-usage accounting. */
    public boolean tryConsume(String teamId, long generation, long tokens) {
        Reservation reservation = tryReserve(teamId, generation, tokens);
        return reservation.accepted() && settle(reservation, tokens);
    }

    public Map<String, Map<String, Long>> snapshot() {
        Map<String, Map<String, Long>> result = new LinkedHashMap<>();
        counters.forEach((key, counter) -> {
            Map<String, Long> value = new LinkedHashMap<>();
            value.put("used", counter.used.get());
            value.put("reserved", counter.reserved.get());
            value.put("released", counter.released.get());
            value.put("estimated", counter.estimated.get());
            value.put("unknown", counter.unknown.get());
            result.put(key, value);
        });
        return result;
    }

    /** Persists only budget counters, never task content or credentials. */
    public synchronized void persist(Path file) throws IOException {
        if (file == null) return;
        Path target = file.toAbsolutePath().normalize();
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        ObjectNode root = JSON.createObjectNode().put("schemaVersion", CURRENT_SCHEMA_VERSION).put("budgetTokens", budgetTokens);
        root.set("counters", JSON.valueToTree(snapshot()));
        root.set("requests", JSON.valueToTree(requests));
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writeValueAsString(root));
        try {
            Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static TeamTokenBudgetLedger restore(Path file, long configuredBudget) {
        TeamTokenBudgetLedger ledger = new TeamTokenBudgetLedger(configuredBudget);
        if (file == null || !Files.isRegularFile(file)) return ledger;
        try {
            JsonNode root = JSON.readTree(Files.readString(file));
            if (root == null || !root.isObject()) throw new IOException("ledger root is not an object");
            int version = root.path("schemaVersion").asInt(1);
            if (version > CURRENT_SCHEMA_VERSION || !root.path("counters").isObject()) {
                ledger.recoveryState = version > CURRENT_SCHEMA_VERSION ? RecoveryState.INCOMPATIBLE : RecoveryState.CORRUPT;
                return ledger;
            }
            root.path("counters").fields().forEachRemaining(entry -> {
                Counter counter = new Counter();
                counter.used.set(Math.max(0, entry.getValue().path("used").asLong()));
                counter.reserved.set(Math.max(0, entry.getValue().path("reserved").asLong()));
                counter.released.set(Math.max(0, entry.getValue().path("released").asLong()));
                counter.estimated.set(Math.max(0, entry.getValue().path("estimated").asLong()));
                counter.unknown.set(Math.max(0, entry.getValue().path("unknown").asLong()));
                ledger.counters.put(entry.getKey(), counter);
            });
            JsonNode persistedRequests = root.path("requests");
            if (persistedRequests.isObject()) {
                persistedRequests.fields().forEachRemaining(entry -> {
                    try {
                        RequestRecord request = JSON.treeToValue(entry.getValue(), RequestRecord.class);
                        if (request.requestId == null || request.teamId == null || request.estimate < 0
                                || request.state == null) throw new IllegalArgumentException("invalid request");
                        // A process cannot prove that an in-flight provider call was cancelled.
                        // Preserve its reservation but require an explicit recovery decision.
                        if (request.state == RequestState.RESERVED) request.state = RequestState.RECOVERY_REQUIRED;
                        ledger.requests.put(entry.getKey(), request);
                    } catch (Exception e) {
                        throw new IllegalStateException("invalid ledger request", e);
                    }
                });
            }
        } catch (Exception ignored) {
            ledger.recoveryState = RecoveryState.CORRUPT;
        }
        return ledger;
    }

    private boolean persistQuietly() {
        Path path = persistencePath;
        if (path == null) return true;
        try {
            persist(path);
            persistenceHealthy = true;
            return true;
        } catch (IOException ignored) {
            persistenceHealthy = false;
            recoveryState = RecoveryState.PERSISTENCE_FAILED;
            return false;
        }
    }

    private static String key(String teamId, long generation) {
        return String.valueOf(teamId) + ":" + Math.max(1, generation);
    }

    private static boolean sameReservation(RequestRecord record, Reservation reservation) {
        return record != null && reservation != null
                && java.util.Objects.equals(record.requestId, reservation.requestId())
                && java.util.Objects.equals(record.teamId, reservation.teamId())
                && record.generation == reservation.generation()
                && record.estimate == reservation.estimate();
    }

    private static RecoveryRecord recoveryRecord(RequestRecord record) {
        return new RecoveryRecord(record.requestId, record.teamId, record.generation, record.estimate,
                record.actual, record.remoteRequestId, record.recoveryDeadlineAt, record.state);
    }

    private boolean resolveRecovered(String requestId, boolean settle, long actualTokens, boolean usageKnown) {
        if (requestId == null || requestId.isBlank()) return false;
        synchronized (requests) {
            RequestRecord record = requests.get(requestId);
            if (record == null || record.state != RequestState.RECOVERY_REQUIRED) return false;
            Counter counter = counters.computeIfAbsent(key(record.teamId, record.generation), ignored -> new Counter());
            synchronized (counter) {
                long actual = Math.max(0, actualTokens);
                if (settle && budgetTokens > 0 && actual > budgetTokens - counter.used.get()) return false;
                long returned = Math.min(record.estimate, counter.reserved.get());
                counter.reserved.addAndGet(-returned);
                if (settle) {
                    counter.used.addAndGet(actual);
                    counter.released.addAndGet(Math.max(0, record.estimate - actual));
                    if (!usageKnown) {
                        counter.estimated.addAndGet(actual);
                        counter.unknown.incrementAndGet();
                    }
                    record.actual = actual;
                    record.state = RequestState.SETTLED;
                } else {
                    counter.released.addAndGet(returned);
                    record.state = RequestState.RELEASED;
                }
                persistQuietly();
                return true;
            }
        }
    }
}
