package com.zl.ai.gladosclaw.multiagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Durable, server-validated state for a leader election. */
public class TeamElectionState {
    public String electionId;
    public String teamId;
    public String previousLeaderId;
    public String scoreRoundId;
    public long generation;
    /** OPEN 或 CLOSED；终态选举不再接受新票。 */
    public String status = "OPEN";
    public List<String> candidateIds = new ArrayList<>();
    /** One voter maps to one candidate; replacing a vote is explicit and auditable. */
    public Map<String, String> ballots = new LinkedHashMap<>();
    public long createdAtMs;
    public long expiresAtMs;
    public List<String> auditTrail = new ArrayList<>();

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isOpen() {
        return "OPEN".equals(status);
    }

    public boolean isExpired(long now) {
        return expiresAtMs > 0 && now >= expiresAtMs;
    }

    public void audit(String action) {
        auditTrail.add(System.currentTimeMillis() + " " + action);
        if (auditTrail.size() > 100) auditTrail.remove(0);
    }
}
