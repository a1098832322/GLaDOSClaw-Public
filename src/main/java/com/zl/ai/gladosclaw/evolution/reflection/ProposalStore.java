package com.zl.ai.gladosclaw.evolution.reflection;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Durable source of truth for reflection proposal state. */
public final class ProposalStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("reflection.proposals");

    private final Path file;
    private final ObjectMapper mapper;

    public ProposalStore(Path reflectionRoot) {
        this.file = reflectionRoot.resolve("proposals.json");
        this.mapper = new ObjectMapper();
        this.mapper.registerModule(new JavaTimeModule());
        this.mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public List<RepairProposal> load() {
        List<RepairProposal> proposals = AtomicJsonStore.readJsonOrNull(file, mapper, new TypeReference<>() {});
        return proposals == null ? List.of() : proposals;
    }

    public void save(List<RepairProposal> proposals) {
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(proposals));
        } catch (Exception e) {
            logger.error("Failed to persist reflection proposals", Map.of(
                    "file", file.toString(), "error", e.getMessage()));
        }
    }

    Path getFile() {
        return file;
    }
}
