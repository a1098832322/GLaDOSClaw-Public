package com.zl.ai.gladosclaw.feedback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** 基于 JSON 文件的反馈存储 */
public class FeedbackStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private final Path dir;

    public FeedbackStore(String basePath) {
        this.dir = Paths.get(basePath, "feedback");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public List<FeedbackEntry> listAll() {
        List<FeedbackEntry> list = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
            for (Path p : ds) {
                try {
                    list.add(MAPPER.readValue(p.toFile(), FeedbackEntry.class));
                } catch (Exception ignored) {}
            }
        } catch (IOException ignored) {}
        list.sort((a, b) -> Long.compare(b.getCreatedAt(), a.getCreatedAt()));
        return list;
    }

    public List<FeedbackEntry> listPublic() {
        return listAll().stream()
                .filter(f -> f.isPublic() && !"deleted".equals(f.getStatus()))
                .collect(Collectors.toList());
    }

    public FeedbackEntry get(String id) {
        if (!isValidId(id)) return null;
        Path p = dir.resolve(id + ".json");
        if (Files.exists(p)) {
            try { return MAPPER.readValue(p.toFile(), FeedbackEntry.class); } catch (Exception ignored) {}
        }
        return null;
    }

    public void save(FeedbackEntry entry) {
        if (entry == null || !isValidId(entry.getId())) return;
        entry.setUpdatedAt(System.currentTimeMillis());
        Path p = dir.resolve(entry.getId() + ".json");
        try { MAPPER.writeValue(p.toFile(), entry); } catch (IOException ignored) {}
    }

    public boolean delete(String id) {
        if (!isValidId(id)) return false;
        try { return Files.deleteIfExists(dir.resolve(id + ".json")); } catch (IOException e) { return false; }
    }

    private boolean isValidId(String id) {
        return id != null && id.matches("^[A-Za-z0-9_-]{1,128}$");
    }
}
