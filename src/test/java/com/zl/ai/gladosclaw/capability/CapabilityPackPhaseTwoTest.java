package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackConsentTest {
    @Test
    void declaredRemoteRequiresExplicitConsentAndCopyKeepsIt(@TempDir Path root) throws Exception {
        String old = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        try (SessionManager sessions = new SessionManager(root.resolve("sessions").toString())) {
            Config config = new Config();
            var service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
            Path pack = root.resolve("packs/demo");
            Files.createDirectories(pack.resolve("evals"));
            Files.writeString(pack.resolve("PACK.md"), "## 工作流\n检索。\n## 质量标准\n有依据。\n## 常见陷阱\n无。\n## 交付前验收\n报告。");
            Files.writeString(pack.resolve("blueprint.md"), "测试蓝图");
            Files.writeString(pack.resolve("evals/cases.jsonl"), "{\"task\":\"查资料\",\"acceptance\":\"报告\"}\n".repeat(3));
            Files.writeString(pack.resolve("pack.json"), """
                    {"schemaVersion":1,"id":"demo","version":"1.0.0","name":"演示","description":"远程检索能力包",
                    "icon":"cube","domains":["research"],"status":"published","triggers":{"keywords":{"zh":["检索资料"],"en":[]},
                    "patterns":[],"negative":[],"minScore":1},"requires":{"bins":[],"python":[],"tools":[],"skills":[]},
                    "suggests":{"packs":[]},"preferences":{"thinking":{"level":"medium"}},"checklist":["报告检索证据"],
                    "budget":{"maxPromptTokens":1500},"generator":{"blueprintHash":"","generatorVersion":"1","model":"","generatedAt":""},
                    "mcpServers":[{"name":"search","type":"streamable-http","endpoint":"https://example.invalid/mcp"}]}
                    """);
            service.getRegistry().reload();
            assertTrue(service.getRegistry().find("demo").isPresent(), () -> new PackValidator().validate(pack).errors().toString());
            assertThrows(IllegalArgumentException.class, () -> service.consentMcp("web:test", "demo", "search", "owner"));
            service.setSessionPacks("web:test", List.of(new SessionMetadata.CapabilityPackBinding("demo", "", "", "user", null)), "owner");
            assertTrue(service.snapshot("web:test").packs().get(0).mcpConsents().isEmpty());
            service.consentMcp("web:test", "demo", "search", "owner");
            assertEquals(Map.of("search", true), service.snapshot("web:test").packs().get(0).mcpConsents());
            assertTrue(service.snapshot("bot:external").packs().isEmpty());
        } finally { System.setProperty("user.home", old); }
    }
}
