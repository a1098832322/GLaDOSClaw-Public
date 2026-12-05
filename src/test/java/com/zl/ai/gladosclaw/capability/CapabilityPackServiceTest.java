package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackServiceTest {
    @Test
    void webSessionPersistsAndReloadsBinding(@TempDir Path root) throws Exception {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try {
            Config config = new Config();
            config.getAgent().setWorkspace(root.resolve("workspace").toString());
            try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
                var service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
                var result = service.setSessionPacks("web:test", List.of(binding("writing", "user")), "owner");
                assertEquals(1, result.size());
                assertEquals("1.0.0", result.get(0).getVersion());
                assertEquals(result.get(0).getId(), sessions.getOrCreate("web:test").getMetadata().getCapabilityPacks().get(0).getId());
                assertEquals(result.get(0).getContentHash(), sessions.getOrCreate("web:test").getMetadata().getCapabilityPacks().get(0).getContentHash());
                assertEquals(result.get(0).getEnabledAt(), sessions.getOrCreate("web:test").getMetadata().getCapabilityPacks().get(0).getEnabledAt());
                assertEquals(1, service.snapshot("web:test").packs().size());
                assertEquals(0, service.snapshot("telegram:group").packs().size());
                try (SessionManager restored = new SessionManager(root.resolve("sessions").toString())) {
                    var restoredService = new CapabilityPackService(config, restored, root.resolve("packs"), root.resolve("config.json"));
                    assertEquals(1, restoredService.sessionPacks("web:test").size());
                }
            }
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    @Test
    void defaultsApplyToBotAndAdminConfigurationIsDurable(@TempDir Path root) throws Exception {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try {
            Config config = new Config();
            try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
                var service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
                service.setDefaults(List.of("coding"), "owner");
                assertEquals(1, service.snapshot("telegram:123").packs().size());
                assertEquals(List.of("coding"), Config.class.cast(com.zl.ai.gladosclaw.config.ConfigLoader.load(root.resolve("config.json").toString()))
                        .getCapabilityPacks().getDefaults());
                assertThrows(IllegalArgumentException.class, () -> service.setSessionPacks("telegram:123", List.of(binding("writing", "user")), "owner"));
            }
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    @Test
    void draftCannotBeEnabledOrDefault(@TempDir Path root) throws Exception {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try {
            Config config = new Config();
            try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
                var service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
                var copied = service.copyAsLocal("writing", "writing-custom", "owner");
                assertEquals("draft", copied.get("status"));
                assertThrows(IllegalArgumentException.class,
                        () -> service.setSessionPacks("web:test", List.of(binding("writing-custom", "user")), "owner"));
                assertThrows(IllegalArgumentException.class, () -> service.copyAsLocal("writing", "coding", "owner"));
            }
        } finally {
            if (home == null) System.clearProperty("user.home"); else System.setProperty("user.home", home);
        }
    }

    private static SessionMetadata.CapabilityPackBinding binding(String id, String enabledBy) {
        return new SessionMetadata.CapabilityPackBinding(id, "", "", enabledBy, null);
    }
}
