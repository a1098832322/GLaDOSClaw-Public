package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackRecommenderTest {
    @Test
    void scoresAttachmentsAndFiltersEnabledAndChannels(@TempDir Path root) {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = new CapabilityPackService(new Config(), sessions, root.resolve("packs"), root.resolve("config.json"));
            var matches = service.getRecommender().recommend(service, "请帮我处理这个模型",
                    List.of(new CapabilityPackRecommender.Attachment("part.stl", "model/stl")), "web:test");
            assertTrue(matches.stream().anyMatch(item -> item.pack().manifest().getId().equals("modeling-3d")));
            assertTrue(matches.size() <= 2);
            assertTrue(matches.get(0).score() >= matches.get(matches.size() - 1).score());
            assertTrue(service.getRecommender().recommend(service, "请帮我处理这个模型",
                    List.of(new CapabilityPackRecommender.Attachment("part.stl", "model/stl")), "telegram:1").isEmpty());
            service.setSessionPacks("web:test", List.of(new com.zl.ai.gladosclaw.session.SessionMetadata.CapabilityPackBinding(
                    "modeling-3d", "1.0.0", "", "user", null)), "owner");
            assertFalse(service.getRecommender().recommend(service, "请帮我处理这个模型",
                    List.of(new CapabilityPackRecommender.Attachment("part.stl", "model/stl")), "web:test")
                    .stream().anyMatch(item -> item.pack().manifest().getId().equals("modeling-3d")));
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    @Test
    void negativeSignalSuppressesFalsePositive(@TempDir Path root) {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            var service = new CapabilityPackService(new Config(), sessions, root.resolve("packs"), root.resolve("config.json"));
            assertTrue(service.getRecommender().recommend(service, "3D 打印机故障，如何维修", List.of(), "web:test")
                    .stream().noneMatch(item -> item.pack().manifest().getId().equals("modeling-3d")));
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }
}
