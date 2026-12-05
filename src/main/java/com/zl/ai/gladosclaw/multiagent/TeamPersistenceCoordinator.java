package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Owns the delayed snapshot policy for team history, private messages, ratings
 * and shared memory. Message routing and task orchestration stay in
 * {@link MultiAgentService}; this class is the only owner of their persistence
 * scheduling and file serialization boundary.
 */
final class TeamPersistenceCoordinator {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent.persistence");
    private static final long DEBOUNCE_MS = 750;
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final String teamsDir;
    private final ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>> histories;
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>>> privateMessages;
    private final ConcurrentHashMap<String, AgentRating> ratings;
    private final ConcurrentHashMap<String, TeamMemory> memories;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService scheduler;

    TeamPersistenceCoordinator(String teamsDir,
                                ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>> histories,
                                ConcurrentHashMap<String, ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>>> privateMessages,
                                ConcurrentHashMap<String, AgentRating> ratings,
                                ConcurrentHashMap<String, TeamMemory> memories) {
        this.teamsDir = teamsDir;
        this.histories = histories;
        this.privateMessages = privateMessages;
        this.ratings = ratings;
        this.memories = memories;
    }

    void start() {
        if (scheduler != null && !scheduler.isShutdown()) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("multiagent-persistence"));
    }

    void stopAndFlush() {
        ScheduledExecutorService current = scheduler;
        if (current != null) {
            current.shutdownNow();
            scheduler = null;
        }
        Set<String> teamIds = new HashSet<>();
        teamIds.addAll(histories.keySet());
        teamIds.addAll(privateMessages.keySet());
        teamIds.addAll(ratings.keySet());
        teamIds.addAll(memories.keySet());
        teamIds.addAll(pending.keySet());
        teamIds.forEach(this::flushNow);
    }

    void loadTeamHistory(String teamId) {
        try {
            Path file = teamFile(teamId, "-history.json");
            if (!Files.exists(file)) return;
            List<MultiAgentService.TeamMessage> loaded = AtomicJsonStore.readJsonOrNull(
                    file, MAPPER, new TypeReference<List<MultiAgentService.TeamMessage>>() {});
            if (loaded != null && !loaded.isEmpty()) {
                for (MultiAgentService.TeamMessage m : loaded) {
                    // 旧历史迁移：无 messageId 的记录按 (direction,agent,timestamp,content) 确定性补发，
                    // 跨重启稳定、不受 200 条裁剪移位影响（UX-05）。
                    if (m.messageId == null || m.messageId.isBlank()) {
                        m.messageId = "hist-" + Integer.toHexString(java.util.Objects.hash(
                                m.direction, m.agentId, m.timestamp, m.content));
                    }
                    if (m.version <= 0) m.version = 1;
                }
                histories.put(teamId, Collections.synchronizedList(new ArrayList<>(loaded)));
            }
        } catch (Exception e) {
            logger.warn("Failed to load team history", Map.of("teamId", teamId, "error", message(e)));
        }
    }

    void loadPrivateMessages(String teamId) {
        try {
            Path file = teamFile(teamId, "-private.json");
            if (!Files.exists(file)) return;
            Map<String, List<MultiAgentService.TeamMessage>> loaded = AtomicJsonStore.readJsonOrNull(
                    file, MAPPER, new TypeReference<Map<String, List<MultiAgentService.TeamMessage>>>() {});
            if (loaded == null) return;
            ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>> target =
                    privateMessages.computeIfAbsent(teamId, ignored -> new ConcurrentHashMap<>());
            loaded.forEach((key, value) -> target.put(key,
                    Collections.synchronizedList(new ArrayList<>(value == null ? List.of() : value))));
        } catch (Exception e) {
            logger.warn("Failed to load private messages", Map.of("teamId", teamId, "error", message(e)));
        }
    }

    void schedule(String teamId) {
        if (teamId == null) return;
        ScheduledExecutorService current = scheduler;
        if (current == null || current.isShutdown()) {
            flushNow(teamId);
            return;
        }
        pending.computeIfAbsent(teamId, ignored -> current.schedule(
                () -> flushNow(teamId), DEBOUNCE_MS, TimeUnit.MILLISECONDS));
    }

    private void flushNow(String teamId) {
        pending.remove(teamId);
        try {
            synchronized (lock(teamId)) {
                writeHistory(teamId);
                writePrivateMessages(teamId);
                writeRatings(teamId);
                writeMemory(teamId);
            }
        } catch (Exception e) {
            logger.warn("Failed to flush team persistence", Map.of("teamId", teamId, "error", message(e)));
        }
    }

    private void writeHistory(String teamId) throws Exception {
        List<MultiAgentService.TeamMessage> history = histories.get(teamId);
        if (history == null) return;
        List<MultiAgentService.TeamMessage> snapshot;
        synchronized (history) { snapshot = new ArrayList<>(history); }
        AtomicJsonStore.write(teamFile(teamId, "-history.json"), MAPPER.writeValueAsString(snapshot));
    }

    private void writePrivateMessages(String teamId) throws Exception {
        Map<String, List<MultiAgentService.TeamMessage>> snapshot = new LinkedHashMap<>();
        ConcurrentHashMap<String, List<MultiAgentService.TeamMessage>> source = privateMessages.get(teamId);
        if (source == null) return;
        source.forEach((key, value) -> {
            synchronized (value) { snapshot.put(key, new ArrayList<>(value)); }
        });
        AtomicJsonStore.write(teamFile(teamId, "-private.json"), MAPPER.writeValueAsString(snapshot));
    }

    private void writeRatings(String teamId) throws Exception {
        AgentRating rating = ratings.get(teamId);
        if (rating != null) rating.save(teamFile(teamId, "-ratings.json").toFile());
    }

    private void writeMemory(String teamId) throws Exception {
        TeamMemory memory = memories.get(teamId);
        if (memory != null) memory.save(teamFile(teamId, "-memory.json").toFile());
    }

    Object lock(String teamId) {
        if (!WebUtils.isValidIdentifier(teamId)) throw new IllegalArgumentException("非法 teamId: " + teamId);
        return locks.computeIfAbsent(teamId, ignored -> new Object());
    }

    Path teamFile(String teamId, String suffix) {
        if (!WebUtils.isValidIdentifier(teamId)) throw new IllegalArgumentException("非法 teamId: " + teamId);
        Path root = Paths.get(teamsDir).toAbsolutePath().normalize();
        Path file = root.resolve(teamId + suffix).normalize();
        if (!file.startsWith(root)) throw new IllegalArgumentException("teamId 解析越出团队目录: " + teamId);
        return file;
    }

    private static ThreadFactory daemonFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
