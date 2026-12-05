package com.zl.ai.gladosclaw.team;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Ephemeral collaboration presence. It is deliberately not persisted or sent to the model. */
public final class TeamPresenceStore {
    private static final Duration STALE_AFTER = Duration.ofMinutes(10);

    private final Map<String, Map<String, Presence>> sessions = new ConcurrentHashMap<>();

    public Presence touch(String sessionKey, String username, boolean viewing, boolean typing) {
        if (blank(sessionKey) || blank(username)) return null;
        Instant now = Instant.now();
        Map<String, Presence> participants = sessions.computeIfAbsent(sessionKey,
                ignored -> new ConcurrentHashMap<>());
        Presence presence = new Presence(username, viewing, typing, now);
        participants.put(username, presence);
        removeStale(participants, now);
        return presence.copy();
    }

    public List<Presence> get(String sessionKey) {
        if (blank(sessionKey)) return List.of();
        Map<String, Presence> participants = sessions.get(sessionKey);
        if (participants == null) return List.of();
        removeStale(participants, Instant.now());
        List<Presence> result = new ArrayList<>();
        participants.values().forEach(item -> result.add(item.copy()));
        result.sort(Comparator.comparing(Presence::getUsername));
        return result;
    }

    public void remove(String sessionKey, String username) {
        if (blank(sessionKey) || blank(username)) return;
        Map<String, Presence> participants = sessions.get(sessionKey);
        if (participants != null) {
            participants.remove(username);
            if (participants.isEmpty()) sessions.remove(sessionKey, participants);
        }
    }

    public void clear(String sessionKey) {
        if (sessionKey != null) sessions.remove(sessionKey);
    }

    private void removeStale(Map<String, Presence> participants, Instant now) {
        participants.entrySet().removeIf(entry -> entry.getValue().lastSeen == null
                || Duration.between(entry.getValue().lastSeen, now).compareTo(STALE_AFTER) > 0);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    @RequiredArgsConstructor
    @Getter
    public static final class Presence {
        private final String username;
        private final boolean viewing;
        private final boolean typing;
        private final Instant lastSeen;

        public Map<String, Object> asMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("username", username);
            result.put("viewing", viewing);
            result.put("typing", typing);
            result.put("lastSeen", lastSeen == null ? null : lastSeen.toEpochMilli());
            return result;
        }

        private Presence copy() {
            return new Presence(username, viewing, typing, lastSeen);
        }
    }
}
