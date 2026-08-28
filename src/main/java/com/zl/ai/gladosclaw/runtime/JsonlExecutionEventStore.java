package com.zl.ai.gladosclaw.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/** Append-only execution event store with a process-local single writer. */
public final class JsonlExecutionEventStore implements ExecutionEventStore {
    private final Path file;
    private final ObjectMapper mapper;

    public JsonlExecutionEventStore(Path file) {
        this.file = file;
        this.mapper = new ObjectMapper().findAndRegisterModules();
    }

    @Override
    public synchronized void append(ExecutionEvent event) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            String line = mapper.writeValueAsString(event) + System.lineSeparator();
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to append execution event", e);
        }
    }

    @Override
    public synchronized List<ExecutionEvent> events(String executionId) {
        if (executionId == null || !Files.isRegularFile(file)) return List.of();
        List<ExecutionEvent> result = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    ExecutionEvent event = mapper.readValue(line, ExecutionEvent.class);
                    if (executionId.equals(event.executionId())) result.add(event);
                } catch (IOException ignored) {
                    // A torn last line is ignored; prior complete events remain replayable.
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read execution events", e);
        }
        return List.copyOf(result);
    }
}
