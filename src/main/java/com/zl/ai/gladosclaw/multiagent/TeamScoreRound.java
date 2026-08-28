package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Durable scoring contract for one completed team-work generation. */
public class TeamScoreRound {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public String roundId;
    public String teamId;
    public long generation;
    public List<String> participantIds = new ArrayList<>();
    public long openedAtMs;
    public long deadlineAtMs;
    /** OPEN or SETTLED. A settled round may be explicitly recomputed after user feedback. */
    public String status = "OPEN";
    public long settledAtMs;
    public boolean notificationSent;

    public boolean isOpen() { return "OPEN".equals(status); }
    public boolean isDue(long now) { return isOpen() && deadlineAtMs > 0 && now >= deadlineAtMs; }

    public void normalizeParticipants() {
        participantIds = new ArrayList<>(new LinkedHashSet<>(participantIds == null ? List.of() : participantIds));
    }

    static TeamScoreRound load(File file) {
        if (!file.exists()) return null;
        TeamScoreRound round = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, TeamScoreRound.class);
        if (round != null) round.normalizeParticipants();
        return round;
    }

    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }
}
